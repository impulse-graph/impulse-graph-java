package org.impulsegraph.compiler.impscm;

import org.impulsegraph.api.Decimal64;
import org.impulsegraph.api.OutputColumnMeta;
import org.impulsegraph.storage.csr.BinarySnapshotLoader;
import org.impulsegraph.storage.csr.DefaultSnapshotBuilder;
import org.impulsegraph.storage.csr.GraphSnapshot;
import org.impulsegraph.storage.csr.RelationSnapshot;
import org.impulsegraph.vm.ImpulseInterpreter;
import org.impulsegraph.vm.ImpulseSnapshotAdapter;
import org.impulsegraph.vm.ImpulseSnapshotView;
import org.impulsegraph.vm.ImpulseWorkspace;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import org.impulsegraph.api.memory.OffHeapArena;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.impulsegraph.vm.ImpulseIsaTables.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies post-fuzz compiler decimal optimizations & DCE:
 * <ol>
 * <li>Non-nullable {@code ALWAYS_TRUE} scan elision vs. nullable 3VL
 * {@code IS_NOT_NULL} preservation.</li>
 * <li>Dead-frontier ({@code knownEmpty}) propagation across {@code filter},
 * {@code walk}, and {@code set-intersect}.</li>
 * <li>Compile-time {@code DECIMAL64} arithmetic constant folding with safe
 * runtime fallback on overflow and division by zero.</li>
 * </ol>
 */
class ImpScmDecimalDceAndFoldingTest {

	private static final byte TYPE_DECIMAL64 = (byte) 0x15;
	private static final byte TYPE_DECIMAL64_NULLABLE = (byte) (0x15 | 0x80);

	private static int countOpcode(long[] codeWords, int targetOp) {
		int count = 0;
		for (int i = 0; i < codeWords.length; i++) {
			int op = (int) (codeWords[i] & 0xFFL);
			if (op == targetOp) {
				count++;
			}
			// Skip 2nd word of .ext instructions (OP_LOAD_CONST subop 4,5,6)
			if (op == OP_LOAD_CONST) {
				int sub = (int) ((codeWords[i] >>> 8) & 0xFL);
				if (sub >= 4 && sub <= 6) {
					i++;
				}
			}
		}
		return count;
	}

