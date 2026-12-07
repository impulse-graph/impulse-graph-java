package org.impulsegraph.compiler.cypher;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class CypherCompilerAndParserMcdcTest {

	@Test
	void testSingleLanePathsPredicatesUnboundedAndCount() {
		// Unbounded forward -> :transitive+ + collect :frontier-bitset
		String scmUnbounded = CypherCompiler
				.lowerToImpScheme("MATCH (a:User)-[:KNOWS*]->(b:User) WHERE a.id = 1 RETURN b", null);
		assertTrue(scmUnbounded.contains("(seed \"User\" 1)"));
		assertTrue(scmUnbounded.contains("(walk :fwd \"KNOWS\" f0 :transitive+)"));
		assertTrue(scmUnbounded.contains("(collect :frontier-ids"));

		// Single-hop forward with edge predicate -> edge-stream with where +
		// yield-frontier (scalar constant 0.5 hoisted to __ek1 outside morsel)
		String scmEdgePred = CypherCompiler.lowerToImpScheme(
				"MATCH (a:User)-[e:KNOWS]->(b:User) WHERE a.id = 1 AND e.weight > 0.5 RETURN b", null);
		assertTrue(scmEdgePred.contains("[__ek1 0.5]"));
		assertTrue(scmEdgePred.contains("(edge-stream :fwd \"KNOWS\""));
		assertTrue(scmEdgePred.contains("(> (edge-attr e \"weight\") __ek1)"));
		assertTrue(scmEdgePred.contains("(yield-frontier"));

		// Edge predicate on unbounded hop fails fast
		assertThrows(UnsupportedOperationException.class, () -> CypherCompiler.lowerToImpScheme(
				"MATCH (a:User)-[e:KNOWS*]->(b:User) WHERE a.id = 1 AND e.weight > 0.5 RETURN b", null));

		// Unbounded reverse
		String scmUnboundedRev = CypherCompiler.lowerToImpScheme("MATCH (a:User)<-[:FOLLOWS*]-(b:User) RETURN b", null);
		assertTrue(scmUnboundedRev.contains("(walk :rev \"FOLLOWS\" f0 :transitive+)"));

		// Bounded 3-hop + count(b) -> walk-bounded + cardinality + collect :scalar
		String scmBounded = CypherCompiler.lowerToImpScheme("MATCH (a:User)-[:KNOWS*1..3]->(b:User) RETURN count(b)",
				null);
		assertTrue(scmBounded.contains("(walk-bounded :fwd \"KNOWS\" f0 1 3)"));
		assertTrue(scmBounded.contains("(cardinality "));
		assertTrue(scmBounded.contains("(collect :scalar"));

		// Undirected union + count(b) -> walk :both + set-union + cardinality
		String scmUnion = CypherCompiler.lowerToImpScheme("MATCH (a:User)-[:KNOWS|FOLLOWS]-(b:User) RETURN count(b)",
				null);
		assertTrue(scmUnion.contains("(walk :both \"KNOWS\""));
		assertTrue(scmUnion.contains("(walk :both \"FOLLOWS\""));
		assertTrue(scmUnion.contains("(set-union "));
		assertTrue(scmUnion.contains("(collect :scalar"));
	}

	@Test
	void testMultiLaneModesAndHopValidationErrors() {
		// Multi-lane unbounded single relation + quorum
		String scmMulti = CypherCompiler.lowerToImpScheme(
				"MATCH (a:User)-[:R1*]->(b:User) WHERE a.id IN [0, 1] AND quorum >= 2 RETURN b", null);
		assertTrue(scmMulti.contains("(lane-init-seeds \"User\" 0 1)"));
		assertTrue(scmMulti.contains("(lane-walk :fwd \"R1\" f0 :transitive+)"));
		assertTrue(scmMulti.contains("(lane-filter-quorum "));

		// Multi-lane unbounded union fails fast
		assertThrows(UnsupportedOperationException.class, () -> CypherCompiler.lowerToImpScheme(
				"MATCH (a:User)-[:R1|R2*]-(b:User) WHERE a.id IN [0, 1] AND quorum >= 2 RETURN b", null));

		// Multi-lane reverse bounded 2-hop
		String scmMultiRev = CypherCompiler
				.lowerToImpScheme("MATCH (a:User)<-[:FOLLOWS*1..2]-(b:User) WHERE a.id IN [3, 4] RETURN b", null);
		assertTrue(scmMultiRev.contains("(lane-init-seeds \"User\" 3 4)"));
		assertTrue(scmMultiRev.contains("(lane-walk :rev \"FOLLOWS\""));
		assertTrue(scmMultiRev.contains("(set-union "));

		// Vector ANN + single-lane (no quorum)
		String scmAnnSingle = CypherCompiler.lowerToImpScheme(
				"MATCH (a:User)-[:KNOWS]->(b:User) WHERE vector_ann(a.emb, [1.0, 0.0], 5) RETURN b", null);
		assertTrue(scmAnnSingle.contains("(vector-ann \"User\" \"emb\" __ann_q 5)"));
		assertTrue(scmAnnSingle.contains("(v2f-ids __ann_ids \"User\")"));

		// Invalid hop bounds
		CypherParser.NodePattern n = new CypherParser.NodePattern("a", "User");
		CypherParser.NodePattern m = new CypherParser.NodePattern("b", "User");
		CypherParser.ReturnProjection ret = new CypherParser.ReturnProjection("b", false);

		CypherParser.CypherQuery negMin = new CypherParser.CypherQuery(new CypherParser.PathPattern(n,
				List.of(new CypherParser.PathStep(
						new CypherParser.EdgePattern("e", "R", true, -1, 2, null, List.of("R"), false, false), m))),
				List.of(), ret, null);
		assertThrows(IllegalArgumentException.class, () -> CypherCompiler.lowerToImpScheme(negMin, null, Map.of()));

		CypherParser.CypherQuery maxLtMin = new CypherParser.CypherQuery(new CypherParser.PathPattern(n,
				List.of(new CypherParser.PathStep(
						new CypherParser.EdgePattern("e", "R", true, 3, 1, null, List.of("R"), false, false), m))),
				List.of(), ret, null);
		assertThrows(IllegalArgumentException.class, () -> CypherCompiler.lowerToImpScheme(maxLtMin, null, Map.of()));

		CypherParser.CypherQuery maxTooBig = new CypherParser.CypherQuery(new CypherParser.PathPattern(n,
				List.of(new CypherParser.PathStep(
						new CypherParser.EdgePattern("e", "R", true, 1, 65, null, List.of("R"), false, false), m))),
				List.of(), ret, null);
		assertThrows(IllegalArgumentException.class, () -> CypherCompiler.lowerToImpScheme(maxTooBig, null, Map.of()));
	}
}
