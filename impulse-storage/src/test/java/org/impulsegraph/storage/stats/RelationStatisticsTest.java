package org.impulsegraph.storage.stats;

import org.impulsegraph.api.memory.OffHeapArena;
import org.impulsegraph.api.memory.OffHeapSlice;
import org.impulsegraph.api.stats.GraphStatistics;
import org.impulsegraph.api.stats.RelationStatistics;
import org.impulsegraph.storage.csr.GraphSnapshot;
import org.impulsegraph.storage.csr.RelationSnapshot;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

public class RelationStatisticsTest {

	@Test
	@DisplayName("Verify accuracy of supernode detection, percentiles, and degree metrics on skewed graph")
	public void testRelationStatisticsCalculation() {
		try (OffHeapArena arena = OffHeapArena.ofShared()) {
			int nodeCount = 100;
			// Node 0 has 50 edges; nodes 1..99 have 1 edge each
			int totalEdges = 50 + 99; // 149

			OffHeapSlice offsets = arena.allocate((long) (nodeCount + 1) * 4);
			OffHeapSlice targets = arena.allocate((long) totalEdges * 4);

			int currentOffset = 0;
			offsets.setIntAtIndexLE(0, currentOffset);

			// Node 0: 50 edges to node 1..50
			for (int i = 0; i < 50; i++) {
				targets.setIntAtIndexLE(currentOffset + i, i + 1);
			}
			currentOffset += 50;
			offsets.setIntAtIndexLE(1, currentOffset);

			// Nodes 1..99: 1 edge to node 0
			for (int i = 1; i < nodeCount; i++) {
				targets.setIntAtIndexLE(currentOffset, 0);
				currentOffset += 1;
				offsets.setIntAtIndexLE(i + 1, currentOffset);
			}

			RelationSnapshot snapshot = new RelationSnapshot(arena, nodeCount, totalEdges, offsets, targets);
			RelationStatistics stats = snapshot.getStatistics();

			assertNotNull(stats);
			assertEquals(nodeCount, stats.getNodeCount());
			assertEquals(totalEdges, stats.getEdgeCount());
			assertEquals(nodeCount, stats.getUniqueSourceNodes()); // all 100 nodes have > 0 degree
			assertEquals(50, stats.getMaxDegree());
			assertEquals(1.49, stats.getAvgDegree(), 0.001);

			// Percentiles: 99 nodes have degree 1, 1 node has degree 50
			assertEquals(1, stats.getP50Degree());
			assertEquals(1, stats.getP90Degree());
			assertEquals(50, stats.getP99Degree());

			// Supernode detection
			assertTrue(stats.isSupernode(0), "Node 0 (degree 50) should be classified as supernode");
			assertFalse(stats.isSupernode(1), "Node 1 (degree 1) should NOT be classified as supernode");
		}
	}

	@Test
	@DisplayName("Verify GraphStatistics aggregates multiple relation snapshots correctly")
	public void testGraphStatisticsAggregation() {
		try (OffHeapArena arena = OffHeapArena.ofShared()) {
			OffHeapSlice u2gOffsets = arena.allocate(12);
			u2gOffsets.copyFromIntArrayLE(new int[]{0, 2, 4}, 0, 0L, 3);
			OffHeapSlice u2gTargets = arena.allocate(16);
			u2gTargets.copyFromIntArrayLE(new int[]{10, 20, 30, 40}, 0, 0L, 4);
			RelationSnapshot rel1 = new RelationSnapshot(arena, 2, 4, u2gOffsets, u2gTargets);

			GraphSnapshot graphSnapshot = new GraphSnapshot(arena, Map.of("userToGroup", rel1));
			GraphStatistics graphStats = graphSnapshot.getGraphStatistics();

			assertNotNull(graphStats);
			RelationStatistics relStats = graphStats.getRelationStatistics("userToGroup");
			assertNotNull(relStats);
			assertEquals(2, relStats.getNodeCount());
			assertEquals(4, relStats.getEdgeCount());
		}
	}
}
