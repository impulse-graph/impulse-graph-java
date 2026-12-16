package org.impulsegraph.vm;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Map;
import org.impulsegraph.api.memory.OffHeapSlice;

/**
 * Immutable, zero-copy off-heap Topology &amp; Attribute View for ImpulseVM
 * v0.11.0 execution.
 *
 * <p>
 * All CSR/CSC/COO topology reads go exclusively through off-heap
 * {@link OffHeapSlice}s (strictly little-endian, zero heap topology arrays, and
 * zero runtime CSC/COO/CST synthesis). Test fixtures pack into off-heap slices
 * via {@code ImpulseOffHeapFixtureBuilder} at fixture-construction time.
 */
public final class ImpulseSnapshotView {

	/**
	 * Immutable off-heap attribute column descriptor (zero full-column heap
	 * copies).
	 */
	public record OffHeapAttrColumn(byte typeCode, int count, boolean nullable, OffHeapSlice dataSeg,
			OffHeapSlice validSeg, OffHeapSlice offsetsSeg, boolean isLegacyEmb) {

		public OffHeapAttrColumn(byte typeCode, int count, boolean nullable, OffHeapSlice dataSeg,
				OffHeapSlice validSeg, OffHeapSlice offsetsSeg) {
			this(typeCode, count, nullable, dataSeg, validSeg, offsetsSeg, false);
		}

		public boolean isValidAt(int idx) {
			if (nullable && validSeg != null && !validSeg.isNull()) {
				long byteIdx = idx >>> 3;
				if (byteIdx >= validSeg.byteSize())
					return false;
				if ((validSeg.getByte(byteIdx) & (1 << (idx & 7))) == 0)
					return false;
			}
			int base = typeCode & 0x7F;
			if (base == 6) {
				return !Float.isNaN(dataSeg.getFloatAtIndexLE(idx));
			}
			if (base == 7 || base == 10) {
				return !Double.isNaN(dataSeg.getDoubleAtIndexLE(idx));
			}
			return true;
		}

		public long readI64(int idx) {
			int base = typeCode & 0x7F;
			return switch (base) {
				case 1 -> dataSeg.getByte(idx);
				case 2 -> dataSeg.getShortAtIndexLE(idx);
				case 3 -> dataSeg.getIntAtIndexLE(idx);
				case 4, 8, 9, 21 -> dataSeg.getLongAtIndexLE(idx);
				default -> throw new IllegalStateException("Non-integer attribute typeCode: " + base);
			};
		}

		public double readF64(int idx) {
			int base = typeCode & 0x7F;
			return switch (base) {
				case 6 -> dataSeg.getFloatAtIndexLE(idx);
				case 7, 10 -> dataSeg.getDoubleAtIndexLE(idx);
				case 8, 9 -> ImpulseMath.u64ToF64(readI64(idx));
				default -> (double) readI64(idx);
			};
		}

		public String readString(int idx) {
			if (!isValidAt(idx) || offsetsSeg == null || offsetsSeg.isNull())
				return null;
			long offBytePos = (long) (idx + 1) << 2;
			if (offBytePos + 4L > offsetsSeg.byteSize())
				return null;
			long start = Integer.toUnsignedLong(offsetsSeg.getIntAtIndexLE(idx));
			long end = Integer.toUnsignedLong(offsetsSeg.getIntAtIndexLE(idx + 1L));
			if (end < start || end > dataSeg.byteSize()) {
				throw new IllegalStateException("Out-of-bounds UTF-8 string offset [" + start + ", " + end + ")");
			}
			int len = Math.toIntExact(end - start);
			byte[] tmp = dataSeg.toByteArray(start, len);
			return new String(tmp, StandardCharsets.UTF_8);
		}

		/**
		 * Zero-copy UTF-8 unsigned byte comparison between off-heap string element
		 * {@code idx} and {@code targetUtf8} (zero Java {@code String} allocations).
		 */
		public int compareUtf8(int idx, byte[] targetUtf8) {
			if (offsetsSeg == null || offsetsSeg.isNull()) {
				throw new IllegalStateException("Missing offsets segment for UTF-8 attribute");
			}
			long offBytePos = (long) (idx + 1) << 2;
			if (offBytePos + 4L > offsetsSeg.byteSize()) {
				throw new IllegalStateException("Out-of-bounds UTF-8 offsets index: " + idx);
			}
			long start = Integer.toUnsignedLong(offsetsSeg.getIntAtIndexLE(idx));
			long end = Integer.toUnsignedLong(offsetsSeg.getIntAtIndexLE(idx + 1L));
			if (end < start || end > dataSeg.byteSize()) {
				throw new IllegalStateException("Out-of-bounds UTF-8 string offset [" + start + ", " + end + ")");
			}
			long len = end - start;
			int tLen = targetUtf8.length;
			long minLen = Math.min(len, tLen);
			for (long i = 0; i < minLen; i++) {
				int a = Byte.toUnsignedInt(dataSeg.getByte(start + i));
				int b = Byte.toUnsignedInt(targetUtf8[(int) i]);
				if (a != b) {
					return a - b;
				}
			}
			return Long.compare(len, tLen);
		}

		public int embDim() {
			if (count <= 0 || dataSeg == null || dataSeg.isNull())
				return 0;
			int base = typeCode & 0x7F;
			long strideUnit = (long) count * 4L;
			boolean hasOffsets = offsetsSeg != null && !offsetsSeg.isNull();
			if ((base == 12 && !hasOffsets) || (base == 9 && isLegacyEmb)) {
				if (dataSeg.byteSize() >= strideUnit && (dataSeg.byteSize() % strideUnit) == 0L) {
					return Math.toIntExact(dataSeg.byteSize() / strideUnit);
				}
			}
			return 0;
		}

		public void readEmbRow(int idx, int dim, double[] dst) {
			long baseOff = (long) idx * dim * 4L;
			for (int d = 0; d < dim; d++) {
				dst[d] = dataSeg.getFloatLE(baseOff + ((long) d << 2));
			}
		}

		public int elemTag() {
			int base = typeCode & 0x7F;
			if ((base >= 1 && base <= 4) || base == 21)
				return ImpulseVector.TAG_I64;
			if (base == 6 || base == 7 || base == 10)
				return ImpulseVector.TAG_F64;
			if (base == 8 || base == 9)
				return ImpulseVector.TAG_U64;
			if (base == 11)
				return ImpulseVector.TAG_STR;
			if (base == 12)
				return (offsetsSeg != null && !offsetsSeg.isNull()) ? ImpulseVector.TAG_STR : ImpulseVector.TAG_EMB;
			return ImpulseVector.TAG_I64;
		}
	}

