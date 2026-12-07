package org.impulsegraph.compiler.impk;

import org.impulsegraph.api.memory.OffHeapArena;
import org.impulsegraph.api.memory.OffHeapSlice;
import org.impulsegraph.storage.csr.BinarySnapshotLoader;
import org.impulsegraph.storage.csr.GraphSnapshot;
import org.impulsegraph.storage.csr.RelationSnapshot;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ImpKCompilerMcdcTest {

	@Test
	void testTokenizerCommentsOperatorsAndAssignments() {
		String script = """
				# hash comment
				// slash comment
				n = 42;
				y = A @ x;
				z : v + w;
				""";
		List<ImpKStatement> stmts = ImpKCompiler.parse(script);
		assertThrows(IllegalArgumentException.class, () -> ImpKCompiler.parse("u = unknown_fn(1, \"abc\", 'def');"));
		assertEquals(3, stmts.size());
		assertEquals(ImpKOpType.MATRIX_VECTOR_MUL, stmts.get(1).opType());
		assertEquals("A", stmts.get(1).matrixVar());
		assertEquals("x", stmts.get(1).vectorVar1());

		assertEquals(ImpKOpType.VECTOR_ADD, stmts.get(2).opType());
		assertEquals("v", stmts.get(2).vectorVar1());
		assertEquals("w", stmts.get(2).vectorVar2());
	}

	@Test
	void testCoreGraphBlasAndVectorCalls() {
		String script = """
				p = pagerank("knows", x0, 0.9);
				c = afforest(knows);
				d = degree(knows);
				t = topk(p, 5);
				a1 = ann_search([0.5, -1.25], 8, 2, true);
				a2 = vector_ann_search(qvec, 4);
				r1 = rerank(cands, [1.0, 2.0], "cosine");
				r2 = rerank_dot(cands, qvec, 3, "l2");
				r3 = vector_rerank_dot(cands, qvec, 1, 3);
				""";
		List<ImpKStatement> stmts = ImpKCompiler.parse(script);
		assertEquals(9, stmts.size());

		assertEquals(ImpKOpType.PAGERANK_STEP, stmts.get(0).opType());
		assertEquals(0.9, stmts.get(0).scalarParam(), 1e-9);
		assertEquals(ImpKOpType.CONNECTED_COMPONENTS, stmts.get(1).opType());
		assertEquals(ImpKOpType.DEGREE_NORM, stmts.get(2).opType());
		assertEquals(ImpKOpType.TOP_K, stmts.get(3).opType());
		assertEquals(5, stmts.get(3).topK());

		ImpKStatement a1 = stmts.get(4);
		assertEquals(ImpKOpType.VECTOR_ANN_SEARCH, a1.opType());
		assertEquals(List.of(0.5f, -1.25f), a1.floatList());
		assertEquals(8, a1.topK());
		assertEquals(2, a1.intParam1());
		assertTrue(a1.boolParam());

		ImpKStatement a2 = stmts.get(5);
		assertEquals("qvec", a2.vectorVar1());
		assertFalse(a2.boolParam());

		assertEquals(2, stmts.get(6).intParam2()); // cosine
		assertEquals(3, stmts.get(7).intParam1());
		assertEquals(1, stmts.get(7).intParam2()); // l2
		assertEquals(3, stmts.get(8).intParam2()); // numeric metric 3
	}

	@Test
	void testLane64FunctionsAndOverloads() {
		String script = """
				s1 = lane_seeds([10, 20, 30]);
				s2 = lane_init_seeds(1, 2, 3);
				s3 = lane_seeds();
				g = lane_groups([0, 1, 2, 3], 4);
				em = lane_edge_mask("follows", [1, 2]);
				w1 = lane_spmm("follows", s1, fixpoint);
				w2 = lane_walk_csr("follows", 1);
				w3 = lane_spmm_csc("follows", w1, true);
				w4 = lane_walk_csc("follows", 0);
				p1 = lane_prune(w1, 2, 5, 1);
				q1 = lane_quorum(p1, 3);
				ra = lane_reduce_and(q1);
				rt = lane_reduce_attr(ra, 7, 2);
				sc1 = lane_set_cover(ra, 5);
				sc2 = lane_set_cover(ra, 4, 15, 1);
				""";
		List<ImpKStatement> stmts = ImpKCompiler.parse(script);
		assertEquals(15, stmts.size());

		assertEquals(List.of(10L, 20L, 30L), stmts.get(0).intList());
		assertEquals(List.of(1L, 2L, 3L), stmts.get(1).intList());
		assertTrue(stmts.get(2).intList().isEmpty());
		assertEquals(4, stmts.get(3).intParam1());
		assertEquals(ImpKOpType.LANE_SET_EDGE_MASK, stmts.get(4).opType());
		assertTrue(stmts.get(5).boolParam());
		assertTrue(stmts.get(6).boolParam());
		assertTrue(stmts.get(7).boolParam());
		assertFalse(stmts.get(8).boolParam());
		assertEquals(1L, stmts.get(9).intList().get(0));
		assertEquals(3, stmts.get(10).topK());
		assertEquals(ImpKOpType.LANE_REDUCE_AND, stmts.get(11).opType());
		assertEquals(2, stmts.get(12).intParam2());
		assertEquals(5, stmts.get(13).intParam1());
		assertEquals(4, stmts.get(14).topK());
		assertEquals(15, stmts.get(14).intParam1());
		assertEquals(1, stmts.get(14).intParam2());
	}

	@Test
	void testLoweringBranchesAndErrors() {
		// Empty script fails fast (CRIT-29)
		assertThrows(IllegalArgumentException.class, () -> ImpKCompiler.lowerToImpScheme("", null));

		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			RelationSnapshot rel = new RelationSnapshot(arena, 3, 2, new int[]{0, 1, 2, 2}, new int[]{1, 2});
			OffHeapSlice embSeg = arena.allocate(6L * Float.BYTES, Float.BYTES);
			BinarySnapshotLoader.LoadedAttribute embAttr = new BinarySnapshotLoader.LoadedAttribute("emb", (byte) 12, 2,
					0L, 0L, 0L, 6L * Float.BYTES, 0L, 0L);
			BinarySnapshotLoader.LoadedDomain dom = new BinarySnapshotLoader.LoadedDomain(0, "Node", (byte) 0, (byte) 4,
					3L, 0xFFFF, List.of(embAttr), List.of(embSeg), List.of(OffHeapSlice.NULL),
					List.of(OffHeapSlice.NULL));
			GraphSnapshot snap = new GraphSnapshot(arena, Map.of("A", rel), Map.of(), Map.of(), Map.of("Node", dom));

			// Unfused ANN search lowers to collect :vec
			String annScm = ImpKCompiler.lowerToImpScheme("a = ann_search($q, 5);", snap);
			assertTrue(annScm.contains("(vector-ann \"Node\" \"emb\" $q 5)"));
			assertTrue(annScm.contains("(collect :vec \"a\" a)"));

			// TopK lowers to (top-k :desc 3 $v)
			String topkScm = ImpKCompiler.lowerToImpScheme("t = topk($v, 3);", snap, Map.of("v", "VEC<F64>"));
			assertTrue(topkScm.contains("(top-k :desc 3 $v)"));
			assertTrue(topkScm.contains("(collect :vec \"t\" t)"));

			// Lane reduce attr lowers to (lane-reduce-attr ...)
			String laneReduceScm = ImpKCompiler
					.lowerToImpScheme("s = lane_seeds([0, 1]); r = lane_reduce_attr(s, 0, 2);", snap);
			assertTrue(laneReduceScm.contains("(lane-reduce-attr s (load-node-attr \"Node\" \"emb\") :max)"));

			// Unsupported metric code in v0.11 rerank throws UnsupportedOperationException
			assertThrows(UnsupportedOperationException.class,
					() -> ImpKCompiler.lowerToImpScheme("r = rerank($c, [1.0], \"hamming\");", snap));

			// Unsupported v0.11 lane ops fail fast
			assertThrows(UnsupportedOperationException.class,
					() -> ImpKCompiler.lowerToImpScheme("g = lane_groups([0, 1], 2);", snap));
		}

		// Malformed syntax throws IllegalArgumentException
		assertThrows(IllegalArgumentException.class, () -> ImpKCompiler.parse("a = degree(edge"));
		assertThrows(IllegalArgumentException.class, () -> ImpKCompiler.parse("a = lane_seeds([1, 2"));
	}
}
