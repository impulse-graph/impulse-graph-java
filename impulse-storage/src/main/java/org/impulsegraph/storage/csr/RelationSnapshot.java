package org.impulsegraph.storage.csr;

import org.impulsegraph.api.bitset.ImpulseBitSet;
import org.impulsegraph.api.bitset.OffHeapBitSet;
import org.impulsegraph.api.memory.OffHeapArena;
import org.impulsegraph.api.memory.OffHeapSlice;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * High-performance off-heap CSR relation snapshot container holding edge
 * targets for a single relation. Backed by {@link OffHeapArena} and strictly
 * little-endian {@link OffHeapSlice}s.
 */
public class RelationSnapshot implements org.impulsegraph.api.RelationSnapshot, AutoCloseable {

	private final OffHeapArena arena;
	private volatile boolean ownsArena = true;
	private final AtomicBoolean closed = new AtomicBoolean(false);
	private final long nodeCount;
	private final int edgeCount;
	private final OffHeapSlice rowOffsetsSegment;
	private final OffHeapSlice columnTargetsSegment;
	private final int[] rowOffsetsData;
	private final int[] columnIndicesData;
	private final byte srcNodeIdWidth;
	private final byte nodeIdWidth;
	private final byte edgeIndexWidth;

	public RelationSnapshot(OffHeapArena arena, int nodeCount, int edgeCount, int[] rowOffsetsData,
			int[] columnIndicesData) {
		this.arena = Objects.requireNonNull(arena, "arena must not be null");
		this.nodeCount = nodeCount;
		this.edgeCount = edgeCount;
		this.rowOffsetsData = Objects.requireNonNull(rowOffsetsData, "rowOffsetsData must not be null");
		this.columnIndicesData = Objects.requireNonNull(columnIndicesData, "columnIndicesData must not be null");
		this.srcNodeIdWidth = 4;
		this.nodeIdWidth = 4;
		this.edgeIndexWidth = 4;

		// Allocate off-heap memory segments for row offsets and column targets (strict
		// little-endian)
		this.rowOffsetsSegment = arena.allocate((long) rowOffsetsData.length * 4L, 4L);
		if (rowOffsetsData.length > 0) {
			rowOffsetsSegment.copyFromIntArrayLE(rowOffsetsData, 0, 0L, rowOffsetsData.length);
		}

		this.columnTargetsSegment = arena.allocate((long) columnIndicesData.length * 4L, 4L);
		if (columnIndicesData.length > 0) {
			columnTargetsSegment.copyFromIntArrayLE(columnIndicesData, 0, 0L, columnIndicesData.length);
		}
	}

	private final java.util.List<OffHeapSlice> attributeSegments = new java.util.ArrayList<>();
	private final java.util.List<OffHeapSlice> validitySegments = new java.util.ArrayList<>();
	private final java.util.List<OffHeapSlice> offsetsSegments = new java.util.ArrayList<>();
	private final java.util.List<BinarySnapshotLoader.LoadedAttribute> loadedAttributes = new java.util.ArrayList<>();
	private final java.util.List<String> attributeNames = new java.util.ArrayList<>();
	private final java.util.List<Byte> attributeTypeCodes = new java.util.ArrayList<>();
	private long targetNodeCount = -1L;
	private int relationId = -1;
	private int srcDomainId = 0;
	private int tgtDomainId = 0;
	private byte encodingId = 0;
	private long sectionFeatures = 0L;
	private int[] componentIds = new int[0];
	private RelationSnapshot[] componentRelations = new RelationSnapshot[0];
	private OffHeapSlice cscEdgeIdsSegment = OffHeapSlice.NULL;
	private OffHeapSlice cooSrcSegment = OffHeapSlice.NULL;
	private OffHeapSlice cooTgtSegment = OffHeapSlice.NULL;
	private OffHeapSlice cooEdgeIdsSegment = OffHeapSlice.NULL;
	private byte cooOrder = 0;
	private boolean hasCooFlag = false;
	private java.util.List<org.impulsegraph.api.meta.AttributeMeta> cachedAttributeMetas = java.util.List.of();

	public RelationSnapshot(OffHeapArena arena, int nodeCount, int edgeCount, OffHeapSlice rowOffsetsSegment,
			OffHeapSlice columnTargetsSegment, java.util.List<OffHeapSlice> attributeSegments) {
		this(arena, nodeCount, edgeCount, rowOffsetsSegment, columnTargetsSegment, OffHeapSlice.NULL, OffHeapSlice.NULL,
				attributeSegments, java.util.Collections.emptyList(), (byte) 4, (byte) 4);
	}

	public RelationSnapshot(OffHeapArena arena, int nodeCount, int edgeCount, OffHeapSlice rowOffsetsSegment,
			OffHeapSlice columnTargetsSegment) {
		this(arena, nodeCount, edgeCount, rowOffsetsSegment, columnTargetsSegment, java.util.Collections.emptyList());
	}

	public void setAttributeNames(java.util.List<String> names) {
		this.attributeNames.clear();
		if (names != null)
			this.attributeNames.addAll(names);
	}

	public void setAttributeTypeCodes(java.util.List<Byte> typeCodes) {
		this.attributeTypeCodes.clear();
		if (typeCodes != null)
			this.attributeTypeCodes.addAll(typeCodes);
	}

	public String getAttributeName(int index) {
		return (index >= 0 && index < attributeNames.size()) ? attributeNames.get(index) : null;
	}

	public byte getAttributeTypeCode(int index) {
		return (index >= 0 && index < attributeTypeCodes.size()) ? attributeTypeCodes.get(index) : (byte) 0;
	}

	public void setTargetNodeCount(long targetNodeCount) {
		this.targetNodeCount = targetNodeCount;
	}

	public long getTargetNodeCountLong() {
		if (targetNodeCount >= 0L) {
			return targetNodeCount;
		}
		int cscCnt = getCscNodeCountFromTopology();
		return cscCnt > 0 ? cscCnt : nodeCount;
	}