	public static final byte INDEX_TYPE_PERMUTATION = 0x01;
	public static final byte INDEX_TYPE_ZONE_MAP = 0x02;
	public static final long ZONE_MAP_FEAT_EXACT_I64 = 1L;
	public static final long PERM_FEAT_NULLS_LAST = 1L;

	/**
	 * Immutable zero-copy off-heap secondary index view ({@code 0x01} Permutation
	 * or {@code 0x02} ZoneMap).
	 */
	public record OffHeapSecondaryIndex(int indexId, int domainId, int attributeIndex, byte indexType, String name,
			OffHeapSlice dataSeg, long featureMask) {

		public int permCount() {
			return Math.toIntExact(dataSeg.getLongLE(0L));
		}

		public byte permTypeCode() {
			return dataSeg.getByte(8L);
		}

		public int permNodeId(int pos) {
			return dataSeg.getIntLE(16L + ((long) pos << 2));
		}

		public boolean permIsNullsLast() {
			return (featureMask & PERM_FEAT_NULLS_LAST) != 0L;
		}

		public long zmElementCount() {
			return dataSeg.getLongLE(0L);
		}

		public int zmPageSize() {
			return dataSeg.getIntLE(8L);
		}

		public int zmPageCount() {
			return dataSeg.getIntLE(12L);
		}

		public byte zmTypeCode() {
			return dataSeg.getByte(16L);
		}

		public boolean zmIsExactI64() {
			return (featureMask & ZONE_MAP_FEAT_EXACT_I64) != 0L;
		}

		public long zmMinI64(int page) {
			return dataSeg.getLongLE(24L + ((long) page << 4));
		}

		public long zmMaxI64(int page) {
			return dataSeg.getLongLE(32L + ((long) page << 4));
		}

		public double zmMinF64(int page) {
			return dataSeg.getDoubleLE(24L + ((long) page << 4));
		}

		public double zmMaxF64(int page) {
			return dataSeg.getDoubleLE(32L + ((long) page << 4));
		}
	}

