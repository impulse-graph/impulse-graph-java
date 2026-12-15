package org.impulsegraph.vm.multilane;

import org.impulsegraph.api.memory.OffHeapArena;
import org.impulsegraph.api.memory.OffHeapSlice;
import org.impulsegraph.api.multilane.CounterfactualLaneSpec;
import org.impulsegraph.api.multilane.MultiLaneBatchResult;
import org.impulsegraph.vm.ImpulseSnapshotView;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

final class MultiLaneBatchTest {

    private static ImpulseSnapshotView buildTestSnapshot(OffHeapArena arena, int nodeCount, int[] rowOff, int[] colTgt) {
        OffHeapSlice roSlice = arena.allocate((long) rowOff.length * 4L, 8);
        for (int i = 0; i < rowOff.length; i++) roSlice.setIntLE((long) i * 4L, rowOff[i]);
        OffHeapSlice ctSlice = arena.allocate((long) colTgt.length * 4L, 8);
        for (int i = 0; i < colTgt.length; i++) ctSlice.setIntLE((long) i * 4L, colTgt[i]);

        ImpulseSnapshotView.RelView rel = new ImpulseSnapshotView.RelView(
                0, 0, 0, roSlice, ctSlice, null, null, (byte) 4, (byte) 4,
                nodeCount, nodeCount, colTgt.length, java.util.Map.of(), true, false);
        return new ImpulseSnapshotView(
                new long[] { nodeCount },
                new ImpulseSnapshotView.RelView[] { rel },
                java.util.Map.of(),
                java.util.Map.of(),
                java.util.Map.of());
    }

    @Test
    void testAsymmetric75Pos40Neg115Lanes() {
        try (OffHeapArena arena = OffHeapArena.ofConfined()) {
            ImpulseSnapshotView snap = buildTestSnapshot(arena, 4, new int[] { 0, 3, 3, 3, 3 }, new int[] { 1, 2, 3 });
            List<CounterfactualLaneSpec> lanes = new ArrayList<>(115);
            for (int i = 0; i < 75; i++) {
                lanes.add(CounterfactualLaneSpec.positive(i < 60 ? new long[] { 2L } : new long[0], "pos-" + i));
            }
            for (int i = 0; i < 40; i++) {
                lanes.add(CounterfactualLaneSpec.negative(
                        i < 10 ? new long[] { 0L, 1L } : new long[] { 0L }, "neg-" + i));
            }

            MultiLaneBatchResult res = MultiLaneBatchExecutor.execute(snap, 0, 7, new long[] { 0L }, lanes);
            assertEquals(115, res.laneCount());
            assertEquals(2, res.wordCount());
            assertEquals(75, res.positiveCount());
            assertEquals(40, res.negativeCount());
            assertEquals(0, res.baselineCount());

            assertEquals(75, res.positiveCountFor(1L));
            assertEquals(0, res.negativeCountFor(1L));
            assertTrue(res.isReachedInLane(1L, 0));
            assertTrue(res.isReachedInLane(1L, 64));
            assertTrue(res.isReachedInLane(1L, 74));
            assertFalse(res.isReachedInLane(1L, 75));
            assertFalse(res.isReachedInLane(1L, 114));

            assertEquals(75, res.positiveCountFor(2L));
            assertEquals(30, res.negativeCountFor(2L));
            assertFalse(res.isReachedInLane(2L, 75));
            assertFalse(res.isReachedInLane(2L, 84));
            assertTrue(res.isReachedInLane(2L, 85));
            assertTrue(res.isReachedInLane(2L, 114));

            assertEquals(60, res.positiveCountFor(3L));
            assertEquals(0, res.negativeCountFor(3L));
            assertTrue(res.isReachedInLane(3L, 59));
            assertFalse(res.isReachedInLane(3L, 60));

            assertArrayEquals(new long[] { 1L, 3L }, res.asymmetricQuorumNodes(60, 5));
            assertArrayEquals(new long[] { 1L, 2L, 3L }, res.reachedNodesForLane(59));
            assertArrayEquals(new long[] { 1L, 2L }, res.reachedNodesForLane(64));
            assertArrayEquals(new long[] { 2L }, res.reachedNodesForLane(114));
        }
    }

    @Test
    void testBoundary129LanesThreeChunks() {
        try (OffHeapArena arena = OffHeapArena.ofConfined()) {
            ImpulseSnapshotView snap = buildTestSnapshot(arena, 3, new int[] { 0, 1, 2, 2 }, new int[] { 1, 2 });
            List<CounterfactualLaneSpec> lanes = new ArrayList<>(129);
            lanes.add(CounterfactualLaneSpec.baseline("base"));
            for (int i = 1; i < 129; i++) {
                lanes.add(CounterfactualLaneSpec.negative((i & 1) == 1 ? new long[] { 0L } : new long[0], "neg-" + i));
            }

            MultiLaneBatchResult res = MultiLaneBatchExecutor.execute(snap, 0, 7, new long[] { 0L }, lanes);
            assertEquals(129, res.laneCount());
            assertEquals(3, res.wordCount());
            assertEquals(1, res.baselineCount());
            assertEquals(128, res.negativeCount());
            assertEquals(65, res.totalCountFor(1L));
            assertTrue(res.isReachedInLane(1L, 0));
            assertFalse(res.isReachedInLane(1L, 127));
            assertTrue(res.isReachedInLane(1L, 128));
        }
    }

