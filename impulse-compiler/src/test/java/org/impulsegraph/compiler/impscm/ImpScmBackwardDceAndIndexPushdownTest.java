package org.impulsegraph.compiler.impscm;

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
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.impulsegraph.vm.ImpulseIsaTables.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies:
 * <ol>
 * <li>Compile-time constant comparison folding and constant boolean
 * {@code node-filter} folding ({@code 1 == 0}, {@code false}, {@code 1 == 1},
 * {@code true}).</li>
 * <li>Post-lowering backward register-liveness DCE stripping dead walks,
 * filters, params, and unused {@code let}-bindings while preserving live
 * multi-walk queries.</li>
 * <li>Automatic {@code OP_INDEX_SCAN} pushdown on {@code domain-all} for
 * {@code I64}, {@code F64}, {@code DECIMAL64} (single predicates and compound
 * range lambdas) when {@code 0x01} Permutation or {@code 0x02} ZoneMap exists,
 * and guarding against non-range index types ({@code 0x03}).</li>
 * </ol>
 */
class ImpScmBackwardDceAndIndexPushdownTest {

	private static final byte TYPE_I64 = (byte) 0x04;
	private static final byte TYPE_F64 = (byte) 0x07;
	private static final byte TYPE_DECIMAL64 = (byte) 0x15;
	private static final byte INDEX_TYPE_INVERTED_BITSET = (byte) 0x03;

	private static int countOpcode(long[] codeWords, int targetOp) {
		int count = 0;
		for (int i = 0; i < codeWords.length; i++) {
			long w = codeWords[i];
			int op = (int) (w & 0xFFL);
			int flags = (int) ((w >>> 12) & 0x0FL);
			if (op == targetOp) {
				count++;
			}
			if ((flags & FLAG_EXTENDED) != 0) {
				i++;
			}
		}
		return count;
	}

	private static byte[] packLongs(long[] vals) {
		ByteBuffer bb = ByteBuffer.allocate(vals.length * 8).order(ByteOrder.LITTLE_ENDIAN);
		for (long v : vals) {
			bb.putLong(v);
		}
		return bb.array();
	}

	private static byte[] packDoubles(double[] vals) {
		ByteBuffer bb = ByteBuffer.allocate(vals.length * 8).order(ByteOrder.LITTLE_ENDIAN);
		for (double v : vals) {
			bb.putDouble(v);
		}
		return bb.array();
	}

