package org.impulsegraph.compiler.cypher;

import org.impulsegraph.api.ImpulseGraphSnapshot;
import org.impulsegraph.api.bitset.ImpulseBitSet;
import org.impulsegraph.api.context.GraphContext;
import org.impulsegraph.api.context.QueryResult;
import org.impulsegraph.api.statement.RowReader;
import org.impulsegraph.api.memory.OffHeapArena;
import org.impulsegraph.api.memory.OffHeapSlice;
import org.impulsegraph.storage.csr.BinarySnapshotLoader;
import org.impulsegraph.storage.csr.GraphSnapshot;
import org.impulsegraph.storage.csr.RelationSnapshot;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

@DisplayName("Issue #25 Item 4: Cypher Multi-Seed IN, Unbounded *, Undirected/Union, Quorum & Vector Lowering Tests")
public class CypherMultiLaneAndVectorCompilerTest {

	private static OffHeapSlice allocInts(OffHeapArena arena, int... vals) {
		OffHeapSlice seg = arena.allocate((long) vals.length * Integer.BYTES, Integer.BYTES);
		for (int i = 0; i < vals.length; i++) {
			seg.setIntAtIndexLE(i, vals[i]);
		}
		return seg;
	}

	private static ImpulseGraphSnapshot createCypherSnapshot(OffHeapArena arena) {
		// 4 nodes:
		// KNOWS: 0 -> {2}, 1 -> {2, 3}, 2 -> {3}, 3 -> {}
		// LIKES: 0 -> {3}, 1 -> {}, 2 -> {}, 3 -> {}
		int[] kOff = {0, 1, 3, 4, 4};
		int[] kTgt = {2, 2, 3, 3};
		int[] lOff = {0, 1, 1, 1, 1};
		int[] lTgt = {3};
		float[] embs = {1.0f, 0.0f, 0.0f, 1.0f, 0.9f, 0.1f, 0.5f, 0.5f};
		OffHeapSlice embSeg = arena.allocate((long) embs.length * Float.BYTES, Float.BYTES);
		for (int i = 0; i < embs.length; i++) {
			embSeg.setFloatAtIndexLE(i, embs[i]);
		}
		// CSC for KNOWS: 0 <- {}, 1 <- {}, 2 <- {0, 1}, 3 <- {1, 2}
		int[] kCscOff = {0, 0, 0, 2, 4};
		int[] kCscTgt = {0, 1, 1, 2};
		RelationSnapshot kRel = new RelationSnapshot(arena, 4, 4, allocInts(arena, kOff), allocInts(arena, kTgt),
				allocInts(arena, kCscOff), allocInts(arena, kCscTgt));
		RelationSnapshot lRel = new RelationSnapshot(arena, 4, 1, lOff, lTgt);
		Map<String, RelationSnapshot> rels = new LinkedHashMap<>();
		rels.put("KNOWS", kRel);
		rels.put("LIKES", lRel);
		BinarySnapshotLoader.LoadedAttribute embAttr = new BinarySnapshotLoader.LoadedAttribute("emb", (byte) 12, 2, 0L,
				0L, 0L, (long) embs.length * Float.BYTES, 0L, 0L);
		BinarySnapshotLoader.LoadedDomain dom = new BinarySnapshotLoader.LoadedDomain(0, "User", (byte) 0, (byte) 4, 4L,
				0xFFFF, List.of(embAttr), List.of(embSeg), List.of(OffHeapSlice.NULL), List.of(OffHeapSlice.NULL));
		return new GraphSnapshot(arena, rels, Map.of(), Map.of(), Map.of("User", dom));
	}

