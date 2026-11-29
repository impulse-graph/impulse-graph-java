package org.impulsegraph.compiler.impscm;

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
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;

import static org.impulsegraph.compiler.impscm.ImpScmCompiler.*;
import static org.impulsegraph.vm.ImpulseIsaTables.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies Item 5: Walk + Filter Fusion
 * ({@link ImpScmCompiler#OPT_WALK_FILTER_FUSION}).
 */
class ImpScmWalkFilterFusionTest {

	private static final byte TYPE_I64 = (byte) 0x04;
	private static final byte TYPE_I64_NULLABLE = (byte) (0x04 | 0x80);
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

	private static int countOpcodeSubop(long[] codeWords, int targetOp, int targetSubop) {
		int count = 0;
		for (int i = 0; i < codeWords.length; i++) {
			long w = codeWords[i];
			int op = (int) (w & 0xFFL);
			int subop = (int) ((w >>> 8) & 0x0FL);
			int flags = (int) ((w >>> 12) & 0x0FL);
			if (op == targetOp && subop == targetSubop) {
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

	/**
	 * Builds a 6-node graph on domain "Node" (0..5) with relation "R" (CSR + CSC):
	 * 0 -> 1, 2, 3, 4, 5 1 -> 5 2 -> 5 3 -> 5 4 -> 5 Node attributes: - val (I64):
	 * [5, 10, 20, 30, 40, 50] - opt_val (I64 nullable): [10, 10, 20, 10, NULL, 30]
	 * (node 4 is NULL) - balance (DECIMAL(10, 2)): [1000, 1500, 2500, 3500, 4500,
	 * 5500]
	 */
	private static Path buildSnapshot(Path dir) throws Exception {
		try (Arena arena = Arena.ofConfined()) {
			int n = 6;
			int[] rowOffsets = {0, 5, 6, 7, 8, 9, 9};
			int[] colTargets = {1, 2, 3, 4, 5, 5, 5, 5, 5};
			long[] nodeVals = {5L, 10L, 20L, 30L, 40L, 50L};
			long[] optVals = {10L, 10L, 20L, 10L, 999L, 30L};
			byte[] optValid = new byte[]{(byte) 0b0010_1111}; // node 4 is NULL
			long[] balances = {1000L, 1500L, 2500L, 3500L, 4500L, 5500L};

			RelationSnapshot rel = new RelationSnapshot(arena, n, colTargets.length, rowOffsets, colTargets);
			GraphSnapshot raw = new GraphSnapshot(arena, Map.of("R", rel));
			byte[] bytes = new DefaultSnapshotBuilder().withVersion((short) 11).withCsc(true)
					.withDomain(0, "Node", (byte) 0x03, n).withDomainAttribute(0, "val", TYPE_I64, packLongs(nodeVals))
					.withDomainAttribute(0, "opt_val", TYPE_I64_NULLABLE, 1, packLongs(optVals), null, optValid)
					.withDomainAttribute(0, "balance", TYPE_DECIMAL64, 1, 10, 2, packLongs(balances), null, null)
					.build(new BinarySnapshotLoader.DefaultLoadedSnapshot(0x494D5053, (short) 11, raw, Map.of(),
							Map.of(), Map.of(), Map.of()));
			Path path = dir.resolve("walk_filter_fusion.imps");
			Files.write(path, bytes);
			return path;
		}
	}

	private static long[] executeFrontierIds(CompileResult cr, ImpulseInterpreter.SnapshotBinding bind,
			Map<Integer, ImpulseWorkspace.ParamScalar> params) {
		assertEquals(IMPULSE_VM_OK, ImpulseValidator.validate(cr.codeWords()).status(),
				"Compiled bytecode must pass ImpulseValidator");
		ImpulseWorkspace ws = new ImpulseWorkspace(16);
		if (params != null) {
			ws.params.putAll(params);
		}
		ImpulseInterpreter.execute(cr.codeWords(), bind, ws);
		assertEquals(IMPULSE_VM_OK, ws.status, "VM execution must succeed");
		assertEquals(1, ws.outputs.size());
		long[] raw = Arrays.copyOf(ws.outputs.get(0).i64Data, ws.outputs.get(0).length);
		Arrays.sort(raw);
		return raw;
	}

	@Test
	void forwardWalkAndFilterFusesForm1AndForm2IncludingFlipped(@TempDir Path tempDir) throws Exception {
		Path path = buildSnapshot(tempDir);
		try (Arena arena = Arena.ofConfined()) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(path, arena).graph();
			ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(snap);
			ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{6}, view);

			String[] queries = {
					// Form 1: (node-filter w "attr" op rhs)
					"""
							(query
							  (collect :frontier-ids "hits"
							    (node-filter (walk :fwd "R" (seed "Node" 0)) "val" ">" 20)))
							""",
					// Form 2: (node-filter w (lambda (u) (> (attr u "val") 20)))
					"""
							(query
							  (collect :frontier-ids "hits"
							    (node-filter (walk :fwd "R" (seed "Node" 0))
							      (lambda (u) (> (attr u "val") 20)))))
							""",
					// Form 2 flipped: (node-filter w (lambda (u) (< 20 (attr u "val"))))
					"""
							(query
							  (collect :frontier-ids "hits"
							    (node-filter (walk :fwd "R" (seed "Node" 0))
							      (lambda (u) (< 20 (attr u "val"))))))
							"""};

			long[] expected = {3L, 4L, 5L};
			for (String q : queries) {
				CompileResult fused = ImpScmCompiler.compile(q, snap, OPT_DEFAULT);
				CompileResult noFusion = ImpScmCompiler.compile(q, snap, OPT_DEFAULT & ~OPT_WALK_FILTER_FUSION);
				CompileResult optNone = ImpScmCompiler.compile(q, snap, OPT_NONE);

				assertEquals(1, countOpcode(fused.codeWords(), OP_WALK_MORSEL), "Must emit 1 OP_WALK_MORSEL");
				assertEquals(1, countOpcodeSubop(fused.codeWords(), OP_WALK_MORSEL, SUBOP_WALK_MORSEL_FWD));
				assertEquals(0, countOpcode(fused.codeWords(), OP_WALK), "Must not emit unfused OP_WALK");
				assertEquals(0, countOpcode(fused.codeWords(), OP_NODE_FILTER), "Must not emit OP_NODE_FILTER");

				long[] outFused = executeFrontierIds(fused, bind, null);
				long[] outNoFusion = executeFrontierIds(noFusion, bind, null);
				long[] outNone = executeFrontierIds(optNone, bind, null);

				assertArrayEquals(expected, outFused);
				assertArrayEquals(outNoFusion, outFused);
				assertArrayEquals(outNone, outFused);
			}
		}
	}

	@Test
	void reverseWalkAndFilterFusesWithRevSubop(@TempDir Path tempDir) throws Exception {
		Path path = buildSnapshot(tempDir);
		try (Arena arena = Arena.ofConfined()) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(path, arena).graph();
			ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(snap);
			ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{6}, view);

			// Reverse edges into node 5 come from nodes {0, 1, 2, 3, 4} with vals [5, 10,
			// 20, 30, 40].
			// val >= 20 selects {2, 3, 4}.
			String q = """
					(query
					  (collect :frontier-ids "hits"
					    (node-filter (walk :rev "R" (seed "Node" 5)) "val" ">=" 20)))
					""";

			CompileResult fused = ImpScmCompiler.compile(q, snap, OPT_DEFAULT);
			CompileResult noFusion = ImpScmCompiler.compile(q, snap, OPT_DEFAULT & ~OPT_WALK_FILTER_FUSION);
			CompileResult optNone = ImpScmCompiler.compile(q, snap, OPT_NONE);

			assertEquals(1, countOpcode(fused.codeWords(), OP_WALK_MORSEL));
			assertEquals(1, countOpcodeSubop(fused.codeWords(), OP_WALK_MORSEL, SUBOP_WALK_MORSEL_REV));
			assertEquals(0, countOpcode(fused.codeWords(), OP_WALK));
			assertEquals(0, countOpcode(fused.codeWords(), OP_NODE_FILTER));

			long[] expected = {2L, 3L, 4L};
			long[] outFused = executeFrontierIds(fused, bind, null);
			long[] outNoFusion = executeFrontierIds(noFusion, bind, null);
			long[] outNone = executeFrontierIds(optNone, bind, null);

			assertArrayEquals(expected, outFused);
			assertArrayEquals(outNoFusion, outFused);
			assertArrayEquals(outNone, outFused);
		}
	}

	@Test
	void nullableTargetAttributeExcludesNullUnderEqAndNe(@TempDir Path tempDir) throws Exception {
		Path path = buildSnapshot(tempDir);
		try (Arena arena = Arena.ofConfined()) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(path, arena).graph();
			ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(snap);
			ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{6}, view);

			// Targets of 0 are {1, 2, 3, 4, 5}; opt_val = [_, 10, 20, 10, NULL, 30].
			// = 10 -> {1, 3}; != 10 -> {2, 5} (node 4 is NULL and MUST be excluded by 3VL).
			String qEq = """
					(query
					  (collect :frontier-ids "hits"
					    (node-filter (walk :fwd "R" (seed "Node" 0)) "opt_val" "=" 10)))
					""";
			String qNe = """
					(query
					  (collect :frontier-ids "hits"
					    (node-filter (walk :fwd "R" (seed "Node" 0)) "opt_val" "!=" 10)))
					""";

			CompileResult fusedEq = ImpScmCompiler.compile(qEq, snap, OPT_DEFAULT);
			CompileResult unfusedEq = ImpScmCompiler.compile(qEq, snap, OPT_DEFAULT & ~OPT_WALK_FILTER_FUSION);
			assertEquals(1, countOpcode(fusedEq.codeWords(), OP_WALK_MORSEL));
			assertEquals(0, countOpcode(fusedEq.codeWords(), OP_WALK));
			long[] outEq = executeFrontierIds(fusedEq, bind, null);
			assertArrayEquals(new long[]{1L, 3L}, outEq);
			assertArrayEquals(executeFrontierIds(unfusedEq, bind, null), outEq);

			CompileResult fusedNe = ImpScmCompiler.compile(qNe, snap, OPT_DEFAULT);
			CompileResult unfusedNe = ImpScmCompiler.compile(qNe, snap, OPT_DEFAULT & ~OPT_WALK_FILTER_FUSION);
			assertEquals(1, countOpcode(fusedNe.codeWords(), OP_WALK_MORSEL));
			assertEquals(0, countOpcode(fusedNe.codeWords(), OP_WALK));
			long[] outNe = executeFrontierIds(fusedNe, bind, null);
			assertArrayEquals(new long[]{2L, 5L}, outNe);
			assertArrayEquals(executeFrontierIds(unfusedNe, bind, null), outNe);
		}
	}

	@Test
	void fusedMorselInteractsWithMorselBlockBackwardDce(@TempDir Path tempDir) throws Exception {
		Path path = buildSnapshot(tempDir);
		try (Arena arena = Arena.ofConfined()) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(path, arena).graph();
			ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(snap);
			ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{6}, view);

			String q = """
					(query
					  (collect :frontier-ids "hits"
					    (node-filter
					      (node-filter (walk :fwd "R" (seed "Node" 0)) "val" ">" 10)
					      (lambda (u) (= 1 0)))))
					""";

			CompileResult opt = ImpScmCompiler.compile(q, snap, OPT_DEFAULT);
			assertEquals(IMPULSE_VM_OK, ImpulseValidator.validate(opt.codeWords()).status());
			assertEquals(0, countOpcode(opt.codeWords(), OP_WALK_MORSEL),
					"Dead fused OP_WALK_MORSEL must be eliminated");
			assertEquals(0, countOpcode(opt.codeWords(), OP_WALK));
			assertEquals(3, opt.codeWords().length, "Must collapse to OP_FSEED.empty -> OP_COLLECT -> OP_HALT");
			assertArrayEquals(new long[0], executeFrontierIds(opt, bind, null));
		}
	}

	@Test
	void dynamicParamRhsFusesAndMatchesUnfusedAcrossValues(@TempDir Path tempDir) throws Exception {
		Path path = buildSnapshot(tempDir);
		try (Arena arena = Arena.ofConfined()) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(path, arena).graph();
			ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(snap);
			ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{6}, view);

			String q = """
					(query
					  (param $p i64)
					  (collect :frontier-ids "hits"
					    (node-filter (walk :fwd "R" (seed "Node" 0)) "val" ">=" $p)))
					""";

			CompileResult fused = ImpScmCompiler.compile(q, snap, OPT_DEFAULT);
			CompileResult unfused = ImpScmCompiler.compile(q, snap, OPT_DEFAULT & ~OPT_WALK_FILTER_FUSION);

			assertEquals(1, countOpcode(fused.codeWords(), OP_WALK_MORSEL));
			assertEquals(0, countOpcode(fused.codeWords(), OP_WALK));
			assertEquals(0, countOpcode(fused.codeWords(), OP_NODE_FILTER));

			int pId = fused.paramNameToId().get("$p");
			long[] thresholds = {0L, 10L, 25L, 50L, 100L};
			long[][] expectedByThreshold = {{1L, 2L, 3L, 4L, 5L}, {1L, 2L, 3L, 4L, 5L}, {3L, 4L, 5L}, {5L}, {}};
			for (int i = 0; i < thresholds.length; i++) {
				Map<Integer, ImpulseWorkspace.ParamScalar> params = Map.of(pId,
						new ImpulseWorkspace.ParamScalar(SCALAR_I64, true, thresholds[i]));
				long[] outFused = executeFrontierIds(fused, bind, params);
				long[] outUnfused = executeFrontierIds(unfused, bind, params);
				assertArrayEquals(expectedByThreshold[i], outFused);
				assertArrayEquals(outUnfused, outFused);
			}
		}
	}

	@Test
	void gracefulFallbackWhenFlagOffOrDecimal64Attr(@TempDir Path tempDir) throws Exception {
		Path path = buildSnapshot(tempDir);
		try (Arena arena = Arena.ofConfined()) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(path, arena).graph();
			ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(snap);
			ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{6}, view);

			// 1. Flag OFF -> OP_WALK == 1, OP_NODE_FILTER == 1, OP_WALK_MORSEL == 0
			String qI64 = """
					(query
					  (collect :frontier-ids "hits"
					    (node-filter (walk :fwd "R" (seed "Node" 0)) "val" ">" 20)))
					""";
			CompileResult flagOff = ImpScmCompiler.compile(qI64, snap, OPT_DEFAULT & ~OPT_WALK_FILTER_FUSION);
			assertEquals(1, countOpcode(flagOff.codeWords(), OP_WALK));
			assertEquals(1, countOpcode(flagOff.codeWords(), OP_NODE_FILTER));
			assertEquals(0, countOpcode(flagOff.codeWords(), OP_WALK_MORSEL));
			assertArrayEquals(new long[]{3L, 4L, 5L}, executeFrontierIds(flagOff, bind, null));

			// 2. DECIMAL64 attribute -> falls back cleanly to OP_WALK + OP_NODE_FILTER
			String qDec = """
					(query
					  (collect :frontier-ids "hits"
					    (node-filter (walk :fwd "R" (seed "Node" 0)) "balance" ">=" (dec "30.00" 10 2))))
					""";
			CompileResult decFused = ImpScmCompiler.compile(qDec, snap, OPT_DEFAULT);
			CompileResult decUnfused = ImpScmCompiler.compile(qDec, snap, OPT_DEFAULT & ~OPT_WALK_FILTER_FUSION);
			assertEquals(1, countOpcode(decFused.codeWords(), OP_WALK));
			assertEquals(1, countOpcode(decFused.codeWords(), OP_NODE_FILTER));
			assertEquals(0, countOpcode(decFused.codeWords(), OP_WALK_MORSEL));

			long[] outDec = executeFrontierIds(decFused, bind, null);
			assertArrayEquals(new long[]{3L, 4L, 5L}, outDec);
			assertArrayEquals(executeFrontierIds(decUnfused, bind, null), outDec);
		}
	}

	@Test
	void crossDomainForwardAndReverseWalkFilterFusion(@TempDir Path tempDir) throws Exception {
		Path path;
		try (Arena arena = Arena.ofConfined()) {
			int nPersons = 4;
			int nItems = 6; // nItems > nPersons so Item IDs 4, 5 test tgtDom cardinality bounds
			// Person(0) -> Item(1):
			// Person 0 -> Items 0, 1, 2, 3, 4, 5
			// Person 1 -> Items 1, 3
			// Person 2 -> Item 3
			// Person 3 -> (none)
			int[] rowOffsets = {0, 6, 8, 9, 9};
			int[] colTargets = {0, 1, 2, 3, 4, 5, 1, 3, 3};
			// Explicit CSC for nItems=6:
			// Item 0 <- P0; Item 1 <- P0, P1; Item 2 <- P0; Item 3 <- P0, P1, P2; Item 4 <-
			// P0; Item 5 <- P0
			int[] cscOffsets = {0, 1, 3, 4, 7, 8, 9};
			int[] cscSources = {0, 0, 1, 0, 0, 1, 2, 0, 0};
			long[] personAges = {18L, 30L, 45L, 22L};
			long[] itemPrices = {10L, 25L, 50L, 100L, 75L, 150L};

			var csrOffSeg = arena.allocate(4L * rowOffsets.length, 4);
			for (int i = 0; i < rowOffsets.length; i++)
				csrOffSeg.setAtIndex(java.lang.foreign.ValueLayout.JAVA_INT_UNALIGNED, i, rowOffsets[i]);
			var csrColSeg = arena.allocate(4L * colTargets.length, 4);
			for (int i = 0; i < colTargets.length; i++)
				csrColSeg.setAtIndex(java.lang.foreign.ValueLayout.JAVA_INT_UNALIGNED, i, colTargets[i]);
			var cscOffSeg = arena.allocate(4L * cscOffsets.length, 4);
			for (int i = 0; i < cscOffsets.length; i++)
				cscOffSeg.setAtIndex(java.lang.foreign.ValueLayout.JAVA_INT_UNALIGNED, i, cscOffsets[i]);
			var cscSrcSeg = arena.allocate(4L * cscSources.length, 4);
			for (int i = 0; i < cscSources.length; i++)
				cscSrcSeg.setAtIndex(java.lang.foreign.ValueLayout.JAVA_INT_UNALIGNED, i, cscSources[i]);

			RelationSnapshot bought = new RelationSnapshot(arena, nPersons, colTargets.length, csrOffSeg, csrColSeg,
					cscOffSeg, cscSrcSeg);
			GraphSnapshot raw = new GraphSnapshot(arena, Map.of("BOUGHT", bought));
			byte[] bytes = new DefaultSnapshotBuilder().withVersion((short) 11).withCsc(true)
					.withDomain(0, "Person", (byte) 0x03, nPersons).withDomain(1, "Item", (byte) 0x03, nItems)
					.withRelationDomain("BOUGHT", 0, 1).withDomainAttribute(0, "age", TYPE_I64, packLongs(personAges))
					.withDomainAttribute(1, "price", TYPE_I64, packLongs(itemPrices))
					.build(new BinarySnapshotLoader.DefaultLoadedSnapshot(0x494D5053, (short) 11, raw, Map.of(),
							Map.of(), Map.of(), Map.of()));
			path = tempDir.resolve("cross_domain_fusion.imps");
			Files.write(path, bytes);
		}

		try (Arena arena = Arena.ofConfined()) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(path, arena).graph();
			ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(snap);
			ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{4, 6}, view);

			// Forward: Person(0) -> Item(1), price >= 25 -> {1, 2, 3, 4, 5}
			String qFwd = """
					(query
					  (collect :frontier-ids "hits"
					    (node-filter (walk :fwd "BOUGHT" (seed "Person" 0)) "price" ">=" 25)))
					""";
			CompileResult fusedFwd = ImpScmCompiler.compile(qFwd, snap, OPT_DEFAULT);
			CompileResult unfusedFwd = ImpScmCompiler.compile(qFwd, snap, OPT_DEFAULT & ~OPT_WALK_FILTER_FUSION);
			CompileResult optNoneFwd = ImpScmCompiler.compile(qFwd, snap, OPT_NONE);

			assertEquals(IMPULSE_VM_OK, ImpulseValidator.validate(fusedFwd.codeWords()).status());
			assertEquals(1, countOpcodeSubop(fusedFwd.codeWords(), OP_WALK_MORSEL, SUBOP_WALK_MORSEL_FWD));
			assertEquals(0, countOpcode(fusedFwd.codeWords(), OP_WALK));
			assertEquals(0, countOpcode(fusedFwd.codeWords(), OP_NODE_FILTER));

			// Verify OP_FSEED.empty encodes immHi = 1 AND OP_MORSEL_COMMIT.yield_frontier
			// encodes immLo = 1 (Item domain)
			boolean foundEmptyDom1 = false;
			boolean foundCommitDom1 = false;
			for (int i = 0; i < fusedFwd.codeWords().length; i++) {
				long w = fusedFwd.codeWords()[i];
				int op = (int) (w & 0xFFL);
				int subop = (int) ((w >>> 8) & 0x0FL);
				int flags = (int) ((w >>> 12) & 0x0FL);
				if (op == OP_FSEED && subop == SUBOP_FSEED_EMPTY) {
					int immLo = (int) ((w >>> 32) & 0xFFFFL);
					int immHi = (int) ((w >>> 48) & 0xFFFFL);
					assertEquals(0, immLo, "OP_FSEED.empty immLo must be 0");
					assertEquals(1, immHi, "OP_FSEED.empty immHi must encode tgtDom=1");
					foundEmptyDom1 = true;
				}
				if (op == OP_MORSEL_COMMIT && subop == SUBOP_MORSEL_COMMIT_YIELD_FRONTIER) {
					int immLo = (int) ((w >>> 32) & 0xFFFFL);
					assertEquals(1, immLo, "OP_MORSEL_COMMIT.yield_frontier immLo must encode tgtDom=1");
					foundCommitDom1 = true;
				}
				if ((flags & FLAG_EXTENDED) != 0) {
					i++;
				}
			}
			assertTrue(foundEmptyDom1, "Expected OP_FSEED.empty for tgtDom=1");
			assertTrue(foundCommitDom1, "Expected OP_MORSEL_COMMIT.yield_frontier for tgtDom=1");

			long[] outFwd = executeFrontierIds(fusedFwd, bind, null);
			assertArrayEquals(new long[]{1L, 2L, 3L, 4L, 5L}, outFwd);
			assertArrayEquals(executeFrontierIds(unfusedFwd, bind, null), outFwd);
			assertArrayEquals(executeFrontierIds(optNoneFwd, bind, null), outFwd);

			// Chained downstream domain-checked node-filter on fused Item(1) frontier
			// (matching Item 4 >= nPersons=4)
			String qChained = """
					(query
					  (collect :frontier-ids "hits"
					    (node-filter
					      (node-filter (walk :fwd "BOUGHT" (seed "Person" 0)) "price" ">=" 25)
					      "price" "<=" 80)))
					""";
			CompileResult fusedChained = ImpScmCompiler.compile(qChained, snap, OPT_DEFAULT);
			CompileResult unfusedChained = ImpScmCompiler.compile(qChained, snap,
					OPT_DEFAULT & ~OPT_WALK_FILTER_FUSION);
			assertEquals(IMPULSE_VM_OK, ImpulseValidator.validate(fusedChained.codeWords()).status());
			assertEquals(1, countOpcodeSubop(fusedChained.codeWords(), OP_WALK_MORSEL, SUBOP_WALK_MORSEL_FWD));
			assertEquals(1, countOpcode(fusedChained.codeWords(), OP_NODE_FILTER));
			long[] outChained = executeFrontierIds(fusedChained, bind, null);
			assertArrayEquals(new long[]{1L, 2L, 4L}, outChained);
			assertArrayEquals(executeFrontierIds(unfusedChained, bind, null), outChained);

			// Reverse: Item(1) -> Person(0), age >= 30 -> {1, 2}
			String qRev = """
					(query
					  (collect :frontier-ids "hits"
					    (node-filter (walk :rev "BOUGHT" (seed "Item" 3)) "age" ">=" 30)))
					""";
			CompileResult fusedRev = ImpScmCompiler.compile(qRev, snap, OPT_DEFAULT);
			CompileResult unfusedRev = ImpScmCompiler.compile(qRev, snap, OPT_DEFAULT & ~OPT_WALK_FILTER_FUSION);
			CompileResult optNoneRev = ImpScmCompiler.compile(qRev, snap, OPT_NONE);

			assertEquals(IMPULSE_VM_OK, ImpulseValidator.validate(fusedRev.codeWords()).status());
			assertEquals(1, countOpcodeSubop(fusedRev.codeWords(), OP_WALK_MORSEL, SUBOP_WALK_MORSEL_REV));
			assertEquals(0, countOpcode(fusedRev.codeWords(), OP_WALK));
			assertEquals(0, countOpcode(fusedRev.codeWords(), OP_NODE_FILTER));

			long[] outRev = executeFrontierIds(fusedRev, bind, null);
			assertArrayEquals(new long[]{1L, 2L}, outRev);
			assertArrayEquals(executeFrontierIds(unfusedRev, bind, null), outRev);
			assertArrayEquals(executeFrontierIds(optNoneRev, bind, null), outRev);
		}
	}

	@Test
	void f64NaNNotEqualDropsNaNInBothFusedAndUnfused(@TempDir Path tempDir) throws Exception {
		Path path;
		try (Arena arena = Arena.ofConfined()) {
			int n = 6;
			int[] rowOffsets = {0, 5, 5, 5, 5, 5, 5};
			int[] colTargets = {1, 2, 3, 4, 5};
			double[] scores = {1.0, 2.0, Double.NaN, 10.0, Double.NaN, 5.0};

			RelationSnapshot rel = new RelationSnapshot(arena, n, colTargets.length, rowOffsets, colTargets);
			GraphSnapshot raw = new GraphSnapshot(arena, Map.of("R", rel));
			byte[] bytes = new DefaultSnapshotBuilder().withVersion((short) 11).withCsc(true)
					.withDomain(0, "Node", (byte) 0x03, n)
					.withDomainAttribute(0, "score", TYPE_F64, packDoubles(scores))
					.build(new BinarySnapshotLoader.DefaultLoadedSnapshot(0x494D5053, (short) 11, raw, Map.of(),
							Map.of(), Map.of(), Map.of()));
			path = tempDir.resolve("nan_fusion.imps");
			Files.write(path, bytes);
		}

		try (Arena arena = Arena.ofConfined()) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(path, arena).graph();
			ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(snap);
			ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{6}, view);

			String q = """
					(query
					  (collect :frontier-ids "hits"
					    (node-filter (walk :fwd "R" (seed "Node" 0)) "score" "!=" 2.0)))
					""";
			CompileResult fused = ImpScmCompiler.compile(q, snap, OPT_DEFAULT);
			CompileResult unfused = ImpScmCompiler.compile(q, snap, OPT_DEFAULT & ~OPT_WALK_FILTER_FUSION);
			CompileResult optNone = ImpScmCompiler.compile(q, snap, OPT_NONE);

			assertEquals(1, countOpcodeSubop(fused.codeWords(), OP_WALK_MORSEL, SUBOP_WALK_MORSEL_FWD));
			assertEquals(0, countOpcode(fused.codeWords(), OP_WALK));
			assertEquals(0, countOpcode(fused.codeWords(), OP_NODE_FILTER));

			// Node 1 has 2.0 (excluded), nodes 2 and 4 have NaN (must be dropped under !=),
			// nodes 3 (10.0) and 5 (5.0) match.
			long[] expected = {3L, 5L};
			long[] outFused = executeFrontierIds(fused, bind, null);
			long[] outUnfused = executeFrontierIds(unfused, bind, null);
			long[] outNone = executeFrontierIds(optNone, bind, null);

			assertArrayEquals(expected, outFused);
			assertArrayEquals(outUnfused, outFused);
			assertArrayEquals(outNone, outFused);
		}
	}
}