    @Test
    void testSubop9FixpointIslandingAndHeterogeneousSeedsAndBoundariesAndErrors() {
        try (OffHeapArena arena = OffHeapArena.ofConfined()) {
            int[] csrRo = { 0, 1, 2, 3, 3 };
            int[] csrCt = { 1, 2, 3 };
            int[] cscRo = { 0, 0, 1, 2, 3 };
            int[] cscCs = { 0, 1, 2 };
            int[] cscEid = { 0, 1, 2 };

            OffHeapSlice roS = arena.allocate((long) csrRo.length * 4L, 8);
            for (int i = 0; i < csrRo.length; i++) roS.setIntLE((long) i * 4L, csrRo[i]);
            OffHeapSlice ctS = arena.allocate((long) csrCt.length * 4L, 8);
            for (int i = 0; i < csrCt.length; i++) ctS.setIntLE((long) i * 4L, csrCt[i]);
            OffHeapSlice croS = arena.allocate((long) cscRo.length * 4L, 8);
            for (int i = 0; i < cscRo.length; i++) croS.setIntLE((long) i * 4L, cscRo[i]);
            OffHeapSlice ccsS = arena.allocate((long) cscCs.length * 4L, 8);
            for (int i = 0; i < cscCs.length; i++) ccsS.setIntLE((long) i * 4L, cscCs[i]);
            OffHeapSlice ceidS = arena.allocate((long) cscEid.length * 4L, 8);
            for (int i = 0; i < cscEid.length; i++) ceidS.setIntLE((long) i * 4L, cscEid[i]);

            ImpulseSnapshotView.RelView rel = new ImpulseSnapshotView.RelView(
                    0, 0, 0, roS, ctS, croS, ccsS, ceidS, (byte) 4, (byte) 4,
                    4, 4, 3, java.util.Map.of(), java.util.Map.of(), true, true, false, false);
            ImpulseSnapshotView snap = new ImpulseSnapshotView(
                    new long[] { 4 }, new ImpulseSnapshotView.RelView[] { rel },
                    java.util.Map.of(), java.util.Map.of(), java.util.Map.of());

            // 1. Subop 9 (both_fixpoint_star_masked) across 70 lanes (50 pos + 20 neg)
            List<CounterfactualLaneSpec> lanes = new ArrayList<>(70);
            for (int i = 0; i < 50; i++) {
                lanes.add(CounterfactualLaneSpec.positive(i < 40 ? new long[] { 2L } : new long[0], "p" + i));
            }
            for (int i = 0; i < 20; i++) {
                lanes.add(CounterfactualLaneSpec.negative(new long[] { 1L }, "n" + i));
            }
            MultiLaneBatchResult res = MultiLaneBatchExecutor.execute(snap, 0, 9, new long[] { 0L }, lanes);
            assertEquals(70, res.laneCount());
            assertEquals(2, res.wordCount());
            assertEquals(50, res.positiveCountFor(0L));
            assertEquals(20, res.negativeCountFor(0L));
            assertEquals(50, res.positiveCountFor(2L));
            assertEquals(0, res.negativeCountFor(2L));
            assertEquals(40, res.positiveCountFor(3L));
            assertEquals(0, res.negativeCountFor(3L));

            // 2. Heterogeneous per-lane seeds across N = 65 lanes
            List<CounterfactualLaneSpec> het = new ArrayList<>(65);
            for (int i = 0; i < 65; i++) {
                het.add(new CounterfactualLaneSpec(
                        org.impulsegraph.api.multilane.CounterfactualPolarity.BASELINE,
                        new long[] { (i & 1) == 0 ? 0L : 2L }, new long[0], "h" + i));
            }
            MultiLaneBatchResult hres = MultiLaneBatchExecutor.execute(snap, 0, 7, new long[0], het);
            assertEquals(33, hres.totalCountFor(1L));
            assertEquals(32, hres.totalCountFor(3L));
            assertTrue(hres.isReachedInLane(1L, 64));

            // 3. Boundary counts: N = 0, 1, 64, 128
            for (int nb : new int[] { 0, 1, 64, 128 }) {
                List<CounterfactualLaneSpec> bl = new ArrayList<>(nb);
                for (int i = 0; i < nb; i++) bl.add(CounterfactualLaneSpec.baseline("b" + i));
                MultiLaneBatchResult bres = MultiLaneBatchExecutor.execute(snap, 0, 7, new long[] { 0L }, bl);
                assertEquals(nb, bres.laneCount());
                assertEquals(nb == 0 ? 0 : (nb + 63) / 64, bres.wordCount());
                assertEquals(nb, bres.totalCountFor(1L));
            }

            // 4. Negative error paths
            assertThrows(IllegalArgumentException.class, () -> MultiLaneBatchExecutor.execute(
                    snap, 0, 7, new long[] { 0L }, List.of(CounterfactualLaneSpec.negative(new long[] { 99L }, "bad"))));
            assertThrows(IllegalArgumentException.class, () -> MultiLaneBatchExecutor.execute(
                    snap, 0, 7, new long[] { 99L }, List.of(CounterfactualLaneSpec.baseline("bad"))));
            assertThrows(IllegalArgumentException.class, () -> MultiLaneBatchExecutor.execute(
                    snap, 0, 5, new long[] { 0L }, List.of(CounterfactualLaneSpec.baseline("bad"))));
            assertThrows(IllegalArgumentException.class, () -> MultiLaneBatchExecutor.execute(
                    snap, 9, 7, new long[] { 0L }, List.of(CounterfactualLaneSpec.baseline("bad"))));
        }
    }
}