	/**
	 * Off-heap key resolver interface (avoids materializing String[N] key catalogs
	 * on heap).
	 */
	public interface KeyResolver {
		int nodeCount();
		String resolveKey(int denseId);
		default int resolveDenseId(String key) {
			if (key == null)
				return -1;
			int n = nodeCount();
			for (int i = 0; i < n; i++) {
				if (key.equals(resolveKey(i)))
					return i;
			}
			return -1;
		}
	}

	public static final class RelView {
		public final int relId;
		public final int srcDom;
		public final int tgtDom;
		public final OffHeapSlice csrRowOffsetsSeg;
		public final OffHeapSlice csrColTargetsSeg;
		public final OffHeapSlice cscRowOffsetsSeg;
		public final OffHeapSlice cscColSourcesSeg;
		public final OffHeapSlice cscEdgeIdsSeg; // optional off-heap CSC -> canonical CSR edge IDs [E]
		public final OffHeapSlice cooSrcSeg; // optional off-heap COO source IDs [E]
		public final OffHeapSlice cooTgtSeg; // optional off-heap COO target IDs [E]
		public final OffHeapSlice cooEdgeIdsSeg; // optional off-heap COO -> canonical edge IDs [E]
		public final byte nodeIdWidth;
		public final byte edgeIdxWidth;
		public final byte cooSrcWidth;
		public final byte cooTgtWidth;
		public final byte cooOrder; // 0=UNSORTED, 1=SRC, 2=SRC_TGT, 3=TGT, 4=TGT_SRC
		public final int csrNodeCount;
		public final int cscNodeCount;
		public final int edgeCount;
		public final int cooEdgeCount;

		public final Map<Integer, ImpulseVector> edgeAttrs;
		public final Map<Integer, OffHeapAttrColumn> offHeapEdgeAttrs;
		public static final long SECTION_FEAT_CSR_SORTED = 0x0000000000000800L;
		public static final long SECTION_FEAT_NO_SELF_LOOPS = 0x0000000000001000L;
		public static final long SECTION_FEAT_SYMMETRIC = 0x0000000000002000L;
		public static final long SECTION_FEAT_SIMPLE_UNDIRECTED =
				SECTION_FEAT_CSR_SORTED | SECTION_FEAT_NO_SELF_LOOPS | SECTION_FEAT_SYMMETRIC;

		public final boolean hasCsr;
		public final boolean hasCsc;
		public final boolean hasCoo;
		public final boolean hasDense;
		public final long sectionFeatures;

		public boolean isSimpleUndirectedCsr() {
			return hasCsr && ((sectionFeatures & SECTION_FEAT_SIMPLE_UNDIRECTED) == SECTION_FEAT_SIMPLE_UNDIRECTED);
		}