	private static Path buildItemSnapshot(Path dir) throws Exception {
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			// 5 Item nodes with prices: [10.00, 10.82, 10.83, 20.00, 25.00]
			// Nullable column `opt_price` has node 1 and node 3 NULL (valid bits: 0b10101 =
			// 0x15).
			long[] prices = {1000L, 1082L, 1083L, 2000L, 2500L};
			ByteBuffer pBuf = ByteBuffer.allocate(prices.length * 8).order(ByteOrder.LITTLE_ENDIAN);
			for (long v : prices) {
				pBuf.putLong(v);
			}
			byte[] validBitmap = new byte[]{0x15}; // bits 0, 2, 4 valid; bits 1, 3 NULL

			RelationSnapshot rel = new RelationSnapshot(arena, 5, 4, new int[]{0, 1, 2, 3, 4, 4},
					new int[]{1, 2, 3, 4});
			GraphSnapshot raw = new GraphSnapshot(arena, Map.of("LINK", rel));
			byte[] bytes = new DefaultSnapshotBuilder().withVersion((short) 11).withDomain(0, "Item", (byte) 0x03, 5L)
					.withDomainAttribute(0, "price", TYPE_DECIMAL64, 1, 10, 2, pBuf.array(), null, null)
					.withDomainAttribute(0, "opt_price", TYPE_DECIMAL64_NULLABLE, 1, 10, 2, pBuf.array(), null,
							validBitmap)
					.build(new BinarySnapshotLoader.DefaultLoadedSnapshot(0x494D5053, (short) 11, raw, Map.of(),
							Map.of(), Map.of(), Map.of()));
			Path path = dir.resolve("items.imps");
			Files.write(path, bytes);
			return path;
		}
	}

	@Test
	void alwaysTrueElidesNodeFilterOnNonNullableAndPreservesIsNotNullOnNullable(@TempDir Path tempDir)
			throws Exception {
		Path path = buildItemSnapshot(tempDir);
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(path, arena).graph();
			ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(snap);
			ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{5}, view);

			// Non-nullable price != 19.995 -> ALWAYS_TRUE -> 0 OP_NODE_FILTER words!
			String qNonNull = "(query (let ([all (domain-all \"Item\")] "
					+ "[f (node-filter all \"price\" != (dec \"19.995\" 10 3))]) "
					+ "(collect :frontier-ids \"hits\" f)))";
			var crNonNull = ImpScmCompiler.compile(qNonNull, snap, true);
			assertEquals(0, countOpcode(crNonNull.codeWords(), OP_NODE_FILTER),
					"Non-nullable ALWAYS_TRUE must elide OP_NODE_FILTER completely");
			assertEquals(0, countOpcode(crNonNull.codeWords(), OP_SCALAR_DECIMAL_ALU));

			ImpulseWorkspace wsNonNull = new ImpulseWorkspace(16);
			ImpulseInterpreter.execute(crNonNull.codeWords(), bind, wsNonNull);
			assertEquals(IMPULSE_VM_OK, wsNonNull.status);
			assertEquals(5, wsNonNull.outputs.get(0).length);

			// Nullable opt_price != 19.995 -> ALWAYS_TRUE -> MUST emit OP_NODE_FILTER
			// (IS_NOT_NULL) and exclude NULL rows 1 and 3!
			String qNullable = "(query (let ([all (domain-all \"Item\")] "
					+ "[f (node-filter all \"opt_price\" != (dec \"19.995\" 10 3))]) "
					+ "(collect :frontier-ids \"hits\" f)))";
			var crNullable = ImpScmCompiler.compile(qNullable, snap, true);
			assertEquals(1, countOpcode(crNullable.codeWords(), OP_NODE_FILTER),
					"Nullable ALWAYS_TRUE must keep OP_NODE_FILTER.is_not_null for 3VL NULL exclusion");

			ImpulseWorkspace wsNullable = new ImpulseWorkspace(16);
			ImpulseInterpreter.execute(crNullable.codeWords(), bind, wsNullable);
			assertEquals(IMPULSE_VM_OK, wsNullable.status);
			assertEquals(3, wsNullable.outputs.get(0).length);
			assertEquals(0L, wsNullable.outputs.get(0).i64Data[0]);
			assertEquals(2L, wsNullable.outputs.get(0).i64Data[1]);
			assertEquals(4L, wsNullable.outputs.get(0).i64Data[2]);
		}
	}

	@Test
	void deadFrontierPropagationEliminatesDownstreamWalkFilterAndIntersect(@TempDir Path tempDir) throws Exception {
		Path path = buildItemSnapshot(tempDir);
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(path, arena).graph();
			ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(snap);
			ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{5}, view);

			// Pipeline: ALWAYS_FALSE filter -> walk -> filter -> set-intersect
			String qPipe = "(query (let (" + "[all (domain-all \"Item\")] "
					+ "[f0 (node-filter all \"price\" = (dec \"19.995\" 10 3))] " + "[f1 (walk :fwd \"LINK\" f0)] "
					+ "[f2 (node-filter f1 \"price\" > (dec \"10.00\" 10 2))] " + "[f3 (set-intersect f2 all)]) "
					+ "(collect :frontier-ids \"hits\" f3)))";
			var cr = ImpScmCompiler.compile(qPipe, snap, true);
			assertEquals(0, countOpcode(cr.codeWords(), OP_WALK), "Dead frontier must eliminate downstream OP_WALK");
			assertEquals(0, countOpcode(cr.codeWords(), OP_NODE_FILTER),
					"Dead frontier must eliminate downstream OP_NODE_FILTER");
			assertEquals(0, countOpcode(cr.codeWords(), OP_SET_OP),
					"Dead frontier must eliminate downstream OP_SET_OP.intersect");

			ImpulseWorkspace ws = new ImpulseWorkspace(16);
			ImpulseInterpreter.execute(cr.codeWords(), bind, ws);
			assertEquals(IMPULSE_VM_OK, ws.status);
			assertEquals(0, ws.outputs.get(0).length);

			// Explicit (empty-frontier "Item") also eliminates downstream walk/filter
			String qEmpty = "(query (let (" + "[e (empty-frontier \"Item\")] " + "[w (walk :fwd \"LINK\" e)] "
					+ "[f (node-filter w \"price\" > (dec \"1.00\" 10 2))]) " + "(collect :frontier-ids \"hits\" f)))";
			var crEmpty = ImpScmCompiler.compile(qEmpty, snap, true);
			assertEquals(0, countOpcode(crEmpty.codeWords(), OP_WALK));
			assertEquals(0, countOpcode(crEmpty.codeWords(), OP_NODE_FILTER));

			ImpulseWorkspace wsEmpty = new ImpulseWorkspace(16);
			ImpulseInterpreter.execute(crEmpty.codeWords(), bind, wsEmpty);
			assertEquals(IMPULSE_VM_OK, wsEmpty.status);
			assertEquals(0, wsEmpty.outputs.get(0).length);
		}
	}

	@Test
	void decimalConstantFoldingExactZeroAluAndSafeFallback(@TempDir Path tempDir) throws Exception {
		// 1. Mixed-scale constant folding: *, +, -, / -> 0 OP_SCALAR_DECIMAL_ALU words
		record FoldCase(String expr, BigDecimal expected) {
		}
		FoldCase[] cases = {new FoldCase("(* (dec \"10.00\" 10 2) (dec \"1.0825\" 10 4))", new BigDecimal("10.825000")),
				new FoldCase("(+ (dec \"1.50\" 10 2) (dec \"0.005\" 10 3))", new BigDecimal("1.505")),
				new FoldCase("(- (dec \"10.00\" 10 2) (dec \"0.005\" 10 3))", new BigDecimal("9.995")),
				new FoldCase("(/ (dec \"10.00\" 10 2) (dec \"4\" 10 0))", new BigDecimal("2.500000"))};
		for (FoldCase tc : cases) {
			String src = "(query (collect :scalar \"res\" " + tc.expr + "))";
			var cr = ImpScmCompiler.compile(src, null, true);
			assertEquals(0, countOpcode(cr.codeWords(), OP_SCALAR_DECIMAL_ALU),
					"Constant decimal expression must fold with 0 OP_SCALAR_DECIMAL_ALU: " + tc.expr);
			OutputColumnMeta meta = cr.outputSchema().get(0);
			assertTrue(meta.isDecimal());

			ImpulseWorkspace ws = new ImpulseWorkspace(16);
			ImpulseInterpreter.execute(cr.codeWords(), null, ws);
			assertEquals(IMPULSE_VM_OK, ws.status, tc.expr);
			Decimal64 actual = new Decimal64(ws.outputs.get(0).i64Data[0], meta.precision(), meta.scale());
			assertEquals(0, tc.expected.compareTo(actual.toBigDecimal()),
					tc.expr + " expected " + tc.expected + " got " + actual);
		}

		// 2. End-to-end: price > 10.00d * 1.0825d folds straight into
		// DecimalBoundaryFolder with 0 OP_SCALAR_DECIMAL_ALU!
		Path path = buildItemSnapshot(tempDir);
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(path, arena).graph();
			ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(snap);
			ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{5}, view);

			String qFilter = "(query (let ([all (domain-all \"Item\")] "
					+ "[f (node-filter all \"price\" > (* (dec \"10.00\" 10 2) (dec \"1.0825\" 10 4)))]) "
					+ "(collect :frontier-ids \"hits\" f)))";
			var crFilter = ImpScmCompiler.compile(qFilter, snap, true);
			assertEquals(0, countOpcode(crFilter.codeWords(), OP_SCALAR_DECIMAL_ALU),
					"price > 10.00 * 1.0825 must fold into DecimalBoundaryFolder with 0 OP_SCALAR_DECIMAL_ALU");

			ImpulseWorkspace wsFilter = new ImpulseWorkspace(16);
			ImpulseInterpreter.execute(crFilter.codeWords(), bind, wsFilter);
			assertEquals(IMPULSE_VM_OK, wsFilter.status);
			// 10.00 * 1.0825 = 10.825 -> matches nodes 2 (10.83), 3 (20.00), 4 (25.00)
			assertEquals(3, wsFilter.outputs.get(0).length);
			assertEquals(2L, wsFilter.outputs.get(0).i64Data[0]);
			assertEquals(3L, wsFilter.outputs.get(0).i64Data[1]);
			assertEquals(4L, wsFilter.outputs.get(0).i64Data[2]);
		}

		// 3. Overflow fallback: compile succeeds, runtime traps ARITHMETIC_OVERFLOW
		String qOvf = "(query (collect :scalar \"r\" (* (dec \"999999999999.00\" 14 2) (dec \"999999999999.00\" 14 2))))";
		var crOvf = ImpScmCompiler.compile(qOvf, null, true);
		assertTrue(countOpcode(crOvf.codeWords(), OP_SCALAR_DECIMAL_ALU) > 0,
				"Overflowing constant mul must fall back to runtime OP_SCALAR_DECIMAL_ALU");
		ImpulseWorkspace wsOvf = new ImpulseWorkspace(16);
		ImpulseInterpreter.execute(crOvf.codeWords(), null, wsOvf);
		assertEquals(IMPULSE_VM_ERR_ARITHMETIC_OVERFLOW, wsOvf.status);

		// 4. Div-by-zero fallback: compile succeeds, runtime traps DIV_BY_ZERO
		String qDivZero = "(query (collect :scalar \"r\" (/ (dec \"10.00\" 10 2) (dec \"0.00\" 10 2))))";
		var crDivZero = ImpScmCompiler.compile(qDivZero, null, true);
		assertTrue(countOpcode(crDivZero.codeWords(), OP_SCALAR_DECIMAL_ALU) > 0,
				"Div-by-zero constant must fall back to runtime OP_SCALAR_DECIMAL_ALU");
		ImpulseWorkspace wsDivZero = new ImpulseWorkspace(16);
		ImpulseInterpreter.execute(crDivZero.codeWords(), null, wsDivZero);
		assertEquals(IMPULSE_VM_ERR_DIV_BY_ZERO, wsDivZero.status);

		// 5. Safe-div by zero fallback: compile succeeds, runtime produces NULL
		String qSafeZero = "(query (collect :scalar \"r\" (safe-div (dec \"10.00\" 10 2) (dec \"0.00\" 10 2))))";
		var crSafeZero = ImpScmCompiler.compile(qSafeZero, null, true);
		ImpulseWorkspace wsSafeZero = new ImpulseWorkspace(16);
		ImpulseInterpreter.execute(crSafeZero.codeWords(), null, wsSafeZero);
		assertEquals(IMPULSE_VM_OK, wsSafeZero.status);
		assertFalse(wsSafeZero.outputs.get(0).isValidAt(0), "safe-div by zero must produce NULL");
	}
}
