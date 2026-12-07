package org.impulsegraph.compiler.e2e;

import org.impulsegraph.api.ArgType;
import org.impulsegraph.api.ImpulseGraphQuery;
import org.impulsegraph.api.ReturnType;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ImpulseQueryBuilderTest {

	@Test
	@DisplayName("Build fluent ImpScheme query for user to group to role traversal")
	void testBuildUserToRoleQuery() {
		ImpulseGraphQuery<Object> query = ImpulseGraphQuery.builder().input("USER", ArgType.ROARING_BITSET)
				.walkEdge("userToGroup").walkEdge("groupToRole").collect(ReturnType.ROARING_BITSET);

		assertNotNull(query);
		assertTrue(query.getOperationName().contains("USER"));
		assertTrue(query.toImpScheme().contains("userToGroup"));
		assertTrue(query.toImpScheme().contains("groupToRole"));
		assertEquals(3, query.getSteps().size());
	}

	@Test
	@DisplayName("Build repeatUntilStable transitive closure query")
	void testBuildTransitiveClosureQuery() {
		ImpulseGraphQuery<Object> query = ImpulseGraphQuery.builder().input("ORG", ArgType.SINGLE_NODE)
				.repeatUntilStable(step -> step.walkEdge("orgToParentOrg")).collect(ReturnType.ROARING_BITSET);

		assertNotNull(query);
		assertTrue(query.getOperationName().contains("ORG"));
		assertTrue(query.toImpScheme().contains("repeat-until-stable"));
	}

	@Test
	@DisplayName("Build baseball batting average query using outWithState and projectState")
	void testBuildBattingAverageQuery() {
		ImpulseGraphQuery<Object> query = ImpulseGraphQuery.builder().input("Player", ArgType.SINGLE_NODE)
				.walkEdgeWithState("PLAYED_IN",
						"state.total_hits:SUM = edge.hits, state.total_at_bats:SUM = edge.at_bats")
				.projectState("state.batting_avg = state.total_hits / math.max(1.0, state.total_at_bats)")
				.collect(ReturnType.NODE_ARRAY);

		assertNotNull(query);
		assertTrue(query.getOperationName().contains("Player"));
		assertTrue(query.toImpScheme().contains("PLAYED_IN"));
	}
}