	public int getTargetNodeCount() {
		return Math.toIntExact(getTargetNodeCountLong());
	}

	public void setCatalogMetadata(int relationId, int srcDomainId, int tgtDomainId, byte encodingId,
			long sectionFeatures, int[] componentIds) {
		this.relationId = relationId;
		this.srcDomainId = srcDomainId;
		this.tgtDomainId = tgtDomainId;
		this.encodingId = encodingId;
		this.sectionFeatures = sectionFeatures;
		this.componentIds = componentIds != null ? componentIds.clone() : new int[0];
	}

	public void setCscEdgeIdsSegment(OffHeapSlice cscEdgeIdsSegment) {
		this.cscEdgeIdsSegment = cscEdgeIdsSegment != null ? cscEdgeIdsSegment : OffHeapSlice.NULL;
	}

	@Override
	public OffHeapSlice getCscEdgeIdsSegment() {
		return cscEdgeIdsSegment;
	}

	/**
	 * Reads the canonical CSR edge ID corresponding to CSC position {@code cscPos}
	 * directly from the off-heap {@code cscEdgeIdsSegment} in O(1) with zero heap
	 * allocation. Returns {@code -1L} if no CSC-to-CSR edge ID array is present or
	 * {@code cscPos} is out of bounds.
	 */
	public long readCscEdgeId(long cscPos) {
		if (cscPos < 0L || cscEdgeIdsSegment == null || cscEdgeIdsSegment.isNull()) {
			return -1L;
		}
		int offW = offsetWidthBytes();
		if (cscPos >= cscEdgeIdsSegment.byteSize() / offW) {
			return -1L;
		}
		return readEdgeIndex(cscEdgeIdsSegment, cscPos);
	}

	public void setCooSegments(OffHeapSlice cooSrcSegment, OffHeapSlice cooTgtSegment, OffHeapSlice cooEdgeIdsSegment,
			byte cooOrder) {
		this.cooSrcSegment = cooSrcSegment != null ? cooSrcSegment : OffHeapSlice.NULL;
		this.cooTgtSegment = cooTgtSegment != null ? cooTgtSegment : OffHeapSlice.NULL;
		this.cooEdgeIdsSegment = cooEdgeIdsSegment != null ? cooEdgeIdsSegment : OffHeapSlice.NULL;
		this.cooOrder = cooOrder;
		this.hasCooFlag = true;
	}

	@Override
	public boolean hasCoo() {
		return hasCooFlag || (cooSrcSegment != null && !cooSrcSegment.isNull() && cooSrcSegment.byteSize() > 0
				&& cooTgtSegment != null && !cooTgtSegment.isNull() && cooTgtSegment.byteSize() > 0);
	}

	@Override
	public OffHeapSlice getCooSrcSegment() {
		return cooSrcSegment;
	}

	@Override
	public OffHeapSlice getCooTgtSegment() {
		return cooTgtSegment;
	}

	@Override
	public OffHeapSlice getCooEdgeIdsSegment() {
		return cooEdgeIdsSegment;
	}

	@Override
	public byte getCooOrder() {
		return cooOrder;
	}

	public void setLoadedAttributes(java.util.List<BinarySnapshotLoader.LoadedAttribute> attrs,
			java.util.List<OffHeapSlice> attrOffsets) {
		this.loadedAttributes.clear();
		if (attrs != null && !attrs.isEmpty()) {
			this.loadedAttributes.addAll(attrs);
			java.util.List<org.impulsegraph.api.meta.AttributeMeta> metas = new java.util.ArrayList<>(attrs.size());
			for (BinarySnapshotLoader.LoadedAttribute attr : attrs) {
				metas.add(attr.toAttributeMeta());
			}
			this.cachedAttributeMetas = java.util.Collections.unmodifiableList(metas);
		} else {
			this.cachedAttributeMetas = java.util.List.of();
		}
		this.offsetsSegments.clear();
		if (attrOffsets != null) {
			this.offsetsSegments.addAll(attrOffsets);
		}
	}

	public java.util.List<BinarySnapshotLoader.LoadedAttribute> getLoadedAttributes() {
		return java.util.Collections.unmodifiableList(loadedAttributes);
	}

	@Override
	public java.util.List<org.impulsegraph.api.meta.AttributeMeta> getAttributeMetas() {
		return cachedAttributeMetas;
	}

	public java.util.List<OffHeapSlice> getOffsetsSegments() {
		return java.util.Collections.unmodifiableList(offsetsSegments);
	}

	public java.util.List<OffHeapSlice> getAttributeOffsetsSegments() {
		return getOffsetsSegments();
	}

	@Override
	public int[] getComponentIds() {
		return componentIds.clone();
	}

	public void setComponentRelations(RelationSnapshot[] componentRelations) {
		this.componentRelations = componentRelations != null ? componentRelations.clone() : new RelationSnapshot[0];
	}

	public RelationSnapshot[] getComponentRelations() {
		return componentRelations;
	}

	@Override
	public int getRelationId() {
		return relationId;
	}

	@Override
	public int getSrcDomainId() {
		return srcDomainId;
	}

	@Override
	public int getTgtDomainId() {
		return tgtDomainId;
	}

	@Override
	public byte getEncodingId() {
		return encodingId;
	}

	@Override
	public long getSectionFeatures() {
		return sectionFeatures;
	}

	@Override
	public boolean isVirtual() {
		return (sectionFeatures & 0x04L) != 0L && (componentRelations.length > 0 || componentIds.length > 0);
	}

	@Override
	public boolean isFlatForward() {
		return !isVirtual() && rowOffsetsData == null
				&& (rowOffsetsSegment == null || rowOffsetsSegment.isNull() || rowOffsetsSegment.byteSize() == 0)
				&& columnTargetsSegment != null && !columnTargetsSegment.isNull()
				&& columnTargetsSegment.byteSize() > 0;
	}