	private static Path buildIndexedSnapshot(Path dir) throws Exception {
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			// 5 Item nodes: chain 0 -> 1 -> 2 -> 3 -> 4
			long[] i64Vals = {10L, 20L, 30L, 40L, 50L};
			double[] f64Vals = {5.5, 15.5, 25.5, 35.5, 45.5};
			long[] decPrices = {1000L, 1500L, 2000L, 2500L, 3000L}; // DECIMAL(10, 2)

			RelationSnapshot rel = new RelationSnapshot(arena, 5, 4, new int[]{0, 1, 2, 3, 4, 4},
					new int[]{1, 2, 3, 4});
			GraphSnapshot raw = new GraphSnapshot(arena, Map.of("LINK", rel));
			byte[] bytes = new DefaultSnapshotBuilder().withVersion((short) 11).withDomain(0, "Item", (byte) 0x03, 5L)
					.withDomainAttribute(0, "i64_perm", TYPE_I64, packLongs(i64Vals))
					.withDomainAttribute(0, "f64_zm", TYPE_F64, packDoubles(f64Vals))
					.withDomainAttribute(0, "price", TYPE_DECIMAL64, 1, 10, 2, packLongs(decPrices), null, null)
					.withDomainAttribute(0, "unindexed", TYPE_I64, packLongs(i64Vals))
					.withDomainAttribute(0, "inv_only", TYPE_I64, packLongs(i64Vals))
					.withDomainPermutationIndex(0, "i64_perm").withDomainZoneMapIndex(0, "f64_zm", 2)
					.withDomainPermutationIndex(0, "price")
					.withDomainSecondaryIndex(0, 4, INDEX_TYPE_INVERTED_BITSET, "idx_inv_only", new byte[16], 0L)
					.build(new BinarySnapshotLoader.DefaultLoadedSnapshot(0x494D5053, (short) 11, raw, Map.of(),
							Map.of(), Map.of(), Map.of()));
			Path path = dir.resolve("indexed_items.imps");
			Files.write(path, bytes);
			return path;
		}
	}

	@Test
	void constantFalseNodeFilterCollapsesMultiWalkToEmptySeed(@TempDir Path tempDir) throws Exception {
		Path path = buildIndexedSnapshot(tempDir);
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(path, arena).graph();
			ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(snap);
			ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{5}, view);

			// Case 1: seed -> walk A -> walk B -> node-filter(1 == 0) -> collect
			String qEqFalse = "(query (param $seed (id \"Item\")) " + "(let ([f0 (seed \"Item\" $seed)] "
					+ "[f1 (walk :fwd \"LINK\" f0)] " + "[f2 (walk :fwd \"LINK\" f1)] "
					+ "[f3 (node-filter f2 (lambda (u) (= 1 0)))]) " + "(collect :frontier-ids \"hits\" f3)))";
			var cr1 = ImpScmCompiler.compile(qEqFalse, snap, true);
			assertEquals(0, countOpcode(cr1.codeWords(), OP_WALK), "Dead walks must be stripped");
			assertEquals(0, countOpcode(cr1.codeWords(), OP_NODE_FILTER), "Constant-false filter must be folded");
			assertEquals(1, countOpcode(cr1.codeWords(), OP_LOAD_PARAM),
					"OP_LOAD_PARAM can trap on missing/mismatched param and must be preserved by DCE");
			assertEquals(0, countOpcode(cr1.codeWords(), OP_SCALAR_3VL), "Constant cmp must not emit runtime CMP");
			assertEquals(1, countOpcode(cr1.codeWords(), OP_FSEED), "Must collapse to single OP_FSEED.empty");
			assertEquals(4, cr1.codeWords().length,
					"Must collapse to OP_LOAD_PARAM + OP_FSEED.empty + OP_COLLECT + OP_HALT");

			ImpulseWorkspace ws1 = new ImpulseWorkspace(16);
			ws1.params.put(0, new ImpulseWorkspace.ParamScalar(SCALAR_U64, true, 0L));
			ImpulseInterpreter.execute(cr1.codeWords(), bind, ws1);
			assertEquals(IMPULSE_VM_OK, ws1.status);
			assertEquals(0, ws1.outputs.get(0).length);

			// Case 2: boolean literal `false`
			String qLitFalse = "(query (param $seed (id \"Item\")) " + "(let ([f0 (seed \"Item\" $seed)] "
					+ "[f1 (walk :fwd \"LINK\" f0)] " + "[f2 (node-filter f1 (lambda (u) false))]) "
					+ "(collect :frontier-ids \"hits\" f2)))";
			var cr2 = ImpScmCompiler.compile(qLitFalse, snap, true);
			assertEquals(0, countOpcode(cr2.codeWords(), OP_WALK));
			assertEquals(0, countOpcode(cr2.codeWords(), OP_NODE_FILTER));
			assertEquals(1, countOpcode(cr2.codeWords(), OP_LOAD_PARAM));
			assertEquals(4, cr2.codeWords().length);

			// Case 3: seed -> walk A -> walk B -> node-filter(price = 19.995) -> collect
			String qDecFalse = "(query (param $seed (id \"Item\")) " + "(let ([f0 (seed \"Item\" $seed)] "
					+ "[f1 (walk :fwd \"LINK\" f0)] " + "[f2 (walk :fwd \"LINK\" f1)] "
					+ "[f3 (node-filter f2 \"price\" = (dec \"19.995\" 10 3))]) "
					+ "(collect :frontier-ids \"hits\" f3)))";
			var cr3 = ImpScmCompiler.compile(qDecFalse, snap, true);
			assertEquals(0, countOpcode(cr3.codeWords(), OP_WALK), "Dead walks before ALWAYS_FALSE must be stripped");
			assertEquals(0, countOpcode(cr3.codeWords(), OP_NODE_FILTER));
			assertEquals(1, countOpcode(cr3.codeWords(), OP_LOAD_PARAM));
			assertEquals(4, cr3.codeWords().length);

			ImpulseWorkspace ws3 = new ImpulseWorkspace(16);
			ws3.params.put(0, new ImpulseWorkspace.ParamScalar(SCALAR_U64, true, 0L));
			ImpulseInterpreter.execute(cr3.codeWords(), bind, ws3);
			assertEquals(IMPULSE_VM_OK, ws3.status);
			assertEquals(0, ws3.outputs.get(0).length);
		}
	}

	@Test
	void constantTrueNodeFilterElidesFilterAndPreservesWalk(@TempDir Path tempDir) throws Exception {
		Path path = buildIndexedSnapshot(tempDir);
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(path, arena).graph();
			ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(snap);
			ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{5}, view);

			String qTrue = "(query (let ([f0 (seed \"Item\" 0)] " + "[f1 (walk :fwd \"LINK\" f0)] "
					+ "[f2 (node-filter f1 (lambda (u) (= 1 1)))] " + "[f3 (node-filter f2 (lambda (u) true))]) "
					+ "(collect :frontier-ids \"hits\" f3)))";
			var cr = ImpScmCompiler.compile(qTrue, snap, true);
			assertEquals(1, countOpcode(cr.codeWords(), OP_WALK));
			assertEquals(0, countOpcode(cr.codeWords(), OP_NODE_FILTER));
			assertEquals(0, countOpcode(cr.codeWords(), OP_SCALAR_3VL));

			ImpulseWorkspace ws = new ImpulseWorkspace(16);
			ImpulseInterpreter.execute(cr.codeWords(), bind, ws);
			assertEquals(IMPULSE_VM_OK, ws.status);
			assertEquals(1, ws.outputs.get(0).length);
			assertEquals(1L, ws.outputs.get(0).i64Data[0]);
		}
	}

	@Test
	void unusedLetBoundWalksStrippedAndLiveMultiWalkPreserved(@TempDir Path tempDir) throws Exception {
		Path path = buildIndexedSnapshot(tempDir);
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(path, arena).graph();
			ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(snap);
			ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{5}, view);

			String q = "(query (let ([s0 (seed \"Item\" 0)] " + "[dead1 (walk :fwd \"LINK\" s0)] "
					+ "[dead2 (walk :fwd \"LINK\" dead1)] " + "[live1 (walk :fwd \"LINK\" s0)] "
					+ "[live2 (walk :fwd \"LINK\" live1)]) " + "(collect :frontier-ids \"hits\" live2)))";

			var crOpt = ImpScmCompiler.compile(q, snap, true);
			assertEquals(2, countOpcode(crOpt.codeWords(), OP_WALK),
					"Unused let-bound walks must be stripped by backward DCE");

			var crNoOpt = ImpScmCompiler.compile(q, snap, false);
			assertEquals(4, countOpcode(crNoOpt.codeWords(), OP_WALK),
					"With enableOptimizations=false, DCE must be skipped");

			ImpulseWorkspace ws = new ImpulseWorkspace(16);
			ImpulseInterpreter.execute(crOpt.codeWords(), bind, ws);
			assertEquals(IMPULSE_VM_OK, ws.status);
			assertEquals(1, ws.outputs.get(0).length);
			assertEquals(2L, ws.outputs.get(0).i64Data[0]);
		}
	}

	@Test
	void domainAllNodeFilterAutoPushdownAndIndexTypeGuard(@TempDir Path tempDir) throws Exception {
		Path path = buildIndexedSnapshot(tempDir);
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(path, arena).graph();
			ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(snap);
			ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{5}, view);

			// Verify GraphSnapshot.hasRangeSecondaryIndex distinguishes 0x01/0x02 vs 0x03
			assertTrue(snap.hasRangeSecondaryIndex(0, 0), "0x01 Permutation is a range index");
			assertTrue(snap.hasRangeSecondaryIndex(0, 1), "0x02 ZoneMap is a range index");
			assertTrue(snap.hasRangeSecondaryIndex(0, 2), "0x01 Permutation on DECIMAL64 is a range index");
			assertFalse(snap.hasRangeSecondaryIndex(0, 3), "Unindexed attribute returns false");
			assertTrue(snap.hasSecondaryIndex(0, 4), "0x03 InvertedBitSet exists as secondary index");
			assertFalse(snap.hasRangeSecondaryIndex(0, 4), "0x03 InvertedBitSet must NOT qualify as range index");

			// 1. I64 Permutation auto-pushdown (let-bound domain-all stripped by DCE)
			String qI64 = "(query (let ([all (domain-all \"Item\")] " + "[f (node-filter all \"i64_perm\" >= 30)]) "
					+ "(collect :frontier-ids \"hits\" f)))";
			var crI64 = ImpScmCompiler.compile(qI64, snap, true);
			assertEquals(1, countOpcode(crI64.codeWords(), OP_INDEX_SCAN));
			assertEquals(0, countOpcode(crI64.codeWords(), OP_INIT_DOMAIN_SPAN));
			assertEquals(0, countOpcode(crI64.codeWords(), OP_NODE_FILTER));
			ImpulseWorkspace wsI64 = new ImpulseWorkspace(16);
			ImpulseInterpreter.execute(crI64.codeWords(), bind, wsI64);
			assertEquals(IMPULSE_VM_OK, wsI64.status);
			assertArrayEquals(new long[]{2L, 3L, 4L},
					java.util.Arrays.copyOf(wsI64.outputs.get(0).i64Data, wsI64.outputs.get(0).length));

			// 2. F64 ZoneMap auto-pushdown via lambda
			String qF64 = "(query (let ([f (node-filter (domain-all \"Item\") (lambda (u) (> (attr u \"f64_zm\") 20.0)))]) "
					+ "(collect :frontier-ids \"hits\" f)))";
			var crF64 = ImpScmCompiler.compile(qF64, snap, true);
			assertEquals(1, countOpcode(crF64.codeWords(), OP_INDEX_SCAN));
			assertEquals(0, countOpcode(crF64.codeWords(), OP_INIT_DOMAIN_SPAN));
			assertEquals(0, countOpcode(crF64.codeWords(), OP_NODE_FILTER));
			ImpulseWorkspace wsF64 = new ImpulseWorkspace(16);
			ImpulseInterpreter.execute(crF64.codeWords(), bind, wsF64);
			assertEquals(IMPULSE_VM_OK, wsF64.status);
			assertArrayEquals(new long[]{2L, 3L, 4L},
					java.util.Arrays.copyOf(wsF64.outputs.get(0).i64Data, wsF64.outputs.get(0).length));

			// 3. DECIMAL64 Permutation auto-pushdown
			String qDec = "(query (let ([f (node-filter (domain-all \"Item\") \"price\" <= (dec \"20.00\" 10 2))]) "
					+ "(collect :frontier-ids \"hits\" f)))";
			var crDec = ImpScmCompiler.compile(qDec, snap, true);
			assertEquals(1, countOpcode(crDec.codeWords(), OP_INDEX_SCAN));
			assertEquals(0, countOpcode(crDec.codeWords(), OP_INIT_DOMAIN_SPAN));
			assertEquals(0, countOpcode(crDec.codeWords(), OP_NODE_FILTER));
			ImpulseWorkspace wsDec = new ImpulseWorkspace(16);
			ImpulseInterpreter.execute(crDec.codeWords(), bind, wsDec);
			assertEquals(IMPULSE_VM_OK, wsDec.status);
			assertArrayEquals(new long[]{0L, 1L, 2L},
					java.util.Arrays.copyOf(wsDec.outputs.get(0).i64Data, wsDec.outputs.get(0).length));

			// 4. Compound range lambda -> OP_INDEX_SCAN.between_cc and between_co
			String qBetweenCC = "(query (let ([f (node-filter (domain-all \"Item\") "
					+ "(lambda (u) (and (>= (attr u \"i64_perm\") 20) (<= (attr u \"i64_perm\") 40))))]) "
					+ "(collect :frontier-ids \"hits\" f)))";
			var crCC = ImpScmCompiler.compile(qBetweenCC, snap, true);
			assertEquals(1, countOpcode(crCC.codeWords(), OP_INDEX_SCAN));
			assertEquals(0, countOpcode(crCC.codeWords(), OP_INIT_DOMAIN_SPAN));
			assertEquals(0, countOpcode(crCC.codeWords(), OP_NODE_FILTER));
			ImpulseWorkspace wsCC = new ImpulseWorkspace(16);
			ImpulseInterpreter.execute(crCC.codeWords(), bind, wsCC);
			assertEquals(IMPULSE_VM_OK, wsCC.status);
			assertArrayEquals(new long[]{1L, 2L, 3L},
					java.util.Arrays.copyOf(wsCC.outputs.get(0).i64Data, wsCC.outputs.get(0).length));

			String qBetweenCO = "(query (let ([f (node-filter (domain-all \"Item\") "
					+ "(lambda (u) (and (>= (attr u \"i64_perm\") 20) (< (attr u \"i64_perm\") 40))))]) "
					+ "(collect :frontier-ids \"hits\" f)))";
			var crCO = ImpScmCompiler.compile(qBetweenCO, snap, true);
			assertEquals(1, countOpcode(crCO.codeWords(), OP_INDEX_SCAN));
			assertEquals(0, countOpcode(crCO.codeWords(), OP_INIT_DOMAIN_SPAN));
			assertEquals(0, countOpcode(crCO.codeWords(), OP_NODE_FILTER));
			ImpulseWorkspace wsCO = new ImpulseWorkspace(16);
			ImpulseInterpreter.execute(crCO.codeWords(), bind, wsCO);
			assertEquals(IMPULSE_VM_OK, wsCO.status);
			assertArrayEquals(new long[]{1L, 2L},
					java.util.Arrays.copyOf(wsCO.outputs.get(0).i64Data, wsCO.outputs.get(0).length));

			// 5. Unindexed and 0x03 InvertedBitSet-only MUST stay OP_NODE_FILTER
			String qUnindexed = "(query (let ([f (node-filter (domain-all \"Item\") \"unindexed\" >= 30)]) "
					+ "(collect :frontier-ids \"hits\" f)))";
			var crUn = ImpScmCompiler.compile(qUnindexed, snap, true);
			assertEquals(0, countOpcode(crUn.codeWords(), OP_INDEX_SCAN));
			assertEquals(1, countOpcode(crUn.codeWords(), OP_NODE_FILTER));

			String qInvOnly = "(query (let ([f (node-filter (domain-all \"Item\") \"inv_only\" >= 30)]) "
					+ "(collect :frontier-ids \"hits\" f)))";
			var crInv = ImpScmCompiler.compile(qInvOnly, snap, true);
			assertEquals(0, countOpcode(crInv.codeWords(), OP_INDEX_SCAN),
					"0x03 InvertedBitSet must NOT push down to OP_INDEX_SCAN");
			assertEquals(1, countOpcode(crInv.codeWords(), OP_NODE_FILTER));
		}
	}
}
