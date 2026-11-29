package org.impulsegraph.compiler.impscm;

import org.impulsegraph.compiler.emitter.ProgramBuilder;
import org.impulsegraph.storage.csr.BinarySnapshotLoader;
import org.impulsegraph.storage.csr.DefaultSnapshotBuilder;
import org.impulsegraph.storage.csr.GraphSnapshot;
import org.impulsegraph.storage.csr.RelationSnapshot;
import org.impulsegraph.vm.ImpulseInterpreter;
import org.impulsegraph.vm.ImpulseSnapshotAdapter;
import org.impulsegraph.vm.ImpulseSnapshotView;
import org.impulsegraph.vm.ImpulseValidator;
import org.impulsegraph.vm.ImpulseWorkspace;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.impulsegraph.vm.ImpulseIsaTables.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies Item 4: morsel-block backward Dead Code Elimination (DCE) and
 * {@code OP_SPILL}/{@code OP_RELOAD} liveness tracking in
 * {@link ImpScmCompiler#eliminateDeadCode(long[])}.
 */
class ImpScmMorselDceTest {

	private static final byte TYPE_I64 = (byte) 0x04;
	private static final byte TYPE_F64 = (byte) 0x07;
	private static final byte TYPE_DECIMAL64 = (byte) 0x15;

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

	private static Path buildSnapshot(Path dir) throws Exception {
		try (Arena arena = Arena.ofConfined()) {
			// 5 Node vertices: chain 0 -> 1 -> 2 -> 3 -> 4
			int n = 5;
			int e = 4;
			long[] nodeVals = {10L, 20L, 30L, 40L, 50L};
			double[] edgeWeights = {100.0, 200.0, 300.0, 400.0};
			long[] edgeAmounts = {1050L, 2050L, 3050L, 4050L}; // DECIMAL(10, 2)
			int[] rowOffsets = {0, 1, 2, 3, 4, 4};
			int[] colTargets = {1, 2, 3, 4};

			ValueLayout.OfInt leInt = ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
			ValueLayout.OfLong leLong = ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
			ValueLayout.OfDouble leDouble = ValueLayout.JAVA_DOUBLE_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
			MemorySegment rowSeg = arena.allocate((long) (n + 1) * 4L, 4);
			for (int i = 0; i <= n; i++) {
				rowSeg.set(leInt, (long) i * 4L, rowOffsets[i]);
			}
			MemorySegment colSeg = arena.allocate((long) e * 4L, 4);
			for (int i = 0; i < e; i++) {
				colSeg.set(leInt, (long) i * 4L, colTargets[i]);
			}
			MemorySegment wSeg = arena.allocate((long) e * 8L, 8);
			MemorySegment amtSeg = arena.allocate((long) e * 8L, 8);
			for (int i = 0; i < e; i++) {
				wSeg.set(leDouble, (long) i * 8L, edgeWeights[i]);
				amtSeg.set(leLong, (long) i * 8L, edgeAmounts[i]);
			}

			RelationSnapshot rel = new RelationSnapshot(arena, n, e, rowSeg, colSeg, MemorySegment.NULL,
					MemorySegment.NULL, List.of(wSeg, amtSeg), List.of(MemorySegment.NULL, MemorySegment.NULL),
					(byte) 4, (byte) 4, (byte) 4);
			rel.setAttributeNames(List.of("w", "amount"));
			rel.setAttributeTypeCodes(List.of(TYPE_F64, TYPE_DECIMAL64));
			rel.setLoadedAttributes(
					List.of(new BinarySnapshotLoader.LoadedAttribute("w", TYPE_F64, 0, 0, 0, 0, 0, 0, e * 8L, 0, 0),
							new BinarySnapshotLoader.LoadedAttribute("amount", TYPE_DECIMAL64, 1, 10, 2, 0, 0, 0,
									e * 8L, 0, 0)),
					List.of(MemorySegment.NULL, MemorySegment.NULL));

			GraphSnapshot raw = new GraphSnapshot(arena, Map.of("R", rel));
			byte[] bytes = new DefaultSnapshotBuilder().withVersion((short) 11).withDomain(0, "Node", (byte) 0x03, n)
					.withDomainAttribute(0, "val", TYPE_I64, packLongs(nodeVals))
					.build(new BinarySnapshotLoader.DefaultLoadedSnapshot(0x494D5053, (short) 11, raw, Map.of(),
							Map.of(), Map.of(), Map.of()));
			Path path = dir.resolve("morsel_dce.imps");
			Files.write(path, bytes);
			return path;
		}
	}

	@Test
	void deadYieldEdgeStreamBeforeConstantFalseFilterCollapsesToThreeWords(@TempDir Path tempDir) throws Exception {
		Path path = buildSnapshot(tempDir);
		try (Arena arena = Arena.ofConfined()) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(path, arena).graph();
			ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(snap);
			ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{5}, view);

			String q = """
					(query
					  (let ([outF (empty-frontier "Node")]
					        [src  (seed "Node" 0)]
					        [f    (edge-stream :fwd "R" src
					                (lambda (u v e) (yield-frontier outF v)))]
					        [g    (node-filter f (lambda (u) (= 1 0)))])
					    (collect :frontier-ids "hits" g)))
					""";

			var unopt = ImpScmCompiler.compile(q, snap, false);
			var opt = ImpScmCompiler.compile(q, snap, true);

			assertEquals(IMPULSE_VM_OK, ImpulseValidator.validate(opt.codeWords()).status());
			assertEquals(1, countOpcode(unopt.codeWords(), OP_WALK_MORSEL));
			assertEquals(0, countOpcode(opt.codeWords(), OP_WALK_MORSEL), "Dead OP_WALK_MORSEL must be eliminated");
			assertEquals(0, countOpcode(opt.codeWords(), OP_MORSEL_COMMIT), "Dead OP_MORSEL_COMMIT must be eliminated");
			assertEquals(0, countOpcode(opt.codeWords(), OP_MORSEL_END), "Dead OP_MORSEL_END must be eliminated");
			assertEquals(1, countOpcode(opt.codeWords(), OP_FSEED), "Only empty OP_FSEED for g should remain");
			assertEquals(3, opt.codeWords().length, "Must collapse to OP_FSEED.empty + OP_COLLECT + OP_HALT");

			ImpulseWorkspace wsUnopt = new ImpulseWorkspace(16);
			ImpulseInterpreter.execute(unopt.codeWords(), bind, wsUnopt);
			assertEquals(IMPULSE_VM_OK, wsUnopt.status);

			ImpulseWorkspace wsOpt = new ImpulseWorkspace(16);
			ImpulseInterpreter.execute(opt.codeWords(), bind, wsOpt);
			assertEquals(IMPULSE_VM_OK, wsOpt.status);
			assertEquals(0, wsUnopt.outputs.get(0).length);
			assertEquals(0, wsOpt.outputs.get(0).length);
		}
	}

	@Test
	void deadScatterAddEdgeStreamEliminatesMorselVecInitAndHoistedConst(@TempDir Path tempDir) throws Exception {
		Path path = buildSnapshot(tempDir);
		try (Arena arena = Arena.ofConfined()) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(path, arena).graph();
			ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(snap);
			ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{5}, view);

			String q = """
					(query
					  (let ([lo       10]
					        [src      (seed "Node" 0)]
					        [deadAcc  (vec-fill "Node" f64 0.0)]
					        [deadRes  (edge-stream :fwd "R" src
					                    (lambda (u v e)
					                      (where (>= (attr u "val") lo))
					                      (scatter-add deadAcc v (edge-attr e "w"))))]
					        [liveAll  (domain-all "Node")])
					    (collect :frontier-ids "live" liveAll)))
					""";

			var unopt = ImpScmCompiler.compile(q, snap, false);
			var opt = ImpScmCompiler.compile(q, snap, true);

			assertEquals(IMPULSE_VM_OK, ImpulseValidator.validate(opt.codeWords()).status());
			assertTrue(countOpcode(unopt.codeWords(), OP_WALK_MORSEL) > 0);
			assertTrue(countOpcode(unopt.codeWords(), OP_VEC_INIT) > 0);
			assertTrue(countOpcode(unopt.codeWords(), OP_LOAD_CONST) > 0);

			assertEquals(0, countOpcode(opt.codeWords(), OP_WALK_MORSEL), "Dead scatter-add morsel must be eliminated");
			assertEquals(0, countOpcode(opt.codeWords(), OP_MORSEL_COMMIT));
			assertEquals(0, countOpcode(opt.codeWords(), OP_MORSEL_END));
			assertEquals(0, countOpcode(opt.codeWords(), OP_VEC_INIT),
					"Dead pre-morsel OP_VEC_INIT must be eliminated");
			assertEquals(0, countOpcode(opt.codeWords(), OP_LOAD_CONST),
					"Dead hoisted OP_LOAD_CONST must be eliminated");
			assertEquals(0, countOpcode(opt.codeWords(), OP_FSEED), "Dead src OP_FSEED must be eliminated");
			assertEquals(1, countOpcode(opt.codeWords(), OP_INIT_DOMAIN_SPAN),
					"Only liveAll OP_INIT_DOMAIN_SPAN should remain");

			ImpulseWorkspace wsUnopt = new ImpulseWorkspace(16);
			ImpulseInterpreter.execute(unopt.codeWords(), bind, wsUnopt);
			assertEquals(IMPULSE_VM_OK, wsUnopt.status);

			ImpulseWorkspace wsOpt = new ImpulseWorkspace(16);
			ImpulseInterpreter.execute(opt.codeWords(), bind, wsOpt);
			assertEquals(IMPULSE_VM_OK, wsOpt.status);
			assertEquals(5, wsOpt.outputs.get(0).length);
			assertEquals(wsUnopt.outputs.get(0).length, wsOpt.outputs.get(0).length);
		}
	}

	@Test
	void liveYieldAndScatterAddPreservedWhileUnrelatedDeadConstAndMorselEliminated(@TempDir Path tempDir)
			throws Exception {
		Path path = buildSnapshot(tempDir);
		try (Arena arena = Arena.ofConfined()) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(path, arena).graph();
			ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(snap);
			ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{5}, view);

			String q = """
					(query
					  (let ([unusedConst (+ 111 222)]
					        [lo          20]
					        [src         (domain-all "Node")]
					        [deadOut     (empty-frontier "Node")]
					        [deadMorsel  (edge-stream :fwd "R" src
					                       (lambda (u v e) (yield-frontier deadOut v)))]
					        [liveOut     (empty-frontier "Node")]
					        [liveAcc     (vec-fill "Node" f64 0.0)]
					        [liveMorsel  (edge-stream :fwd "R" src
					                       (lambda (u v e)
					                         (where (>= (attr u "val") lo))
					                         (yield-frontier liveOut v)
					                         (scatter-add liveAcc v (edge-attr e "w"))))])
					    (collect :frontier-ids "hits" liveOut)
					    (collect :vec "weights" liveAcc)))
					""";

			var unopt = ImpScmCompiler.compile(q, snap, false);
			var opt = ImpScmCompiler.compile(q, snap, true);

			assertEquals(IMPULSE_VM_OK, ImpulseValidator.validate(opt.codeWords()).status());
			assertEquals(2, countOpcode(unopt.codeWords(), OP_WALK_MORSEL));
			assertEquals(1, countOpcode(opt.codeWords(), OP_WALK_MORSEL),
					"Live morsel must be preserved while dead morsel is eliminated");
			assertEquals(1, countOpcode(opt.codeWords(), OP_MORSEL_END));
			assertEquals(2, countOpcode(opt.codeWords(), OP_MORSEL_COMMIT));
			assertTrue(countOpcode(opt.codeWords(), OP_LOAD_CONST) < countOpcode(unopt.codeWords(), OP_LOAD_CONST),
					"Unrelated dead OP_LOAD_CONST must be eliminated");

			ImpulseWorkspace wsUnopt = new ImpulseWorkspace(16);
			ImpulseInterpreter.execute(unopt.codeWords(), bind, wsUnopt);
			assertEquals(IMPULSE_VM_OK, wsUnopt.status);

			ImpulseWorkspace wsOpt = new ImpulseWorkspace(16);
			ImpulseInterpreter.execute(opt.codeWords(), bind, wsOpt);
			assertEquals(IMPULSE_VM_OK, wsOpt.status);

			assertEquals(wsUnopt.outputs.get(0).length, wsOpt.outputs.get(0).length);
			for (int i = 0; i < wsOpt.outputs.get(0).length; i++) {
				assertEquals(wsUnopt.outputs.get(0).i64Data[i], wsOpt.outputs.get(0).i64Data[i]);
			}
			assertEquals(wsUnopt.outputs.get(1).length, wsOpt.outputs.get(1).length);
			for (int i = 0; i < wsOpt.outputs.get(1).length; i++) {
				assertEquals(wsUnopt.outputs.get(1).f64Data[i], wsOpt.outputs.get(1).f64Data[i], 1e-9);
			}
		}
	}

	@Test
	void spillAndReloadAroundDeadMorselEliminatedWhenDeadAndPreservedWhenLive(@TempDir Path tempDir) throws Exception {
		Path path = buildSnapshot(tempDir);
		try (Arena arena = Arena.ofConfined()) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(path, arena).graph();
			ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(snap);
			ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{5}, view);

			// Subcase A: spilled F8 is dead downstream (consumed only by constant-false
			// node-filter) -> OP_SPILL, dead morsel, and OP_RELOAD are ALL eliminated.
			StringBuilder qDeadSpill = new StringBuilder();
			qDeadSpill.append("(query\n");
			qDeadSpill.append("  (let ([deadOut (empty-frontier \"Node\")]\n");
			qDeadSpill.append("        [srcF    (seed \"Node\" 0)]\n");
			for (int i = 2; i <= 8; i++) {
				qDeadSpill.append("        [f").append(i).append(" (seed \"Node\" ").append(i % 5).append(")]\n");
			}
			qDeadSpill.append("        [deadM   (edge-stream :fwd \"R\" srcF\n");
			qDeadSpill.append("                  (lambda (u v e) (yield-frontier deadOut v)))]\n");
			qDeadSpill.append("        [deadF8  (node-filter f8 (lambda (u) (= 1 0)))])\n");
			for (int i = 2; i <= 7; i++) {
				qDeadSpill.append("    (collect :frontier-ids \"f").append(i).append("\" f").append(i).append(")\n");
			}
			qDeadSpill.append("    (collect :frontier-ids \"empty\" deadF8)))\n");

			var unoptA = ImpScmCompiler.compile(qDeadSpill.toString(), snap, false);
			var optA = ImpScmCompiler.compile(qDeadSpill.toString(), snap, true);

			assertEquals(IMPULSE_VM_OK, ImpulseValidator.validate(optA.codeWords()).status());
			assertEquals(1, countOpcode(unoptA.codeWords(), OP_SPILL), "Unoptimized must spill F8 around morsel");
			assertEquals(1, countOpcode(unoptA.codeWords(), OP_RELOAD), "Unoptimized must reload F8 around morsel");
			assertEquals(0, countOpcode(optA.codeWords(), OP_SPILL), "Dead spill must be eliminated");
			assertEquals(0, countOpcode(optA.codeWords(), OP_RELOAD), "Dead reload must be eliminated");
			assertEquals(0, countOpcode(optA.codeWords(), OP_WALK_MORSEL), "Dead morsel must be eliminated");

			ImpulseWorkspace wsOptA = new ImpulseWorkspace(16);
			ImpulseInterpreter.execute(optA.codeWords(), bind, wsOptA);
			assertEquals(IMPULSE_VM_OK, wsOptA.status);
			assertEquals(0, wsOptA.outputs.get(6).length);

			// Subcase B: spilled F8 is live downstream (collected) -> dead morsel is
			// eliminated, while OP_SPILL and OP_RELOAD are preserved so F8 stays intact.
			StringBuilder qLiveSpill = new StringBuilder();
			qLiveSpill.append("(query\n");
			qLiveSpill.append("  (let ([deadOut (empty-frontier \"Node\")]\n");
			qLiveSpill.append("        [srcF    (seed \"Node\" 0)]\n");
			for (int i = 2; i <= 8; i++) {
				qLiveSpill.append("        [f").append(i).append(" (seed \"Node\" ").append(i % 5).append(")]\n");
			}
			qLiveSpill.append("        [deadM   (edge-stream :fwd \"R\" srcF\n");
			qLiveSpill.append("                  (lambda (u v e) (yield-frontier deadOut v)))])\n");
			for (int i = 2; i <= 7; i++) {
				qLiveSpill.append("    (collect :frontier-ids \"f").append(i).append("\" f").append(i).append(")\n");
			}
			qLiveSpill.append("    (collect :frontier-ids \"f8\" f8)))\n");

			var unoptB = ImpScmCompiler.compile(qLiveSpill.toString(), snap, false);
			var optB = ImpScmCompiler.compile(qLiveSpill.toString(), snap, true);

			assertEquals(IMPULSE_VM_OK, ImpulseValidator.validate(optB.codeWords()).status());
			assertEquals(1, countOpcode(unoptB.codeWords(), OP_WALK_MORSEL));
			assertEquals(0, countOpcode(optB.codeWords(), OP_WALK_MORSEL), "Dead morsel must be eliminated");
			assertEquals(1, countOpcode(optB.codeWords(), OP_SPILL), "Live F8 spill must be preserved");
			assertEquals(1, countOpcode(optB.codeWords(), OP_RELOAD), "Live F8 reload must be preserved");

			ImpulseWorkspace wsUnoptB = new ImpulseWorkspace(16);
			ImpulseInterpreter.execute(unoptB.codeWords(), bind, wsUnoptB);
			assertEquals(IMPULSE_VM_OK, wsUnoptB.status);

			ImpulseWorkspace wsOptB = new ImpulseWorkspace(16);
			ImpulseInterpreter.execute(optB.codeWords(), bind, wsOptB);
			assertEquals(IMPULSE_VM_OK, wsOptB.status);
			assertEquals(1, wsOptB.outputs.get(6).length);
			assertEquals(wsUnoptB.outputs.get(6).i64Data[0], wsOptB.outputs.get(6).i64Data[0]);
			assertEquals(3L, wsOptB.outputs.get(6).i64Data[0]);
		}
	}

	@Test
	void sideEffectingOpsInsideMorselPreventElimination(@TempDir Path tempDir) throws Exception {
		Path path = buildSnapshot(tempDir);
		try (Arena arena = Arena.ofConfined()) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(path, arena).graph();

			// 1. Decimal scatter-add emits SCATTER_ADD_CHK (subop 9), which can trap on
			// decimal overflow — morsel must NOT be eliminated even if accumulator is
			// unused.
			String qDecChk = """
					(query
					  (let ([src     (domain-all "Node")]
					        [acc     (vec-fill "Node" (decimal 18 2) (dec "0.00" 10 2))]
					        [unused  (edge-stream :fwd "R" src
					                   (lambda (u v e)
					                     (scatter-add acc v (edge-attr e "amount"))))]
					        [liveOut (seed "Node" 1)])
					    (collect :frontier-ids "live" liveOut)))
					""";

			var optDec = ImpScmCompiler.compile(qDecChk, snap, true);
			assertEquals(IMPULSE_VM_OK, ImpulseValidator.validate(optDec.codeWords()).status());
			assertEquals(1, countOpcode(optDec.codeWords(), OP_WALK_MORSEL),
					"Morsel containing SCATTER_ADD_CHK must not be eliminated");
			assertEquals(1, countOpcode(optDec.codeWords(), OP_MORSEL_COMMIT));
			assertEquals(1, countOpcode(optDec.codeWords(), OP_MORSEL_END));
		}

		// 2. Direct bytecode test: morsel containing OP_ASSERT whose commit target is
		// unused must NOT be eliminated by eliminateDeadCode.
		ProgramBuilder b = new ProgramBuilder();
		b.emitU16(OP_FSEED, SUBOP_FSEED_SINGLE_IMM, 0, 0, 0, 0, 0, 0, 0); // F0 = {0} (live: read by morsel header)
		b.emitU16(OP_FSEED, SUBOP_FSEED_EMPTY, 0, 1, 0, 0, 0, 0, 0); // F1 = empty (live: in-place commit target)
		b.emitLoadConstI64(2, 1L); // R2 = 1 (live: read by OP_ASSERT inside morsel)
		b.emitLoadConstI64(3, 99L); // R3 = 99 (dead: unused anywhere)
		int startPc = b.emitU16(OP_WALK_MORSEL, SUBOP_WALK_MORSEL_FWD, 0, 0, 0, 0, 0, 0, 0);
		b.emit(OP_ASSERT, SUBOP_ASSERT_TRUE_R, 0, 0, 2, 0, 0, 0);
		b.emit(OP_MORSEL_COMMIT, SUBOP_MORSEL_COMMIT_YIELD_FRONTIER, 0, 1, 9, 0, 0, 0);
		int bodyLen = b.pc() - startPc;
		b.patchImm16Hi(startPc, bodyLen);
		b.emitU16(OP_MORSEL_END, 0, 0, 0, 0, 0, 0, 0, bodyLen);
		b.emit(OP_HALT, 0, 0, 0, 0, 0, 0, 0);

		long[] rawWords = b.toWordArray();
		long[] pruned = ImpScmCompiler.eliminateDeadCode(rawWords);
		assertEquals(1, countOpcode(pruned, OP_WALK_MORSEL), "Morsel with OP_ASSERT must not be eliminated");
		assertEquals(1, countOpcode(pruned, OP_ASSERT));
		assertEquals(1, countOpcode(pruned, OP_MORSEL_END));
		assertEquals(1, countOpcode(pruned, OP_LOAD_CONST), "Dead R3 load must be eliminated while live R2 is kept");
	}

	@Test
	void envBoundEmptyFrontierMutatedByYieldFrontierNotFoldedEmpty(@TempDir Path tempDir) throws Exception {
		Path path = buildSnapshot(tempDir);
		try (Arena arena = Arena.ofConfined()) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(path, arena).graph();
			ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(snap);
			ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{5}, view);

			String q = """
					(query
					  (let ([outF (empty-frontier "Node")])
					    (edge-stream :fwd "R" (seed "Node" 0)
					      (lambda (u v e) (yield-frontier outF v)))
					    (collect :frontier-ids "hits"
					      (node-filter outF (lambda (u) (> (attr u "val") 0))))))
					""";

			var unopt = ImpScmCompiler.compile(q, snap, false);
			var opt = ImpScmCompiler.compile(q, snap, true);

			assertEquals(IMPULSE_VM_OK, ImpulseValidator.validate(opt.codeWords()).status());
			assertEquals(1, countOpcode(unopt.codeWords(), OP_WALK_MORSEL));
			assertEquals(1, countOpcode(opt.codeWords(), OP_WALK_MORSEL),
					"OP_WALK_MORSEL mutating env-bound outF must be preserved");
			assertEquals(1, countOpcode(opt.codeWords(), OP_MORSEL_COMMIT));
			assertEquals(1, countOpcode(opt.codeWords(), OP_MORSEL_END));

			ImpulseWorkspace wsUnopt = new ImpulseWorkspace(16);
			ImpulseInterpreter.execute(unopt.codeWords(), bind, wsUnopt);
			assertEquals(IMPULSE_VM_OK, wsUnopt.status);

			ImpulseWorkspace wsOpt = new ImpulseWorkspace(16);
			ImpulseInterpreter.execute(opt.codeWords(), bind, wsOpt);
			assertEquals(IMPULSE_VM_OK, wsOpt.status);

			assertEquals(1, wsUnopt.outputs.get(0).length);
			assertEquals(1L, wsUnopt.outputs.get(0).i64Data[0]);
			assertEquals(1, wsOpt.outputs.get(0).length);
			assertEquals(1L, wsOpt.outputs.get(0).i64Data[0]);
		}
	}

	@Test
	void yieldLaneOrCommitTracksFrontierDstAndScalarRhsRead() {
		ProgramBuilder b = new ProgramBuilder();
		b.emitU16(OP_FSEED, SUBOP_FSEED_SINGLE_IMM, 0, 0, 0, 0, 0, 0, 0); // F0 = {0} (live: morsel header s1)
		b.emitU16(OP_FSEED, SUBOP_FSEED_EMPTY, 0, 1, 0, 0, 0, 0, 0); // F1 = empty (live: commit dst F1)
		b.emitLoadConstI64(2, 0x05L); // R2 = lane mask (live: FLAG_SCALAR_RHS s2)
		b.emitLoadConstI64(3, 99L); // R3 = 99 (dead)
		int startPc = b.emitU16(OP_WALK_MORSEL, SUBOP_WALK_MORSEL_FWD, 0, 0, 0, 0, 0, 0, 0);
		b.emit(OP_MORSEL_COMMIT, SUBOP_MORSEL_COMMIT_YIELD_LANE_OR, FLAG_SCALAR_RHS, 1, 9, 2, 0, 0);
		int bodyLen = b.pc() - startPc;
		b.patchImm16Hi(startPc, bodyLen);
		b.emitU16(OP_MORSEL_END, 0, 0, 0, 0, 0, 0, 0, bodyLen);
		b.emit(OP_COLLECT, SUBOP_COLLECT_FRONTIER_IDS, 0, 0, 1, 0, 0, 0); // F1 live, V1 dead
		b.emit(OP_HALT, 0, 0, 0, 0, 0, 0, 0);

		long[] rawWords = b.toWordArray();
		long[] pruned = ImpScmCompiler.eliminateDeadCode(rawWords);

		assertEquals(1, countOpcode(pruned, OP_WALK_MORSEL),
				"Morsel with YIELD_LANE_OR targeting live F1 must be preserved");
		assertEquals(1, countOpcode(pruned, OP_MORSEL_COMMIT));
		assertEquals(1, countOpcode(pruned, OP_MORSEL_END));
		assertEquals(2, countOpcode(pruned, OP_FSEED), "Both F0 (header) and F1 (in-place dst) must be preserved");
		assertEquals(1, countOpcode(pruned, OP_LOAD_CONST),
				"Live R2 scalar RHS load must be preserved while dead R3 load is eliminated");
	}
}