		public RelView(int relId, int srcDom, int tgtDom, OffHeapSlice csrRowOffsetsSeg, OffHeapSlice csrColTargetsSeg,
				OffHeapSlice cscRowOffsetsSeg, OffHeapSlice cscColSourcesSeg, byte nodeIdWidth, byte edgeIdxWidth,
				int csrNodeCount, int cscNodeCount, int edgeCount, Map<Integer, OffHeapAttrColumn> offHeapEdgeAttrs,
				boolean hasCsr, boolean hasCsc) {
			this(relId, srcDom, tgtDom, csrRowOffsetsSeg, csrColTargetsSeg, cscRowOffsetsSeg, cscColSourcesSeg, null,
					nodeIdWidth, edgeIdxWidth, csrNodeCount, cscNodeCount, edgeCount, null, offHeapEdgeAttrs, hasCsr,
					hasCsc, false, false);
		}

		public RelView(int relId, int srcDom, int tgtDom, OffHeapSlice csrRowOffsetsSeg, OffHeapSlice csrColTargetsSeg,
				OffHeapSlice cscRowOffsetsSeg, OffHeapSlice cscColSourcesSeg, OffHeapSlice cscEdgeIdsSeg,
				byte nodeIdWidth, byte edgeIdxWidth, int csrNodeCount, int cscNodeCount, int edgeCount,
				Map<Integer, ImpulseVector> edgeAttrs, Map<Integer, OffHeapAttrColumn> offHeapEdgeAttrs, boolean hasCsr,
				boolean hasCsc, boolean hasCoo, boolean hasDense) {
			this(relId, srcDom, tgtDom, csrRowOffsetsSeg, csrColTargetsSeg, cscRowOffsetsSeg, cscColSourcesSeg,
					cscEdgeIdsSeg, null, null, null, nodeIdWidth, edgeIdxWidth, nodeIdWidth, nodeIdWidth, (byte) 0,
					csrNodeCount, cscNodeCount, edgeCount, 0, edgeAttrs, offHeapEdgeAttrs, hasCsr, hasCsc, hasCoo,
					hasDense);
		}

		public RelView(int relId, int srcDom, int tgtDom, OffHeapSlice csrRowOffsetsSeg, OffHeapSlice csrColTargetsSeg,
				OffHeapSlice cscRowOffsetsSeg, OffHeapSlice cscColSourcesSeg, OffHeapSlice cscEdgeIdsSeg,
				OffHeapSlice cooSrcSeg, OffHeapSlice cooTgtSeg, OffHeapSlice cooEdgeIdsSeg, byte nodeIdWidth,
				byte edgeIdxWidth, byte cooSrcWidth, byte cooTgtWidth, byte cooOrder, int csrNodeCount,
				int cscNodeCount, int edgeCount, int cooEdgeCount, Map<Integer, ImpulseVector> edgeAttrs,
				Map<Integer, OffHeapAttrColumn> offHeapEdgeAttrs, boolean hasCsr, boolean hasCsc, boolean hasCoo,
				boolean hasDense) {
			this(relId, srcDom, tgtDom, csrRowOffsetsSeg, csrColTargetsSeg, cscRowOffsetsSeg, cscColSourcesSeg,
					cscEdgeIdsSeg, cooSrcSeg, cooTgtSeg, cooEdgeIdsSeg, nodeIdWidth, edgeIdxWidth, cooSrcWidth,
					cooTgtWidth, cooOrder, csrNodeCount, cscNodeCount, edgeCount, cooEdgeCount, edgeAttrs,
					offHeapEdgeAttrs, hasCsr, hasCsc, hasCoo, hasDense, 0L);
		}

