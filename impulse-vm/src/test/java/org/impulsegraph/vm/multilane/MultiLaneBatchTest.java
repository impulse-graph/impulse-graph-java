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
}
