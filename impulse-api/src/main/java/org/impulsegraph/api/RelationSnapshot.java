package org.impulsegraph.api;

import java.util.List;
import org.impulsegraph.api.bitset.ImpulseBitSet;
import org.impulsegraph.api.memory.OffHeapSlice;
import org.impulsegraph.api.meta.AttributeMeta;

/**
 * Read-only interface for a relation's physical memory layout.
 */
public interface RelationSnapshot {

	byte CMP_GT = 0x01;
	byte CMP_GTE = 0x02;
	byte CMP_LT = 0x03;
	byte CMP_LTE = 0x04;
	byte CMP_EQ = 0x05;
	byte CMP_NEQ = 0x06;

	long getEdgeCount();
	OffHeapSlice getRowOffsetsSegment();
	OffHeapSlice getColumnTargetsSegment();
	OffHeapSlice getCscColumnTargetsSegment();
	OffHeapSlice getCscRowOffsetsSegment();
	default OffHeapSlice getCscEdgeIdsSegment() {
		return OffHeapSlice.NULL;
	}
	boolean hasCsc();
	boolean hasCsr();
	default boolean hasCoo() {
		return false;
	}
	default OffHeapSlice getCooSrcSegment() {
		return OffHeapSlice.NULL;
	}
	default OffHeapSlice getCooTgtSegment() {
		return OffHeapSlice.NULL;
	}
	default OffHeapSlice getCooEdgeIdsSegment() {
		return OffHeapSlice.NULL;
	}
	default byte getCooOrder() {
		return 0;
	}
	int getNodeCount();
	default int getCscNodeCount() {
		OffHeapSlice cscOff = getCscRowOffsetsSegment();
		if (cscOff == null || cscOff.isNull()) {
			return 0;
		}
		int width = getEdgeIndexWidth();
		if (width != 4 && width != 8) {
			throw new IllegalStateException("Invalid edgeIndexWidth (must be 4 or 8): " + width);
		}
		if (cscOff.byteSize() < width) {
			return 0;
		}
		return Math.toIntExact(cscOff.byteSize() / width - 1);
	}
	int getDegree(int nodeId);
	int getInDegree(int nodeId);
	int[] getTargets(int nodeId);
	default int getTargetAt(int nodeId, int index) {
		int[] targets = getTargets(nodeId);
		return (targets != null && index >= 0 && index < targets.length) ? targets[index] : -1;
	}
	default int[] getInTargets(int nodeId) {
		return new int[0];
	}
	default int getRelationId() {
		return -1;
	}
	default int getSrcDomainId() {
		return 0;
	}
	default int getTgtDomainId() {
		return 0;
	}
	default boolean isVirtual() {
		return false;
	}
	default byte getEncodingId() {
		return 0;
	}
	default long getSectionFeatures() {
		return 0L;
	}
	default int[] getComponentIds() {
		return new int[0];
	}
	default List<AttributeMeta> getAttributeMetas() {
		return List.of();
	}
	default boolean isFlatForward() {
		return false;
	}
	default boolean isFlatReverse() {
		return false;
	}
	void copyTargetsSimd(int nodeId, ImpulseBitSet frontier);
	void copyInTargetsSimd(int nodeId, ImpulseBitSet frontier);
	void copyTargetsSimdFilteredFloat(int nodeId, OffHeapSlice attrSegment, float threshold, byte cmpOp,
			ImpulseBitSet outBs);
	java.util.List<OffHeapSlice> getAttributeSegments();
	org.impulsegraph.api.stats.RelationStatistics getStatistics();
	long readEdgeIndex(OffHeapSlice segment, long nodeId);
	int readNodeId(OffHeapSlice segment, long index);
	int readSrcNodeId(OffHeapSlice segment, long index);
	byte getSrcNodeIdWidth();
	byte getNodeIdWidth();
	byte getEdgeIndexWidth();
}
