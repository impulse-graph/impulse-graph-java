package org.impulsegraph.compiler.impscm;

import org.impulsegraph.compiler.emitter.ProgramBuilder;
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
 * Verifies Item 2: post-lowering straight-line CSE and peephole deduplication
 * ({@code OP_LOAD_CONST}, {@code OP_LOAD_COLUMN}, and redundant self
 * {@code OP_MOV} elimination) in {@link ImpScmCompiler}.
 */
class ImpScmCseAndPeepholeTest {

	private static final byte TYPE_I64 = (byte) 0x04;
	private static final byte TYPE_F64 = (byte) 0x07;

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

	private static Path buildSnapshot(Path dir) throws Exception {
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			long[] xVals = {10L, 20L, 30L, 40L, 50L};
			double[] yVals = {1.5, 2.5, 3.5, 4.5, 5.5};
			RelationSnapshot rel = new RelationSnapshot(arena, 5, 4, new int[]{0, 1, 2, 3, 4, 4},
					new int[]{1, 2, 3, 4});
			GraphSnapshot raw = new GraphSnapshot(arena, Map.of("LINK", rel));
			byte[] bytes = new DefaultSnapshotBuilder().withVersion((short) 11).withDomain(0, "Item", (byte) 0x03, 5L)
					.withDomainAttribute(0, "x", TYPE_I64, packLongs(xVals))
					.withDomainAttribute(0, "y", TYPE_F64, packDoubles(yVals))
					.build(new BinarySnapshotLoader.DefaultLoadedSnapshot(0x494D5053, (short) 11, raw, Map.of(),
							Map.of(), Map.of(), Map.of()));
			Path path = dir.resolve("cse_items.imps");
			Files.write(path, bytes);
			return path;
		}
	}

	@Test
	void duplicateLoadNodeAttrDeduplicatedWithIdenticalResults(@TempDir Path tempDir) throws Exception {
		Path path = buildSnapshot(tempDir);
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(path, arena).graph();
			ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(snap);
			ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{5}, view);

			String query = "(query "
					+ "(let ([sumVec (+ (load-node-attr \"Item\" \"x\") (load-node-attr \"Item\" \"x\"))] "
					+ "[total (reduce :sum sumVec)]) " + "(collect :scalar \"total\" total)))";

			var unopt = ImpScmCompiler.compile(query, snap, false);
			var opt = ImpScmCompiler.compile(query, snap, true);

			assertEquals(2, countOpcode(unopt.codeWords(), OP_LOAD_COLUMN),
					"Unoptimized query should emit 2 OP_LOAD_COLUMN instructions");
			assertEquals(1, countOpcode(opt.codeWords(), OP_LOAD_COLUMN),
					"Optimized query must deduplicate identical OP_LOAD_COLUMN to 1 instruction");

			ImpulseWorkspace wsUnopt = new ImpulseWorkspace(16);
			ImpulseInterpreter.execute(unopt.codeWords(), bind, wsUnopt);
			assertEquals(IMPULSE_VM_OK, wsUnopt.status);

			ImpulseWorkspace wsOpt = new ImpulseWorkspace(16);
			ImpulseInterpreter.execute(opt.codeWords(), bind, wsOpt);
			assertEquals(IMPULSE_VM_OK, wsOpt.status);

			assertEquals(wsUnopt.outputs.get(0).f64Data[0], wsOpt.outputs.get(0).f64Data[0]);
			assertEquals(300.0, wsOpt.outputs.get(0).f64Data[0], 1e-9);
		}
	}

	@Test
	void duplicateLoadConstDeduplicatedForBoth32BitAnd64BitExtended(@TempDir Path tempDir) throws Exception {
		Path path = buildSnapshot(tempDir);
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(path, arena).graph();
			ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(snap);
			ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{5}, view);

			// 32-bit constant 20 used in two separate node-filters, plus 64-bit extended
			// constant 5000000000L used in two separate let bindings.
			String query = "(query " + "(let ([f0 (domain-all \"Item\")] " + "[f1 (node-filter f0 \"x\" >= 20)] "
					+ "[f3 (node-filter f0 \"x\" > 20)] " + "[f2 (node-filter f1 \"x\" <= 40)] " + "[c1 5000000000] "
					+ "[c2 5000000000] " + "[big (+ c1 c2)] " + "[cnt (+ (cardinality f2) (cardinality f3))]) "
					+ "(collect :scalar \"cnt\" cnt) " + "(collect :scalar \"big\" big)))";

			var unopt = ImpScmCompiler.compile(query, snap, false);
			var opt = ImpScmCompiler.compile(query, snap, true);

			int unoptConstCount = countOpcode(unopt.codeWords(), OP_LOAD_CONST);
			int optConstCount = countOpcode(opt.codeWords(), OP_LOAD_CONST);
			assertTrue(optConstCount < unoptConstCount, "Expected fewer OP_LOAD_CONST when opt=true (unopt="
					+ unoptConstCount + ", opt=" + optConstCount + ")");
			assertEquals(3, optConstCount, "Expected 3 unique constants (20, 40, 5000000000), got " + optConstCount);

			ImpulseWorkspace wsUnopt = new ImpulseWorkspace(16);
			ImpulseInterpreter.execute(unopt.codeWords(), bind, wsUnopt);
			assertEquals(IMPULSE_VM_OK, wsUnopt.status);

			ImpulseWorkspace wsOpt = new ImpulseWorkspace(16);
			ImpulseInterpreter.execute(opt.codeWords(), bind, wsOpt);
			assertEquals(IMPULSE_VM_OK, wsOpt.status);

			assertEquals(wsUnopt.outputs.get(0).i64Data[0], wsOpt.outputs.get(0).i64Data[0]);
			assertEquals(wsUnopt.outputs.get(1).i64Data[0], wsOpt.outputs.get(1).i64Data[0]);
			assertEquals(6L, wsOpt.outputs.get(0).i64Data[0]); // f2 has {20,30,40}=3, f3 has {30,40,50}=3 -> 6
			assertEquals(10_000_000_000L, wsOpt.outputs.get(1).i64Data[0]);
		}
	}

	@Test
	void overwriteSafetyPreventsClobberingAliasedConst(@TempDir Path tempDir) throws Exception {
		Path path = buildSnapshot(tempDir);
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(path, arena).graph();
			ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(snap);
			ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{5}, view);

			// R0 = 10
			// R1 = 10 (cannot alias to R0 because R0 is overwritten before R1 is redefined)
			// R0 = R0 + R0 (20)
			// R2 = R0 + R1 (must be 20 + 10 = 30, NOT 20 + 20 = 40!)
			// COLLECT_SCALAR R2
			// HALT
			ProgramBuilder pb = new ProgramBuilder();
			pb.emitLoadConstI64(0, 10L);
			pb.emitLoadConstI64(1, 10L);
			pb.emit(OP_SCALAR_INT_ALU, SUBOP_SCALAR_INT_ALU_ADD, 0, 0, 0, 0, 0, 0);
			pb.emit(OP_SCALAR_INT_ALU, SUBOP_SCALAR_INT_ALU_ADD, 0, 2, 0, 1, 0, 0);
			pb.emitU16(OP_COLLECT, SUBOP_COLLECT_SCALAR, 0, 0, 2, 0, 0, 0, 0);
			pb.emit(OP_HALT, SUBOP_HALT_OK, 0, 0, 0, 0, 0, 0);

			long[] raw = pb.toWordArray();
			long[] deduped = ImpScmCompiler.deduplicateStraightLine(raw);

			assertEquals(2, countOpcode(deduped, OP_LOAD_CONST),
					"Both OP_LOAD_CONST must be preserved when R0 is overwritten before R1 is read");

			ImpulseWorkspace ws = new ImpulseWorkspace(16);
			ImpulseInterpreter.execute(deduped, bind, ws);
			assertEquals(IMPULSE_VM_OK, ws.status);
			assertEquals(30L, ws.outputs.get(0).i64Data[0], "R1 must not be clobbered when R0 is overwritten");
		}
	}

	@Test
	void accumTargetIsNeverElided() {
		// R0 = 10; R1 = 10; R1 += R0 (FLAG_ACCUM); COLLECT R1; HALT
		ProgramBuilder pb = new ProgramBuilder();
		pb.emitLoadConstI64(0, 10L);
		pb.emitLoadConstI64(1, 10L);
		pb.emit(OP_SCALAR_INT_ALU, SUBOP_SCALAR_INT_ALU_ADD, FLAG_ACCUM, 1, 0, 0, 0, 0);
		pb.emitU16(OP_COLLECT, SUBOP_COLLECT_SCALAR, 0, 0, 1, 0, 0, 0, 0);
		pb.emit(OP_HALT, SUBOP_HALT_OK, 0, 0, 0, 0, 0, 0);

		long[] deduped = ImpScmCompiler.deduplicateStraightLine(pb.toWordArray());
		assertEquals(2, countOpcode(deduped, OP_LOAD_CONST),
				"OP_LOAD_CONST targeting a FLAG_ACCUM register must not be elided");
	}

	@Test
	void selfMoveEliminationStripsNoOpMovesAndPreservesRealMoves() {
		ProgramBuilder pb = new ProgramBuilder();
		pb.emitLoadConstI64(0, 42L);
		pb.emit(OP_MOV, SUBOP_MOV_R, 0, 0, 0, 0, 0, 0); // self-move R0 <- R0 (strip)
		pb.emit(OP_MOV, SUBOP_MOV_F, 0, 2, 2, 0, 0, 0); // self-move F2 <- F2 (strip)
		pb.emit(OP_MOV, SUBOP_MOV_V, 0, 3, 3, 0, 0, 0); // self-move V3 <- V3 (strip)
		pb.emit(OP_MOV, SUBOP_MOV_R, 0, 1, 0, 0, 0, 0); // real move R1 <- R0 (keep)
		pb.emit(OP_MOV, SUBOP_MOV_CLEAR_R, 0, 0, 0, 0, 0, 0); // clear R0 (keep, not a self-copy)
		pb.emitU16(OP_COLLECT, SUBOP_COLLECT_SCALAR, 0, 0, 1, 0, 0, 0, 0);
		pb.emit(OP_HALT, SUBOP_HALT_OK, 0, 0, 0, 0, 0, 0);

		long[] raw = pb.toWordArray();
		long[] deduped = ImpScmCompiler.deduplicateStraightLine(raw);

		assertEquals(raw.length - 3, deduped.length, "All 3 self-moves (R/F/V) must be stripped");
		assertEquals(2, countOpcode(deduped, OP_MOV), "Real move R1<-R0 and CLEAR_R R0 must be preserved");
	}

	@Test
	void bailsOutUnchangedOnControlFlowProgram() {
		ProgramBuilder pb = new ProgramBuilder();
		pb.emitLoadConstI64(0, 7L);
		pb.emitLoadConstI64(1, 7L);
		pb.emit(OP_MOV, SUBOP_MOV_R, 0, 0, 0, 0, 0, 0);
		pb.emit(OP_JMP, 0, 0, 0, 0, 0, 0, 0);
		pb.emit(OP_HALT, SUBOP_HALT_OK, 0, 0, 0, 0, 0, 0);

		long[] raw = pb.toWordArray();
		long[] out = ImpScmCompiler.deduplicateStraightLine(raw);
		assertSame(raw, out, "Control-flow programs must bail out unchanged");
	}

	@Test
	void bailsOutUnchangedOnAssertZfSet() {
		ProgramBuilder pb = new ProgramBuilder();
		pb.emitLoadConstI64(0, 0L);
		pb.emitLoadConstI64(1, 0L);
		pb.emit(OP_ASSERT, SUBOP_ASSERT_ZF_SET, 0, 0, 0, 0, 0, 0);
		pb.emit(OP_HALT, SUBOP_HALT_OK, 0, 0, 0, 0, 0, 0);

		long[] raw = pb.toWordArray();
		long[] out = ImpScmCompiler.deduplicateStraightLine(raw);
		assertSame(raw, out, "Programs containing OP_ASSERT ZF_SET must bail out unchanged");
	}

	@Test
	void assertFiniteIsPreservedByCseAndDce() {
		ProgramBuilder pb = new ProgramBuilder();
		pb.emitU16(OP_LOAD_COLUMN, SUBOP_LOAD_COLUMN_NODE_ATTR, 0, 0, 0, 0, 0, 0, 1);
		pb.emit(OP_VEC_3VL_OP, SUBOP_VEC_3VL_OP_ASSERT_FINITE, 0, 0, 0, 0, 0, 0);
		pb.emitU16(OP_LOAD_COLUMN, SUBOP_LOAD_COLUMN_NODE_ATTR, 0, 1, 0, 0, 0, 0, 1);
		pb.emitU16(OP_COLLECT, SUBOP_COLLECT_VEC, 0, 0, 1, 0, 0, 0, 0);
		pb.emit(OP_HALT, SUBOP_HALT_OK, 0, 0, 0, 0, 0, 0);

		long[] raw = pb.toWordArray();
		long[] deduped = ImpScmCompiler.deduplicateStraightLine(raw);
		assertEquals(1, countOpcode(deduped, OP_VEC_3VL_OP),
				"OP_VEC_3VL_OP ASSERT_FINITE must be preserved by deduplicateStraightLine");
		assertEquals(1, countOpcode(deduped, OP_LOAD_COLUMN),
				"OP_VEC_3VL_OP ASSERT_FINITE must not invalidate V[dst] during CSE");

		long[] afterDce = ImpScmCompiler.eliminateDeadCode(deduped);
		assertEquals(1, countOpcode(afterDce, OP_VEC_3VL_OP),
				"OP_VEC_3VL_OP ASSERT_FINITE must be preserved as a side-effecting root by eliminateDeadCode");
		assertEquals(1, countOpcode(afterDce, OP_LOAD_COLUMN),
				"OP_LOAD_COLUMN feeding ASSERT_FINITE/COLLECT must remain live");
	}
}
