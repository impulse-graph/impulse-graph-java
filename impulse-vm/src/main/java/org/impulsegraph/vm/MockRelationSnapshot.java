package org.impulsegraph.vm;

import org.impulsegraph.api.RelationSnapshot;
import org.impulsegraph.api.bitset.ImpulseBitSet;
import org.impulsegraph.api.memory.OffHeapArena;
import org.impulsegraph.api.memory.OffHeapSlice;
import java.util.List;

public class MockRelationSnapshot implements RelationSnapshot {
	private final int nodeCount;
	private final long edgeCount;
	private int relationId = 0;
	private final OffHeapSlice rowOffsets;
	private final OffHeapSlice colTargets;
	private OffHeapSlice cscRowOffsets;
	private OffHeapSlice cscColTargets;

	public MockRelationSnapshot(OffHeapArena arena, int nodeCount, long edgeCount, int[] offsets, int[] targets) {
		this.nodeCount = nodeCount;
		this.edgeCount = edgeCount;
		this.rowOffsets = arena.allocate((long) offsets.length * 4L, 4L);
		this.rowOffsets.copyFromIntArrayLE(offsets, 0, 0L, offsets.length);
		this.colTargets = arena.allocate((long) targets.length * 4L, 4L);
		this.colTargets.copyFromIntArrayLE(targets, 0, 0L, targets.length);
		this.cscRowOffsets = this.rowOffsets;
		this.cscColTargets = this.colTargets;
	}

	public void setRelationId(int relationId) {
		this.relationId = relationId;
	}

	@Override
	public int getRelationId() {
		return relationId;
	}

	public void setCsc(OffHeapSlice cscRowOffsets, OffHeapSlice cscColTargets) {
		this.cscRowOffsets = cscRowOffsets;
		this.cscColTargets = cscColTargets;
	}

	@Override
	public long getEdgeCount() {
		return edgeCount;
	}

	@Override
	public OffHeapSlice getRowOffsetsSegment() {
		return rowOffsets;
	}

	@Override
	public OffHeapSlice getColumnTargetsSegment() {
		return colTargets;
	}

	@Override
	public OffHeapSlice getCscColumnTargetsSegment() {
		return cscColTargets;
	}

	@Override
	public OffHeapSlice getCscRowOffsetsSegment() {
		return cscRowOffsets;
	}

	@Override
	public boolean hasCsc() {
		return cscRowOffsets != null && !cscRowOffsets.isNull();
	}

	@Override
	public boolean hasCsr() {
		return rowOffsets != null && !rowOffsets.isNull();
	}

	@Override
	public int getNodeCount() {
		return nodeCount;
	}

	@Override
	public int getCscNodeCount() {
		if (cscRowOffsets != null && !cscRowOffsets.isNull() && cscRowOffsets.byteSize() >= 4L) {
			return Math.max(0, (int) (cscRowOffsets.byteSize() / 4L) - 1);
		}
		return nodeCount;
	}

	@Override
	public int getDegree(int nodeId) {
		if (rowOffsets == null || rowOffsets.isNull() || nodeId < 0 || nodeId >= nodeCount)
			return 0;
		int start = rowOffsets.getIntAtIndexLE(nodeId);
		int end = rowOffsets.getIntAtIndexLE(nodeId + 1);
		return Math.max(0, end - start);
	}

	@Override
	public int getInDegree(int nodeId) {
		if (cscRowOffsets == null || cscRowOffsets.isNull())
			return 0;
		int cscNodeCount = Math.max(0, (int) (cscRowOffsets.byteSize() / 4L) - 1);
		if (nodeId < 0 || nodeId >= cscNodeCount)
			return 0;
		int start = cscRowOffsets.getIntAtIndexLE(nodeId);
		int end = cscRowOffsets.getIntAtIndexLE(nodeId + 1);
		return Math.max(0, end - start);
	}

	@Override
	public int[] getTargets(int nodeId) {
		if (rowOffsets == null || colTargets == null || nodeId < 0 || nodeId >= nodeCount)
			return new int[0];
		int start = rowOffsets.getIntAtIndexLE(nodeId);
		int end = rowOffsets.getIntAtIndexLE(nodeId + 1);
		int len = Math.max(0, end - start);
		int[] out = new int[len];
		for (int i = 0; i < len; i++) {
			out[i] = colTargets.getIntAtIndexLE(start + i);
		}
		return out;
	}

	@Override
	public int getTargetAt(int nodeId, int index) {
		if (rowOffsets == null || colTargets == null || nodeId < 0 || nodeId >= nodeCount || index < 0)
			return -1;
		int start = rowOffsets.getIntAtIndexLE(nodeId);
		int end = rowOffsets.getIntAtIndexLE(nodeId + 1);
		if (start + index >= end)
			return -1;
		return colTargets.getIntAtIndexLE(start + index);
	}

	@Override
	public void copyTargetsSimd(int nodeId, ImpulseBitSet frontier) {
		if (rowOffsets == null || colTargets == null || nodeId < 0 || nodeId >= nodeCount)
			return;
		int start = rowOffsets.getIntAtIndexLE(nodeId);
		int end = rowOffsets.getIntAtIndexLE(nodeId + 1);
		for (int i = start; i < end; i++) {
			int target = colTargets.getIntAtIndexLE(i);
			frontier.set(target);
		}
	}

	@Override
	public void copyInTargetsSimd(int nodeId, ImpulseBitSet frontier) {
		if (cscRowOffsets == null || cscColTargets == null)
			return;
		int cscNodeCount = Math.max(0, (int) (cscRowOffsets.byteSize() / 4L) - 1);
		if (nodeId < 0 || nodeId >= cscNodeCount)
			return;
		int start = cscRowOffsets.getIntAtIndexLE(nodeId);
		int end = cscRowOffsets.getIntAtIndexLE(nodeId + 1);
		for (int i = start; i < end; i++) {
			int target = cscColTargets.getIntAtIndexLE(i);
			frontier.set(target);
		}
	}

	@Override
	public void copyTargetsSimdFilteredFloat(int nodeId, OffHeapSlice attrSegment, float threshold, byte cmpOp,
			ImpulseBitSet outBs) {
	}

	@Override
	public List<OffHeapSlice> getAttributeSegments() {
		return List.of();
	}

	@Override
	public org.impulsegraph.api.stats.RelationStatistics getStatistics() {
		return null;
	}

	@Override
	public long readEdgeIndex(OffHeapSlice segment, long nodeId) {
		return Integer.toUnsignedLong(segment.getIntAtIndexLE(nodeId));
	}

	@Override
	public int readNodeId(OffHeapSlice segment, long index) {
		return segment.getIntAtIndexLE(index);
	}

	@Override
	public int readSrcNodeId(OffHeapSlice segment, long index) {
		return segment.getIntAtIndexLE(index);
	}

	@Override
	public byte getSrcNodeIdWidth() {
		return 4;
	}

	@Override
	public byte getNodeIdWidth() {
		return 4;
	}

	@Override
	public byte getEdgeIndexWidth() {
		return 4;
	}
}