		public RelView(int relId, int srcDom, int tgtDom, OffHeapSlice csrRowOffsetsSeg, OffHeapSlice csrColTargetsSeg,
				OffHeapSlice cscRowOffsetsSeg, OffHeapSlice cscColSourcesSeg, OffHeapSlice cscEdgeIdsSeg,
				OffHeapSlice cooSrcSeg, OffHeapSlice cooTgtSeg, OffHeapSlice cooEdgeIdsSeg, byte nodeIdWidth,
				byte edgeIdxWidth, byte cooSrcWidth, byte cooTgtWidth, byte cooOrder, int csrNodeCount,
				int cscNodeCount, int edgeCount, int cooEdgeCount, Map<Integer, ImpulseVector> edgeAttrs,
				Map<Integer, OffHeapAttrColumn> offHeapEdgeAttrs, boolean hasCsr, boolean hasCsc, boolean hasCoo,
				boolean hasDense, long sectionFeatures) {
			if (relId < 0) {
				throw new IllegalArgumentException("Invalid negative relationId: " + relId);
			}
			if (nodeIdWidth != 2 && nodeIdWidth != 4 && nodeIdWidth != 8) {
				throw new IllegalArgumentException("Unsupported nodeIdWidth=" + nodeIdWidth + " (must be 2, 4, or 8)");
			}
			if (edgeIdxWidth != 4 && edgeIdxWidth != 8) {
				throw new IllegalArgumentException("Unsupported edgeIdxWidth=" + edgeIdxWidth + " (must be 4 or 8)");
			}
			if (cooSrcWidth != 2 && cooSrcWidth != 4 && cooSrcWidth != 8) {
				throw new IllegalArgumentException("Unsupported cooSrcWidth=" + cooSrcWidth + " (must be 2, 4, or 8)");
			}
			if (cooTgtWidth != 2 && cooTgtWidth != 4 && cooTgtWidth != 8) {
				throw new IllegalArgumentException("Unsupported cooTgtWidth=" + cooTgtWidth + " (must be 2, 4, or 8)");
			}
			if (csrNodeCount < 0 || cscNodeCount < 0 || edgeCount < 0 || cooEdgeCount < 0) {
				throw new IllegalArgumentException("Negative topology counts for relId=" + relId);
			}
			if (hasCsr) {
				long needRo = ((long) csrNodeCount + 1L) * edgeIdxWidth;
				if (csrRowOffsetsSeg == null || csrRowOffsetsSeg.isNull() || csrRowOffsetsSeg.byteSize() < needRo) {
					throw new IllegalArgumentException("Truncated CSR rowOffsets for relId=" + relId);
				}
				long needCt = (long) edgeCount * nodeIdWidth;
				if (edgeCount > 0 && (csrColTargetsSeg == null || csrColTargetsSeg.isNull()
						|| csrColTargetsSeg.byteSize() < needCt)) {
					throw new IllegalArgumentException("Truncated CSR colTargets for relId=" + relId);
				}
			}
			if (cscRowOffsetsSeg != null && !cscRowOffsetsSeg.isNull()) {
				long needCscRo = ((long) cscNodeCount + 1L) * edgeIdxWidth;
				if (cscRowOffsetsSeg.byteSize() < needCscRo) {
					throw new IllegalArgumentException("Truncated CSC rowOffsets for relId=" + relId);
				}
				long needCscCt = (long) edgeCount * cooSrcWidth;
				if (edgeCount > 0 && (cscColSourcesSeg == null || cscColSourcesSeg.isNull()
						|| cscColSourcesSeg.byteSize() < needCscCt)) {
					throw new IllegalArgumentException("Truncated CSC colSources for relId=" + relId);
				}
				if (cscEdgeIdsSeg != null && !cscEdgeIdsSeg.isNull() && edgeCount > 0
						&& cscEdgeIdsSeg.byteSize() < (long) edgeCount * edgeIdxWidth) {
					throw new IllegalArgumentException("Truncated CSC edgeIds segment for relId=" + relId);
				}
			}
			if (hasCoo && cooEdgeCount > 0) {
				if (cooSrcSeg == null || cooSrcSeg.isNull() || cooSrcSeg.byteSize() < (long) cooEdgeCount * cooSrcWidth
						|| cooTgtSeg == null || cooTgtSeg.isNull()
						|| cooTgtSeg.byteSize() < (long) cooEdgeCount * cooTgtWidth) {
					throw new IllegalArgumentException("Truncated COO segments for relId=" + relId);
				}
				if (cooEdgeIdsSeg != null && !cooEdgeIdsSeg.isNull()
						&& cooEdgeIdsSeg.byteSize() < (long) cooEdgeCount * edgeIdxWidth) {
					throw new IllegalArgumentException("Truncated COO edgeIds segment for relId=" + relId);
				}
			}
			this.relId = relId;
			this.srcDom = srcDom;
			this.tgtDom = tgtDom;
			this.csrRowOffsetsSeg = (csrRowOffsetsSeg != null && !csrRowOffsetsSeg.isNull()) ? csrRowOffsetsSeg : null;
			this.csrColTargetsSeg = (csrColTargetsSeg != null && !csrColTargetsSeg.isNull()) ? csrColTargetsSeg : null;
			this.cscRowOffsetsSeg = (cscRowOffsetsSeg != null && !cscRowOffsetsSeg.isNull()) ? cscRowOffsetsSeg : null;
			this.cscColSourcesSeg = (cscColSourcesSeg != null && !cscColSourcesSeg.isNull()) ? cscColSourcesSeg : null;
			this.cscEdgeIdsSeg = (cscEdgeIdsSeg != null && !cscEdgeIdsSeg.isNull()) ? cscEdgeIdsSeg : null;
			this.cooSrcSeg = (cooSrcSeg != null && !cooSrcSeg.isNull()) ? cooSrcSeg : null;
			this.cooTgtSeg = (cooTgtSeg != null && !cooTgtSeg.isNull()) ? cooTgtSeg : null;
			this.cooEdgeIdsSeg = (cooEdgeIdsSeg != null && !cooEdgeIdsSeg.isNull()) ? cooEdgeIdsSeg : null;
			this.nodeIdWidth = nodeIdWidth;
			this.edgeIdxWidth = edgeIdxWidth;
			this.cooSrcWidth = cooSrcWidth;
			this.cooTgtWidth = cooTgtWidth;
			this.cooOrder = cooOrder;
			this.csrNodeCount = csrNodeCount;
			this.cscNodeCount = cscNodeCount;
			this.edgeCount = edgeCount;
			this.cooEdgeCount = cooEdgeCount;
			this.edgeAttrs = edgeAttrs != null ? Collections.unmodifiableMap(edgeAttrs) : Map.of();
			this.offHeapEdgeAttrs = offHeapEdgeAttrs != null ? Collections.unmodifiableMap(offHeapEdgeAttrs) : Map.of();
			this.hasCsr = hasCsr;
			this.hasCsc = hasCsc;
			this.hasCoo = hasCoo;
			this.hasDense = hasDense;
			this.sectionFeatures = sectionFeatures;
		}

