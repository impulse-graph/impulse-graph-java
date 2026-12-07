package org.impulsegraph.compiler.datalog;

import org.impulsegraph.api.memory.OffHeapArena;
import org.impulsegraph.api.memory.OffHeapSlice;
import org.impulsegraph.storage.csr.BinarySnapshotLoader;
import org.impulsegraph.storage.csr.GraphSnapshot;
import org.impulsegraph.storage.csr.RelationSnapshot;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ImpLogCompilerMcdcTest {

	private static OffHeapSlice allocInts(OffHeapArena arena, int... vals) {
		OffHeapSlice seg = arena.allocate((long) vals.length * Integer.BYTES, Integer.BYTES);
		for (int i = 0; i < vals.length; i++) {
			seg.setIntAtIndexLE(i, vals[i]);
		}
		return seg;
	}

	private static GraphSnapshot buildSnapshot(OffHeapArena arena) {
		int[] off = {0, 1, 2, 3, 3};
		int[] tgt = {1, 2, 3};
		int[] cscOff = {0, 0, 1, 2, 3};
		int[] cscTgt = {0, 1, 2};
		RelationSnapshot edge = new RelationSnapshot(arena, 4, 3, allocInts(arena, off), allocInts(arena, tgt),
				allocInts(arena, cscOff), allocInts(arena, cscTgt));
		RelationSnapshot knows = new RelationSnapshot(arena, 4, 3, allocInts(arena, off), allocInts(arena, tgt),
				allocInts(arena, cscOff), allocInts(arena, cscTgt));
		RelationSnapshot follows = new RelationSnapshot(arena, 4, 3, allocInts(arena, off), allocInts(arena, tgt),
				allocInts(arena, cscOff), allocInts(arena, cscTgt));
		RelationSnapshot blocked = new RelationSnapshot(arena, 4, 1, new int[]{0, 1, 1, 1, 1}, new int[]{2});
		BinarySnapshotLoader.LoadedDomain dom = new BinarySnapshotLoader.LoadedDomain(0, "Node", (byte) 0, 4L);
		return new GraphSnapshot(arena, Map.of("edge", edge, "knows", knows, "follows", follows, "blocked", blocked),
				Map.of(), Map.of(), Map.of("Node", dom));
	}

	@Test
	void testDirectivesCommentsReverseAndNegationSingleLane() {
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot snap = buildSnapshot(arena);

			String src = """
					% prolog comment
					// slash comment
					# hash comment
					.decl reach(x, y)
					?- reach(x, y).
					reach(x, y) :- edge(x, y) // inline comment
					reach(x, y) :- reach(x, z), edge(z, y). % inline pct
					""";
			String scm = ImpLogCompiler.lowerToImpScheme(src, snap);
			assertTrue(scm.contains("(walk :fwd \"edge\""));
			assertTrue(scm.contains(":transitive+"));
			assertTrue(scm.contains("(collect :frontier-ids \"reach\""));

			// Reverse ^T + negation with singleton seed
			String revNegSrc = """
					.seed(2).
					rev(x, y) :- knows^T(x, y), !blocked(x, y).
					""";
			String revNegScm = ImpLogCompiler.lowerToImpScheme(revNegSrc, snap);
			assertTrue(revNegScm.contains("(walk :rev \"knows\""));
			assertTrue(revNegScm.contains("(walk :fwd \"blocked\""));
			assertTrue(revNegScm.contains("(set-diff "));

			// _rev suffix lowers to :rev
			String rev2Scm = ImpLogCompiler.lowerToImpScheme("rev2(x, y) :- follows_rev(x, y).", snap);
			assertTrue(rev2Scm.contains("(walk :rev \"follows\""));

			// Empty source -> fail fast
			assertThrows(IllegalArgumentException.class,
					() -> ImpLogCompiler.lowerToImpScheme("   \n// only comment\n", snap));
		}
	}

	@Test
	void testSeedDeniedAndUnsupportedGroupDirectives() {
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot snap = buildSnapshot(arena);

			String src = """
					.seed(1, 2).
					seeds(3).
					.denied(0).
					reach(x, y) :- edge(x, y).
					""";
			String scm = ImpLogCompiler.lowerToImpScheme(src, snap);
			assertTrue(scm.contains("(seed \"Node\" 1 2 3)"));
			assertTrue(scm.contains("(seed \"Node\" 0)"));
			assertTrue(scm.contains("(set-diff "));

			// Non-integer seed fails fast
			assertThrows(IllegalArgumentException.class,
					() -> ImpLogCompiler.lowerToImpScheme(".seed(1, bad).\nreach(x, y) :- edge(x, y).", snap));

			// .group directive throws UnsupportedOperationException in v0.11
			String grpSrc = """
					.group(1, 0).
					reach(x, y) :- edge(x, y).
					""";
			assertThrows(UnsupportedOperationException.class, () -> ImpLogCompiler.lowerToImpScheme(grpSrc, snap));
		}
	}

	@Test
	void testParseRulesEdgeCasesAndNegatedHeadRejection() {
		List<ImpLogCompiler.ParsedRule> rules = ImpLogCompiler.parseRules("""
				% comment
				helper(x, y) :- edge(x, y).
				out(x, z) :- helper(x, y), !blocked(y, z), not knows(x, z).
				""");
		assertEquals(2, rules.size());
		assertEquals("helper", rules.get(0).headPredicate());
		assertEquals("out", rules.get(1).headPredicate());
		assertTrue(rules.get(1).body().get(1).negated());
		assertTrue(rules.get(1).body().get(2).negated());

		// Negated head is rejected
		assertThrows(IllegalArgumentException.class, () -> ImpLogCompiler.parseRules("!bad(x) :- edge(x, y)."));
	}
}