	@Override
	public boolean isFlatReverse() {
		return !isVirtual()
				&& (cscRowOffsetsSegment == null || cscRowOffsetsSegment.isNull()
						|| cscRowOffsetsSegment.byteSize() == 0)
				&& cscColumnTargetsSegment != null && !cscColumnTargetsSegment.isNull()
				&& cscColumnTargetsSegment.byteSize() > 0;
	}

	public void setOwnsArena(boolean ownsArena) {
		this.ownsArena = ownsArena;
	}

	public static boolean isSentinelNodeId(int rawId, byte widthBytes) {
		return (widthBytes == 2) ? (rawId == 0xFFFF) : (rawId == -1);
	}

	public static boolean isSentinelNodeId(long rawId, byte widthBytes) {
		return switch (widthBytes) {
			case 2 -> rawId == 0xFFFFL;
			case 8 -> rawId == -1L;
			default -> rawId == 0xFFFFFFFFL;
		};
	}

	private int getCscNodeCountFromTopology() {
		if (isVirtual() && componentRelations.length > 0) {
			return componentRelations[0].getCscNodeCount();
		}
		int cscFromOffsets = org.impulsegraph.api.RelationSnapshot.super.getCscNodeCount();
		if (cscFromOffsets > 0) {
			return cscFromOffsets;
		}
		if (isFlatReverse()) {
			int w = idWidthBytes(srcNodeIdWidth);
			return (int) (cscColumnTargetsSegment.byteSize() / w);
		}
		return 0;
	}

	@Override
	public int getCscNodeCount() {
		if (targetNodeCount > 0L) {
			return Math.toIntExact(targetNodeCount);
		}
		return getCscNodeCountFromTopology();
	}

	public int findAttributeIndex(String name) {
		if (name == null)
			return -1;
		for (int i = 0; i < attributeNames.size(); i++) {
			if (attributeNames.get(i).equalsIgnoreCase(name))
				return i;
		}
		String suffix = "." + name.toLowerCase();
		for (int i = 0; i < attributeNames.size(); i++) {
			if (attributeNames.get(i).toLowerCase().endsWith(suffix))
				return i;
		}
		return -1;
	}

	public RelationSnapshot(OffHeapArena arena, int nodeCount, int edgeCount, OffHeapSlice rowOffsetsSegment,
			OffHeapSlice columnTargetsSegment, OffHeapSlice cscRowOffsetsSegment, OffHeapSlice cscColumnTargetsSegment,
			java.util.List<OffHeapSlice> attributeSegments, java.util.List<OffHeapSlice> validitySegments,
			byte nodeIdWidth, byte edgeIndexWidth) {
		this(arena, nodeCount, edgeCount, rowOffsetsSegment, columnTargetsSegment, cscRowOffsetsSegment,
				cscColumnTargetsSegment, attributeSegments, validitySegments, nodeIdWidth, nodeIdWidth, edgeIndexWidth);
	}

	public RelationSnapshot(OffHeapArena arena, int nodeCount, int edgeCount, OffHeapSlice rowOffsetsSegment,
			OffHeapSlice columnTargetsSegment, OffHeapSlice cscRowOffsetsSegment, OffHeapSlice cscColumnTargetsSegment,
			java.util.List<OffHeapSlice> attributeSegments, java.util.List<OffHeapSlice> validitySegments,
			byte srcNodeIdWidth, byte dstNodeIdWidth, byte edgeIndexWidth) {
		this(arena, (long) nodeCount, edgeCount, rowOffsetsSegment, columnTargetsSegment, cscRowOffsetsSegment,
				cscColumnTargetsSegment, attributeSegments, validitySegments, srcNodeIdWidth, dstNodeIdWidth,
				edgeIndexWidth);
	}

	public RelationSnapshot(OffHeapArena arena, long nodeCount, int edgeCount, OffHeapSlice rowOffsetsSegment,
			OffHeapSlice columnTargetsSegment, OffHeapSlice cscRowOffsetsSegment, OffHeapSlice cscColumnTargetsSegment,
			java.util.List<OffHeapSlice> attributeSegments, java.util.List<OffHeapSlice> validitySegments,
			byte srcNodeIdWidth, byte dstNodeIdWidth, byte edgeIndexWidth) {
		this.arena = Objects.requireNonNull(arena, "arena must not be null");
		validateNodeIdWidth(srcNodeIdWidth, "srcNodeIdWidth");
		validateNodeIdWidth(dstNodeIdWidth, "dstNodeIdWidth");
		validateEdgeIndexWidth(edgeIndexWidth);
		this.nodeCount = nodeCount;
		this.edgeCount = edgeCount;
		this.rowOffsetsSegment = Objects.requireNonNull(rowOffsetsSegment, "rowOffsetsSegment must not be null");
		this.columnTargetsSegment = Objects.requireNonNull(columnTargetsSegment,
				"columnTargetsSegment must not be null");
		this.cscRowOffsetsSegment = cscRowOffsetsSegment != null ? cscRowOffsetsSegment : OffHeapSlice.NULL;
		this.cscColumnTargetsSegment = cscColumnTargetsSegment != null ? cscColumnTargetsSegment : OffHeapSlice.NULL;
		this.cscPresent = (!this.cscRowOffsetsSegment.isNull()
				&& (!this.cscColumnTargetsSegment.isNull() || edgeCount == 0))
				|| (this.cscRowOffsetsSegment.isNull() && !this.cscColumnTargetsSegment.isNull()
						&& this.cscColumnTargetsSegment.byteSize() > 0);
		this.srcNodeIdWidth = srcNodeIdWidth;
		this.nodeIdWidth = dstNodeIdWidth;
		this.edgeIndexWidth = edgeIndexWidth;
		this.rowOffsetsData = null;
		this.columnIndicesData = null;
		if (attributeSegments != null) {
			this.attributeSegments.addAll(attributeSegments);
		}
		if (validitySegments != null) {
			this.validitySegments.addAll(validitySegments);
		}
	}