		public boolean hasCooSegments() {
			return hasCoo && (cooEdgeCount == 0 || (cooSrcSeg != null && cooTgtSeg != null));
		}

		public int cooEdgeCount() {
			return cooEdgeCount;
		}

		public int cooSrc(int i) {
			return switch (cooSrcWidth) {
				case 4 -> cooSrcSeg.getIntAtIndexLE(i);
				case 2 -> Short.toUnsignedInt(cooSrcSeg.getShortAtIndexLE(i));
				case 8 -> Math.toIntExact(cooSrcSeg.getLongAtIndexLE(i));
				default -> throw new IllegalStateException("Unsupported cooSrcWidth=" + cooSrcWidth);
			};
		}

		public int cooTgt(int i) {
			return switch (cooTgtWidth) {
				case 4 -> cooTgtSeg.getIntAtIndexLE(i);
				case 2 -> Short.toUnsignedInt(cooTgtSeg.getShortAtIndexLE(i));
				case 8 -> Math.toIntExact(cooTgtSeg.getLongAtIndexLE(i));
				default -> throw new IllegalStateException("Unsupported cooTgtWidth=" + cooTgtWidth);
			};
		}

		public int cooEdgeId(int i) {
			if (cooEdgeIdsSeg == null)
				return i;
			return edgeIdxWidth == 8
					? Math.toIntExact(cooEdgeIdsSeg.getLongAtIndexLE(i))
					: cooEdgeIdsSeg.getIntAtIndexLE(i);
		}

