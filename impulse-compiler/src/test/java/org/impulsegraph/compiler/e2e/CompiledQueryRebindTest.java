package org.impulsegraph.compiler.e2e;

import org.impulsegraph.api.ImpulseGraphSnapshot;
import org.impulsegraph.api.bitset.ImpulseBitSet;
import org.impulsegraph.api.context.GraphContext;
import org.impulsegraph.api.context.QueryLanguage;
import org.impulsegraph.api.context.QueryParams;
import org.impulsegraph.api.memory.OffHeapArena;
import org.impulsegraph.storage.csr.RelationSnapshot;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("GraphContext Blue/Green Rebinding Tests (v0.11)")
public class CompiledQueryRebindTest {

	private static final String QUERY_SCM = "(query (param $u (id \"USER\")) "
			+ "(let ((f0 (seed \"USER\" $u)) (f1 (walk :fwd \"knows\" f0))) "
			+ "(collect :frontier-bitset \"result\" f1)))";

	private static ImpulseGraphSnapshot createSnapshot(OffHeapArena arena, String relName, int srcNode, int tgtNode) {
		int maxNode = Math.max(srcNode, tgtNode) + 1;
		int[] offsets = new int[maxNode + 1];
		for (int i = srcNode + 1; i <= maxNode; i++) {
			offsets[i] = 1;
		}
		int[] targets = new int[]{tgtNode};
		RelationSnapshot rel = new RelationSnapshot(arena, maxNode, 1, offsets, targets);
		return E2eTestHelper.snapshotWithDomain(arena, "USER", maxNode, Map.of(relName, rel));
	}

	@Test
	@DisplayName("Swap to same snapshot keeps pinned plans serving cleanly")
	public void testSwapToSameSnapshotKeepsServing() throws Exception {
		try (OffHeapArena arena = OffHeapArena.ofShared()) {
			ImpulseGraphSnapshot snap = createSnapshot(arena, "knows", 0, 5);
			try (GraphContext ctx = GraphContext.of(snap)) {
				ctx.pin(QueryLanguage.IMPSCHEME, QUERY_SCM);
				long genBefore = ctx.generation();
				ctx.swap(snap, false);
				assertThat(ctx.generation()).isGreaterThan(genBefore);
				ImpulseBitSet res = ctx.impScheme(QUERY_SCM, QueryParams.builder().bindNode("u", 0L).build())
						.toBitSet();
				assertThat(res.get(5)).isTrue();
			}
		}
	}

	@Test
	@DisplayName("Swap to new snapshot routes query to new graph topology and permuted relation IDs")
	public void testSwapToNewSnapshotTopologyAndPermutedRelationIds() throws Exception {
		try (OffHeapArena arena = OffHeapArena.ofShared()) {
			ImpulseGraphSnapshot snapshotA = createSnapshot(arena, "knows", 0, 10);

			// Snapshot B puts "other" at relId 0 and "knows" at relId 1 (0 -> 20)
			int[] offOther = {0, 1, 1, 1, 1, 1};
			int[] tgtOther = {4};
			RelationSnapshot relOther = new RelationSnapshot(arena, 5, 1, offOther, tgtOther);
			int[] offKnows = new int[22];
			for (int i = 1; i <= 21; i++) {
				offKnows[i] = 1;
			}
			RelationSnapshot relKnows = new RelationSnapshot(arena, 21, 1, offKnows, new int[]{20});
			Map<String, RelationSnapshot> mapB = new LinkedHashMap<>();
			mapB.put("other", relOther);
			mapB.put("knows", relKnows);
			ImpulseGraphSnapshot snapshotB = E2eTestHelper.snapshotWithDomain(arena, "USER", 21L, mapB);

			try (GraphContext ctx = GraphContext.of(snapshotA)) {
				ctx.pin(QueryLanguage.IMPSCHEME, QUERY_SCM);
				QueryParams params = QueryParams.builder().bindNode("u", 0L).build();

				ImpulseBitSet resA = ctx.impScheme(QUERY_SCM, params).toBitSet();
				assertThat(resA.get(10)).isTrue();
				assertThat(resA.get(20)).isFalse();

				ctx.swap(snapshotB, false);

				ImpulseBitSet resB = ctx.impScheme(QUERY_SCM, params).toBitSet();
				assertThat(resB.get(20)).isTrue();
				assertThat(resB.get(10)).isFalse();
			}
		}
	}

	@Test
	@DisplayName("Swap rejects null snapshot")
	public void testSwapRejectsNull() {
		try (OffHeapArena arena = OffHeapArena.ofShared()) {
			ImpulseGraphSnapshot snap = createSnapshot(arena, "knows", 0, 5);
			try (GraphContext ctx = GraphContext.of(snap)) {
				assertThatThrownBy(() -> ctx.swap((ImpulseGraphSnapshot) null, false))
						.isInstanceOf(NullPointerException.class);
			}
		}
	}
}