	public RelationSnapshot(OffHeapArena arena, int nodeCount, int edgeCount, OffHeapSlice rowOffsetsSegment,
			OffHeapSlice columnTargetsSegment, OffHeapSlice cscRowOffsetsSegment,
			OffHeapSlice cscColumnTargetsSegment) {
		this(arena, nodeCount, edgeCount, rowOffsetsSegment, columnTargetsSegment, cscRowOffsetsSegment,
				cscColumnTargetsSegment, java.util.Collections.emptyList(), java.util.Collections.emptyList(), (byte) 4,
				(byte) 4, (byte) 4);
	}

	private static void validateNodeIdWidth(byte width, String name) {
		if (width != 2 && width != 4 && width != 8) {
			throw new IllegalArgumentException("Invalid " + name + " (must be 2, 4, or 8): " + width);
		}
	}

	private static void validateEdgeIndexWidth(byte width) {
		if (width != 4 && width != 8) {
			throw new IllegalArgumentException("Invalid edgeIndexWidth (must be 4 or 8): " + width);
		}
	}

	public byte getSrcNodeIdWidth() {
		return srcNodeIdWidth;
	}

	public byte getNodeIdWidth() {
		return nodeIdWidth;
	}

	public byte getEdgeIndexWidth() {
		return edgeIndexWidth;
	}

	private boolean cscPresent = false;
	private OffHeapSlice cscRowOffsetsSegment = OffHeapSlice.NULL;
	private OffHeapSlice cscColumnTargetsSegment = OffHeapSlice.NULL;

	public boolean hasCsc() {
		if (isVirtual()) {
			for (RelationSnapshot child : componentRelations) {
				if (child != null && child.hasCsc()) {
					return true;
				}
			}
			return false;
		}
		if (isFlatReverse()) {
			return true;
		}
		return cscPresent && cscRowOffsetsSegment != null && !cscRowOffsetsSegment.isNull()
				&& cscRowOffsetsSegment.byteSize() > 0
				&& ((cscColumnTargetsSegment != null && !cscColumnTargetsSegment.isNull()) || edgeCount == 0);
	}

	public OffHeapSlice getCscRowOffsetsSegment() {
		return cscRowOffsetsSegment;
	}

	public OffHeapSlice getCscColumnTargetsSegment() {
		return cscColumnTargetsSegment;
	}

	public boolean hasCsr() {
		if (isVirtual()) {
			for (RelationSnapshot child : componentRelations) {
				if (child != null && child.hasCsr()) {
					return true;
				}
			}
			return false;
		}
		return (rowOffsetsData != null && rowOffsetsData.length > 0)
				|| (rowOffsetsSegment != null && !rowOffsetsSegment.isNull() && rowOffsetsSegment.byteSize() > 0)
				|| isFlatForward();
	}

	private volatile org.impulsegraph.api.stats.RelationStatistics cachedStats;

	private volatile String metadataJson;

	public void injectMetadata(String metadataJson) {
		this.metadataJson = metadataJson;
	}

	private int extractInt(String json, String key) {
		int idx = json.indexOf(key);
		if (idx == -1)
			return 0;
		idx += key.length();
		while (idx < json.length() && Character.isWhitespace(json.charAt(idx))) {
			idx++;
		}
		int end = idx;
		while (end < json.length() && Character.isDigit(json.charAt(end))) {
			end++;
		}
		if (end == idx)
			return 0;
		try {
			return Integer.parseInt(json.substring(idx, end));
		} catch (NumberFormatException ex) {
			return Integer.MAX_VALUE;
		}
	}

	private org.impulsegraph.api.stats.RelationStatistics parseFromJson(String json) {
		int maxDegree = extractInt(json, "\"max\":");
		int p50 = extractInt(json, "\"p50\":");
		int p90 = extractInt(json, "\"p90\":");
		int p99 = extractInt(json, "\"p99\":");
		int zeroCount = extractInt(json, "\"zero_count\":");

		int ncInt = Math.toIntExact(nodeCount);
		int uniqueSources = Math.max(0, ncInt - zeroCount);
		double avgOut = ncInt > 0 ? (double) edgeCount / ncInt : 0.0;
		double sparsity = ncInt > 0 ? (double) uniqueSources / ncInt : 0.0;

		org.impulsegraph.api.stats.RelationStatistics.Multiplicity multiplicity = org.impulsegraph.api.stats.RelationStatistics.Multiplicity.MANY_TO_MANY;

		if (maxDegree <= 1) {
			multiplicity = org.impulsegraph.api.stats.RelationStatistics.Multiplicity.MANY_TO_ONE;
		}

		return new org.impulsegraph.api.stats.RelationStatistics(ncInt, edgeCount, uniqueSources, maxDegree, avgOut,
				0.0, p50, p90, p99, sparsity, OffHeapBitSet.heapBacked(0), multiplicity, 0, avgOut, false, false,
				false);
	}

	public org.impulsegraph.api.stats.RelationStatistics getStatistics() {
		if (cachedStats == null) {
			synchronized (this) {
				if (cachedStats == null) {
					if (metadataJson != null && !metadataJson.isEmpty()) {
						cachedStats = parseFromJson(metadataJson);
					} else {
						cachedStats = org.impulsegraph.storage.stats.RelationStatisticsCalculator.calculate(this);
					}
				}
			}
		}
		return cachedStats;
	}

	public java.util.List<OffHeapSlice> getAttributeSegments() {
		return attributeSegments;
	}

	public java.util.List<OffHeapSlice> getValiditySegments() {
		return validitySegments;
	}

