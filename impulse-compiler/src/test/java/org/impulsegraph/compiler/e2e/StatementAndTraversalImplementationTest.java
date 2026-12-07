package org.impulsegraph.compiler.e2e;

import org.impulsegraph.api.ArgType;
import org.impulsegraph.api.ImpulseGraphQuery;
import org.impulsegraph.api.ImpulseGraphSnapshot;
import org.impulsegraph.api.ReturnType;
import org.impulsegraph.api.bitset.ImpulseBitSet;
import org.impulsegraph.api.bitset.OffHeapBitSet;
import org.impulsegraph.api.context.GraphContext;
import org.impulsegraph.api.context.QueryParams;
import org.impulsegraph.api.memory.OffHeapArena;
import org.impulsegraph.api.memory.OffHeapSlice;
import org.impulsegraph.api.statement.ImpulseStatement;
import org.impulsegraph.api.statement.RowReader;
import org.impulsegraph.api.traversal.Reducer;
import org.impulsegraph.storage.csr.RelationSnapshot;
import org.impulsegraph.vm.statement.ImpulseStatementImpl;
import org.impulsegraph.vm.traversal.DefaultTraversal;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("Statement and Traversal E2E Implementation Tests")
public class StatementAndTraversalImplementationTest {

	private static ImpulseGraphSnapshot createMockGraph(OffHeapArena arena, Map<String, int[][]> edges,
			Map<String, String> metadata) {
		Map<String, RelationSnapshot> relMap = new HashMap<>();
		int maxNodes = 4;
		for (Map.Entry<String, int[][]> entry : edges.entrySet()) {
			int[][] edgeList = entry.getValue();
			int[] offsets = edgeList[0];
			int[] targets = edgeList[1];
			int nodeCount = offsets.length - 1;
			maxNodes = Math.max(maxNodes, nodeCount);
			int edgeCount = targets.length;
			int[] inDeg = new int[nodeCount];
			for (int t : targets) {
				if (t >= 0 && t < nodeCount) {
					inDeg[t]++;
				}
			}
			int[] cscOff = new int[nodeCount + 1];
			for (int i = 0; i < nodeCount; i++) {
				cscOff[i + 1] = cscOff[i] + inDeg[i];
			}
			int[] cscSrc = new int[edgeCount];
			int[] cur = cscOff.clone();
			for (int u = 0; u < nodeCount; u++) {
				for (int e = offsets[u]; e < offsets[u + 1]; e++) {
					int t = targets[e];
					if (t >= 0 && t < nodeCount) {
						cscSrc[cur[t]++] = u;
					}
				}
			}
			OffHeapSlice roSeg = E2eTestHelper.allocateInts(arena, offsets);
			OffHeapSlice ctSeg = E2eTestHelper.allocateInts(arena, targets);
			OffHeapSlice cscRoSeg = E2eTestHelper.allocateInts(arena, cscOff);
			OffHeapSlice cscCtSeg = E2eTestHelper.allocateInts(arena, cscSrc);
			RelationSnapshot rel = new RelationSnapshot(arena, nodeCount, edgeCount, roSeg, ctSeg, cscRoSeg, cscCtSeg);
			relMap.put(entry.getKey(), rel);
		}
		return E2eTestHelper.snapshotWithDomain(arena, "User", maxNodes, relMap, metadata);
	}