		public boolean hasCscSegments() {
			return cscRowOffsetsSeg != null && (edgeCount == 0 || cscColSourcesSeg != null);
		}

		public boolean hasCsrSegments() {
			return csrRowOffsetsSeg != null && (edgeCount == 0 || csrColTargetsSeg != null);
		}

		public int csrRowCount() {
			return csrNodeCount;
		}

		public int cscRowCount() {
			return cscNodeCount;
		}

		public int edgeCount() {
			return edgeCount;
		}

		public int csrRowOffset(int u) {
			return edgeIdxWidth == 8
					? Math.toIntExact(csrRowOffsetsSeg.getLongAtIndexLE(u))
					: csrRowOffsetsSeg.getIntAtIndexLE(u);
		}

		public int csrColTarget(int e) {
			return switch (nodeIdWidth) {
				case 4 -> csrColTargetsSeg.getIntAtIndexLE(e);
				case 2 -> Short.toUnsignedInt(csrColTargetsSeg.getShortAtIndexLE(e));
				case 8 -> Math.toIntExact(csrColTargetsSeg.getLongAtIndexLE(e));
				default -> throw new IllegalStateException("Unsupported nodeIdWidth=" + nodeIdWidth);
			};
		}

		public int cscRowOffset(int u) {
			return edgeIdxWidth == 8
					? Math.toIntExact(cscRowOffsetsSeg.getLongAtIndexLE(u))
					: cscRowOffsetsSeg.getIntAtIndexLE(u);
		}

		public int cscColSource(int e) {
			return switch (cooSrcWidth) {
				case 4 -> cscColSourcesSeg.getIntAtIndexLE(e);
				case 2 -> Short.toUnsignedInt(cscColSourcesSeg.getShortAtIndexLE(e));
				case 8 -> Math.toIntExact(cscColSourcesSeg.getLongAtIndexLE(e));
				default -> throw new IllegalStateException("Unsupported cooSrcWidth=" + cooSrcWidth);
			};
		}

		public boolean missingRequiredCscEdgeIds() {
			return cscEdgeIdsSeg == null && cscRowOffsetsSeg != null && cscNodeCount > 0
					&& cscRowOffset(cscNodeCount) > 0;
		}

		public int cscEdgeId(int cscPos) {
			if (cscEdgeIdsSeg != null) {
				long eid = edgeIdxWidth == 8
						? cscEdgeIdsSeg.getLongAtIndexLE(cscPos)
						: Integer.toUnsignedLong(cscEdgeIdsSeg.getIntAtIndexLE(cscPos));
				return (eid >= 0L && eid < edgeCount) ? (int) eid : -1;
			}
			return cscPos;
		}
	}

	public final long[] domainCards;
	public final RelView[] relations;
	public final Map<Long, ImpulseVector> nodeAttrs;
	public final Map<Long, OffHeapAttrColumn> offHeapNodeAttrs;
	public final Map<Integer, String[]> keyCatalogs;
	public final Map<Integer, KeyResolver> offHeapKeyResolvers;
	public final Map<Long, String> indexes;
	public final Map<Long, OffHeapSecondaryIndex> zoneMapIndexes;
	public final Map<Long, OffHeapSecondaryIndex> permutationIndexes;

	public ImpulseSnapshotView(long[] domainCards, RelView[] relations, Map<Long, ImpulseVector> nodeAttrs,
			Map<Integer, String[]> keyCatalogs, Map<Long, String> indexes) {
		this(domainCards, relations, nodeAttrs, Map.of(), keyCatalogs, Map.of(), indexes, Map.of(), Map.of());
	}

