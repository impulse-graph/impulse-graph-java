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

	@Test
	void crit18SharedPlannerRegressions() {
		final int nPin = 20_000;
		final int nTile = 128;
		ImpulseSnapshotView view = buildMultiDomainFixture(nPin, nTile);

		// 1. OP_VECTOR_POOL uses immLo as domId (not relId) and OP_COLLECT bills embDim
		double[][] tileEmbs = new double[nTile][64];
		Map<Long, ImpulseVector> embAttrs = Map.of(ImpulseSnapshotView.domAttrKey(1, 0),
				ImpulseVector.ofEmb(64, tileEmbs));
		ImpulseSnapshotView embView = new ImpulseSnapshotView(new long[]{nPin, nTile}, view.relations, embAttrs,
				Map.of(), Map.of());
		long[] embProg = {enc(OP_VECTOR_POOL, 0, SUBOP_VECTOR_POOL_LOAD_NODE, 0, 0, 0, 0, pack16(1, 0)),
				enc(OP_COLLECT, 0, SUBOP_COLLECT_VEC, 0, 0, 0, 0, pack16(0, 0)), enc(OP_HALT, 0, 0, 0, 0, 0, 0, 0)};
		ImpulseMemoryPlanner.MemoryPlan embPlan = ImpulseMemoryPlanner.plan(embProg, embView);
		long minEmbBytes = (long) nTile * 64L * 8L;
		assertTrue(embPlan.resultBytes() >= minEmbBytes,
				"OP_COLLECT of TAG_EMB must bill embDim*8, got " + embPlan.resultBytes());
		assertTrue(embPlan.scratchBytes() < 256L * 1024L,
				"OP_VECTOR_POOL on small domain 1 must not bill domain 0, got " + embPlan.scratchBytes());

		// 2. OP_VECTOR_ANN_SEARCH writes V[dst] and OP_VECTOR_RERANK reads vDomCard[s1]
		long[] annProg = {enc(OP_VECTOR_ANN_SEARCH, 0, SUBOP_VECTOR_ANN_SEARCH_IDS, 1, 0, 0, 0, pack16(1, 16)),
				enc(OP_VECTOR_RERANK, 0, SUBOP_VECTOR_RERANK_COSINE, 2, 1, 0, 0, pack16(1, 0)),
				enc(OP_COLLECT, 0, SUBOP_COLLECT_VEC, 0, 2, 0, 0, pack16(0, 0)), enc(OP_HALT, 0, 0, 0, 0, 0, 0, 0)};
		ImpulseMemoryPlanner.MemoryPlan annPlan = ImpulseMemoryPlanner.plan(annProg, view);
		assertTrue(annPlan.resultBytes() < 8192L,
				"ANN+RERANK on small domain 1 must propagate vDomCard[1]=128, got resultBytes="
						+ annPlan.resultBytes());

		// 3. OP_LANE_STATE_WALK reads vLaneK[s1] (not s2) and OP_LANE_STATE_OP subop 3
		// writes F[dst]
		long[] lsProg = {enc(OP_LANE_STATE_INIT, 0, 0, 0, 0, 0, 0, pack16(1, 32)),
				enc(OP_LANE_STATE_WALK, 0, 0, 1, 0, 0, 0, pack16(1, 0)),
				enc(OP_LANE_STATE_OP, 0, SUBOP_LANE_STATE_OP_TO_LANE_FRONTIER, 2, 1, 0, 0, 0),
				enc(OP_COLLECT, 0, SUBOP_COLLECT_VEC, 0, 1, 0, 0, pack16(0, 0)), enc(OP_HALT, 0, 0, 0, 0, 0, 0, 0)};
		ImpulseMemoryPlanner.MemoryPlan lsPlan = ImpulseMemoryPlanner.plan(lsProg, view);
		long minLsBytes = (long) nTile * 32L * 18L;
		assertTrue(lsPlan.resultBytes() >= minLsBytes,
				"COLLECT of TAG_LANE_STATE must bill laneK=32, got resultBytes=" + lsPlan.resultBytes());

		// 4. OP_GRAPH_KERNEL subop 4 (TRI_COUNT_VEC) writes V[dst] and budgets
		// symmetric adj
		long[] triProg = {enc(OP_GRAPH_KERNEL, 0, SUBOP_GRAPH_KERNEL_TRI_COUNT_VEC, 0, 0, 0, 0, pack16(0, 0)),
				enc(OP_COLLECT, 0, SUBOP_COLLECT_VEC, 0, 0, 0, 0, pack16(0, 0)), enc(OP_HALT, 0, 0, 0, 0, 0, 0, 0)};
		ImpulseMemoryPlanner.MemoryPlan triPlan = ImpulseMemoryPlanner.plan(triProg, view);
		assertTrue(triPlan.scratchBytes() >= (long) nPin * 8L * 2L,
				"TRI_COUNT_VEC must budget V[dst] + undirected adj, got " + triPlan.scratchBytes());

		// 5. OP_VEC_BLEND odd subop (scalar s3) must not contaminate domCard with
		// unknown V[s3]
		long[] blendProg = {enc(OP_LOAD_COLUMN, 0, SUBOP_LOAD_COLUMN_NODE_ATTR, 0, 0, 0, 0, pack16(1, 0)),
				enc(OP_VEC_BLEND, FLAG_SCALAR_RHS, SUBOP_VEC_BLEND_KLEENE_VR, 1, 0, 0, 5, 0),
				enc(OP_COLLECT, 0, SUBOP_COLLECT_VEC, 0, 1, 0, 0, pack16(0, 0)), enc(OP_HALT, 0, 0, 0, 0, 0, 0, 0)};
		ImpulseMemoryPlanner.MemoryPlan blendPlan = ImpulseMemoryPlanner.plan(blendProg, view);
		assertTrue(blendPlan.resultBytes() < 8192L,
				"OP_VEC_BLEND with scalar s3 must keep domain 1 card=128, got resultBytes=" + blendPlan.resultBytes());

		// 6. OP_MAP_KEYS_TO_DENSE subop 1 writes V[dst] with s1 card; subop 2 writes
		// R[dst]
		long[] mapProg = {enc(OP_LOAD_COLUMN, 0, SUBOP_LOAD_COLUMN_NODE_ATTR, 0, 0, 0, 0, pack16(1, 0)),
				enc(OP_MAP_KEYS_TO_DENSE, 0, SUBOP_MAP_KEYS_TO_DENSE_VEC_TO_V, 1, 0, 0, 0, pack16(0, 0)),
				enc(OP_COLLECT, 0, SUBOP_COLLECT_VEC, 0, 1, 0, 0, pack16(0, 0)), enc(OP_HALT, 0, 0, 0, 0, 0, 0, 0)};
		ImpulseMemoryPlanner.MemoryPlan mapPlan = ImpulseMemoryPlanner.plan(mapProg, view);
		assertTrue(mapPlan.resultBytes() < 8192L,
				"OP_MAP_KEYS_TO_DENSE.vec_to_v must preserve s1 card=128, got resultBytes=" + mapPlan.resultBytes());
	}
}