	@Test
	@DisplayName("ImpulseStatementImpl executes arrow pipelines and returns RowReader, BitSet, count, scalar")
	public void testStatementExecutionAndArrowParsing() {
		try (OffHeapArena arena = OffHeapArena.ofShared()) {
			Map<String, int[][]> edges = Map.of("knows", new int[][]{{0, 2, 2, 2, 2}, {1, 2}}, "likes",
					new int[][]{{0, 0, 1, 1, 1}, {3}});
			ImpulseGraphSnapshot snap = createMockGraph(arena, edges, Map.of());

			try (ImpulseStatement stmt = new ImpulseStatementImpl(snap, "FROM User WHERE id = $id -> out('knows')")) {
				stmt.bindNode("$id", 0L);

				assertThat(stmt.count()).isEqualTo(2L);
				assertThat(stmt.executeScalar()).isEqualTo(2.0);

				ImpulseBitSet bs = stmt.executeBitSet();
				assertThat(bs).isNotNull();
				assertThat(bs.get(1)).isTrue();
				assertThat(bs.get(2)).isTrue();

				try (RowReader rr = stmt.execute()) {
					assertThat(rr.next()).isTrue();
					assertThat(rr.getNodeId(0)).isEqualTo(1L);
					assertThat(rr.next()).isTrue();
					assertThat(rr.getNodeId(0)).isEqualTo(2L);
					assertThat(rr.next()).isFalse();
				}
			}

			try (ImpulseStatement stmt2 = new ImpulseStatementImpl(snap,
					"FROM User WHERE id = $id -> out(\"knows\") -> likes")) {
				stmt2.bindNode("$id", 0L);
				ImpulseBitSet bs2 = stmt2.executeBitSet();
				assertThat(bs2.get(3)).isTrue();
			}

			try (ImpulseStatement stmt3 = new ImpulseStatementImpl(snap, "FROM User WHERE id = $id -> in('likes')")) {
				stmt3.bindNode("$id", 1L);
				ImpulseBitSet bs3 = stmt3.executeBitSet();
				assertThat(bs3).isNotNull();
			}
		}
	}

	@Test
	@DisplayName("ImpulseStatementImpl primary input resolution covers arrays, bitsets, positional bindings, and defaults")
	public void testStatementPrimaryInputResolution() {
		try (OffHeapArena arena = OffHeapArena.ofShared()) {
			Map<String, int[][]> edges = Map.of("knows", new int[][]{{0, 1, 2, 2}, {1, 2}});
			ImpulseGraphSnapshot snap = createMockGraph(arena, edges, Map.of());

			try (ImpulseStatement stmt = new ImpulseStatementImpl(snap, "FROM User -> out('knows')")) {
				stmt.bindNode(1, 1L);
				assertThat(stmt.executeBitSet().get(2)).isTrue();
			}

			try (ImpulseStatement stmt = new ImpulseStatementImpl(snap, "FROM User -> out('knows')")) {
				stmt.bindNodes("ids", new long[]{0L});
				assertThat(stmt.executeBitSet().get(1)).isTrue();
			}

			try (ImpulseStatement stmt = new ImpulseStatementImpl(snap, "FROM User -> out('knows')")) {
				ImpulseBitSet seedBs = new OffHeapBitSet(arena, 4);
				seedBs.set(0);
				stmt.bindBitset("seed", seedBs);
				assertThat(stmt.executeBitSet().get(1)).isTrue();
			}

			try (ImpulseStatement stmt = new ImpulseStatementImpl(snap, "FROM User -> out('knows')")) {
				assertThat(stmt.executeBitSet().get(1)).isTrue();
			}
		}
	}

