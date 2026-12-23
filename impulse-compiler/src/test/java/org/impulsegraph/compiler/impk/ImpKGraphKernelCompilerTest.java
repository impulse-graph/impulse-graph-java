package org.impulsegraph.compiler.impk;

import org.impulsegraph.api.context.GraphContext;
import org.impulsegraph.api.context.GraphSession;
import org.impulsegraph.api.memory.OffHeapArena;
import org.impulsegraph.api.memory.OffHeapSlice;
import org.impulsegraph.compiler.impscm.ImpScmCompiler;
import org.impulsegraph.storage.csr.BinarySnapshotLoader;
import org.impulsegraph.storage.csr.GraphSnapshot;
import org.impulsegraph.storage.csr.RelationSnapshot;
import org.impulsegraph.vm.ImpulseInterpreter;
import org.impulsegraph.vm.ImpulseIsaTables;
import org.impulsegraph.vm.ImpulseSnapshotAdapter;
import org.impulsegraph.vm.ImpulseSnapshotView;
import org.impulsegraph.vm.ImpulseWorkspace;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

@DisplayName("ImpK Graph Kernel (OP_GRAPH_KERNEL 0..15) Lowering & Execution Tests")
public class ImpKGraphKernelCompilerTest {

	private static OffHeapSlice allocInts(OffHeapArena arena, int... vals) {
		OffHeapSlice s = arena.allocate((long) vals.length * Integer.BYTES, Integer.BYTES);
		for (int i = 0; i < vals.length; i++) {
			s.setIntAtIndexLE(i, vals[i]);
		}
		return s;
	}

	/**
	 * Undirected 4-node graph: triangle {0, 1, 2} + tail edge 2-3 (symmetric CSR &
	 * CSC).
	 */
	private static GraphSnapshot buildUndirectedTriangleTail(OffHeapArena arena) {
		OffHeapSlice csrOff = allocInts(arena, 0, 2, 4, 7, 8);
		OffHeapSlice csrTgt = allocInts(arena, 1, 2, 0, 2, 0, 1, 3, 2);
		RelationSnapshot rel = new RelationSnapshot(arena, 4, 8, csrOff, csrTgt, csrOff, csrTgt, List.of(), List.of(),
				(byte) 4, (byte) 4);
		rel.setCatalogMetadata(0, 0, 0, (byte) 3, 0L, null);
		BinarySnapshotLoader.LoadedDomain dom = new BinarySnapshotLoader.LoadedDomain(0, "Node", (byte) 0, (byte) 4, 4L,
				0xFFFF, List.of(), List.of(), List.of(), List.of());
		return new GraphSnapshot(arena, Map.of("EDGE", rel), Map.of(), Map.of(), Map.of("Node", dom));
	}

	/**
	 * Directed 4-node DAG: 0 -> 1 -> 2 -> 3 (with CSC for SCC & PageRank pull).
	 */
	private static GraphSnapshot buildDirectedChain(OffHeapArena arena) {
		OffHeapSlice csrOff = allocInts(arena, 0, 1, 2, 3, 3);
		OffHeapSlice csrTgt = allocInts(arena, 1, 2, 3);
		OffHeapSlice cscOff = allocInts(arena, 0, 0, 1, 2, 3);
		OffHeapSlice cscSrc = allocInts(arena, 0, 1, 2);
		RelationSnapshot rel = new RelationSnapshot(arena, 4, 3, csrOff, csrTgt, cscOff, cscSrc, List.of(), List.of(),
				(byte) 4, (byte) 4);
		rel.setCatalogMetadata(0, 0, 0, (byte) 3, 0L, null);
		BinarySnapshotLoader.LoadedDomain dom = new BinarySnapshotLoader.LoadedDomain(0, "Node", (byte) 0, (byte) 4, 4L,
				0xFFFF, List.of(), List.of(), List.of(), List.of());
		return new GraphSnapshot(arena, Map.of("NEXT", rel), Map.of(), Map.of(), Map.of("Node", dom));
	}