	public java.util.List<OffHeapSlice> getAttributeValiditySegments() {
		return java.util.Collections.unmodifiableList(validitySegments);
	}

	public long getNodeCountLong() {
		return nodeCount;
	}

	public int getNodeCount() {
		return Math.toIntExact(nodeCount);
	}

	public long getEdgeCount() {
		if (isVirtual() && edgeCount == 0) {
			long total = 0L;
			for (RelationSnapshot child : componentRelations) {
				if (child != null) {
					total += child.getEdgeCount();
				}
			}
			return total;
		}
		return edgeCount;
	}

	private int offsetWidthBytes() {
		if (edgeIndexWidth == 4 || edgeIndexWidth == 8) {
			return edgeIndexWidth;
		}
		throw new IllegalArgumentException("Invalid edgeIndexWidth (must be 4 or 8): " + edgeIndexWidth);
	}

	private static int idWidthBytes(byte width) {
		if (width == 2 || width == 4 || width == 8) {
			return width;
		}
		throw new IllegalArgumentException("Invalid nodeIdWidth (must be 2, 4, or 8): " + width);
	}

	public long readEdgeIndex(OffHeapSlice segment, long nodeId) {
		if (edgeIndexWidth == 8) {
			return segment.getLongAtIndexLE(nodeId);
		}
		if (edgeIndexWidth == 4) {
			return Integer.toUnsignedLong(segment.getIntAtIndexLE(nodeId));
		}
		throw new IllegalArgumentException("Invalid edgeIndexWidth (must be 4 or 8): " + edgeIndexWidth);
	}

	public int readNodeId(OffHeapSlice segment, long index) {
		return readNodeId(segment, index, nodeIdWidth);
	}

	public int readSrcNodeId(OffHeapSlice segment, long index) {
		return readNodeId(segment, index, srcNodeIdWidth);
	}

	public static int readNodeId(OffHeapSlice segment, long index, byte width) {
		if (width == 2) {
			return Short.toUnsignedInt(segment.getShortAtIndexLE(index));
		} else if (width == 4) {
			return segment.getIntAtIndexLE(index);
		} else if (width == 8) {
			long v = segment.getLongAtIndexLE(index);
			if (v != -1L && (v < 0L || v > Integer.MAX_VALUE)) {
				throw new ArithmeticException("64-bit node ID exceeds 32-bit int range: " + Long.toUnsignedString(v));
			}
			return (int) v;
		}
		throw new IllegalArgumentException("Invalid nodeIdWidth (must be 2, 4, or 8): " + width);
	}

	public int[] getRowOffsets() {
		if (rowOffsetsData != null)
			return rowOffsetsData;
		if (rowOffsetsSegment == null || rowOffsetsSegment.isNull())
			return new int[0];
		int offW = offsetWidthBytes();
		long rawCount = rowOffsetsSegment.byteSize() / offW;
		if (rawCount <= 0 || rawCount > Integer.MAX_VALUE)
			return new int[0];
		int numRowOffsets = (int) rawCount;
		int[] arr = new int[numRowOffsets];
		if (offW == 4) {
			rowOffsetsSegment.copyToIntArrayLE(0L, arr, 0, numRowOffsets);
		} else {
			for (int i = 0; i < numRowOffsets; i++)
				arr[i] = (int) readEdgeIndex(rowOffsetsSegment, i);
		}
		return arr;
	}

	public int[] getColumnIndices() {
		if (columnIndicesData != null)
			return columnIndicesData;
		if (columnTargetsSegment == null || columnTargetsSegment.isNull())
			return new int[0];
		int tgtW = idWidthBytes(nodeIdWidth);
		long rawCount = columnTargetsSegment.byteSize() / tgtW;
		if (rawCount <= 0 || rawCount > Integer.MAX_VALUE)
			return new int[0];
		int numCols = (int) rawCount;
		int[] arr = new int[numCols];
		if (tgtW == 4) {
			columnTargetsSegment.copyToIntArrayLE(0L, arr, 0, numCols);
		} else {
			for (int i = 0; i < numCols; i++)
				arr[i] = readNodeId(columnTargetsSegment, i);
		}
		return arr;
	}

	public OffHeapSlice getRowOffsetsSegment() {
		return rowOffsetsSegment;
	}

	public OffHeapSlice getColumnTargetsSegment() {
		return columnTargetsSegment;
	}

	/**
	 * Gets the out-degree for a specific node ID zero-copy directly from off-heap
	 * memory.
	 */
	public int getDegree(int nodeId) {
		if (nodeId < 0 || nodeId >= nodeCount)
			return 0;
		if (isVirtual()) {
			int total = 0;
			for (RelationSnapshot child : componentRelations) {
				if (child != null) {
					total += child.getDegree(nodeId);
				}
			}
			return total;
		}
		if (isFlatForward()) {
			int w = idWidthBytes(nodeIdWidth);
			if (((long) nodeId + 1L) * w > columnTargetsSegment.byteSize()) {
				return 0;
			}
			int t = readNodeId(columnTargetsSegment, nodeId);
			return isSentinelNodeId(t, nodeIdWidth) ? 0 : 1;
		}
		int offW = offsetWidthBytes();
		if (rowOffsetsSegment == null || rowOffsetsSegment.isNull()
				|| ((long) nodeId + 2L) * offW > rowOffsetsSegment.byteSize())
			return 0;
		long start = readEdgeIndex(rowOffsetsSegment, nodeId);
		long end = readEdgeIndex(rowOffsetsSegment, nodeId + 1L);
		if (start < 0 || end <= start || (end - start) > Integer.MAX_VALUE)
			return 0;
		return (int) (end - start);
	}