	@Test
	@DisplayName("DefaultTraversal pipeline methods, loops, and materializations")
	public void testDefaultTraversalPipeline() {
		try (OffHeapArena arena = OffHeapArena.ofShared()) {
			Map<String, int[][]> edges = Map.of("knows", new int[][]{{0, 1, 2, 2}, {1, 2}});
			ImpulseGraphSnapshot snap = createMockGraph(arena, edges, Map.of());

			DefaultTraversal<ImpulseBitSet> trav = new DefaultTraversal<>(snap, "User", 0L);
			assertThat(trav.filter("age > 18")).isSameAs(trav);
			assertThat(trav.project("state.x = 1.0")).isSameAs(trav);
			assertThat(trav.out("knows")).isSameAs(trav);
			assertThat(trav.out("knows", Reducer.OR)).isSameAs(trav);
			assertThat(trav.outWithState("knows", "state.w = 1.0")).isSameAs(trav);
			assertThat(trav.in("knows")).isSameAs(trav);
			assertThat(trav.in("knows", Reducer.OR)).isSameAs(trav);
			assertThat(trav.withParam("key", "val")).isSameAs(trav);
			assertThat(trav.repeatUntilStable(t -> t.out("knows"))).isSameAs(trav);
			assertThat(trav.repeat(2, t -> t.out("knows"))).isSameAs(trav);

			DefaultTraversal<ImpulseBitSet> cleanTrav = new DefaultTraversal<>(snap, "User", 0L);
			cleanTrav.out("knows");

			assertThat(cleanTrav.count()).isEqualTo(1L);
			assertThat(cleanTrav.toList()).containsExactly(1L);
			assertThat(cleanTrav.toSet()).containsExactly(1L);
			assertThat(cleanTrav.toKeyList()).containsExactly("User_1");
			assertThat(cleanTrav.toKeySet()).containsExactly("User_1");

			ImpulseBitSet bs = cleanTrav.toBitSet();
			assertThat(bs.get(1)).isTrue();

			String asm = cleanTrav.toImpAsm();
			assertThat(asm).isNotNull();
			assertThat(asm).contains("IMPULSE VM BYTECODE DISASSEMBLY");

			Object collected = cleanTrav.collect();
			assertThat(collected).isInstanceOf(ImpulseBitSet.class);

			// State projection fails honestly on execution per AGENTS.md §3.16
			DefaultTraversal<ImpulseBitSet> projTrav = new DefaultTraversal<>(snap, "User", 0L);
			projTrav.project("state.x = 1.0");
			assertThatThrownBy(projTrav::toBitSet).isInstanceOf(UnsupportedOperationException.class);
		}
	}

	@Test
	@DisplayName("DefaultTraversal handles empty seed on domain snapshot")
	public void testDefaultTraversalEmptySeed() {
		try (OffHeapArena arena = OffHeapArena.ofShared()) {
			ImpulseGraphSnapshot snap = E2eTestHelper.snapshotWithDomain(arena, "node", 4L, Map.of());
			DefaultTraversal<ImpulseBitSet> trav = new DefaultTraversal<>(snap, null, new long[0]);
			assertThat(trav.toList()).isEmpty();
			assertThat(trav.toSet()).isEmpty();
			assertThat(trav.toKeyList()).isEmpty();
			assertThat(trav.toKeySet()).isEmpty();
		}
	}

	@Test
	@DisplayName("GraphContext caches compiled plans and ImpulseGraphQuery disassembles via SPI")
	public void testGraphContextCachingAndQueryDisassembly() {
		try (OffHeapArena arena = OffHeapArena.ofShared()) {
			ImpulseGraphSnapshot snap = createMockGraph(arena, Map.of("rel", new int[][]{{0, 1, 1}, {1}}), Map.of());

			ImpulseGraphQuery<ImpulseBitSet> query = ImpulseGraphQuery.<ImpulseBitSet>builder()
					.input("User", ArgType.SINGLE_NODE).walkEdge("rel").collect(ReturnType.ROARING_BITSET);

			ImpulseBitSet res = query.execute(snap, 0);
			assertThat(res.get(1)).isTrue();

			String dis = query.disassemble(snap);
			assertThat(dis).contains("IMPULSE VM BYTECODE DISASSEMBLY");
			assertThat(dis).contains("OP_WALK");

			String scm = "(query (param $u (id \"User\")) "
					+ "(let ((f0 (seed \"User\" $u)) (f1 (walk :fwd \"rel\" f0))) "
					+ "(collect :frontier-bitset \"result\" f1)))";
			try (GraphContext ctx = GraphContext.of(snap)) {
				assertThat(ctx.cachedPlanCount()).isEqualTo(0);
				ImpulseBitSet r1 = ctx.impScheme(scm, QueryParams.builder().bindNode("u", 0L).build()).toBitSet();
				assertThat(r1.get(1)).isTrue();
				assertThat(ctx.cachedPlanCount()).isEqualTo(1);
				ImpulseBitSet r2 = ctx.impScheme(scm, QueryParams.builder().bindNode("u", 0L).build()).toBitSet();
				assertThat(r2.get(1)).isTrue();
				assertThat(ctx.cachedPlanCount()).isEqualTo(1);
			}
		}
	}
}
