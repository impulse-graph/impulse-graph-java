package org.impulsegraph.vm;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Map;

import static org.impulsegraph.vm.ImpulseIsaTables.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression &amp; soundness tests for {@link ImpulseMemoryPlanner}
 * ({@code impulse-graph-core#183}): verifies per-register scratch-allocation
 * tracking, per-register domain cardinality tracking, subop-aware
 * {@code OP_COLLECT} result sizing, and end-to-end execution across
 * straight-line DAG, multi-domain, loop, fixpoint, spill/reload, and morsel
 * programs.
 */
public final class ImpulseMemoryPlannerTest {

	private static long enc(int op, int flags, int subop, int dst, int s1, int s2, int s3, int imm32) {
		return ImpulseInterpreter.encode(op, flags, subop, dst, s1, s2, s3, imm32);
	}

	private static int pack16(int lo, int hi) {
		return (lo & 0xFFFF) | ((hi & 0xFFFF) << 16);
	}

	private static ImpulseSnapshotView buildMultiDomainFixture(int nPin, int nTile) {
		// Rel 0: Pin -> Pin DAG chain (i -> i+1), weight = 1.0
		int[] pinRo = new int[nPin + 1];
		long[] pinCt = new long[nPin - 1];
		double[] pinW = new double[nPin - 1];
		for (int i = 0; i < nPin - 1; i++) {
			pinRo[i] = i;
			pinCt[i] = i + 1;
			pinW[i] = 1.0;
		}
		pinRo[nPin - 1] = nPin - 1;
		pinRo[nPin] = nPin - 1;

		ImpulseSnapshotView.RelView relPin = ImpulseOffHeapFixtureBuilder.buildRel(0, 0, 0, nPin, pinRo, pinCt,
				Map.of(0, ImpulseVector.ofF64(pinW, null)), true, false, false, false, false);

		// Rel 1: Tile3D -> Tile3D ring (i -> (i+1)%nTile), weight = 1.5
		int[] tileRo = new int[nTile + 1];
		long[] tileCt = new long[nTile];
		double[] tileW = new double[nTile];
		for (int i = 0; i < nTile; i++) {
			tileRo[i] = i;
			tileCt[i] = (i + 1) % nTile;
			tileW[i] = 1.5;
		}
		tileRo[nTile] = nTile;

		ImpulseSnapshotView.RelView relTile = ImpulseOffHeapFixtureBuilder.buildRel(1, 1, 1, nTile, tileRo, tileCt,
				Map.of(0, ImpulseVector.ofF64(tileW, null)), true, false, false, false, false);

		double[] pinArr = new double[nPin];
		double[] tileCost = new double[nTile];
		Arrays.fill(tileCost, 2.0);

		Map<Long, ImpulseVector> nodeAttrs = Map.of(ImpulseSnapshotView.domAttrKey(0, 0),
				ImpulseVector.ofF64(pinArr, null), ImpulseSnapshotView.domAttrKey(1, 0),
				ImpulseVector.ofF64(tileCost, null));

		return new ImpulseSnapshotView(new long[]{nPin, nTile}, new ImpulseSnapshotView.RelView[]{relPin, relTile},
				nodeAttrs, Map.of(), Map.of());
	}

	@Test
	void multiDomainPinDagAndCollectScalarIsTightAndExecutes() {
		final int nPin = 50_000;
		final int nTile = 256;
		ImpulseSnapshotView view = buildMultiDomainFixture(nPin, nTile);
		ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{nPin, nTile}, view);

		// Scenario A (#183 exact repro):
		// INIT_DOMAIN_SPAN(Pin) + LOAD_COLUMN(Pin) + SPMV.fwd_max_plus_dag +
		// VEC_REDUCE.max + COLLECT.scalar
		long[] prog = {enc(OP_INIT_DOMAIN_SPAN, 0, 0, 0, 0, 0, 0, pack16(0, 0)),
				enc(OP_LOAD_COLUMN, 0, SUBOP_LOAD_COLUMN_NODE_ATTR, 0, 0, 0, 0, pack16(0, 0)),
				enc(OP_SPMV, 0, SUBOP_SPMV_FWD_MAX_PLUS_DAG, 1, 0, 0, 0, pack16(0, 0)),
				enc(OP_VEC_REDUCE, 0, SUBOP_VEC_REDUCE_MAX, 0, 1, 0, 0, 0),
				enc(OP_COLLECT, 0, SUBOP_COLLECT_SCALAR, 0, 0, 0, 0, pack16(0, 0)), enc(OP_HALT, 0, 0, 0, 0, 0, 0, 0)};

		ImpulseMemoryPlanner.MemoryPlan plan = ImpulseMemoryPlanner.plan(prog, view);
		long liveVecBytes = (long) nPin * 8L;
		assertTrue(plan.scratchBytes() < 3L * liveVecBytes + 128L * 1024L,
				"Expected < 3x live working set for Pin DAG query, got scratchBytes=" + plan.scratchBytes());
		assertTrue(plan.resultBytes() > 0L && plan.resultBytes() <= 4096L,
				"Expected COLLECT.scalar resultBytes <= 4 KiB, got " + plan.resultBytes());

		ImpulseWorkspace ws = new ImpulseWorkspace(plan.maxDomainCard());
		ImpulseResultBuffer res = new ImpulseResultBuffer(plan);
		assertEquals(IMPULSE_VM_OK, ImpulseInterpreter.execute(prog, bind, ws));
		res.captureFrom(ws);
		assertNotNull(res.getOutput(0));
		assertEquals(49_999.0, res.getOutput(0).f64Data[0], 1e-6);
	}

	@Test
	void smallDomainTileQueryDoesNotBillLargeDomain() {
		final int nPin = 50_000;
		final int nTile = 256;
		ImpulseSnapshotView view = buildMultiDomainFixture(nPin, nTile);
		ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{nPin, nTile}, view);

		// Scenario B: Tile3D query on the same 50K-node snapshot
		long[] prog = {enc(OP_INIT_DOMAIN_SPAN, 0, 0, 0, 0, 0, 0, pack16(1, 0)),
				enc(OP_LOAD_COLUMN, 0, SUBOP_LOAD_COLUMN_NODE_ATTR, 0, 0, 0, 0, pack16(1, 0)),
				enc(OP_SPMV, 0, SUBOP_SPMV_FWD_PLUS_TIMES, 1, 0, 0, 0, pack16(1, 0)),
				enc(OP_COLLECT, 0, SUBOP_COLLECT_VEC, 0, 1, 0, 0, pack16(0, 0)), enc(OP_HALT, 0, 0, 0, 0, 0, 0, 0)};

		ImpulseMemoryPlanner.MemoryPlan plan = ImpulseMemoryPlanner.plan(prog, view);
		assertTrue(plan.scratchBytes() < 256L * 1024L,
				"Tile3D query should not bill Pin's 50K cardinality, got scratchBytes=" + plan.scratchBytes());
		assertTrue(plan.resultBytes() < 8192L,
				"Tile3D COLLECT.vec should size for 256 nodes, got resultBytes=" + plan.resultBytes());

		ImpulseWorkspace ws = new ImpulseWorkspace(plan.maxDomainCard());
		assertEquals(IMPULSE_VM_OK, ImpulseInterpreter.execute(prog, bind, ws));
		assertEquals(nTile, ws.outputs.get(0).length);
		assertEquals(3.0, ws.outputs.get(0).f64Data[0], 1e-6);
	}

	@Test
	void loopFixpointSpillAndMorselPlansAreSoundAndExecute() {
		final int nPin = 4_096;
		final int nTile = 128;
		ImpulseSnapshotView view = buildMultiDomainFixture(nPin, nTile);
		ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{nPin, nTile}, view);

		// 1. Loop / back-edge with FLAG_EXTENDED constants
		long f1Bits = Double.doubleToRawLongBits(1.0);
		long[] loopProg = {enc(OP_LOAD_COLUMN, 0, SUBOP_LOAD_COLUMN_NODE_ATTR, 0, 0, 0, 0, pack16(0, 0)),
				enc(OP_LOAD_CONST, FLAG_EXTENDED, SUBOP_LOAD_CONST_I64, 0, 0, 0, 0, 10),
				enc(OP_EXTENSION_PAYLOAD, 0, 0, 0, 0, 0, 0, 0),
				enc(OP_LOAD_CONST, FLAG_EXTENDED, SUBOP_LOAD_CONST_F64, 1, 0, 0, 0, (int) f1Bits),
				enc(OP_EXTENSION_PAYLOAD, 0, 0, 0, 0, 0, 0, (int) (f1Bits >>> 32)),
				enc(OP_MOV, 0, SUBOP_MOV_V, 1, 0, 0, 0, 0), enc(OP_VEC_MATH_ARITH, FLAG_SCALAR_RHS, 0, 1, 1, 1, 0, 0),
				enc(OP_LOOP_DECR, 0, 0, 0, 0, 0, 0, -1), enc(OP_VEC_REDUCE, 0, SUBOP_VEC_REDUCE_MAX, 0, 1, 0, 0, 0),
				enc(OP_COLLECT, 0, SUBOP_COLLECT_SCALAR, 0, 0, 0, 0, pack16(0, 0)), enc(OP_HALT, 0, 0, 0, 0, 0, 0, 0)};
		ImpulseMemoryPlanner.MemoryPlan loopPlan = ImpulseMemoryPlanner.plan(loopProg, view);
		assertTrue(loopPlan.scratchBytes() > (long) nPin * 8L);
		assertTrue(loopPlan.resultBytes() <= 4096L);
		ImpulseWorkspace ws1 = new ImpulseWorkspace(loopPlan.maxDomainCard());
		assertEquals(IMPULSE_VM_OK, ImpulseInterpreter.execute(loopProg, bind, ws1));
		assertEquals(10.0, ws1.outputs.get(0).f64Data[0], 1e-6);

		// 2. Fixpoint SpMV
		long[] fpProg = {enc(OP_LOAD_CONST, 0, 0, 0, 0, 0, 0, 0), enc(OP_FSEED, 0, 2, 0, 0, 0, 0, pack16(0, 0)),
				enc(OP_LOAD_COLUMN, 0, SUBOP_LOAD_COLUMN_NODE_ATTR, 0, 0, 0, 0, pack16(0, 0)),
				enc(OP_SPMV, 0, SUBOP_SPMV_FWD_MIN_PLUS_FIXPOINT, 1, 0, 0, 0, pack16(0, 0)),
				enc(OP_VEC_REDUCE, 0, SUBOP_VEC_REDUCE_MAX, 0, 1, 0, 0, 0),
				enc(OP_COLLECT, 0, SUBOP_COLLECT_SCALAR, 0, 0, 0, 0, pack16(0, 0)), enc(OP_HALT, 0, 0, 0, 0, 0, 0, 0)};
		ImpulseMemoryPlanner.MemoryPlan fpPlan = ImpulseMemoryPlanner.plan(fpProg, view);
		assertTrue(fpPlan.scratchBytes() > (long) nPin * 20L);
		ImpulseWorkspace ws2 = new ImpulseWorkspace(fpPlan.maxDomainCard());
		assertEquals(IMPULSE_VM_OK, ImpulseInterpreter.execute(fpProg, bind, ws2));

		// 3. Spill / reload across Pin + Tile3D
		long[] spillProg = {enc(OP_VEC_INIT, 0, 8 | 4, 0, 0, 0, 0, pack16(0, 0)),
				enc(OP_SPILL, 0, SUBOP_SPILL_V, 0, 0, 0, 0, pack16(0, 0)),
				enc(OP_VEC_INIT, 0, 8 | 4, 0, 0, 0, 0, pack16(1, 0)),
				enc(OP_RELOAD, 0, SUBOP_RELOAD_V, 1, 0, 0, 0, pack16(0, 0)),
				enc(OP_VEC_REDUCE, 0, SUBOP_VEC_REDUCE_SUM, 0, 1, 0, 0, 0),
				enc(OP_COLLECT, 0, SUBOP_COLLECT_SCALAR, 0, 0, 0, 0, pack16(0, 0)), enc(OP_HALT, 0, 0, 0, 0, 0, 0, 0)};
		ImpulseMemoryPlanner.MemoryPlan spillPlan = ImpulseMemoryPlanner.plan(spillProg, view);
		assertTrue(spillPlan.scratchBytes() > (long) nPin * 8L);
		ImpulseWorkspace ws3 = new ImpulseWorkspace(spillPlan.maxDomainCard());
		assertEquals(IMPULSE_VM_OK, ImpulseInterpreter.execute(spillProg, bind, ws3));

		// 4. Morsel on Tile3D
		long[] morselProg = {enc(OP_INIT_DOMAIN_SPAN, 0, 0, 0, 0, 0, 0, pack16(1, 0)),
				enc(OP_VEC_INIT, 0, 8 | 4, 0, 0, 0, 0, pack16(1, 0)),
				enc(OP_WALK_MORSEL, 0, 0, 0, 0, 0, 0, pack16(1, 3)),
				enc(OP_GATHER_EDGE_ATTR, 0, 0, 12, 10, 0, 0, pack16(1, 0)),
				enc(OP_MORSEL_COMMIT, 0, SUBOP_MORSEL_COMMIT_SCATTER_ADD, 0, 9, 12, 0, pack16(1, 0)),
				enc(OP_MORSEL_END, 0, 0, 0, 0, 0, 0, pack16(0, 3)),
				enc(OP_COLLECT, 0, SUBOP_COLLECT_VEC, 0, 0, 0, 0, pack16(0, 0)), enc(OP_HALT, 0, 0, 0, 0, 0, 0, 0)};
		ImpulseMemoryPlanner.MemoryPlan morselPlan = ImpulseMemoryPlanner.plan(morselProg, view);
		assertTrue(morselPlan.resultBytes() < 8192L);
		ImpulseWorkspace ws4 = new ImpulseWorkspace(morselPlan.maxDomainCard());
		assertEquals(IMPULSE_VM_OK, ImpulseInterpreter.execute(morselProg, bind, ws4));
		assertEquals(nTile, ws4.outputs.get(0).length);
	}
}