	private static ImpulseWorkspace runImpK(String script, GraphSnapshot snap) {
		ImpScmCompiler.CompileResult compiled = ImpKCompiler.compileToBytecode(script, snap);
		ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(snap);
		ImpulseInterpreter.SnapshotBinding binding = new ImpulseInterpreter.SnapshotBinding(
				new int[]{(int) snap.getDomain("Node").nodeCount()}, view);
		ImpulseWorkspace ws = new ImpulseWorkspace(16);
		ImpulseInterpreter.execute(compiled.codeWords(), binding, ws);
		assertThat(ws.status).isEqualTo(ImpulseIsaTables.IMPULSE_VM_OK);
		return ws;
	}

	@Test
	@DisplayName("All 16 OP_GRAPH_KERNEL subops lower and execute end-to-end from ImpK")
	void testAll16GraphKernelsEndToEnd() {
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot undir = buildUndirectedTriangleTail(arena);
			GraphSnapshot dag = buildDirectedChain(arena);

			// 0: cc / afforest / connected_components
			assertThat(ImpKCompiler.lowerToImpScheme("c = cc(EDGE)", undir)).contains("(graph-kernel :cc \"EDGE\")");
			ImpulseWorkspace wsCc = runImpK("c = cc(EDGE)", undir);
			assertThat(Arrays.copyOf(wsCc.outputs.get(0).i64Data, 4)).containsExactly(0L, 0L, 0L, 0L);

			// 1: kcore / k_core
			assertThat(ImpKCompiler.lowerToImpScheme("k = k_core(EDGE)", undir))
					.contains("(graph-kernel :kcore \"EDGE\")");
			ImpulseWorkspace wsKcore = runImpK("k = kcore(EDGE)", undir);
			assertThat(Arrays.copyOf(wsKcore.outputs.get(0).i64Data, 4)).containsExactly(2L, 2L, 2L, 1L);

			// 2: kcore_frontier / k_core_frontier
			assertThat(ImpKCompiler.lowerToImpScheme("f = kcore_frontier(EDGE, 2)", undir))
					.contains("(graph-kernel :kcore-frontier \"EDGE\" 2)");
			ImpulseWorkspace wsKf = runImpK("f = kcore_frontier(EDGE, 2)", undir);
			assertThat(wsKf.outputs.get(0).boolDataBits[0]).isEqualTo(0b0111L); // nodes 0, 1, 2

			// 3: triangles / triangle_count
			assertThat(ImpKCompiler.lowerToImpScheme("t = triangle_count(EDGE)", undir))
					.contains("(graph-kernel :triangles \"EDGE\")");
			ImpulseWorkspace wsTri = runImpK("t = triangles(EDGE)", undir);
			assertThat(wsTri.outputs.get(0).i64Data[0]).isEqualTo(1L);

			// 4: triangles_vec / triangle_count_vec
			assertThat(ImpKCompiler.lowerToImpScheme("tv = triangles_vec(EDGE)", undir))
					.contains("(graph-kernel :triangles-vec \"EDGE\")");
			ImpulseWorkspace wsTriVec = runImpK("tv = triangles_vec(EDGE)", undir);
			assertThat(Arrays.copyOf(wsTriVec.outputs.get(0).i64Data, 4)).containsExactly(1L, 1L, 1L, 0L);

			// 5: bfs_levels / bfs (single int seed, multi-seed bracket list, and frontier
			// var composition)
			assertThat(ImpKCompiler.lowerToImpScheme("d = bfs(NEXT, 0)", dag))
					.contains("(graph-kernel :bfs-levels \"NEXT\" (seed \"Node\" 0))");
			ImpulseWorkspace wsBfs = runImpK("d = bfs_levels(NEXT, 0)", dag);
			assertThat(Arrays.copyOf(wsBfs.outputs.get(0).i64Data, 4)).containsExactly(0L, 1L, 2L, 3L);

			ImpulseWorkspace wsBfsCap = runImpK("d = bfs_levels(NEXT, [0], 2)", dag);
			assertThat(Arrays.copyOf(wsBfsCap.outputs.get(0).i64Data, 4)).containsExactly(0L, 1L, 2L, -1L);

			// Composed frontier variable: kcore_frontier -> bfs_levels
			ImpulseWorkspace wsComp = runImpK("f = kcore_frontier(EDGE, 2)\nd = bfs_levels(EDGE, f)", undir);
			assertThat(Arrays.copyOf(wsComp.outputs.get(0).i64Data, 4)).containsExactly(0L, 0L, 0L, 1L);

			// 6: bfs_parent
			ImpulseWorkspace wsPar = runImpK("p = bfs_parent(NEXT, 0)", dag);
			assertThat(Arrays.copyOf(wsPar.outputs.get(0).i64Data, 4)).containsExactly(0L, 0L, 1L, 2L);

			// 7: sssp_delta / sssp (unweighted default = 1.0)
			ImpulseWorkspace wsSssp = runImpK("dist = sssp(NEXT, 0)", dag);
			assertThat(wsSssp.outputs.get(0).f64Data[3]).isCloseTo(3.0, within(1e-9));

			// 8: pagerank_pull
			ImpulseWorkspace wsPr = runImpK("pr = pagerank_pull(EDGE, 0.85, 10)", undir);
			double prSum = Arrays.stream(Arrays.copyOf(wsPr.outputs.get(0).f64Data, 4)).sum();
			assertThat(prSum).isCloseTo(1.0, within(1e-6));

			// 9: scc / scc_fb_color
			ImpulseWorkspace wsScc = runImpK("s = scc(EDGE)", undir);
			assertThat(Arrays.copyOf(wsScc.outputs.get(0).i64Data, 4)).containsExactly(0L, 0L, 0L, 0L);

			// 10: topo_sort / topological_sort
			ImpulseWorkspace wsTopo = runImpK("o = topological_sort(NEXT)", dag);
			assertThat(Arrays.copyOf(wsTopo.outputs.get(0).i64Data, 4)).containsExactly(0L, 1L, 2L, 3L);

			// 11: lpa / label_propagation
			ImpulseWorkspace wsLpa = runImpK("c = lpa(EDGE, 5)", undir);
			assertThat(wsLpa.outputs.get(0).length).isEqualTo(4);

			// 12: msf_boruvka / msf / mst
			ImpulseWorkspace wsMsf = runImpK("w = mst(EDGE)", undir);
			assertThat(wsMsf.outputs.get(0).f64Data[0]).isCloseTo(3.0, within(1e-9));

			// 13: ppr_acl / ppr
			ImpulseWorkspace wsPpr = runImpK("p = ppr(EDGE, 0, 0.5, 2)", undir);
			assertThat(wsPpr.outputs.get(0).f64Data[0]).isGreaterThanOrEqualTo(0.5);

			// 14: link_pred_cn / common_neighbors
			ImpulseWorkspace wsCn = runImpK("cn = common_neighbors(EDGE, 0)", undir);
			assertThat(wsCn.outputs.get(0).i64Data[0]).isEqualTo(2L); // deg(0) = 2
			assertThat(wsCn.outputs.get(0).i64Data[3]).isEqualTo(1L); // shares neighbor 2 with node 0

			// 15: link_pred_jaccard / jaccard
			ImpulseWorkspace wsJac = runImpK("j = jaccard(EDGE, 0)", undir);
			assertThat(wsJac.outputs.get(0).f64Data[0]).isCloseTo(1.0, within(1e-9));
			assertThat(wsJac.outputs.get(0).f64Data[3]).isCloseTo(0.5, within(1e-9)); // 1 / (2 + 1 - 1)
		}
	}

	@Test
	@DisplayName("ImpK graph kernels auto-declare $params and reject invalid arguments")
	void testGraphKernelParamsAndValidation() {
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot undir = buildUndirectedTriangleTail(arena);

			String scmSeedParam = ImpKCompiler.lowerToImpScheme("d = bfs_levels(EDGE, $seed, 4)", undir);
			assertThat(scmSeedParam).contains("(param $seed (frontier \"Node\"))");
			assertThat(scmSeedParam).contains("(graph-kernel :bfs-levels \"EDGE\" $seed 4)");

			String scmPprParams = ImpKCompiler.lowerToImpScheme("p = ppr_acl(EDGE, $seed, $alpha, 5)", undir);
			assertThat(scmPprParams).contains("(param $seed (frontier \"Node\"))");
			assertThat(scmPprParams).contains("(param $alpha f64)");
			assertThat(scmPprParams).contains("(graph-kernel :ppr-acl \"EDGE\" $seed $alpha 5)");

			String scmCnParam = ImpKCompiler.lowerToImpScheme("cn = link_pred_cn(EDGE, $src)", undir);
			assertThat(scmCnParam).contains("(param $src u64)");
			assertThat(scmCnParam).contains("(graph-kernel :link-pred-cn \"EDGE\" $src)");

			// Negative: passing a VEC variable as BFS seed frontier -> TYPE_MISMATCH
			assertThatThrownBy(() -> ImpKCompiler.lowerToImpScheme("k = kcore(EDGE)\nd = bfs_levels(EDGE, k)", undir))
					.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("TYPE_MISMATCH");

			// Negative: ppr_acl eps_exp > 12
			assertThatThrownBy(() -> ImpKCompiler.lowerToImpScheme("p = ppr_acl(EDGE, 0, 0.15, 13)", undir))
					.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("eps_exp");
		}
	}

	@Test
	@DisplayName("GraphContext.kernels() and GraphSession.kernels() execute all 16 graph kernels")
	void testFluentGraphKernelsApi() {
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot undir = buildUndirectedTriangleTail(arena);
			GraphSnapshot dag = buildDirectedChain(arena);

			try (GraphContext ctx = GraphContext.of(undir); GraphSession session = ctx.openSession()) {
				var k = session.kernels();
				assertThat(k.cc("EDGE").toLongArray()).containsExactly(0L, 0L, 0L, 0L);
				assertThat(k.kcore("EDGE").toLongArray()).containsExactly(2L, 2L, 2L, 1L);
				assertThat(k.kcoreFrontier("EDGE", 2).toBitSet().cardinality()).isEqualTo(3L);
				assertThat(k.triangles("EDGE").count()).isEqualTo(1L);
				assertThat(k.trianglesVec("EDGE").toLongArray()).containsExactly(1L, 1L, 1L, 0L);
				assertThat(Arrays.stream(k.pagerankPull("EDGE", 0.85, 10).toDoubleArray()).sum()).isCloseTo(1.0,
						within(1e-6));
				assertThat(k.scc("EDGE").toLongArray()).containsExactly(0L, 0L, 0L, 0L);
				assertThat(k.lpa("EDGE", 5).toLongArray()).hasSize(4);
				assertThat(k.msfBoruvka("EDGE").toScalar()).isCloseTo(3.0, within(1e-9));
				assertThat(k.pprAcl("EDGE", 0L, 0.5, 2).toDoubleArray()[0]).isGreaterThanOrEqualTo(0.5);
				assertThat(k.linkPredCn("EDGE", 0L).toLongArray()[3]).isEqualTo(1L);
				assertThat(k.linkPredJaccard("EDGE", 0L).toDoubleArray()[3]).isCloseTo(0.5, within(1e-9));
			}

			try (GraphContext ctx = GraphContext.of(dag)) {
				var k = ctx.kernels();
				assertThat(k.bfsLevels("NEXT", 0L).toLongArray()).containsExactly(0L, 1L, 2L, 3L);
				assertThat(k.bfsLevels("NEXT", new long[]{0L}, 2).toLongArray()).containsExactly(0L, 1L, 2L, -1L);
				assertThat(k.bfsParent("NEXT", 0L).toLongArray()).containsExactly(0L, 0L, 1L, 2L);
				assertThat(k.ssspDelta("NEXT", 0L).toDoubleArray()[3]).isCloseTo(3.0, within(1e-9));
				assertThat(k.topoSort("NEXT").toLongArray()).containsExactly(0L, 1L, 2L, 3L);
			}
		}
	}

	@Test
	@DisplayName("ImpK v1 structured loops (repeat + fixpoint), ImpLog v1 mutual recursion, and cross-DSL composition")
	void testImpKAndImpLogV1AndCrossDsl() {
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot dag = buildDirectedChain(arena);
			GraphSnapshot undir = buildUndirectedTriangleTail(arena);

			// 1. ImpK v1 repeat + fixpoint + vec_fill + spmv + collect
			String repeatSrc = """
					r0 = vec_fill("Node", f64, 1.0)
					r = repeat(3, v, r0, spmv(NEXT, v, dir=fwd, semiring=plus_times))
					collect r :vec
					""";
			ImpulseWorkspace wsRep = runImpK(repeatSrc, dag);
			assertThat(Arrays.copyOf(wsRep.outputs.get(0).f64Data, 4)).containsExactly(0.0, 0.0, 0.0, 1.0);

			String fixSrc = """
					r0 = vec_fill("Node", f64, 1.0)
					r = fixpoint(v, r0, spmv(NEXT, v, dir=fwd, semiring=plus_times), max_iters=10, eps=1e-9)
					collect r :vec
					""";
			ImpulseWorkspace wsFix = runImpK(fixSrc, dag);
			assertThat(Arrays.copyOf(wsFix.outputs.get(0).f64Data, 4)).containsExactly(0.0, 0.0, 0.0, 0.0);

			// 2. ImpLog v1 mutual recursion (Tarjan SCC -> fixpoint-multi) + multi-line +
			// .decl + ?-
			String mutualSrc = """
					.decl NEXT(X: Node, Y: Node)
					.seed(0)
					odd(X, Y) :-
					  NEXT(X, Y).
					odd(X, Z) :- even(X, Y), NEXT(Y, Z).
					even(X, Z) :- odd(X, Y), NEXT(Y, Z).
					?- even(0, Y).
					""";
			String logScm = org.impulsegraph.compiler.datalog.ImpLogCompiler.lowerToImpScheme(mutualSrc, dag);
			ImpScmCompiler.CompileResult logProg = ImpScmCompiler.compile(logScm, dag);
			ImpulseSnapshotView dagView = ImpulseSnapshotAdapter.from(dag);
			ImpulseInterpreter.SnapshotBinding dagBinding = new ImpulseInterpreter.SnapshotBinding(
					new int[]{(int) dag.getDomain("Node").nodeCount()}, dagView);
			ImpulseWorkspace wsLog = new ImpulseWorkspace(16);
			ImpulseInterpreter.execute(logProg.codeWords(), dagBinding, wsLog);
			assertThat(wsLog.status).isEqualTo(ImpulseIsaTables.IMPULSE_VM_OK);
			assertThat(wsLog.outputs.get(0).length).isEqualTo(1);
			assertThat(wsLog.outputs.get(0).i64Data[0]).isEqualTo(2L);

			// Negative: 3-ary head -> UNSUPPORTED_DATALOG_FRAGMENT
			assertThatThrownBy(() -> org.impulsegraph.compiler.datalog.ImpLogCompiler
					.lowerToImpScheme(".seed(0)\ntri(X, Y, Z) :- NEXT(X, Y), NEXT(Y, Z).", dag))
					.isInstanceOf(UnsupportedOperationException.class)
					.hasMessageContaining("UNSUPPORTED_DATALOG_FRAGMENT");

			// 3. Cross-DSL: ImpK embedding ImpLog -> bfs_levels
			String crossImpK = """
					s = implog(".seed(0)\\nstart(X, Y) :- NEXT(X, Y).")
					d = bfs_levels(NEXT, s)
					collect d :vec
					""";
			ImpulseWorkspace wsCross = runImpK(crossImpK, dag);
			assertThat(Arrays.copyOf(wsCross.outputs.get(0).i64Data, 4)).containsExactly(-1L, 0L, 1L, 2L);

			// 4. Cross-DSL: ImpScheme embedding ImpLog + ImpK
			String crossScm = """
					(query
					  (let ([f (implog ".seed(0)\\nstart(X, Y) :- EDGE(X, Y).")]
					        [t (impk "t = triangles(EDGE)")])
					    (collect :scalar "t" t)))
					""";
			ImpScmCompiler.CompileResult scmProg = ImpScmCompiler.compile(crossScm, undir);
			ImpulseSnapshotView undirView = ImpulseSnapshotAdapter.from(undir);
			ImpulseInterpreter.SnapshotBinding undirBinding = new ImpulseInterpreter.SnapshotBinding(
					new int[]{(int) undir.getDomain("Node").nodeCount()}, undirView);
			ImpulseWorkspace wsScm = new ImpulseWorkspace(16);
			ImpulseInterpreter.execute(scmProg.codeWords(), undirBinding, wsScm);
			assertThat(wsScm.status).isEqualTo(ImpulseIsaTables.IMPULSE_VM_OK);
			assertThat(wsScm.outputs.get(0).i64Data[0]).isEqualTo(1L);
		}
	}
}
