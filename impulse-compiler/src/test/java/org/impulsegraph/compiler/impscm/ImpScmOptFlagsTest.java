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

import org.impulsegraph.api.memory.OffHeapArena;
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
 * Verifies orthogonal 64-bit {@code OptFlags} gating in {@link ImpScmCompiler}
 * across all 32 combinations ({@code 2^5}) of the 5 active optimization passes
 * as well as individual flag isolation and overload equivalence.
 */
class ImpScmOptFlagsTest {

	private static final byte TYPE_I64 = (byte) 0x04;
	private static final byte TYPE_I64_NULLABLE = (byte) (0x04 | 0x80);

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
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			long[] idxA = {5L, 10L, 20L, 20L, 30L, 50L};
			long[] unidxC = {1L, 1L, 1L, 2L, 1L, 1L};
			byte[] unidxCValid = new byte[]{(byte) 0b0010_1111}; // node 4 is NULL
			long[] unidxD = {10L, 20L, 30L, 40L, 50L, 60L};

			RelationSnapshot rel = new RelationSnapshot(arena, 6, 5, new int[]{0, 5, 5, 5, 5, 5, 5},
					new int[]{1, 2, 3, 4, 5});
			GraphSnapshot raw = new GraphSnapshot(arena, Map.of("LINK", rel));
			byte[] bytes = new DefaultSnapshotBuilder().withVersion((short) 11).withDomain(0, "Node", (byte) 0x03, 6L)
					.withDomainAttribute(0, "idx_a", TYPE_I64, packLongs(idxA))
					.withDomainAttribute(0, "unidx_c", TYPE_I64_NULLABLE, 1, packLongs(unidxC), null, unidxCValid)
					.withDomainAttribute(0, "unidx_d", TYPE_I64, packLongs(unidxD))
					.withDomainPermutationIndex(0, "idx_a").build(new BinarySnapshotLoader.DefaultLoadedSnapshot(
							0x494D5053, (short) 11, raw, Map.of(), Map.of(), Map.of(), Map.of()));
			Path path = dir.resolve("opt_flags.imps");
			Files.write(path, bytes);
			return path;
		}
	}

	private static ImpulseWorkspace execute(CompileResult cr, ImpulseInterpreter.SnapshotBinding bind) {
		assertEquals(IMPULSE_VM_OK, ImpulseValidator.validate(cr.codeWords()).status(),
				"Compiled bytecode must pass ImpulseValidator");
		ImpulseWorkspace ws = new ImpulseWorkspace(16);
		ImpulseInterpreter.execute(cr.codeWords(), bind, ws);
		assertEquals(IMPULSE_VM_OK, ws.status, "VM execution must succeed");
		return ws;
	}

	@Test
	void constantsAndOverloadEquivalence(@TempDir Path tempDir) throws Exception {
		assertEquals(0L, OPT_NONE);
		assertEquals(1L << 0, OPT_REGISTER_REUSE);
		assertEquals(1L << 1, OPT_CSE_PEEPHOLE);
		assertEquals(1L << 2, OPT_INDEX_PUSHDOWN);
		assertEquals(1L << 3, OPT_CONJUNCTIVE_SPLIT);
		assertEquals(1L << 4, OPT_DCE);
		assertEquals(1L << 5, OPT_WALK_FILTER_FUSION);
		assertEquals(1L << 6, OPT_COST_BASED_PLANNING);
		assertEquals((1L << 7) - 1L, OPT_DEFAULT);

		Path path = buildSnapshot(tempDir);
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(path, arena).graph();
			String q = """
					(query
					  (let ([f (node-filter (domain-all "Node") "idx_a" >= 10)])
					    (collect :frontier-ids "ids" f)))
					""";
			var cr2Arg = compile(q, snap);
			var crBoolTrue = compile(q, snap, true);
			var crOptDefault = compile(q, snap, OPT_DEFAULT);
			assertArrayEquals(crOptDefault.impbBytes(), cr2Arg.impbBytes());
			assertArrayEquals(crOptDefault.impbBytes(), crBoolTrue.impbBytes());

			var crBoolFalse = compile(q, snap, false);
			var crOptNone = compile(q, snap, OPT_NONE);
			assertArrayEquals(crOptNone.impbBytes(), crBoolFalse.impbBytes());
		}
	}

	@Test
	void all32CombinationsProduceIdenticalValidResults(@TempDir Path tempDir) throws Exception {
		Path path = buildSnapshot(tempDir);
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(path, arena).graph();
			ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(snap);
			ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{6}, view);

			// Exercises all 5 active flags:
			// - dead let scalar (+ 10 20) and dead walk (OPT_DCE)
			// - mixed indexed (idx_a >= 10) + unindexed nullable (unidx_c = 1)
			// (OPT_CONJUNCTIVE_SPLIT + OPT_INDEX_PUSHDOWN)
			// - duplicate load-node-attr "unidx_d" (OPT_CSE_PEEPHOLE)
			// - let-scoped bindings (OPT_REGISTER_REUSE)
			// Sized to fit within monotonic R/F/V budgets when mask == 0.
			String q = """
					(query
					  (let ([dead_k (+ 10 20)]
					        [f (node-filter (domain-all "Node")
					             (lambda (u)
					               (and (>= (attr u "idx_a") 10)
					                    (= (attr u "unidx_c") 1))))]
					        [dead_w (walk :fwd "LINK" f)]
					        [c1 (load-node-attr "Node" "unidx_d")]
					        [c2 (load-node-attr "Node" "unidx_d")])
					    (collect :frontier-ids "ids" f)
					    (collect :scalar "sum" (+ (reduce :sum c1) (reduce :sum c2)))))
					""";

			// Expected nodes: idx_a >= 10 -> {1, 2, 3, 4, 5}; unidx_c == 1 (non-null) ->
			// {1, 2, 5}
			// unidx_d = {10, 20, 30, 40, 50, 60} -> sum = 210.0; c1 + c2 = 420.0
			long[] expectedIds = {1L, 2L, 5L};
			double expectedSum = 420.0;

			for (long mask = 0L; mask < 32L; mask++) {
				CompileResult cr = compile(q, snap, mask);
				ImpulseWorkspace ws = execute(cr, bind);

				long[] ids = Arrays.copyOf(ws.outputs.get(0).i64Data, ws.outputs.get(0).length);
				Arrays.sort(ids);
				double sum = ws.outputs.get(1).f64Data[0];

				assertArrayEquals(expectedIds, ids, "ids mismatch for mask=" + mask);
				assertEquals(expectedSum, sum, 1e-9, "sum mismatch for mask=" + mask);
			}
		}
	}

	@Test
	void optRegisterReuseToggles18BindingRChain() {
		StringBuilder q = new StringBuilder();
		q.append("(query\n");
		q.append("  (let ([x 1]\n");
		for (int i = 0; i < 18; i++) {
			q.append("        [x (+ x 1)]\n");
		}
		q.append("       )\n");
		q.append("    (collect :scalar \"out\" x)))\n");

		assertThrows(IllegalStateException.class, () -> compile(q.toString(), null, OPT_NONE));
		assertThrows(IllegalStateException.class, () -> compile(q.toString(), null, OPT_DEFAULT & ~OPT_REGISTER_REUSE));

		for (long mask : new long[]{OPT_REGISTER_REUSE, OPT_DEFAULT}) {
			CompileResult cr = compile(q.toString(), null, mask);
			ImpulseWorkspace ws = execute(cr, null);
			assertEquals(19L, ws.outputs.get(0).i64Data[0], "18 increments from 1 should equal 19 for mask=" + mask);
		}
	}

	@Test
	void optCsePeepholeTogglesLoadColumnDedup(@TempDir Path tempDir) throws Exception {
		Path path = buildSnapshot(tempDir);
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(path, arena).graph();
			ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(snap);
			ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{6}, view);

			String q = """
					(query
					  (let ([f (domain-all "Node")]
					        [a (load-node-attr "Node" "unidx_d")]
					        [b (load-node-attr "Node" "unidx_d")])
					    (collect :scalar "sum" (+ (reduce :sum a f) (reduce :sum b f)))))
					""";

			CompileResult noCse = compile(q, snap, OPT_NONE);
			CompileResult dceOnly = compile(q, snap, OPT_DCE);
			CompileResult cseOnly = compile(q, snap, OPT_CSE_PEEPHOLE);
			CompileResult fullOpt = compile(q, snap, OPT_DEFAULT);

			assertEquals(2, countOpcode(noCse.codeWords(), OP_LOAD_COLUMN));
			assertEquals(2, countOpcode(dceOnly.codeWords(), OP_LOAD_COLUMN));
			assertEquals(1, countOpcode(cseOnly.codeWords(), OP_LOAD_COLUMN));
			assertEquals(1, countOpcode(fullOpt.codeWords(), OP_LOAD_COLUMN));

			for (CompileResult cr : new CompileResult[]{noCse, dceOnly, cseOnly, fullOpt}) {
				ImpulseWorkspace ws = execute(cr, bind);
				assertEquals(420.0, ws.outputs.get(0).f64Data[0], 1e-9);
			}
		}
	}

	@Test
	void optIndexPushdownTogglesAutoPushdownButPreservesExplicitIndexScan(@TempDir Path tempDir) throws Exception {
		Path path = buildSnapshot(tempDir);
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(path, arena).graph();
			ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(snap);
			ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{6}, view);

			String autoQ = """
					(query
					  (let ([f (node-filter (domain-all "Node") "idx_a" >= 20)])
					    (collect :frontier-ids "ids" f)))
					""";
			CompileResult withoutPushdown = compile(autoQ, snap, OPT_DEFAULT & ~OPT_INDEX_PUSHDOWN);
			CompileResult withPushdown = compile(autoQ, snap, OPT_INDEX_PUSHDOWN);

			assertEquals(0, countOpcode(withoutPushdown.codeWords(), OP_INDEX_SCAN));
			assertEquals(1, countOpcode(withoutPushdown.codeWords(), OP_NODE_FILTER));
			assertEquals(1, countOpcode(withPushdown.codeWords(), OP_INDEX_SCAN));
			assertEquals(0, countOpcode(withPushdown.codeWords(), OP_NODE_FILTER));

			long[] expected = {2L, 3L, 4L, 5L};
			for (CompileResult cr : new CompileResult[]{withoutPushdown, withPushdown}) {
				ImpulseWorkspace ws = execute(cr, bind);
				long[] ids = Arrays.copyOf(ws.outputs.get(0).i64Data, ws.outputs.get(0).length);
				Arrays.sort(ids);
				assertArrayEquals(expected, ids);
			}

			// Explicit (index-scan ...) ALWAYS emits OP_INDEX_SCAN even when OPT_NONE
			String explicitQ = """
					(query
					  (let ([f (index-scan "Node" "idx_a" >= 20)])
					    (collect :frontier-ids "ids" f)))
					""";
			CompileResult explicitNone = compile(explicitQ, snap, OPT_NONE);
			assertEquals(1, countOpcode(explicitNone.codeWords(), OP_INDEX_SCAN));
			ImpulseWorkspace ws = execute(explicitNone, bind);
			long[] ids = Arrays.copyOf(ws.outputs.get(0).i64Data, ws.outputs.get(0).length);
			Arrays.sort(ids);
			assertArrayEquals(expected, ids);
		}
	}

	@Test
	void optConjunctiveSplitAndIndexPushdownAreOrthogonal(@TempDir Path tempDir) throws Exception {
		Path path = buildSnapshot(tempDir);
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(path, arena).graph();
			ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(snap);
			ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{6}, view);

			String q = """
					(query
					  (let ([f (node-filter (domain-all "Node")
					             (lambda (u)
					               (and (>= (attr u "idx_a") 10)
					                    (= (attr u "unidx_c") 1))))])
					    (collect :frontier-ids "ids" f)))
					""";

			CompileResult neither = compile(q, snap, OPT_NONE);
			CompileResult splitOnly = compile(q, snap, OPT_CONJUNCTIVE_SPLIT);
			CompileResult idxOnly = compile(q, snap, OPT_INDEX_PUSHDOWN);
			CompileResult both = compile(q, snap, OPT_CONJUNCTIVE_SPLIT | OPT_INDEX_PUSHDOWN);

			// Neither: general vector path (OP_LOAD_COLUMN + OP_SET_CONVERT.b2f)
			assertEquals(0, countOpcode(neither.codeWords(), OP_INDEX_SCAN));
			assertEquals(0, countOpcode(neither.codeWords(), OP_NODE_FILTER));
			assertEquals(2, countOpcode(neither.codeWords(), OP_LOAD_COLUMN));

			// Split only: chained OP_NODE_FILTER (no OP_INDEX_SCAN, no OP_LOAD_COLUMN)
			assertEquals(0, countOpcode(splitOnly.codeWords(), OP_INDEX_SCAN));
			assertEquals(2, countOpcode(splitOnly.codeWords(), OP_NODE_FILTER));
			assertEquals(0, countOpcode(splitOnly.codeWords(), OP_LOAD_COLUMN));

			// Index pushdown only (without conjunctive split): falls through to general
			// vector path
			assertEquals(0, countOpcode(idxOnly.codeWords(), OP_INDEX_SCAN));
			assertEquals(0, countOpcode(idxOnly.codeWords(), OP_NODE_FILTER));
			assertEquals(2, countOpcode(idxOnly.codeWords(), OP_LOAD_COLUMN));

			// Both: OP_INDEX_SCAN + OP_NODE_FILTER (no OP_LOAD_COLUMN)
			assertEquals(1, countOpcode(both.codeWords(), OP_INDEX_SCAN));
			assertEquals(1, countOpcode(both.codeWords(), OP_NODE_FILTER));
			assertEquals(0, countOpcode(both.codeWords(), OP_LOAD_COLUMN));

			long[] expected = {1L, 2L, 5L};
			for (CompileResult cr : new CompileResult[]{neither, splitOnly, idxOnly, both}) {
				ImpulseWorkspace ws = execute(cr, bind);
				long[] ids = Arrays.copyOf(ws.outputs.get(0).i64Data, ws.outputs.get(0).length);
				Arrays.sort(ids);
				assertArrayEquals(expected, ids);
			}
		}
	}

	@Test
	void optDceTogglesDeadMorselAndDeadConstRemoval(@TempDir Path tempDir) throws Exception {
		Path path = buildSnapshot(tempDir);
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(path, arena).graph();
			ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(snap);
			ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{6}, view);

			String q = """
					(query
					  (let ([dead_const (+ 100 200)]
					        [outF (empty-frontier "Node")]
					        [src (domain-all "Node")]
					        [dead_morsel (edge-stream :fwd "LINK" src
					                       (lambda (u v e) (yield-frontier outF v)))]
					        [live (node-filter src "idx_a" >= 20)])
					    (collect :frontier-ids "ids" live)))
					""";

			CompileResult noDce = compile(q, snap, OPT_NONE);
			CompileResult noDceWithOthers = compile(q, snap, OPT_DEFAULT & ~OPT_DCE);
			CompileResult dceOnly = compile(q, snap, OPT_DCE);
			CompileResult fullOpt = compile(q, snap, OPT_DEFAULT);

			assertTrue(countOpcode(noDce.codeWords(), OP_WALK_MORSEL) >= 1);
			assertTrue(countOpcode(noDceWithOthers.codeWords(), OP_WALK_MORSEL) >= 1);
			assertEquals(0, countOpcode(dceOnly.codeWords(), OP_WALK_MORSEL));
			assertEquals(0, countOpcode(fullOpt.codeWords(), OP_WALK_MORSEL));
			assertTrue(dceOnly.codeWords().length < noDce.codeWords().length);

			long[] expected = {2L, 3L, 4L, 5L};
			for (CompileResult cr : new CompileResult[]{noDce, noDceWithOthers, dceOnly, fullOpt}) {
				ImpulseWorkspace ws = execute(cr, bind);
				long[] ids = Arrays.copyOf(ws.outputs.get(0).i64Data, ws.outputs.get(0).length);
				Arrays.sort(ids);
				assertArrayEquals(expected, ids);
			}
		}
	}
}