	/**
	 * Zero-allocation read of the single outgoing target for Flat (1:1 / N:1)
	 * relations, returning {@code -1} when unbound/sentinel/out-of-range.
	 */
	public int getFlatForwardTarget(int nodeId) {
		if (!isFlatForward() || nodeId < 0 || nodeId >= nodeCount || columnTargetsSegment == null
				|| columnTargetsSegment.isNull()) {
			return -1;
		}
		int tgtW = idWidthBytes(nodeIdWidth);
		if (((long) nodeId + 1L) * tgtW > columnTargetsSegment.byteSize()) {
			return -1;
		}
		int t = readNodeId(columnTargetsSegment, nodeId);
		return isSentinelNodeId(t, nodeIdWidth) ? -1 : t;
	}

	/**
	 * Zero-allocation read of the single incoming source for Flat Reverse (1:1 /
	 * 1:N) relations, returning {@code -1} when unbound/sentinel/out-of-range.
	 */
	public int getFlatReverseSource(int nodeId) {
		long cscBound = getTargetNodeCountLong();
		if (!isFlatReverse() || nodeId < 0 || nodeId >= cscBound || cscColumnTargetsSegment == null
				|| cscColumnTargetsSegment.isNull()) {
			return -1;
		}
		int srcW = idWidthBytes(srcNodeIdWidth);
		if (((long) nodeId + 1L) * srcW > cscColumnTargetsSegment.byteSize()) {
			return -1;
		}
		int s = readSrcNodeId(cscColumnTargetsSegment, nodeId);
		return isSentinelNodeId(s, srcNodeIdWidth) ? -1 : s;
	}

	@Override
	public int getTargetAt(int nodeId, int index) {
		if (nodeId < 0 || nodeId >= nodeCount || index < 0) {
			return -1;
		}
		if (isVirtual()) {
			int rem = index;
			for (RelationSnapshot child : componentRelations) {
				if (child != null) {
					int deg = child.getDegree(nodeId);
					if (rem < deg) {
						return child.getTargetAt(nodeId, rem);
					}
					rem -= deg;
				}
			}
			return -1;
		}
		if (isFlatForward()) {
			return index == 0 ? getFlatForwardTarget(nodeId) : -1;
		}
		int offW = offsetWidthBytes();
		int tgtW = idWidthBytes(nodeIdWidth);
		if (rowOffsetsSegment == null || rowOffsetsSegment.isNull()
				|| ((long) nodeId + 2L) * offW > rowOffsetsSegment.byteSize() || columnTargetsSegment == null
				|| columnTargetsSegment.isNull()) {
			return -1;
		}
		long start = readEdgeIndex(rowOffsetsSegment, nodeId);
		long end = readEdgeIndex(rowOffsetsSegment, nodeId + 1L);
		long pos = start + index;
		if (start < 0 || pos >= end || pos >= columnTargetsSegment.byteSize() / tgtW) {
			return -1;
		}
		return readNodeId(columnTargetsSegment, pos);
	}

	/**
	 * Returns the array slice of target node IDs for a specific source node ID
	 * zero-copy from off-heap memory.
	 */
	public int[] getTargets(int nodeId) {
		if (nodeId < 0 || nodeId >= nodeCount)
			return new int[0];
		if (isVirtual()) {
			int total = getDegree(nodeId);
			if (total <= 0) {
				return new int[0];
			}
			int[] out = new int[total];
			int pos = 0;
			for (RelationSnapshot child : componentRelations) {
				if (child != null) {
					int[] sub = child.getTargets(nodeId);
					if (sub.length > 0) {
						System.arraycopy(sub, 0, out, pos, sub.length);
						pos += sub.length;
					}
				}
			}
			return pos == out.length ? out : java.util.Arrays.copyOf(out, pos);
		}
		int tgtW = idWidthBytes(nodeIdWidth);
		if (isFlatForward()) {
			if (((long) nodeId + 1L) * tgtW > columnTargetsSegment.byteSize()) {
				return new int[0];
			}
			int t = readNodeId(columnTargetsSegment, nodeId);
			return isSentinelNodeId(t, nodeIdWidth) ? new int[0] : new int[]{t};
		}
		int offW = offsetWidthBytes();
		if (rowOffsetsSegment == null || rowOffsetsSegment.isNull()
				|| ((long) nodeId + 2L) * offW > rowOffsetsSegment.byteSize() || columnTargetsSegment == null
				|| columnTargetsSegment.isNull())
			return new int[0];
		long start = readEdgeIndex(rowOffsetsSegment, nodeId);
		long end = readEdgeIndex(rowOffsetsSegment, nodeId + 1L);
		if (start < 0 || end <= start || (end - start) > Integer.MAX_VALUE
				|| end > columnTargetsSegment.byteSize() / tgtW)
			return new int[0];
		int len = (int) (end - start);
		int[] targets = new int[len];
		if (tgtW == 4) {
			columnTargetsSegment.copyToIntArrayLE(start * 4L, targets, 0, len);
		} else {
			for (int i = 0; i < len; i++) {
				targets[i] = readNodeId(columnTargetsSegment, start + i);
			}
		}
		return targets;
	}

	/**
	 * Gets the in-degree for a specific destination node ID zero-copy directly from
	 * off-heap memory.
	 */
	public int getInDegree(int nodeId) {
		long cscBound = getTargetNodeCountLong();
		if (nodeId < 0 || nodeId >= cscBound)
			return 0;
		if (isVirtual()) {
			int total = 0;
			for (RelationSnapshot child : componentRelations) {
				if (child != null) {
					total += child.getInDegree(nodeId);
				}
			}
			return total;
		}
		if (isFlatReverse()) {
			int w = idWidthBytes(srcNodeIdWidth);
			if (((long) nodeId + 1L) * w > cscColumnTargetsSegment.byteSize()) {
				return 0;
			}
			int s = readSrcNodeId(cscColumnTargetsSegment, nodeId);
			return isSentinelNodeId(s, srcNodeIdWidth) ? 0 : 1;
		}
		int offW = offsetWidthBytes();
		if (cscRowOffsetsSegment == null || cscRowOffsetsSegment.isNull()
				|| ((long) nodeId + 2L) * offW > cscRowOffsetsSegment.byteSize())
			return 0;
		long start = readEdgeIndex(cscRowOffsetsSegment, nodeId);
		long end = readEdgeIndex(cscRowOffsetsSegment, nodeId + 1L);
		if (start < 0 || end <= start || (end - start) > Integer.MAX_VALUE)
			return 0;
		return (int) (end - start);
	}