	@Test
	@DisplayName("Cypher WHERE a.id IN [0, 1] AND quorum >= 2 lowers to lane-init-seeds + lane-walk + lane-filter-quorum and executes on VM")
	public void testCypherMultiSeedInAndQuorum() {
		String q = "MATCH (a:User)-[:KNOWS]->(b:User) WHERE a.id IN [0, 1] AND quorum >= 2 RETURN b";
		String scm = CypherCompiler.lowerToImpScheme(q, null);
		assertThat(scm).contains("(lane-init-seeds \"User\" 0 1)");
		assertThat(scm).contains("(lane-walk :fwd \"KNOWS\"");
		assertThat(scm).contains("(lane-filter-quorum ");

		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			ImpulseGraphSnapshot snap = createCypherSnapshot(arena);
			try (GraphContext ctx = GraphContext.of(snap)) {
				ImpulseBitSet bs = ctx.impCypher(q).toBitSet();
				// Both 0 and 1 reach node 2 -> quorum >= 2 selects only node 2
				assertThat(bs.get(2)).isTrue();
				assertThat(bs.get(3)).isFalse();
			}
		}
	}

	@Test
	@DisplayName("Cypher unbounded Kleene star [:KNOWS*], undirected -[:KNOWS]-, and union -[:KNOWS|LIKES]-> lower and execute")
	public void testCypherKleeneStarUndirectedAndUnion() {
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			ImpulseGraphSnapshot snap = createCypherSnapshot(arena);
			try (GraphContext ctx = GraphContext.of(snap)) {
				// 1. Unbounded Kleene star [:KNOWS*] from seed 0 -> reaches 2 and 3
				String qStar = "MATCH (a:User)-[:KNOWS*]->(b:User) WHERE a.id = 0 RETURN b";
				assertThat(CypherCompiler.lowerToImpScheme(qStar, snap)).contains(":transitive+");
				ImpulseBitSet bsStar = ctx.impCypher(qStar).toBitSet();
				assertThat(bsStar.get(2)).isTrue();
				assertThat(bsStar.get(3)).isTrue();

				// 2. Union relation -[:KNOWS|LIKES]-> from seed 0 -> reaches 2 (via KNOWS) and
				// 3 (via LIKES)
				String qUnion = "MATCH (a:User)-[:KNOWS|LIKES]->(b:User) WHERE a.id = 0 RETURN b";
				assertThat(CypherCompiler.lowerToImpScheme(qUnion, snap)).contains("(set-union ");
				ImpulseBitSet bsUnion = ctx.impCypher(qUnion).toBitSet();
				assertThat(bsUnion.get(2)).isTrue();
				assertThat(bsUnion.get(3)).isTrue();

				// 3. Undirected -[:KNOWS]- from seed 2 -> reaches 0, 1 (incoming) and 3
				// (outgoing)
				String qUndir = "MATCH (a:User)-[:KNOWS]-(b:User) WHERE a.id = 2 RETURN b";
				ImpulseBitSet bsUndir = ctx.impCypher(qUndir).toBitSet();
				assertThat(bsUndir.get(0)).isTrue();
				assertThat(bsUndir.get(1)).isTrue();
				assertThat(bsUndir.get(3)).isTrue();
			}
		}
	}

	@Test
	@DisplayName("Cypher WHERE vector_ann(...) and ORDER BY vector_dot(...) lower to vector-ann + vector-rerank and execute")
	public void testCypherVectorAnnAndOrderByVectorDot() {
		String q = "MATCH (a:User)-[:KNOWS]->(b:User) WHERE vector_ann(a.emb, [1.0, 0.0], 2) AND quorum >= 1 "
				+ "RETURN b, vector_dot(b.emb, [1.0, 0.0]) AS score ORDER BY vector_dot(b.emb, [1.0, 0.0]) DESC";
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			ImpulseGraphSnapshot snap = createCypherSnapshot(arena);
			String scm = CypherCompiler.lowerToImpScheme(q, snap);
			assertThat(scm).contains("(vector-ann \"User\" \"emb\"");
			assertThat(scm).contains("(lane-init-seeds \"User\" __ann_ids)");
			assertThat(scm).contains("(lane-walk :fwd \"KNOWS\"");
			assertThat(scm).contains("(lane-filter-quorum ");
			assertThat(scm).contains("(vector-rerank \"User\" \"emb\"");

			try (GraphContext ctx = GraphContext.of(snap)) {
				QueryResult res = ctx.impCypher(q);
				try (RowReader rr = res.rows()) {
					assertThat(rr.rowCount()).isGreaterThanOrEqualTo(1L);
					assertThat(rr.next()).isTrue();
					assertThat(rr.getNodeId(0)).isEqualTo(2L);
					assertThat(rr.getDouble(1)).isCloseTo(0.9, within(1e-5));
				}
			}
		}
	}
}