	public ImpulseSnapshotView(long[] domainCards, RelView[] relations, Map<Long, ImpulseVector> nodeAttrs,
			Map<Long, OffHeapAttrColumn> offHeapNodeAttrs, Map<Integer, String[]> keyCatalogs,
			Map<Integer, KeyResolver> offHeapKeyResolvers, Map<Long, String> indexes) {
		this(domainCards, relations, nodeAttrs, offHeapNodeAttrs, keyCatalogs, offHeapKeyResolvers, indexes, Map.of(),
				Map.of());
	}

	public ImpulseSnapshotView(long[] domainCards, RelView[] relations, Map<Long, ImpulseVector> nodeAttrs,
			Map<Long, OffHeapAttrColumn> offHeapNodeAttrs, Map<Integer, String[]> keyCatalogs,
			Map<Integer, KeyResolver> offHeapKeyResolvers, Map<Long, String> indexes,
			Map<Long, OffHeapSecondaryIndex> zoneMapIndexes, Map<Long, OffHeapSecondaryIndex> permutationIndexes) {
		this.domainCards = domainCards != null ? domainCards : new long[0];
		this.relations = relations != null ? relations : new RelView[0];
		this.nodeAttrs = nodeAttrs != null ? Collections.unmodifiableMap(nodeAttrs) : Map.of();
		this.offHeapNodeAttrs = offHeapNodeAttrs != null ? Collections.unmodifiableMap(offHeapNodeAttrs) : Map.of();
		this.keyCatalogs = keyCatalogs != null ? Collections.unmodifiableMap(keyCatalogs) : Map.of();
		this.offHeapKeyResolvers = offHeapKeyResolvers != null
				? Collections.unmodifiableMap(offHeapKeyResolvers)
				: Map.of();
		this.indexes = indexes != null ? Collections.unmodifiableMap(indexes) : Map.of();
		this.zoneMapIndexes = zoneMapIndexes != null ? Collections.unmodifiableMap(zoneMapIndexes) : Map.of();
		this.permutationIndexes = permutationIndexes != null
				? Collections.unmodifiableMap(permutationIndexes)
				: Map.of();
	}

	public static long domAttrKey(int dom, int attr) {
		return ((long) dom << 32) | (attr & 0xFFFFFFFFL);
	}

	public ImpulseVector getNodeAttr(int dom, int attr) {
		return nodeAttrs.get(domAttrKey(dom, attr));
	}

	public OffHeapAttrColumn getOffHeapNodeAttr(int dom, int attr) {
		return offHeapNodeAttrs.get(domAttrKey(dom, attr));
	}

	public boolean hasNodeAttr(int dom, int attr) {
		long key = domAttrKey(dom, attr);
		return nodeAttrs.containsKey(key) || offHeapNodeAttrs.containsKey(key);
	}

	public String[] getKeyCatalog(int dom) {
		return keyCatalogs.get(dom);
	}

	public KeyResolver getOffHeapKeyResolver(int dom) {
		return offHeapKeyResolvers.get(dom);
	}

	public boolean hasKeyCatalog(int dom) {
		return keyCatalogs.containsKey(dom) || offHeapKeyResolvers.containsKey(dom);
	}

	public OffHeapSecondaryIndex getZoneMapIndex(int dom, int attr) {
		return zoneMapIndexes.get(domAttrKey(dom, attr));
	}

	public OffHeapSecondaryIndex getPermutationIndex(int dom, int attr) {
		return permutationIndexes.get(domAttrKey(dom, attr));
	}

	public boolean hasIndex(int dom, int attr) {
		long key = domAttrKey(dom, attr);
		return indexes.containsKey(key) || zoneMapIndexes.containsKey(key) || permutationIndexes.containsKey(key);
	}
}