	/**
	 * Returns the array slice of incoming source node IDs for a specific
	 * destination node ID zero-copy from off-heap memory.
	 */
	@Override
	public int[] getInTargets(int nodeId) {
		long cscBound = getTargetNodeCountLong();
		if (nodeId < 0 || nodeId >= cscBound)
			return new int[0];
		if (isVirtual()) {
			int total = getInDegree(nodeId);
			if (total <= 0) {
				return new int[0];
			}
			int[] out = new int[total];
			int pos = 0;
			for (RelationSnapshot child : componentRelations) {
				if (child != null) {
					int[] sub = child.getInTargets(nodeId);
					if (sub.length > 0) {
						System.arraycopy(sub, 0, out, pos, sub.length);
						pos += sub.length;
					}
				}
			}
			return pos == out.length ? out : java.util.Arrays.copyOf(out, pos);
		}
		int srcW = idWidthBytes(srcNodeIdWidth);
		if (isFlatReverse()) {
			if (((long) nodeId + 1L) * srcW > cscColumnTargetsSegment.byteSize()) {
				return new int[0];
			}
			int s = readSrcNodeId(cscColumnTargetsSegment, nodeId);
			return isSentinelNodeId(s, srcNodeIdWidth) ? new int[0] : new int[]{s};
		}
		int offW = offsetWidthBytes();
		if (cscRowOffsetsSegment == null || cscRowOffsetsSegment.isNull()
				|| ((long) nodeId + 2L) * offW > cscRowOffsetsSegment.byteSize() || cscColumnTargetsSegment == null
				|| cscColumnTargetsSegment.isNull())
			return new int[0];
		long start = readEdgeIndex(cscRowOffsetsSegment, nodeId);
		long end = readEdgeIndex(cscRowOffsetsSegment, nodeId + 1L);
		if (start < 0 || end <= start || (end - start) > Integer.MAX_VALUE
				|| end > cscColumnTargetsSegment.byteSize() / srcW)
			return new int[0];
		int len = (int) (end - start);
		int[] targets = new int[len];
		if (srcW == 4) {
			cscColumnTargetsSegment.copyToIntArrayLE(start * 4L, targets, 0, len);
		} else {
			for (int i = 0; i < len; i++) {
				targets[i] = readSrcNodeId(cscColumnTargetsSegment, start + i);
			}
		}
		return targets;
	}

	/**
	 * Off-heap target node traversal into a destination {@link ImpulseBitSet}.
	 */
	public void copyTargetsSimd(int nodeId, ImpulseBitSet outBs) {
		if (nodeId < 0 || nodeId >= nodeCount || outBs == null)
			return;
		if (isVirtual()) {
			for (RelationSnapshot child : componentRelations) {
				if (child != null) {
					child.copyTargetsSimd(nodeId, outBs);
				}
			}
			return;
		}
		if (isFlatForward()) {
			int tgtW = idWidthBytes(nodeIdWidth);
			if (((long) nodeId + 1L) * tgtW <= columnTargetsSegment.byteSize()) {
				int t = readNodeId(columnTargetsSegment, nodeId);
				if (!isSentinelNodeId(t, nodeIdWidth)) {
					outBs.set(t);
				}
			}
			return;
		}
		if (!hasValidRowOffsetPair(nodeId))
			return;

		long start = readEdgeIndex(rowOffsetsSegment, nodeId);
		long end = readEdgeIndex(rowOffsetsSegment, nodeId + 1L);
		if (!isValidTargetSpan(start, end))
			return;
		int count = (int) (end - start);

		for (int i = 0; i < count; i++) {
			outBs.set(readNodeId(columnTargetsSegment, start + i));
		}
	}

	private boolean hasValidRowOffsetPair(int nodeId) {
		return rowOffsetsSegment != null && !rowOffsetsSegment.isNull() && columnTargetsSegment != null
				&& !columnTargetsSegment.isNull()
				&& ((long) nodeId + 2L) * offsetWidthBytes() <= rowOffsetsSegment.byteSize();
	}

	private boolean isValidTargetSpan(long start, long end) {
		return start >= 0 && end > start && (end - start) <= Integer.MAX_VALUE
				&& end <= columnTargetsSegment.byteSize() / idWidthBytes(nodeIdWidth);
	}

	/**
	 * Evaluates a float32 edge attribute predicate directly over the off-heap CSR
	 * or flat-forward adjacency span and writes matching targets into
	 * {@code outBs}.
	 *
	 * <p>
	 * Not supported with a single {@code attrSegment} on virtual union relations
	 * because each constituent physical relation owns an independent edge index
	 * space.
	 */
	public void copyTargetsSimdFilteredFloat(int nodeId, OffHeapSlice attrSegment, float threshold, byte cmpOp,
			ImpulseBitSet outBs) {
		if (nodeId < 0 || nodeId >= nodeCount || outBs == null)
			return;
		if (attrSegment == null || attrSegment.isNull()) {
			copyTargetsSimd(nodeId, outBs);
			return;
		}
		if (isVirtual()) {
			throw new UnsupportedOperationException(
					"copyTargetsSimdFilteredFloat with a single attribute segment is not supported on virtual union relations; filter each physical component relation with its own edge attribute slice");
		}
		if (isFlatForward()) {
			int e = findFlatForwardEdgeIndex(nodeId);
			if (e >= 0 && ((long) e + 1L) * 4L <= attrSegment.byteSize()) {
				float val = attrSegment.getFloatAtIndexLE(e);
				if (matchesFloatCmp(val, threshold, cmpOp)) {
					outBs.set(readNodeId(columnTargetsSegment, nodeId));
				}
			}
			return;
		}
		if (!hasValidRowOffsetPair(nodeId))
			return;

		long start = readEdgeIndex(rowOffsetsSegment, nodeId);
		long end = readEdgeIndex(rowOffsetsSegment, nodeId + 1L);
		if (!isValidTargetSpan(start, end) || end > (attrSegment.byteSize() >>> 2))
			return;
		int count = (int) (end - start);

		for (int i = 0; i < count; i++) {
			float val = attrSegment.getFloatAtIndexLE(start + i);
			if (matchesFloatCmp(val, threshold, cmpOp)) {
				outBs.set(readNodeId(columnTargetsSegment, start + i));
			}
		}
	}

