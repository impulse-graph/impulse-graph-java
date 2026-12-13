package org.impulsegraph.compiler.impscm;

import org.impulsegraph.api.memory.OffHeapArena;
import org.impulsegraph.api.memory.OffHeapSlice;
import org.impulsegraph.storage.csr.BinarySnapshotLoader;
import org.impulsegraph.storage.csr.GraphSnapshot;
import org.impulsegraph.storage.csr.RelationSnapshot;
import org.impulsegraph.vm.*;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for ImpScheme {@code (spmv ... :dag)} and {@code (spmv ... :fixpoint)}
 * lowering targeting {@code OP_SPMV} subops {@code 9..15} (spec#47).
 */
class ImpScmSpmvDagTest {

	private static final byte TYPE_FLOAT64 = 0x07;

	private static OffHeapSlice allocInts(OffHeapArena arena, int... vals) {
		OffHeapSlice seg = arena.allocate((long) vals.length * Integer.BYTES, Integer.BYTES);
		for (int i = 0; i < vals.length; i++) {
			seg.setIntAtIndexLE(i, vals[i]);
		}
		return seg;
	}

	private static OffHeapSlice allocDoubles(OffHeapArena arena, double... vals) {
		OffHeapSlice seg = arena.allocate((long) vals.length * Double.BYTES, Double.BYTES);
		for (int i = 0; i < vals.length; i++) {
			seg.setDoubleLE((long) i * Double.BYTES, vals[i]);
		}
		return seg;
	}

	/**
	 * Weighted 5-node DAG (CSR-only, zero CSC): 0->1 (2.0), 0->2 (10.0), 1->2
	 * (3.0), 2->3 (4.0), 1->4 (1.0), 3->4 (5.0). Shortest 0->4 = 3.0 (0->1->4);
	 * Longest 0->4 = 19.0 (0->2->3->4).
	 */
	private static GraphSnapshot buildWeightedDag(OffHeapArena arena) {
		// u=0: [1, 2], u=1: [2, 4], u=2: [3], u=3: [4], u=4: []
		OffHeapSlice rowSeg = allocInts(arena, 0, 2, 4, 5, 6, 6);
		OffHeapSlice colSeg = allocInts(arena, 1, 2, 2, 4, 3, 4);
		OffHeapSlice wSeg = allocDoubles(arena, 2.0, 10.0, 3.0, 1.0, 4.0, 5.0);
		RelationSnapshot rel = new RelationSnapshot(arena, 5, 6, rowSeg, colSeg, OffHeapSlice.NULL, OffHeapSlice.NULL,
				List.of(wSeg), List.of(OffHeapSlice.NULL), (byte) 4, (byte) 4, (byte) 4);
		rel.setCatalogMetadata(0, 0, 0, (byte) 1, 0L, null);
		rel.setAttributeNames(List.of("w"));
		rel.setAttributeTypeCodes(List.of(TYPE_FLOAT64));
		rel.setLoadedAttributes(
				List.of(new BinarySnapshotLoader.LoadedAttribute("w", TYPE_FLOAT64, 1, 0, 0, 0, 48L, 0, 0)),
				List.of(OffHeapSlice.NULL));
		Map<String, BinarySnapshotLoader.LoadedDomain> doms = Map.of("Node",
				new BinarySnapshotLoader.LoadedDomain(0, "Node", (byte) 0, 5L));
		return new GraphSnapshot(arena, Map.of("NEXT", rel), Map.of(), Map.of(), doms);
	}

	/** Non-DAG graph with back-edge 2 -> 1 (v <= u). */
	private static GraphSnapshot buildCyclicGraph(OffHeapArena arena) {
		RelationSnapshot rel = new RelationSnapshot(arena, 3, 3, allocInts(arena, 0, 1, 2, 3),
				allocInts(arena, 1, 2, 1));
		rel.setCatalogMetadata(0, 0, 0, (byte) 1, 0L, null);
		Map<String, BinarySnapshotLoader.LoadedDomain> doms = Map.of("Node",
				new BinarySnapshotLoader.LoadedDomain(0, "Node", (byte) 0, 3L));
		return new GraphSnapshot(arena, Map.of("NEXT", rel), Map.of(), Map.of(), doms);
	}

	/** Bipartite snapshot (User -> Group) for non-endo negative test. */
	private static GraphSnapshot buildBipartite(OffHeapArena arena) {
		RelationSnapshot rel = new RelationSnapshot(arena, 2, 1, allocInts(arena, 0, 1, 1), allocInts(arena, 0));
		rel.setCatalogMetadata(0, 0, 1, (byte) 1, 0L, null);
		Map<String, BinarySnapshotLoader.LoadedDomain> doms = Map.of("User",
				new BinarySnapshotLoader.LoadedDomain(0, "User", (byte) 0, 2L), "Group",
				new BinarySnapshotLoader.LoadedDomain(1, "Group", (byte) 0, 2L));
		return new GraphSnapshot(arena, Map.of("MEMBER_OF", rel), Map.of(), Map.of(), doms);
	}

	private static ImpulseWorkspace compileAndRun(GraphSnapshot snap, String src) {
		ImpScmCompiler.CompileResult cr = ImpScmCompiler.compile(src, snap, true);
		ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(snap);
		int[] domCards = new int[view.domainCards.length];
		for (int i = 0; i < domCards.length; i++) {
			domCards[i] = (int) view.domainCards[i];
		}
		ImpulseInterpreter.SnapshotBinding binding = new ImpulseInterpreter.SnapshotBinding(domCards, view);
		ImpulseWorkspace ws = new ImpulseWorkspace(16);
		ImpulseInterpreter.execute(cr.codeWords(), binding, ws);
		return ws;
	}

	@Test
	void fwdMinPlusDagWeightedComputesExactShortestPaths() {
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot snap = buildWeightedDag(arena);
			String src = """
					(query
					  (let ([init (spmv :fwd :min-plus "NEXT" (seed "Node" 0) 0.0 :edge-attr "w")]
					        [dist (spmv :fwd :min-plus "NEXT" (domain-all "Node") init :edge-attr "w" :dag)])
					    (collect :vec "dist" dist)))
					""";
			ImpulseWorkspace ws = compileAndRun(snap, src);
			assertEquals(ImpulseIsaTables.IMPULSE_VM_OK, ws.status);
			ImpulseVector out = ws.outputs.get(0);
			assertNotNull(out);
			assertEquals(5, out.length);
			assertFalse(out.isValidAt(0));
			assertEquals(2.0, out.f64Data[1], 1e-12);
			assertEquals(5.0, out.f64Data[2], 1e-12); // 0->1->2 = 2+3 < 10
			assertEquals(9.0, out.f64Data[3], 1e-12); // 0->1->2->3 = 9
			assertEquals(3.0, out.f64Data[4], 1e-12); // 0->1->4 = 2+1 = 3
		}
	}

	@Test
	void revMinPlusDagRunsOnCsrOnlySnapshot() {
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot snap = buildWeightedDag(arena); // hasCsc == false!
			String src = """
					(query
					  (let ([init (spmv :fwd :min-plus "NEXT" (seed "Node" 3) 0.0 :edge-attr "w")]
					        [dist (spmv :rev :min-plus "NEXT" (domain-all "Node") init :edge-attr "w" :dag)])
					    (collect :vec "dist" dist)))
					""";
			ImpulseWorkspace ws = compileAndRun(snap, src);
			assertEquals(ImpulseIsaTables.IMPULSE_VM_OK, ws.status);
			ImpulseVector out = ws.outputs.get(0);
			assertEquals(5, out.length);
			assertEquals(5.0, out.f64Data[4], 1e-12);
			assertEquals(10.0, out.f64Data[3], 1e-12); // 3->4: 5+5
			assertEquals(14.0, out.f64Data[2], 1e-12); // 2->3->4: 4+10
			assertEquals(6.0, out.f64Data[1], 1e-12); // min(1->4: 1+5=6, 1->2: 3+14=17)
			assertEquals(8.0, out.f64Data[0], 1e-12); // min(0->1: 2+6=8, 0->2: 10+14=24)
		}
	}

	@Test
	void fwdMaxPlusDagComputesCriticalPath() {
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot snap = buildWeightedDag(arena);
			String src = """
					(query
					  (let ([dist (spmv :fwd :max-plus "NEXT" (seed "Node" 0) 0.0 :edge-attr "w" :dag)])
					    (collect :vec "dist" dist)))
					""";
			ImpulseWorkspace ws = compileAndRun(snap, src);
			assertEquals(ImpulseIsaTables.IMPULSE_VM_OK, ws.status);
			ImpulseVector out = ws.outputs.get(0);
			assertEquals(5, out.length);
			assertEquals(0.0, out.f64Data[0], 1e-12);
			assertEquals(2.0, out.f64Data[1], 1e-12);
			assertEquals(10.0, out.f64Data[2], 1e-12); // max(10, 2+3)
			assertEquals(14.0, out.f64Data[3], 1e-12); // 10+4
			assertEquals(19.0, out.f64Data[4], 1e-12); // max(2+1, 14+5)
		}
	}

	@Test
	void fwdMaxPlusFixpointMatchesDagOnWeightedDag() {
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot snap = buildWeightedDag(arena);
			String src = """
					(query
					  (let ([dist (spmv :fwd :max-plus "NEXT" (seed "Node" 0) 0.0 :edge-attr "w" :fixpoint)])
					    (collect :vec "dist" dist)))
					""";
			ImpulseWorkspace ws = compileAndRun(snap, src);
			assertEquals(ImpulseIsaTables.IMPULSE_VM_OK, ws.status);
			ImpulseVector out = ws.outputs.get(0);
			assertEquals(19.0, out.f64Data[4], 1e-12);
		}
	}

	@Test
	void accumPreservesInitVectorSsa() {
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot snap = buildWeightedDag(arena);
			String src = """
					(query
					  (let ([base (vec-fill "Node" f64 100.0)]
					        [acc  (spmv :fwd :plus-times "NEXT" (seed "Node" 0) 1.0 :edge-attr "w" :accum base)])
					    (collect :vec "base" base)
					    (collect :vec "acc" acc)))
					""";
			ImpulseWorkspace ws = compileAndRun(snap, src);
			assertEquals(ImpulseIsaTables.IMPULSE_VM_OK, ws.status);
			ImpulseVector base = ws.outputs.get(0);
			ImpulseVector acc = ws.outputs.get(1);
			assertEquals(100.0, base.f64Data[1], 1e-12); // SSA base unmodified
			assertEquals(102.0, acc.f64Data[1], 1e-12); // 100 + 2
			assertEquals(110.0, acc.f64Data[2], 1e-12); // 100 + 10
		}
	}

	@Test
	void dagRuntimeTrapsOnBackEdge() {
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot snap = buildCyclicGraph(arena);
			String src = """
					(query
					  (let ([dist (spmv :fwd :max-plus "NEXT" (seed "Node" 0) 0.0 :dag)])
					    (collect :vec "dist" dist)))
					""";
			ImpulseWorkspace ws = compileAndRun(snap, src);
			assertEquals(ImpulseIsaTables.IMPULSE_VM_ERR_INVALID_OPERAND, ws.status);
		}
	}

	@Test
	void negativeCompileRejections() {
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot bip = buildBipartite(arena);
			IllegalArgumentException nonEndo = assertThrows(IllegalArgumentException.class,
					() -> ImpScmCompiler.compile(
							"(query (collect :vec \"o\" (spmv :fwd :min-plus \"MEMBER_OF\" (seed \"User\" 0) 0.0 :dag)))",
							bip, true));
			assertTrue(nonEndo.getMessage().contains("DOMAIN_MISMATCH"), nonEndo.getMessage());

			GraphSnapshot dag = buildWeightedDag(arena);
			IllegalArgumentException revMax = assertThrows(IllegalArgumentException.class,
					() -> ImpScmCompiler.compile(
							"(query (collect :vec \"o\" (spmv :rev :max-plus \"NEXT\" (seed \"Node\" 0) 0.0 :dag)))",
							dag, true));
			assertTrue(revMax.getMessage().contains("PARSE_ERROR"), revMax.getMessage());

			IllegalArgumentException accumDag = assertThrows(IllegalArgumentException.class,
					() -> ImpScmCompiler.compile(
							"(query (let ([v (vec-fill \"Node\" f64 0.0)]) (collect :vec \"o\" (spmv :fwd :min-plus \"NEXT\" (seed \"Node\" 0) v :accum v :dag))))",
							dag, true));
			assertTrue(accumDag.getMessage().contains("PARSE_ERROR"), accumDag.getMessage());

			IllegalArgumentException bothModes = assertThrows(IllegalArgumentException.class,
					() -> ImpScmCompiler.compile(
							"(query (collect :vec \"o\" (spmv :fwd :min-plus \"NEXT\" (seed \"Node\" 0) 0.0 :fixpoint :dag)))",
							dag, true));
			assertTrue(bothModes.getMessage().contains("PARSE_ERROR"), bothModes.getMessage());

			IllegalArgumentException intScalarRhs = assertThrows(IllegalArgumentException.class,
					() -> ImpScmCompiler.compile(
							"(query (collect :vec \"o\" (spmv :fwd :max-plus \"NEXT\" (seed \"Node\" 0) 0 :dag)))", dag,
							true));
			assertTrue(intScalarRhs.getMessage().contains("TYPE_MISMATCH"), intScalarRhs.getMessage());
		}
	}
}
