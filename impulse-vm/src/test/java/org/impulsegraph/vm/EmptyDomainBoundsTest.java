package org.impulsegraph.vm;

import org.impulsegraph.storage.csr.BinarySnapshotLoader;
import org.impulsegraph.storage.csr.GraphSnapshot;
import org.impulsegraph.storage.csr.RelationSnapshot;
import org.junit.jupiter.api.Test;

import org.impulsegraph.api.memory.OffHeapArena;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.impulsegraph.vm.ImpulseIsaTables.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies bounds-check parity on domains with {@code node_count == 0} across
 * {@code LOAD_PARAM.frontier}, {@code LANE_INIT_SEEDS}, and
 * {@link ImpulseSnapshotAdapter#from}.
 */
public final class EmptyDomainBoundsTest {

	private static long enc(int op, int flags, int subop, int dst, int s1, int s2, int s3, int imm32) {
		return ImpulseInterpreter.encode(op, flags, subop, dst, s1, s2, s3, imm32);
	}

	@Test
	void loadParamFrontierOnEmptyDomainRejectsZeroAndAcceptsEmpty() {
		ImpulseSnapshotView view = new ImpulseSnapshotView(new long[]{4, 0}, new ImpulseSnapshotView.RelView[0],
				Map.of(), Map.of(), Map.of());
		ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{4, 0}, view);

		long[] prog = {enc(OP_LOAD_PARAM, 0, SUBOP_LOAD_PARAM_FRONTIER, 0, 0, 0, 0, ImpulseInterpreter.packImm16(0, 1)),
				enc(OP_HALT, 0, 0, 0, 0, 0, 0, 0)};

		// Seed [0] on dom=1 (node_count == 0) must return ERR_OUT_OF_BOUNDS
		ImpulseWorkspace wsFail = new ImpulseWorkspace(64);
		wsFail.params.put(0, new ImpulseWorkspace.ParamFrontier(1, new long[]{0L}));
		assertEquals(IMPULSE_VM_ERR_OUT_OF_BOUNDS, ImpulseInterpreter.execute(prog, bind, wsFail));

		// Empty seed [] on dom=1 (node_count == 0) must return OK
		ImpulseWorkspace wsOk = new ImpulseWorkspace(64);
		wsOk.params.put(0, new ImpulseWorkspace.ParamFrontier(1, new long[0]));
		assertEquals(IMPULSE_VM_OK, ImpulseInterpreter.execute(prog, bind, wsOk));
		assertTrue(wsOk.fRegs[0].isEmpty());
	}

	@Test
	void laneInitSeedsOnEmptyDomainRejectsZeroAndAcceptsEmpty() {
		ImpulseSnapshotView view = new ImpulseSnapshotView(new long[]{4, 0}, new ImpulseSnapshotView.RelView[0],
				Map.of(), Map.of(), Map.of());
		ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{4, 0}, view);

		long[] prog = {
				enc(OP_LOAD_PARAM, 0, SUBOP_LOAD_PARAM_VEC, 0, 0, 0, 0, ImpulseInterpreter.packImm16(0, SCALAR_U64)),
				enc(OP_LANE_INIT_SEEDS, 0, 0, 0, 0, 0, 0, 1), enc(OP_HALT, 0, 0, 0, 0, 0, 0, 0)};

		// Seed [0] on dom=1 (node_count == 0) must return ERR_OUT_OF_BOUNDS
		ImpulseWorkspace wsFail = new ImpulseWorkspace(64);
		wsFail.params.put(0, new ImpulseWorkspace.ParamVec(ImpulseVector.ofU64(new long[]{0L}, new long[]{1L})));
		assertEquals(IMPULSE_VM_ERR_OUT_OF_BOUNDS, ImpulseInterpreter.execute(prog, bind, wsFail));

		// Empty seed [] on dom=1 (node_count == 0) must return OK
		ImpulseWorkspace wsOk = new ImpulseWorkspace(64);
		wsOk.params.put(0, new ImpulseWorkspace.ParamVec(ImpulseVector.ofU64(new long[0], new long[0])));
		assertEquals(IMPULSE_VM_OK, ImpulseInterpreter.execute(prog, bind, wsOk));
		assertTrue(wsOk.fRegs[0].isEmpty());
	}

	@Test
	void snapshotAdapterPreservesZeroNodeCountWhenRelationTargetsEmptyDomainWithoutCsc() {
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			// Domain 0 has 4 nodes; Domain 1 explicitly has 0 nodes.
			BinarySnapshotLoader.LoadedDomain dom0 = new BinarySnapshotLoader.LoadedDomain(0, "Src", (byte) 4, 4L);
			BinarySnapshotLoader.LoadedDomain dom1 = new BinarySnapshotLoader.LoadedDomain(1, "EmptyTgt", (byte) 4, 0L);

			// Relation 0: Src (4 nodes) -> EmptyTgt (0 nodes), 0 edges, NO CSC.
			RelationSnapshot rel = new RelationSnapshot(arena, 4, 0, new int[]{0, 0, 0, 0, 0}, new int[0]);
			rel.setCatalogMetadata(0, 0, 1, (byte) 0, 0L, new int[0]);

			GraphSnapshot gs = new GraphSnapshot(arena, Map.of("R0", rel), Map.of(), Map.of(),
					Map.of("Src", dom0, "EmptyTgt", dom1));
			ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(gs);
			assertEquals(4L, view.domainCards[0]);
			assertEquals(0L, view.domainCards[1],
					"Authoritative node_count == 0 in Domain Table must not be overwritten by source relation nodeCount");

			int[] domCards = new int[]{(int) view.domainCards[0], (int) view.domainCards[1]};
			ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(domCards, view);

			long[] prog = {
					enc(OP_LOAD_PARAM, 0, SUBOP_LOAD_PARAM_FRONTIER, 0, 0, 0, 0, ImpulseInterpreter.packImm16(0, 1)),
					enc(OP_HALT, 0, 0, 0, 0, 0, 0, 0)};
			ImpulseWorkspace ws = new ImpulseWorkspace(64);
			ws.params.put(0, new ImpulseWorkspace.ParamFrontier(1, new long[]{0L}));
			assertEquals(IMPULSE_VM_ERR_OUT_OF_BOUNDS, ImpulseInterpreter.execute(prog, bind, ws));
		}
	}

	@Test
	void verificationImpsEmptyDomainPreservesZeroNodeCountIfPresent() throws Exception {
		Path verif = Path.of("/Users/jesse/impulse/impulse-verification/datasets/verification.imps");
		if (!Files.exists(verif)) {
			return;
		}
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			BinarySnapshotLoader.LoadedSnapshot loaded = BinarySnapshotLoader.loadSnapshot(verif, arena);
			ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(loaded.graph());
			int emptyDom = -1;
			for (int d = 0; d < view.domainCards.length; d++) {
				if (view.domainCards[d] == 0L) {
					emptyDom = d;
					break;
				}
			}
			if (emptyDom < 0) {
				return;
			}

			int[] domCards = new int[view.domainCards.length];
			for (int i = 0; i < domCards.length; i++) {
				domCards[i] = (int) view.domainCards[i];
			}
			ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(domCards, view);

			long[] prog = {enc(OP_LOAD_PARAM, 0, SUBOP_LOAD_PARAM_FRONTIER, 0, 0, 0, 0,
					ImpulseInterpreter.packImm16(0, emptyDom)), enc(OP_HALT, 0, 0, 0, 0, 0, 0, 0)};
			ImpulseWorkspace wsFail = new ImpulseWorkspace(1024);
			wsFail.params.put(0, new ImpulseWorkspace.ParamFrontier(emptyDom, new long[]{0L}));
			assertEquals(IMPULSE_VM_ERR_OUT_OF_BOUNDS, ImpulseInterpreter.execute(prog, bind, wsFail));

			ImpulseWorkspace wsOk = new ImpulseWorkspace(1024);
			wsOk.params.put(0, new ImpulseWorkspace.ParamFrontier(emptyDom, new long[0]));
			assertEquals(IMPULSE_VM_OK, ImpulseInterpreter.execute(prog, bind, wsOk));
		}
	}
}