	private static boolean matchesFloatCmp(float val, float threshold, byte cmpOp) {
		return switch (cmpOp) {
			case CMP_GT -> val > threshold;
			case CMP_GTE -> val >= threshold;
			case CMP_LT -> val < threshold;
			case CMP_LTE -> val <= threshold;
			case CMP_EQ -> val == threshold;
			case CMP_NEQ -> val != threshold;
			default -> val >= threshold;
		};
	}

	/**
	 * Zero-allocation incoming target node traversal into a destination
	 * {@link ImpulseBitSet}.
	 */
	public void copyInTargetsSimd(int nodeId, ImpulseBitSet outBs) {
		long cscBound = getTargetNodeCountLong();
		if (nodeId < 0 || nodeId >= cscBound || outBs == null)
			return;
		if (isVirtual()) {
			for (RelationSnapshot child : componentRelations) {
				if (child != null) {
					child.copyInTargetsSimd(nodeId, outBs);
				}
			}
			return;
		}
		int srcW = idWidthBytes(srcNodeIdWidth);
		if (isFlatReverse()) {
			if (((long) nodeId + 1L) * srcW <= cscColumnTargetsSegment.byteSize()) {
				int s = readSrcNodeId(cscColumnTargetsSegment, nodeId);
				if (!isSentinelNodeId(s, srcNodeIdWidth)) {
					outBs.set(s);
				}
			}
			return;
		}
		int offW = offsetWidthBytes();
		if (cscRowOffsetsSegment == null || cscRowOffsetsSegment.isNull()
				|| ((long) nodeId + 2L) * offW > cscRowOffsetsSegment.byteSize() || cscColumnTargetsSegment == null
				|| cscColumnTargetsSegment.isNull())
			return;

		long start = readEdgeIndex(cscRowOffsetsSegment, nodeId);
		long end = readEdgeIndex(cscRowOffsetsSegment, nodeId + 1L);
		if (start < 0 || end <= start || (end - start) > Integer.MAX_VALUE
				|| end > cscColumnTargetsSegment.byteSize() / srcW)
			return;
		int count = (int) (end - start);

		for (int i = 0; i < count; i++) {
			outBs.set(readSrcNodeId(cscColumnTargetsSegment, start + i));
		}
	}

	private int findFlatForwardEdgeIndex(int srcU) {
		if (!isFlatForward() || srcU < 0 || srcU >= nodeCount || columnTargetsSegment == null
				|| columnTargetsSegment.isNull()) {
			return -1;
		}
		int w = idWidthBytes(nodeIdWidth);
		if (((long) srcU + 1L) * w > columnTargetsSegment.byteSize()) {
			return -1;
		}
		int t = readNodeId(columnTargetsSegment, srcU);
		if (isSentinelNodeId(t, nodeIdWidth)) {
			return -1;
		}
		if (edgeCount == nodeCount) {
			return srcU;
		}
		int rank = 0;
		for (int u = 0; u < srcU; u++) {
			int uTgt = readNodeId(columnTargetsSegment, u);
			if (!isSentinelNodeId(uTgt, nodeIdWidth)) {
				rank++;
			}
		}
		return rank;
	}

	public int findCsrEdgeIndex(int srcU, int dstV) {
		if (srcU < 0 || srcU >= nodeCount) {
			return -1;
		}
		if (isFlatForward()) {
			int e = findFlatForwardEdgeIndex(srcU);
			if (e < 0) {
				return -1;
			}
			return (readNodeId(columnTargetsSegment, srcU) == dstV) ? e : -1;
		}
		int offW = offsetWidthBytes();
		int tgtW = idWidthBytes(nodeIdWidth);
		if (rowOffsetsSegment != null && !rowOffsetsSegment.isNull()
				&& ((long) srcU + 2L) * offW <= rowOffsetsSegment.byteSize() && columnTargetsSegment != null
				&& !columnTargetsSegment.isNull()) {
			long start = readEdgeIndex(rowOffsetsSegment, srcU);
			long end = readEdgeIndex(rowOffsetsSegment, srcU + 1L);
			if (start < 0 || end <= start || end > columnTargetsSegment.byteSize() / tgtW || end > Integer.MAX_VALUE) {
				return -1;
			}
			for (int e = (int) start; e < (int) end; e++) {
				if (readNodeId(columnTargetsSegment, e) == dstV) {
					return e;
				}
			}
		}
		return -1;
	}

	public long getMemoryFootprintBytes() {
		return rowOffsetsSegment.byteSize() + columnTargetsSegment.byteSize();
	}

	@Override
	public void close() {
		if (!ownsArena) {
			return;
		}
		if (closed.compareAndSet(false, true)) {
			try {
				if (arena.isAlive()) {
					arena.close();
				}
			} catch (UnsupportedOperationException ignored) {
				// Auto / global arenas cannot be explicitly closed.
			} catch (RuntimeException | Error t) {
				if (arena.isAlive()) {
					closed.set(false);
				}
				throw t;
			}
		}
	}
}
