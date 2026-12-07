package org.impulsegraph.storage.stats;

import org.impulsegraph.api.RelationSnapshot;
import org.impulsegraph.api.bitset.ImpulseBitSet;
import org.impulsegraph.api.bitset.OffHeapBitSet;
import org.impulsegraph.api.memory.OffHeapArena;
import org.impulsegraph.api.memory.OffHeapSlice;
import org.impulsegraph.api.stats.RelationStatistics;
import org.impulsegraph.api.stats.RelationStatistics.Multiplicity;

import java.util.Arrays;

/**
 * Calculator that computes structural graph statistics, multiplicity, in/out
 * degrees, and supernode identification.
 */
public class RelationStatisticsCalculator {

	public static final double DEFAULT_SUPERNODE_ZSCORE_THRESHOLD = 3.0;

	public static RelationStatistics calculate(RelationSnapshot snapshot) {
		return calculate(snapshot, null, DEFAULT_SUPERNODE_ZSCORE_THRESHOLD);
	}

	public static RelationStatistics calculate(RelationSnapshot snapshot, OffHeapArena arena,
			double supernodeZScoreThreshold) {
		if (snapshot == null)
			return null;

		int nodeCount = snapshot.getNodeCount();
		int edgeCount = (int) snapshot.getEdgeCount();

		if (nodeCount == 0) {
			ImpulseBitSet emptyBitSet = (arena != null) ? new OffHeapBitSet(arena, 0) : OffHeapBitSet.heapBacked(0);
			return new RelationStatistics(0, 0, 0, 0, 0.0, 0.0, 0, 0, 0, 0.0, emptyBitSet, Multiplicity.MANY_TO_MANY, 0,
					0.0, true, true, true);
		}

		int targetNodeCount;
		if (snapshot instanceof org.impulsegraph.storage.csr.RelationSnapshot csrRel) {
			targetNodeCount = csrRel.getTargetNodeCount();
		} else {
			int cscCnt = snapshot.getCscNodeCount();
			targetNodeCount = cscCnt > 0 ? cscCnt : nodeCount;
		}

		OffHeapSlice rowOffsets = snapshot.getRowOffsetsSegment();
		int[] outDegrees = new int[nodeCount];
		int[] inDegrees = new int[Math.max(0, targetNodeCount)];

		int uniqueSourceNodes = 0;
		int maxOutDegree = 0;

		int offW = (snapshot.getEdgeIndexWidth() == 8) ? 8 : 4;
		if (rowOffsets != null && !rowOffsets.isNull() && rowOffsets.byteSize() >= ((long) nodeCount + 1L) * offW) {
			long currentOffset = snapshot.readEdgeIndex(rowOffsets, 0L);
			for (int i = 0; i < nodeCount; i++) {
				long nextOffset = snapshot.readEdgeIndex(rowOffsets, i + 1L);
				int deg = (int) Math.max(0L, nextOffset - currentOffset);
				outDegrees[i] = deg;
				if (deg > 0) {
					uniqueSourceNodes++;
				}
				if (deg > maxOutDegree) {
					maxOutDegree = deg;
				}
				currentOffset = nextOffset;
			}
		} else if (snapshot.isFlatForward()) {
			for (int i = 0; i < nodeCount; i++) {
				int deg = snapshot.getDegree(i);
				outDegrees[i] = deg;
				if (deg > 0) {
					uniqueSourceNodes++;
				}
				if (deg > maxOutDegree) {
					maxOutDegree = deg;
				}
			}
		}

		// Compute In-Degrees from column targets using target domain cardinality and
		// strict little-endian width-aware decoding.
		OffHeapSlice colTargets = snapshot.getColumnTargetsSegment();
		int maxInDegree = 0;
		int tgtW = (snapshot.getNodeIdWidth() == 2) ? 2 : (snapshot.getNodeIdWidth() == 8 ? 8 : 4);
		if (colTargets != null && !colTargets.isNull() && edgeCount > 0 && inDegrees.length > 0) {
			long totalSlots = colTargets.byteSize() / tgtW;
			long scanCount = snapshot.isFlatForward()
					? Math.min(nodeCount, totalSlots)
					: Math.min(edgeCount, totalSlots);
			for (long e = 0; e < scanCount; e++) {
				int tgt = snapshot.readNodeId(colTargets, e);
				if (snapshot.isFlatForward() && org.impulsegraph.storage.csr.RelationSnapshot.isSentinelNodeId(tgt,
						snapshot.getNodeIdWidth())) {
					continue;
				}
				if (tgt >= 0 && tgt < inDegrees.length) {
					inDegrees[tgt]++;
					if (inDegrees[tgt] > maxInDegree) {
						maxInDegree = inDegrees[tgt];
					}
				}
			}
		}

		double avgOutDegree = nodeCount > 0 ? (double) edgeCount / nodeCount : 0.0;
		double avgInDegree = targetNodeCount > 0 ? (double) edgeCount / targetNodeCount : 0.0;

		double sumSquaredDiffs = 0.0;
		for (int deg : outDegrees) {
			double diff = deg - avgOutDegree;
			sumSquaredDiffs += diff * diff;
		}
		double stdDevDegree = Math.sqrt(sumSquaredDiffs / nodeCount);

		// Percentiles
		int[] sortedDegrees = outDegrees.clone();
		Arrays.sort(sortedDegrees);

		int p50Degree = sortedDegrees[(int) (nodeCount * 0.50)];
		int p90Degree = sortedDegrees[Math.min(nodeCount - 1, (int) (nodeCount * 0.90))];
		int p99Degree = sortedDegrees[Math.min(nodeCount - 1, (int) (nodeCount * 0.99))];

		double sparsity = (double) uniqueSourceNodes / nodeCount;

		// Supernode detection
		double supernodeCutoff = avgOutDegree + (supernodeZScoreThreshold * stdDevDegree);
		double effectiveCutoff = Math.max(supernodeCutoff, 10.0);

		OffHeapBitSet supernodeBs = (arena != null)
				? new OffHeapBitSet(arena, nodeCount)
				: OffHeapBitSet.heapBacked(nodeCount);
		for (int i = 0; i < nodeCount; i++) {
			if (outDegrees[i] >= effectiveCutoff) {
				supernodeBs.set(i);
			}
		}

		// Multiplicity Classification
		Multiplicity multiplicity;
		if (maxOutDegree <= 1 && maxInDegree <= 1) {
			multiplicity = Multiplicity.ONE_TO_ONE;
		} else if (maxOutDegree <= 1) {
			multiplicity = Multiplicity.MANY_TO_ONE;
		} else if (maxInDegree <= 1) {
			multiplicity = Multiplicity.ONE_TO_MANY;
		} else {
			multiplicity = Multiplicity.MANY_TO_MANY;
		}

		return new RelationStatistics(nodeCount, edgeCount, uniqueSourceNodes, maxOutDegree, avgOutDegree, stdDevDegree,
				p50Degree, p90Degree, p99Degree, sparsity, supernodeBs, multiplicity, maxInDegree, avgInDegree, false,
				false, false);
	}
}
