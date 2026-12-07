package org.impulsegraph.compiler.datalog;

import org.impulsegraph.api.ImpulseGraphSnapshot;
import org.impulsegraph.api.bitset.ImpulseBitSet;
import org.impulsegraph.api.context.GraphContext;
import org.impulsegraph.api.context.QueryParams;
import org.impulsegraph.api.memory.OffHeapArena;
import org.impulsegraph.compiler.datalog.StratificationValidator.DependencyEdge;
import org.impulsegraph.storage.csr.BinarySnapshotLoader;
import org.impulsegraph.storage.csr.GraphSnapshot;
import org.impulsegraph.storage.csr.RelationSnapshot;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("Issue #25 Item 2: ImpLog Datalog, ReBAC & Stratification Tests")
public class ImpLogMultiLaneAndStratificationTest {

	private static ImpulseGraphSnapshot createDatalogSnapshot(OffHeapArena arena) {
		// 4 nodes: 0 -> {1}, 1 -> {2}, 2 -> {3}, 3 -> {}
		// blocked: 0 -> {2}
		int[] offsets = {0, 1, 2, 3, 3};
		int[] targets = {1, 2, 3};
		RelationSnapshot memberOf = new RelationSnapshot(arena, 4, 3, offsets, targets);
		RelationSnapshot blocked = new RelationSnapshot(arena, 4, 1, new int[]{0, 1, 1, 1, 1}, new int[]{2});
		BinarySnapshotLoader.LoadedDomain dom = new BinarySnapshotLoader.LoadedDomain(0, "Node", (byte) 0, 4L);
		return new GraphSnapshot(arena, Map.of("member_of", memberOf, "blocked", blocked), Map.of(), Map.of(),
				Map.of("Node", dom));
	}

	@Test
	@DisplayName("ImpLogCompiler lowers multi-seed recursive Datalog rules to :transitive+ and executes on VM")
	public void testMultiSeedRecursiveLoweringAndExecution() {
		String src = """
				.seed(0, 1).
				reach(X, Y) :- member_of(X, Y).
				reach(X, Z) :- reach(X, Y), member_of(Y, Z).
				""";

		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			ImpulseGraphSnapshot snap = createDatalogSnapshot(arena);
			String scm = ImpLogCompiler.lowerToImpScheme(src, snap);
			assertThat(scm).contains("(seed \"Node\" 0 1)");
			assertThat(scm).contains("(walk :fwd \"member_of\"");
			assertThat(scm).contains(":transitive+");

			try (GraphContext ctx = GraphContext.of(snap)) {
				ImpulseBitSet bs = ctx.impLog(src).toBitSet();
				assertThat(bs.get(1)).isTrue();
				assertThat(bs.get(2)).isTrue();
				assertThat(bs.get(3)).isTrue();
			}
		}
	}

	@Test
	@DisplayName("ImpLogCompiler lowers inline .seed and .denied facts and executes stratified negation")
	public void testInlineFactsDenyAndStratifiedNegation() {
		String srcWithDeny = """
				.seed(0, 1).
				.denied(2).
				allowed(X, Y) :- member_of(X, Y).
				""";
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			ImpulseGraphSnapshot snap = createDatalogSnapshot(arena);
			String scm = ImpLogCompiler.lowerToImpScheme(srcWithDeny, snap);
			assertThat(scm).contains("(seed \"Node\" 0 1)");
			assertThat(scm).contains("(seed \"Node\" 2)");
			assertThat(scm).contains("(set-diff ");

			try (GraphContext ctx = GraphContext.of(snap)) {
				ImpulseBitSet bs = ctx.impLog(srcWithDeny).toBitSet();
				assertThat(bs.get(1)).isTrue();
				assertThat(bs.get(2)).isFalse();
			}

			String negSrc = "allowed(X, Y) :- member_of(X, Y), not blocked(X, Y).";
			String negScm = ImpLogCompiler.lowerToImpScheme(negSrc, snap, Map.of("seed", "NODE"));
			assertThat(negScm).contains("(set-diff ");
			try (GraphContext ctx = GraphContext.of(snap)) {
				ImpulseBitSet bs = ctx.impLog(negSrc, QueryParams.builder().bindNode("seed", 0L).build()).toBitSet();
				assertThat(bs.get(1)).isTrue();
				assertThat(bs.get(2)).isFalse();
			}
		}
	}

	@Test
	@DisplayName("StratificationValidator rejects negative cycles (MC/DC) and MagicSetsTransformation prunes unreachable rules")
	public void testStratificationValidatorAndMagicSets() {
		// Positive cycle without negation is valid (recursive Datalog)
		StratificationValidator.validate(
				List.of(new DependencyEdge("reach", "edge", false), new DependencyEdge("reach", "reach", false)));
		assertThat(StratificationValidator.isRecursive("reach", List.of(new DependencyEdge("reach", "reach", false))))
				.isTrue();

		// Negative cycle p :- !q. q :- p. must throw IllegalArgumentException
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			ImpulseGraphSnapshot snap = createDatalogSnapshot(arena);
			assertThatThrownBy(() -> ImpLogCompiler.lowerToImpScheme("""
					p(X, Y) :- member_of(X, Y), !q(X, Y).
					q(X, Y) :- p(X, Y).
					""", snap)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Non-stratifiable");
		}

		// MagicSetsTransformation + DatalogParser.parseRules
		List<ImpLogCompiler.ParsedRule> rules = DatalogParser.parseRules("""
				reach(X, Y) :- member_of(X, Y).
				unused(X, Y) :- other_rel(X, Y).
				""");
		assertThat(rules).hasSize(2);
		Set<String> reachable = MagicSetsTransformation.computeReachablePredicates("reach", List
				.of(new DependencyEdge("reach", "member_of", false), new DependencyEdge("unused", "other_rel", false)));
		assertThat(reachable).containsExactlyInAnyOrder("reach", "member_of");
	}
}
