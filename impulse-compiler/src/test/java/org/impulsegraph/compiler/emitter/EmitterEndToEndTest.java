package org.impulsegraph.compiler.emitter;

import org.impulsegraph.api.ImpulseGraphSnapshot;
import org.impulsegraph.api.memory.OffHeapArena;
import org.impulsegraph.api.memory.OffHeapSlice;
import org.impulsegraph.compiler.impscm.ImpScmCompiler;
import org.impulsegraph.storage.csr.GraphSnapshot;
import org.impulsegraph.storage.csr.RelationSnapshot;
import org.impulsegraph.vm.*;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end tests for {@link ImpulseSnapshotAdapter},
 * {@link ImpulseImpbContainer}, and {@link ImpScmCompiler} v0.11 compilation
 * and execution.
 */
class EmitterEndToEndTest {

	private static OffHeapSlice allocInts(OffHeapArena arena, int... vals) {
		OffHeapSlice seg = arena.allocate((long) vals.length * Integer.BYTES, Integer.BYTES);
		for (int i = 0; i < vals.length; i++) {
			seg.setIntAtIndexLE(i, vals[i]);
		}
		return seg;
	}

	/**
	 * Builds a 5-node directed chain 0->1->2->3->4 in a real off-heap
	 * GraphSnapshot.
	 */
	private static GraphSnapshot buildChainSnapshot(OffHeapArena arena) {
		OffHeapSlice off = allocInts(arena, 0, 1, 2, 3, 4, 4);
		OffHeapSlice tgt = allocInts(arena, 1, 2, 3, 4);
		RelationSnapshot rel = new RelationSnapshot(arena, 5, 4, off, tgt);
		rel.setCatalogMetadata(0, 0, 0, (byte) 0, 0L, new int[0]);
		return new GraphSnapshot(arena, Map.of("NEXT", rel));
	}

	@Test
	void testTwoHopAndFixpointAndReduceEndToEnd() {
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			ImpulseGraphSnapshot snap = buildChainSnapshot(arena);
			ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(snap);
			assertEquals(1, view.domainCards.length);
			assertEquals(5L, view.domainCards[0]);
			ImpulseInterpreter.SnapshotBinding binding = new ImpulseInterpreter.SnapshotBinding(new int[]{5}, view);

			// 1. 2-hop walk from seed {0} -> {2}
			String twoHop = """
					(query
					  (param $seed (frontier "Node"))
					  (let ([f1 (walk :fwd "NEXT" $seed)]
					        [f2 (walk :fwd "NEXT" f1)])
					    (collect :frontier-ids "out" f2)))
					""";
			ImpScmCompiler.CompileResult progOn = ImpScmCompiler.compile(twoHop, snap, true);
			ImpScmCompiler.CompileResult progOff = ImpScmCompiler.compile(twoHop, snap, false);

			// Verify .impb roundtrip
			ImpulseImpbContainer decoded = ImpulseImpbContainer.decode(progOn.impbBytes());
			assertArrayEquals(progOn.codeWords(), decoded.codeWords);

			ImpulseWorkspace wsOn = new ImpulseWorkspace(16);
			wsOn.params.put(0, new ImpulseWorkspace.ParamFrontier(0, new long[]{0L}));
			assertEquals(ImpulseIsaTables.IMPULSE_VM_OK,
					ImpulseInterpreter.executeValidated(progOn.codeWords(), binding, wsOn, 100_000L));
			ImpulseVector outOn = wsOn.outputs.get(0);
			assertNotNull(outOn);
			assertEquals(1, outOn.length);
			assertEquals(2L, outOn.i64Data[0]);

			// Verify opt-ON == opt-OFF
			ImpulseWorkspace wsOff = new ImpulseWorkspace(16);
			wsOff.params.put(0, new ImpulseWorkspace.ParamFrontier(0, new long[]{0L}));
			assertEquals(ImpulseIsaTables.IMPULSE_VM_OK,
					ImpulseInterpreter.executeValidated(progOff.codeWords(), binding, wsOff, 100_000L));
			ImpulseVector outOff = wsOff.outputs.get(0);
			assertNotNull(outOff);
			assertEquals(outOn.length, outOff.length);
			assertEquals(outOn.i64Data[0], outOff.i64Data[0]);

			// 2. Fixpoint Kleene* from seed {1} -> {1, 2, 3, 4} + cardinality -> scalar 4
			String fixCount = """
					(query
					  (param $seed (frontier "Node"))
					  (let ([reach (walk :fwd "NEXT" $seed :transitive*)])
					    (collect :scalar "cnt" (cardinality reach))))
					""";
			ImpScmCompiler.CompileResult progFix = ImpScmCompiler.compile(fixCount, snap, true);
			ImpulseWorkspace wsFix = new ImpulseWorkspace(16);
			wsFix.params.put(0, new ImpulseWorkspace.ParamFrontier(0, new long[]{1L}));
			assertEquals(ImpulseIsaTables.IMPULSE_VM_OK,
					ImpulseInterpreter.executeValidated(progFix.codeWords(), binding, wsFix, 100_000L));
			ImpulseVector outFix = wsFix.outputs.get(0);
			assertNotNull(outFix);
			assertEquals(1, outFix.length);
			assertEquals(4L, outFix.i64Data[0]);
		}
	}

	@Test
	void testMultiLaneQuorumEndToEnd() {
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			// 4-node graph: 0->2, 1->2, 1->3
			OffHeapSlice off = allocInts(arena, 0, 1, 3, 3, 3);
			OffHeapSlice tgt = allocInts(arena, 2, 2, 3);

			RelationSnapshot rel = new RelationSnapshot(arena, 4, 3, off, tgt);
			rel.setCatalogMetadata(0, 0, 0, (byte) 0, 0L, new int[0]);
			ImpulseGraphSnapshot snap = new GraphSnapshot(arena, Map.of("FOLLOWS", rel));
			ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(snap);
			ImpulseInterpreter.SnapshotBinding binding = new ImpulseInterpreter.SnapshotBinding(new int[]{4}, view);

			String quorumQuery = """
					(query
					  (let ([f0 (lane-init-seeds "Node" 0 1)]
					        [f1 (lane-walk :fwd "FOLLOWS" f0)]
					        [q  (lane-filter-quorum f1 2)])
					    (collect :frontier-ids "out" q)))
					""";
			ImpScmCompiler.CompileResult compiled = ImpScmCompiler.compile(quorumQuery, snap, true);

			ImpulseWorkspace ws = new ImpulseWorkspace(16);
			compiled.container().loadIntoWorkspace(ws);
			assertEquals(ImpulseIsaTables.IMPULSE_VM_OK,
					ImpulseInterpreter.executeValidated(compiled.codeWords(), binding, ws, 100_000L));
			ImpulseVector out = ws.outputs.get(0);
			assertNotNull(out);
			assertEquals(1, out.length);
			assertEquals(2L, out.i64Data[0]);
		}
	}
}
