package org.impulsegraph.compiler.impk;

import org.impulsegraph.api.ImpulseGraphSnapshot;
import org.impulsegraph.api.bitset.ImpulseBitSet;
import org.impulsegraph.api.context.GraphContext;
import org.impulsegraph.api.context.QueryResult;
import org.impulsegraph.api.memory.OffHeapArena;
import org.impulsegraph.api.memory.OffHeapSlice;
import org.impulsegraph.storage.csr.BinarySnapshotLoader;
import org.impulsegraph.storage.csr.GraphSnapshot;
import org.impulsegraph.storage.csr.RelationSnapshot;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

@DisplayName("Issue #25 Item 3: ImpK Vector ANN/Rerank & 64-Lane SpMM Lowering Tests")
public class ImpKVectorAndMultiLaneCompilerTest {

	private static ImpulseGraphSnapshot createImpKSnapshot(OffHeapArena arena) {
		int[] offsets = {0, 2, 3, 3};
		int[] targets = {1, 2, 2};
		float[] embs = {1.0f, 0.0f, 0.8f, 0.6f, 0.0f, 1.0f};
		OffHeapSlice embSeg = arena.allocate((long) embs.length * Float.BYTES, Float.BYTES);
		for (int i = 0; i < embs.length; i++) {
			embSeg.setFloatAtIndexLE(i, embs[i]);
		}
		RelationSnapshot rel = new RelationSnapshot(arena, 3, 3, offsets, targets);
		BinarySnapshotLoader.LoadedAttribute embAttr = new BinarySnapshotLoader.LoadedAttribute("emb", (byte) 12, 2, 0L,
				0L, 0L, (long) embs.length * Float.BYTES, 0L, 0L);
		BinarySnapshotLoader.LoadedDomain dom = new BinarySnapshotLoader.LoadedDomain(0, "Node", (byte) 0, (byte) 4, 3L,
				0xFFFF, List.of(embAttr), List.of(embSeg), List.of(OffHeapSlice.NULL), List.of(OffHeapSlice.NULL));
		return new GraphSnapshot(arena, Map.of("A", rel), Map.of(), Map.of(), Map.of("Node", dom));
	}

	@Test
	@DisplayName("ImpKCompiler lowers ann_search, rerank_dot (dot, l2, cosine), and topk and executes on VM")
	public void testImpKVectorAnnAndRerankLowering() {
		String script = """
				cands = ann_search([1.0, 0.0], 2, 0, false)
				scores = rerank_dot(cands, [1.0, 0.0], 0, cosine)
				best = topk(scores, 1)
				""";
		List<ImpKStatement> stmts = ImpKCompiler.parse(script);
		assertThat(stmts).hasSize(3);
		assertThat(stmts.get(0).opType()).isEqualTo(ImpKOpType.VECTOR_ANN_SEARCH);
		assertThat(stmts.get(1).opType()).isEqualTo(ImpKOpType.VECTOR_RERANK_DOT);
		assertThat(stmts.get(1).intParam2()).isEqualTo(2); // cosine = 2
		assertThat(stmts.get(2).opType()).isEqualTo(ImpKOpType.TOP_K);

		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			ImpulseGraphSnapshot snap = createImpKSnapshot(arena);
			String scm = ImpKCompiler.lowerToImpScheme(script, snap);
			assertThat(scm).contains("(vector-ann \"Node\" \"emb\"");
			assertThat(scm).contains("(vector-rerank \"Node\" \"emb\" cands");
			assertThat(scm).contains(":metric :cosine");
			assertThat(scm).contains("(top-k :desc 1 scores)");

			try (GraphContext ctx = GraphContext.of(snap)) {
				QueryResult res = ctx.impK(
						"cands = ann_search([1.0, 0.0], 2, 0, false)\nscores = rerank_dot(cands, [1.0, 0.0], 0, dot)");
				double[] scores = res.toDoubleArray();
				assertThat(scores).hasSize(2);
				assertThat(scores[0]).isCloseTo(1.0, within(1e-5));
				assertThat(scores[1]).isCloseTo(0.8, within(1e-5));
			}
		}
	}

	@Test
	@DisplayName("ImpKCompiler lowers 64-lane boolean SpMM primitives and executes quorum on VM")
	public void testImpKMultiLaneSpMMLowering() {
		String script = """
				F0 = lane_seeds([0, 1])
				F1 = lane_spmm(A, F0, false)
				B = lane_quorum(F1, 2)
				""";
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			ImpulseGraphSnapshot snap = createImpKSnapshot(arena);
			String scm = ImpKCompiler.lowerToImpScheme(script, snap);
			assertThat(scm).contains("(lane-init-seeds \"Node\" 0 1)");
			assertThat(scm).contains("(lane-walk :fwd \"A\" F0)");
			assertThat(scm).contains("(lane-filter-quorum F1 2)");

			// Also verify lane_spmm fixpoint & lane_reduce_and lowering
			String fixScm = ImpKCompiler.lowerToImpScheme("""
					F0 = lane_seeds([0, 1])
					F1 = lane_spmm(A, F0, true)
					M = lane_reduce_and(F1)
					""", snap);
			assertThat(fixScm).contains("(lane-walk :fwd \"A\" F0 :transitive+)");
			assertThat(fixScm).contains("(lane-reduce-and F1)");

			try (GraphContext ctx = GraphContext.of(snap)) {
				ImpulseBitSet bs = ctx.impK(script).toBitSet();
				// Both 0 and 1 have an edge to node 2 -> node 2 has quorum 2
				assertThat(bs.get(2)).isTrue();
				assertThat(bs.get(1)).isFalse();
			}
		}
	}
}
