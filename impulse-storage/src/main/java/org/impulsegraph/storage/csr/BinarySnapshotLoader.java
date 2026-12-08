package org.impulsegraph.storage.csr;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.*;
import java.util.function.BiFunction;

import org.impulsegraph.api.memory.OffHeapArena;
import org.impulsegraph.api.memory.OffHeapSlice;
import org.impulsegraph.api.util.ImpulseAssert;

import static org.impulsegraph.spec.v0_9.ImpulseLayoutsV0_9.SPEC_MAGIC;

public final class BinarySnapshotLoader {

	public static final int SNAPSHOT_MAGIC = SPEC_MAGIC;

	private BinarySnapshotLoader() {
	}

	public static class LoadedDomain {
		private final int domainId;
		private final String name;
		private final byte keyType;
		private final byte denseIdWidth;
		private final long nodeCount;
		private final int attrCount;
		private final int keyAttrIndex;
		private final List<LoadedAttribute> attributes;
		private final List<OffHeapSlice> attributeSegments;
		private final List<OffHeapSlice> validitySegments;
		private final List<OffHeapSlice> offsetsSegments;
		private volatile OffHeapSlice mphfIndexSegment = OffHeapSlice.NULL;
		private volatile OffHeapSlice permKeyIndexSegment = OffHeapSlice.NULL;

		public LoadedDomain(int domainId, String name, byte keyType) {
			this(domainId, name, keyType, (byte) 0, 0L, 0xFFFF, List.of(), List.of(), List.of(), List.of());
		}

		public LoadedDomain(int domainId, String name, byte keyType, long nodeCount) {
			this(domainId, name, keyType, (byte) 0, nodeCount, 0xFFFF, List.of(), List.of(), List.of(), List.of());
		}

		public LoadedDomain(int domainId, String name, byte keyType, long nodeCount, int keyAttrIndex,
				List<LoadedAttribute> attributes) {
			this(domainId, name, keyType, (byte) 0, nodeCount, keyAttrIndex, attributes, List.of(), List.of(),
					List.of());
		}

		public LoadedDomain(int domainId, String name, byte keyType, long nodeCount, int keyAttrIndex,
				List<LoadedAttribute> attributes, List<OffHeapSlice> attributeSegments,
				List<OffHeapSlice> validitySegments, List<OffHeapSlice> offsetsSegments) {
			this(domainId, name, keyType, (byte) 0, nodeCount, keyAttrIndex, attributes, attributeSegments,
					validitySegments, offsetsSegments);
		}

		public LoadedDomain(int domainId, String name, byte keyType, byte denseIdWidth, long nodeCount,
				int keyAttrIndex, List<LoadedAttribute> attributes, List<OffHeapSlice> attributeSegments,
				List<OffHeapSlice> validitySegments, List<OffHeapSlice> offsetsSegments) {
			this.domainId = domainId;
			this.name = name;
			this.keyType = keyType;
			this.denseIdWidth = denseIdWidth;
			this.nodeCount = nodeCount;
			this.attrCount = attributes != null ? attributes.size() : 0;
			this.keyAttrIndex = keyAttrIndex;
			this.attributes = attributes != null ? List.copyOf(attributes) : List.of();
			this.attributeSegments = attributeSegments != null ? List.copyOf(attributeSegments) : List.of();
			this.validitySegments = validitySegments != null ? List.copyOf(validitySegments) : List.of();
			this.offsetsSegments = offsetsSegments != null ? List.copyOf(offsetsSegments) : List.of();
		}

		void attachKeyIndex(LoadedIndex idx) {
			if (idx == null || idx.relationId() != 0xFFFF || idx.dataSegment() == null || idx.dataSegment().isNull()
					|| idx.dataSegment().byteSize() == 0L) {
				return;
			}
			int type = Byte.toUnsignedInt(idx.indexType());
			if (type == 0x04) { // IMP_INDEX_MINIMAL_PERFECT_HASH
				if (idx.attributeIndex() == keyAttrIndex || idx.attributeIndex() == 0
						|| idx.attributeIndex() == 0xFFFF) {
					this.mphfIndexSegment = idx.dataSegment();
				}
			} else if (type == 0x01) { // IMP_INDEX_PERMUTATION
				if (keyAttrIndex != 0xFFFF && idx.attributeIndex() == keyAttrIndex) {
					this.permKeyIndexSegment = idx.dataSegment();
				}
			}
		}

		LoadedDomain withDomainId(int newDomainId) {
			LoadedDomain copy = new LoadedDomain(newDomainId, name, keyType, denseIdWidth, nodeCount, keyAttrIndex,
					attributes, attributeSegments, validitySegments, offsetsSegments);
			copy.mphfIndexSegment = this.mphfIndexSegment;
			copy.permKeyIndexSegment = this.permKeyIndexSegment;
			return copy;
		}

		public int domainId() {
			return domainId;
		}
		public String name() {
			return name;
		}
		public byte keyType() {
			return keyType;
		}
		public byte denseIdWidth() {
			return denseIdWidth;
		}
		public long nodeCount() {
			return nodeCount;
		}
		public int attrCount() {
			return attrCount;
		}
		public int attributeCount() {
			return attrCount;
		}
		public int keyAttrIndex() {
			return keyAttrIndex;
		}
		public List<LoadedAttribute> attributes() {
			return attributes;
		}
		public List<OffHeapSlice> attributeSegments() {
			return attributeSegments;
		}
		public List<OffHeapSlice> validitySegments() {
			return validitySegments;
		}
		public List<OffHeapSlice> offsetsSegments() {
			return offsetsSegments;
		}

		public LoadedAttribute getAttribute(int index) {
			return (index >= 0 && index < attributes.size()) ? attributes.get(index) : null;
		}

		public LoadedAttribute getAttribute(String attrName) {
			if (attrName == null)
				return null;
			for (LoadedAttribute attr : attributes) {
				if (attr.name().equalsIgnoreCase(attrName)) {
					return attr;
				}
			}
			return null;
		}

		public int getAttributeIndex(String attrName) {
			if (attrName == null)
				return -1;
			for (int i = 0; i < attributes.size(); i++) {
				if (attributes.get(i).name().equalsIgnoreCase(attrName)) {
					return i;
				}
			}
			return -1;
		}

		public OffHeapSlice getAttributeSegment(int index) {
			return (index >= 0 && index < attributeSegments.size()) ? attributeSegments.get(index) : OffHeapSlice.NULL;
		}

		public OffHeapSlice getAttributeSegment(String attrName) {
			int idx = getAttributeIndex(attrName);
			return idx >= 0 ? getAttributeSegment(idx) : OffHeapSlice.NULL;
		}

		public OffHeapSlice getValiditySegment(int index) {
			return (index >= 0 && index < validitySegments.size()) ? validitySegments.get(index) : OffHeapSlice.NULL;
		}

		public OffHeapSlice getValiditySegment(String attrName) {
			int idx = getAttributeIndex(attrName);
			return idx >= 0 ? getValiditySegment(idx) : OffHeapSlice.NULL;
		}

		public OffHeapSlice getOffsetsSegment(int index) {
			return (index >= 0 && index < offsetsSegments.size()) ? offsetsSegments.get(index) : OffHeapSlice.NULL;
		}

		public OffHeapSlice getOffsetsSegment(String attrName) {
			int idx = getAttributeIndex(attrName);
			return idx >= 0 ? getOffsetsSegment(idx) : OffHeapSlice.NULL;
		}

		public LoadedAttribute getKeyAttribute() {
			return (keyAttrIndex >= 0 && keyAttrIndex < attributes.size()) ? attributes.get(keyAttrIndex) : null;
		}

		public org.impulsegraph.api.meta.DomainMeta toDomainMeta() {
			List<org.impulsegraph.api.meta.AttributeMeta> attrMetas = new ArrayList<>(attributes.size());
			for (LoadedAttribute a : attributes) {
				attrMetas.add(a.toAttributeMeta());
			}
			return new org.impulsegraph.api.meta.DomainMeta(domainId, name, keyType, denseIdWidth, nodeCount,
					keyAttrIndex, attrMetas);
		}

		private boolean isKeyValid(LoadedAttribute keyAttr, OffHeapSlice valSeg, long denseId) {
			if (!keyAttr.isNullable()) {
				return true;
			}
			if (valSeg != null && !valSeg.isNull() && (denseId >>> 3) < valSeg.byteSize()) {
				byte b = valSeg.getByte(denseId >>> 3);
				return (b & (1 << (int) (denseId & 7L))) != 0;
			}
			return true;
		}

		/**
		 * Resolves external business key string for the given dense ID via §5.1 O(1)
		 * array lookup.
		 */
		public String resolveKey(long denseId) {
			if (denseId < 0 || denseId >= nodeCount || denseId > Integer.MAX_VALUE) {
				return null;
			}
			if (keyAttrIndex < 0 || keyAttrIndex >= attributes.size()) {
				return null;
			}
			LoadedAttribute keyAttr = attributes.get(keyAttrIndex);
			OffHeapSlice valSeg = keyAttr.isNullable() ? getValiditySegment(keyAttrIndex) : OffHeapSlice.NULL;
			if (!isKeyValid(keyAttr, valSeg, denseId)) {
				return null;
			}
			OffHeapSlice dataSeg = getAttributeSegment(keyAttrIndex);
			if (dataSeg == null || dataSeg.isNull()) {
				return null;
			}
			OffHeapSlice offsSeg = getOffsetsSegment(keyAttrIndex);
			boolean hasOffsets = offsSeg != null && !offsSeg.isNull() && offsSeg.byteSize() >= (denseId + 2L) * 4L;
			byte code = (byte) (keyAttr.typeCode() & 0x7F);
			if ((code == 0x0B || code == 0x09) && hasOffsets) { // VAR_STRING
				long start = Integer.toUnsignedLong(offsSeg.getIntAtIndexLE(denseId));
				long end = Integer.toUnsignedLong(offsSeg.getIntAtIndexLE(denseId + 1L));
				if (end < start || end > dataSeg.byteSize() || (end - start) > Integer.MAX_VALUE) {
					ImpulseAssert.checkWellFormed(false, () -> "Corrupt VAR_STRING key offsets at denseId=" + denseId
							+ ": start=" + start + ", end=" + end + ", dataBytes=" + dataSeg.byteSize());
					throw new IllegalArgumentException("Corrupt VAR_STRING key offsets at denseId=" + denseId
							+ ": start=" + start + ", end=" + end + ", dataBytes=" + dataSeg.byteSize());
				}
				return decodeStrictUtf8(dataSeg.asByteBuffer(start, end - start),
						"VAR_STRING primary key for domain '" + name + "' at denseId=" + denseId);
			} else if (code == 0x04 || code == 0x08 || (code == 0x09 && !hasOffsets) || (code == 0x0C && nodeCount > 0
					&& nodeCount <= Long.MAX_VALUE / 8L && dataSeg.byteSize() == nodeCount * 8L)) { // INT64 / TS64
				if ((denseId + 1L) * 8L <= dataSeg.byteSize()) {
					return String.valueOf(dataSeg.getLongAtIndexLE(denseId));
				}
			} else if (code == 0x14) { // UINT64
				if ((denseId + 1L) * 8L <= dataSeg.byteSize()) {
					return Long.toUnsignedString(dataSeg.getLongAtIndexLE(denseId));
				}
			} else if (code == 0x03 || (code == 0x0B && !hasOffsets)) { // INT32 / DATE32
				if ((denseId + 1L) * 4L <= dataSeg.byteSize()) {
					return String.valueOf(dataSeg.getIntAtIndexLE(denseId));
				}
			} else if (code == 0x13) { // UINT32
				if ((denseId + 1L) * 4L <= dataSeg.byteSize()) {
					return Long.toString(Integer.toUnsignedLong(dataSeg.getIntAtIndexLE(denseId)));
				}
			} else if (code == 0x02) { // INT16
				if ((denseId + 1L) * 2L <= dataSeg.byteSize()) {
					return String.valueOf(dataSeg.getShortAtIndexLE(denseId));
				}
			} else if (code == 0x12) { // UINT16
				if ((denseId + 1L) * 2L <= dataSeg.byteSize()) {
					return Integer.toString(Short.toUnsignedInt(dataSeg.getShortAtIndexLE(denseId)));
				}
			} else if (code == 0x01) { // INT8
				if ((denseId + 1L) <= dataSeg.byteSize()) {
					return String.valueOf(dataSeg.getByte(denseId));
				}
			} else if (code == 0x11) { // UINT8
				if ((denseId + 1L) <= dataSeg.byteSize()) {
					return Integer.toString(Byte.toUnsignedInt(dataSeg.getByte(denseId)));
				}
			} else if (code == 0x0C || (code == 0x0A && keyAttr.dimension() == 16)) { // UUID128 / FIXED_BYTES[16]
				if ((denseId + 1L) * 16L <= dataSeg.byteSize()) {
					long mostSig = dataSeg.getLongBE(denseId * 16L);
					long leastSig = dataSeg.getLongBE(denseId * 16L + 8L);
					return new UUID(mostSig, leastSig).toString();
				}
			}
			return null;
		}

		/**
		 * Resolves dense node ID ({@code 0 .. N_d - 1}) for the given external business
		 * key string without materializing a heap reverse-index cache or allocating
		 * per-node Java {@link String}s:
		 * <ol>
		 * <li>O(1) off-heap Section 4 MPHF ({@code 0x04}) lookup when present;</li>
		 * <li>O(log N) off-heap Section 4 Permutation ({@code 0x01}) binary search when
		 * present;</li>
		 * <li>Zero-String-allocation off-heap UTF-8/primitive comparison fallback when
		 * no Section 4 key index is present.</li>
		 * </ol>
		 */
		public long resolveDenseId(String key) {
			if (key == null) {
				return -1L;
			}
			if (nodeCount < 0 || nodeCount > Integer.MAX_VALUE) {
				ImpulseAssert.checkWellFormed(false,
						() -> "Invalid domain nodeCount for reverse key lookup: " + nodeCount);
				throw new IllegalArgumentException("Invalid domain nodeCount for reverse key lookup: " + nodeCount);
			}
			// 1. O(1) off-heap Section 4 MPHF (0x04) lookup
			OffHeapSlice mphfSeg = this.mphfIndexSegment;
			if (mphfSeg != null && !mphfSeg.isNull() && mphfSeg.byteSize() >= 32L) {
				long res = lookupMphf(mphfSeg, key);
				if (res != Long.MIN_VALUE) {
					return res;
				}
			}
			if (keyAttrIndex < 0 || keyAttrIndex >= attributes.size() || nodeCount == 0L) {
				return -1L;
			}
			LoadedAttribute keyAttr = attributes.get(keyAttrIndex);
			OffHeapSlice dataSeg = getAttributeSegment(keyAttrIndex);
			if (dataSeg == null || dataSeg.isNull()) {
				return -1L;
			}
			OffHeapSlice valSeg = keyAttr.isNullable() ? getValiditySegment(keyAttrIndex) : OffHeapSlice.NULL;
			OffHeapSlice offsSeg = getOffsetsSegment(keyAttrIndex);
			byte code = (byte) (keyAttr.typeCode() & 0x7F);
			boolean fullVarOffsets = offsSeg != null && !offsSeg.isNull()
					&& offsSeg.byteSize() >= (nodeCount + 1L) * 4L;

			// 2. O(log N) off-heap Section 4 Permutation (0x01) binary search
			OffHeapSlice permSeg = this.permKeyIndexSegment;
			if (permSeg != null && !permSeg.isNull() && permSeg.byteSize() >= nodeCount * 4L) {
				long res = lookupPermutation(permSeg, key, keyAttr, code, dataSeg, valSeg, offsSeg, fullVarOffsets);
				if (res != Long.MIN_VALUE) {
					return res;
				}
			}

			// 3. Zero-String-allocation off-heap direct scan fallback
			return scanKeyColumnOffHeap(key, keyAttr, code, dataSeg, valSeg, offsSeg, fullVarOffsets);
		}

		/**
		 * Queries a C-ABI Section 4 MPHF (0x04) payload off-heap in O(1) expected time.
		 * Returns {@code >= 0} on hit, {@code -1L} on definitive miss, or
		 * {@code Long.MIN_VALUE} if the payload is malformed / inapplicable.
		 */
		private static long lookupMphf(OffHeapSlice mphfSeg, String key) {
			long bytes = mphfSeg.byteSize();
			if (bytes < 32L) {
				return Long.MIN_VALUE;
			}
			long keyCount = mphfSeg.getLongLE(0L);
			long seed = mphfSeg.getLongLE(8L);
			long strBytes = Integer.toUnsignedLong(mphfSeg.getIntLE(16L));
			if (keyCount <= 0L || strBytes == 0L || strBytes > bytes - 32L) {
				return Long.MIN_VALUE;
			}
			long tableOffset = 32L + strBytes;
			if (Long.compareUnsigned(keyCount, (bytes - tableOffset) / 8L) > 0) {
				return Long.MIN_VALUE;
			}
			if (mphfSeg.getByte(32L + strBytes - 1L) != 0) {
				return Long.MIN_VALUE;
			}
			byte[] keyUtf8 = key.getBytes(StandardCharsets.UTF_8);
			for (byte b : keyUtf8) {
				if (b == 0) {
					return -1L; // C-string MPHF cannot store embedded NUL
				}
			}
			OffHeapSlice keySlice = OffHeapSlice.ofArray(keyUtf8);
			long hash = 0xcbf29ce484222325L ^ seed;
			for (byte b : keyUtf8) {
				hash ^= (b & 0xFFL);
				hash *= 0x100000001b3L;
			}
			long startSlot = Long.remainderUnsigned(hash, keyCount);
			for (long step = 0L; step < keyCount; step++) {
				long slot = startSlot + step;
				if (Long.compareUnsigned(slot, keyCount) >= 0) {
					slot -= keyCount;
				}
				long entryOff = tableOffset + slot * 8L;
				long keyStrOff = Integer.toUnsignedLong(mphfSeg.getIntLE(entryOff));
				if (keyStrOff == 0L) {
					return -1L;
				}
				if (keyStrOff >= strBytes) {
					return Long.MIN_VALUE;
				}
				long poolPos = 32L + keyStrOff;
				if (keyStrOff + keyUtf8.length < strBytes && mphfSeg.getByte(poolPos + keyUtf8.length) == 0) {
					if (keyUtf8.length == 0 || mphfSeg.mismatch(poolPos, poolPos + keyUtf8.length, keySlice, 0L,
							keyUtf8.length) == -1L) {
						return Integer.toUnsignedLong(mphfSeg.getIntLE(entryOff + 4L));
					}
				}
			}
			return -1L;
		}

		/**
		 * Binary-searches a Section 4 Permutation (0x01) index off-heap in O(log N)
		 * without allocating Java Strings per probe. Returns {@code >= 0} on hit,
		 * {@code -1L} on definitive miss, or {@code Long.MIN_VALUE} if inapplicable.
		 */
		private long lookupPermutation(OffHeapSlice permSeg, String key, LoadedAttribute keyAttr, byte code,
				OffHeapSlice dataSeg, OffHeapSlice valSeg, OffHeapSlice offsSeg, boolean fullVarOffsets) {
			long bytes = permSeg.byteSize();
			long permDataOff;
			if (bytes >= 16L + nodeCount * 4L && permSeg.getLongLE(0L) == nodeCount && permSeg.getLongLE(8L) == 0L) {
				permDataOff = 16L;
			} else if (bytes >= nodeCount * 4L) {
				permDataOff = 0L;
			} else {
				return Long.MIN_VALUE;
			}
			boolean isVarString = (code == 0x0B || code == 0x09) && fullVarOffsets;
			boolean isI64 = code == 0x04 || code == 0x08 || (code == 0x09 && !fullVarOffsets) || (code == 0x0C
					&& nodeCount > 0 && nodeCount <= Long.MAX_VALUE / 8L && dataSeg.byteSize() == nodeCount * 8L);
			boolean isU64 = code == 0x14;
			boolean isI32 = code == 0x03 || (code == 0x0B && !fullVarOffsets);
			boolean isU32 = code == 0x13;
			if (!isVarString && !isI64 && !isU64 && !isI32 && !isU32) {
				return Long.MIN_VALUE;
			}
			byte[] keyUtf8 = null;
			long targetLong = 0L;
			int targetInt = 0;
			if (isVarString) {
				keyUtf8 = key.getBytes(StandardCharsets.UTF_8);
			} else if (isI64) {
				try {
					targetLong = Long.parseLong(key);
					if (!String.valueOf(targetLong).equals(key)) {
						return -1L;
					}
				} catch (NumberFormatException ex) {
					return -1L;
				}
			} else if (isU64) {
				try {
					if (code == 0x14) {
						targetLong = Long.parseUnsignedLong(key);
						if (!Long.toUnsignedString(targetLong).equals(key)) {
							return -1L;
						}
					} else {
						targetLong = Long.parseLong(key);
						if (!String.valueOf(targetLong).equals(key)) {
							return -1L;
						}
					}
				} catch (NumberFormatException ex) {
					return -1L;
				}
			} else if (isI32) {
				try {
					targetInt = Integer.parseInt(key);
					if (!String.valueOf(targetInt).equals(key)) {
						return -1L;
					}
				} catch (NumberFormatException ex) {
					return -1L;
				}
			} else {
				try {
					long v = Long.parseLong(key);
					if (v < 0L || v > 0xFFFF_FFFFL || !Long.toString(v).equals(key)) {
						return -1L;
					}
					targetInt = (int) v;
				} catch (NumberFormatException ex) {
					return -1L;
				}
			}

			long lo = 0L;
			long hi = nodeCount;
			while (lo < hi) {
				long mid = lo + ((hi - lo) >>> 1);
				long cand = Integer.toUnsignedLong(permSeg.getIntLE(permDataOff + mid * 4L));
				if (cand >= nodeCount) {
					return Long.MIN_VALUE;
				}
				if (!isKeyValid(keyAttr, valSeg, cand)) {
					hi = mid; // NULLs sort last
					continue;
				}
				int cmp;
				if (isVarString) {
					long s = Integer.toUnsignedLong(offsSeg.getIntAtIndexLE(cand));
					long e = Integer.toUnsignedLong(offsSeg.getIntAtIndexLE(cand + 1L));
					if (e < s || e > dataSeg.byteSize()) {
						return Long.MIN_VALUE;
					}
					cmp = compareOffHeapBytes(dataSeg, s, e, keyUtf8);
				} else if (isI64) {
					if ((cand + 1L) * 8L > dataSeg.byteSize()) {
						return Long.MIN_VALUE;
					}
					cmp = Long.compare(dataSeg.getLongAtIndexLE(cand), targetLong);
				} else if (isU64) {
					if ((cand + 1L) * 8L > dataSeg.byteSize()) {
						return Long.MIN_VALUE;
					}
					cmp = Long.compareUnsigned(dataSeg.getLongAtIndexLE(cand), targetLong);
				} else if (isI32) {
					if ((cand + 1L) * 4L > dataSeg.byteSize()) {
						return Long.MIN_VALUE;
					}
					cmp = Integer.compare(dataSeg.getIntAtIndexLE(cand), targetInt);
				} else {
					if ((cand + 1L) * 4L > dataSeg.byteSize()) {
						return Long.MIN_VALUE;
					}
					cmp = Integer.compareUnsigned(dataSeg.getIntAtIndexLE(cand), targetInt);
				}
				if (cmp == 0) {
					return cand;
				} else if (cmp < 0) {
					lo = mid + 1L;
				} else {
					hi = mid;
				}
			}
			return -1L;
		}

		private static int compareOffHeapBytes(OffHeapSlice seg, long start, long end, byte[] target) {
			long len = end - start;
			long minLen = Math.min(len, target.length);
			for (long i = 0L; i < minLen; i++) {
				int a = Byte.toUnsignedInt(seg.getByte(start + i));
				int b = Byte.toUnsignedInt(target[(int) i]);
				if (a != b) {
					return a - b;
				}
			}
			return Long.compare(len, target.length);
		}

		private long scanKeyColumnOffHeap(String key, LoadedAttribute keyAttr, byte code, OffHeapSlice dataSeg,
				OffHeapSlice valSeg, OffHeapSlice offsSeg, boolean fullVarOffsets) {
			if ((code == 0x0B || code == 0x09) && fullVarOffsets) {
				byte[] keyUtf8 = key.getBytes(StandardCharsets.UTF_8);
				OffHeapSlice keySlice = OffHeapSlice.ofArray(keyUtf8);
				long targetLen = keyUtf8.length;
				long dataSize = dataSeg.byteSize();
				for (long i = 0L; i < nodeCount; i++) {
					if (!isKeyValid(keyAttr, valSeg, i)) {
						continue;
					}
					long start = Integer.toUnsignedLong(offsSeg.getIntAtIndexLE(i));
					long end = Integer.toUnsignedLong(offsSeg.getIntAtIndexLE(i + 1L));
					if (end < start || end > dataSize || (end - start) > Integer.MAX_VALUE) {
						final long badId = i;
						ImpulseAssert.checkWellFormed(false, () -> "Corrupt VAR_STRING key offsets at denseId=" + badId
								+ ": start=" + start + ", end=" + end + ", dataBytes=" + dataSize);
						throw new IllegalArgumentException("Corrupt VAR_STRING key offsets at denseId=" + badId
								+ ": start=" + start + ", end=" + end + ", dataBytes=" + dataSize);
					}
					if ((end - start) != targetLen) {
						validateUtf8Slice(dataSeg, start, (int) (end - start));
						continue;
					}
					if (targetLen == 0L || dataSeg.mismatch(start, end, keySlice, 0L, targetLen) == -1L) {
						return i;
					}
					validateUtf8Slice(dataSeg, start, (int) (end - start));
				}
				return -1L;
			}
			boolean hasPartialOffsets = offsSeg != null && !offsSeg.isNull() && offsSeg.byteSize() >= 8L;
			if ((code == 0x0B || code == 0x09) && hasPartialOffsets) {
				byte[] keyUtf8 = key.getBytes(StandardCharsets.UTF_8);
				OffHeapSlice keySlice = OffHeapSlice.ofArray(keyUtf8);
				for (long i = 0L; i < nodeCount; i++) {
					if (!isKeyValid(keyAttr, valSeg, i)) {
						continue;
					}
					if (offsSeg.byteSize() >= (i + 2L) * 4L) {
						long start = Integer.toUnsignedLong(offsSeg.getIntAtIndexLE(i));
						long end = Integer.toUnsignedLong(offsSeg.getIntAtIndexLE(i + 1L));
						if (end < start || end > dataSeg.byteSize() || (end - start) > Integer.MAX_VALUE) {
							final long badId = i;
							throw new IllegalArgumentException("Corrupt VAR_STRING key offsets at denseId=" + badId);
						}
						if ((end - start) == keyUtf8.length && (keyUtf8.length == 0
								|| dataSeg.mismatch(start, end, keySlice, 0L, keyUtf8.length) == -1L)) {
							return i;
						}
						validateUtf8Slice(dataSeg, start, (int) (end - start));
					} else if (key.equals(resolveKey(i))) {
						return i;
					}
				}
				return -1L;
			}
			if (code == 0x04 || code == 0x08 || (code == 0x09 && !fullVarOffsets) || (code == 0x0C && nodeCount > 0
					&& nodeCount <= Long.MAX_VALUE / 8L && dataSeg.byteSize() == nodeCount * 8L)) {
				long target;
				try {
					target = Long.parseLong(key);
				} catch (NumberFormatException ex) {
					return -1L;
				}
				if (!String.valueOf(target).equals(key)) {
					return -1L;
				}
				long limit = Math.min(nodeCount, dataSeg.byteSize() / 8L);
				for (long i = 0L; i < limit; i++) {
					if (isKeyValid(keyAttr, valSeg, i) && dataSeg.getLongAtIndexLE(i) == target) {
						return i;
					}
				}
				return -1L;
			}
			if (code == 0x14) {
				long target;
				try {
					target = Long.parseUnsignedLong(key);
				} catch (NumberFormatException ex) {
					return -1L;
				}
				if (!Long.toUnsignedString(target).equals(key)) {
					return -1L;
				}
				long limit = Math.min(nodeCount, dataSeg.byteSize() / 8L);
				for (long i = 0L; i < limit; i++) {
					if (isKeyValid(keyAttr, valSeg, i) && dataSeg.getLongAtIndexLE(i) == target) {
						return i;
					}
				}
				return -1L;
			}
			if (code == 0x03 || (code == 0x0B && !fullVarOffsets)) {
				int target;
				try {
					target = Integer.parseInt(key);
				} catch (NumberFormatException ex) {
					return -1L;
				}
				if (!String.valueOf(target).equals(key)) {
					return -1L;
				}
				long limit = Math.min(nodeCount, dataSeg.byteSize() / 4L);
				for (long i = 0L; i < limit; i++) {
					if (isKeyValid(keyAttr, valSeg, i) && dataSeg.getIntAtIndexLE(i) == target) {
						return i;
					}
				}
				return -1L;
			}
			if (code == 0x13) {
				long target;
				try {
					target = Long.parseLong(key);
				} catch (NumberFormatException ex) {
					return -1L;
				}
				if (target < 0L || target > 0xFFFF_FFFFL || !Long.toString(target).equals(key)) {
					return -1L;
				}
				int targetInt = (int) target;
				long limit = Math.min(nodeCount, dataSeg.byteSize() / 4L);
				for (long i = 0L; i < limit; i++) {
					if (isKeyValid(keyAttr, valSeg, i) && dataSeg.getIntAtIndexLE(i) == targetInt) {
						return i;
					}
				}
				return -1L;
			}
			if (code == 0x02) {
				short target;
				try {
					target = Short.parseShort(key);
				} catch (NumberFormatException ex) {
					return -1L;
				}
				if (!String.valueOf(target).equals(key)) {
					return -1L;
				}
				long limit = Math.min(nodeCount, dataSeg.byteSize() / 2L);
				for (long i = 0L; i < limit; i++) {
					if (isKeyValid(keyAttr, valSeg, i) && dataSeg.getShortAtIndexLE(i) == target) {
						return i;
					}
				}
				return -1L;
			}
			if (code == 0x12) {
				int target;
				try {
					target = Integer.parseInt(key);
				} catch (NumberFormatException ex) {
					return -1L;
				}
				if (target < 0 || target > 0xFFFF || !Integer.toString(target).equals(key)) {
					return -1L;
				}
				short targetShort = (short) target;
				long limit = Math.min(nodeCount, dataSeg.byteSize() / 2L);
				for (long i = 0L; i < limit; i++) {
					if (isKeyValid(keyAttr, valSeg, i) && dataSeg.getShortAtIndexLE(i) == targetShort) {
						return i;
					}
				}
				return -1L;
			}
			if (code == 0x01) {
				byte target;
				try {
					target = Byte.parseByte(key);
				} catch (NumberFormatException ex) {
					return -1L;
				}
				if (!String.valueOf(target).equals(key)) {
					return -1L;
				}
				long limit = Math.min(nodeCount, dataSeg.byteSize());
				for (long i = 0L; i < limit; i++) {
					if (isKeyValid(keyAttr, valSeg, i) && dataSeg.getByte(i) == target) {
						return i;
					}
				}
				return -1L;
			}
			if (code == 0x11) {
				int target;
				try {
					target = Integer.parseInt(key);
				} catch (NumberFormatException ex) {
					return -1L;
				}
				if (target < 0 || target > 0xFF || !Integer.toString(target).equals(key)) {
					return -1L;
				}
				byte targetByte = (byte) target;
				long limit = Math.min(nodeCount, dataSeg.byteSize());
				for (long i = 0L; i < limit; i++) {
					if (isKeyValid(keyAttr, valSeg, i) && dataSeg.getByte(i) == targetByte) {
						return i;
					}
				}
				return -1L;
			}
			if (code == 0x0C || (code == 0x0A && keyAttr.dimension() == 16)) {
				UUID target;
				try {
					target = UUID.fromString(key);
				} catch (IllegalArgumentException ex) {
					return -1L;
				}
				if (!target.toString().equals(key)) {
					return -1L;
				}
				long hi = target.getMostSignificantBits();
				long lo = target.getLeastSignificantBits();
				long limit = Math.min(nodeCount, dataSeg.byteSize() / 16L);
				for (long i = 0L; i < limit; i++) {
					if (isKeyValid(keyAttr, valSeg, i) && dataSeg.getLongBE(i * 16L) == hi
							&& dataSeg.getLongBE(i * 16L + 8L) == lo) {
						return i;
					}
				}
				return -1L;
			}
			return -1L;
		}

		private static void validateUtf8Slice(OffHeapSlice seg, long start, int len) {
			int i = 0;
			while (i < len) {
				int b0 = seg.getByte(start + i) & 0xFF;
				if (b0 < 0x80) {
					i++;
				} else if ((b0 & 0xE0) == 0xC0) {
					if (b0 < 0xC2 || i + 1 >= len) {
						throw new IllegalArgumentException("Corrupt UTF-8 in VAR_STRING key payload");
					}
					int b1 = seg.getByte(start + i + 1) & 0xFF;
					if ((b1 & 0xC0) != 0x80) {
						throw new IllegalArgumentException("Corrupt UTF-8 in VAR_STRING key payload");
					}
					i += 2;
				} else if ((b0 & 0xF0) == 0xE0) {
					if (i + 2 >= len) {
						throw new IllegalArgumentException("Corrupt UTF-8 in VAR_STRING key payload");
					}
					int b1 = seg.getByte(start + i + 1) & 0xFF;
					int b2 = seg.getByte(start + i + 2) & 0xFF;
					if ((b1 & 0xC0) != 0x80 || (b2 & 0xC0) != 0x80 || (b0 == 0xE0 && b1 < 0xA0)
							|| (b0 == 0xED && b1 >= 0xA0)) {
						throw new IllegalArgumentException("Corrupt UTF-8 in VAR_STRING key payload");
					}
					i += 3;
				} else if ((b0 & 0xF8) == 0xF0) {
					if (b0 > 0xF4 || i + 3 >= len) {
						throw new IllegalArgumentException("Corrupt UTF-8 in VAR_STRING key payload");
					}
					int b1 = seg.getByte(start + i + 1) & 0xFF;
					int b2 = seg.getByte(start + i + 2) & 0xFF;
					int b3 = seg.getByte(start + i + 3) & 0xFF;
					if ((b1 & 0xC0) != 0x80 || (b2 & 0xC0) != 0x80 || (b3 & 0xC0) != 0x80 || (b0 == 0xF0 && b1 < 0x90)
							|| (b0 == 0xF4 && b1 > 0x8F)) {
						throw new IllegalArgumentException("Corrupt UTF-8 in VAR_STRING key payload");
					}
					i += 4;
				} else {
					throw new IllegalArgumentException("Corrupt UTF-8 in VAR_STRING key payload");
				}
			}
		}
	}

	public static class LoadedRelation {
		private final int relationId;
		private final int srcDomainId;
		private final int tgtDomainId;
		private final byte encodingId;
		private final byte nodeIdWidth;
		private final byte edgeIndexWidth;
		private final long nodeCount;
		private final long edgeCount;
		private final long csrRowOffOffset;
		private final long csrRowOffBytes;
		private final long csrColIdxOffset;
		private final long csrColIdxBytes;
		private final List<LoadedAttribute> attributes;

		public LoadedRelation(int relationId, int srcDomainId, int tgtDomainId, byte encodingId, byte nodeIdWidth,
				byte edgeIndexWidth, long nodeCount, long edgeCount, long csrRowOffOffset, long csrRowOffBytes,
				long csrColIdxOffset, long csrColIdxBytes, List<LoadedAttribute> attributes) {
			this.relationId = relationId;
			this.srcDomainId = srcDomainId;
			this.tgtDomainId = tgtDomainId;
			this.encodingId = encodingId;
			this.nodeIdWidth = nodeIdWidth;
			this.edgeIndexWidth = edgeIndexWidth;
			this.nodeCount = nodeCount;
			this.edgeCount = edgeCount;
			this.csrRowOffOffset = csrRowOffOffset;
			this.csrRowOffBytes = csrRowOffBytes;
			this.csrColIdxOffset = csrColIdxOffset;
			this.csrColIdxBytes = csrColIdxBytes;
			this.attributes = attributes;
		}

		public int relationId() {
			return relationId;
		}
		public int srcDomainId() {
			return srcDomainId;
		}
		public int tgtDomainId() {
			return tgtDomainId;
		}
		public byte encodingId() {
			return encodingId;
		}
		public byte nodeIdWidth() {
			return nodeIdWidth;
		}
		public byte edgeIndexWidth() {
			return edgeIndexWidth;
		}
		public long nodeCount() {
			return nodeCount;
		}
		public long edgeCount() {
			return edgeCount;
		}
		public long csrRowOffOffset() {
			return csrRowOffOffset;
		}
		public long csrRowOffBytes() {
			return csrRowOffBytes;
		}
		public long csrColIdxOffset() {
			return csrColIdxOffset;
		}
		public long csrColIdxBytes() {
			return csrColIdxBytes;
		}
		public List<LoadedAttribute> attributes() {
			return attributes;
		}
	}

	public static class LoadedAttribute {
		private final String name;
		private final byte typeCode;
		private final boolean isNullable;
		private final int dimension;
		private final int precision;
		private final int scale;
		private final long validityOffset;
		private final long validityBytes;
		private final long dataOffset;
		private final long dataBytes;
		private final long offsetsOffset;
		private final long offsetsBytes;

		public LoadedAttribute(String name, byte typeCode, int dimension, long validityOffset, long validityBytes,
				long dataOffset, long dataBytes, long offsetsOffset, long offsetsBytes) {
			this(name, typeCode, dimension, 0, 0, validityOffset, validityBytes, dataOffset, dataBytes, offsetsOffset,
					offsetsBytes);
		}

		public LoadedAttribute(String name, byte typeCode, int dimension, int precision, int scale, long validityOffset,
				long validityBytes, long dataOffset, long dataBytes, long offsetsOffset, long offsetsBytes) {
			this.name = name;
			this.typeCode = (byte) (typeCode & 0x7F);
			this.isNullable = (typeCode & 0x80) != 0;
			this.dimension = dimension;
			this.precision = precision;
			this.scale = scale;
			this.validityOffset = validityOffset;
			this.validityBytes = validityBytes;
			this.dataOffset = dataOffset;
			this.dataBytes = dataBytes;
			this.offsetsOffset = offsetsOffset;
			this.offsetsBytes = offsetsBytes;
		}

		public String name() {
			return name;
		}
		public byte typeCode() {
			return typeCode;
		}
		public boolean isNullable() {
			return isNullable;
		}
		public int dimension() {
			return dimension;
		}
		public int precision() {
			return precision;
		}
		public int scale() {
			return scale;
		}
		public long validityOffset() {
			return validityOffset;
		}
		public long validityBytes() {
			return validityBytes;
		}
		public long dataOffset() {
			return dataOffset;
		}
		public long dataBytes() {
			return dataBytes;
		}
		public long offsetsOffset() {
			return offsetsOffset;
		}
		public long offsetsBytes() {
			return offsetsBytes;
		}

		public org.impulsegraph.api.meta.AttributeMeta toAttributeMeta() {
			byte fullTypeCode = (byte) (typeCode | (isNullable ? 0x80 : 0));
			return new org.impulsegraph.api.meta.AttributeMeta(name, fullTypeCode, typeCode, isNullable, dimension,
					precision, scale, validityOffset, validityBytes, dataOffset, dataBytes, offsetsOffset,
					offsetsBytes);
		}
	}

	public static class LoadedIndex {
		private final int indexId;
		private final int domainId;
		private final int relationId;
		private final int attributeIndex;
		private final byte indexType;
		private final String name;
		private final long dataOffset;
		private final long dataBytes;
		private final long payloadFeatureMask;
		private final OffHeapSlice dataSegment;

		public LoadedIndex(int indexId, int domainId, int relationId, int attributeIndex, byte indexType, String name,
				long dataOffset, long dataBytes, long payloadFeatureMask) {
			this(indexId, domainId, relationId, attributeIndex, indexType, name, dataOffset, dataBytes,
					payloadFeatureMask, OffHeapSlice.NULL);
		}

		public LoadedIndex(int indexId, int domainId, int relationId, int attributeIndex, byte indexType, String name,
				long dataOffset, long dataBytes, long payloadFeatureMask, OffHeapSlice dataSegment) {
			this.indexId = indexId;
			this.domainId = domainId;
			this.relationId = relationId;
			this.attributeIndex = attributeIndex;
			this.indexType = indexType;
			this.name = name;
			this.dataOffset = dataOffset;
			this.dataBytes = dataBytes;
			this.payloadFeatureMask = payloadFeatureMask;
			this.dataSegment = dataSegment != null ? dataSegment : OffHeapSlice.NULL;
		}

		public int indexId() {
			return indexId;
		}
		public int domainId() {
			return domainId;
		}
		public int relationId() {
			return relationId;
		}
		public int attributeIndex() {
			return attributeIndex;
		}

		public org.impulsegraph.api.meta.IndexMeta toIndexMeta() {
			return new org.impulsegraph.api.meta.IndexMeta(indexId, domainId, relationId, attributeIndex, indexType,
					name, dataOffset, dataBytes, payloadFeatureMask);
		}
		public byte indexType() {
			return indexType;
		}
		public String name() {
			return name;
		}
		public long dataOffset() {
			return dataOffset;
		}
		public long dataBytes() {
			return dataBytes;
		}
		public long payloadFeatureMask() {
			return payloadFeatureMask;
		}
		public OffHeapSlice dataSegment() {
			return dataSegment;
		}
	}

	public interface LoadedSnapshot extends AutoCloseable {
		int magic();
		short version();
		int domainCount();
		int relationCount();
		long timestampMs();
		long globalFeatures();

		LoadedDomain getDomain(int domainId);
		LoadedDomain getDomain(String name);
		LoadedRelation getRelation(int relationId);
		Map<Integer, LoadedDomain> domainsById();
		Map<String, LoadedDomain> domainsByName();
		Map<Integer, LoadedRelation> relationsById();
		GraphSnapshot graph();
		default GraphSnapshot getGraph() {
			return graph();
		}
		String getMetadata(String key);
		Map<String, String> getMetadataMap();
		default String getSha256Checksum() {
			return "";
		}
		default Set<String> getRelationNames() {
			return graph() != null ? graph().getAllRelationSnapshots().keySet() : Set.of();
		}
		default List<LoadedIndex> indices() {
			return List.of();
		}
	}

	public static class DefaultLoadedSnapshot implements LoadedSnapshot {
		private final int magic;
		private final short version;
		private final int domainCount;
		private final int relationCount;
		private final long timestampMs;
		private final long globalFeatures;
		private final Map<Integer, LoadedDomain> domainsById;
		private final Map<String, LoadedDomain> domainsByName;
		private final Map<Integer, LoadedRelation> relationsById;
		private final Map<String, String> metadata;
		private final List<LoadedIndex> indices;
		private final GraphSnapshot graph;

		public DefaultLoadedSnapshot(int magic, short version, GraphSnapshot graph,
				Map<Integer, LoadedDomain> domainsById, Map<String, LoadedDomain> domainsByName,
				Map<Integer, LoadedRelation> relationsById, Map<String, String> metadata) {
			this(magic, version, graph, domainsById, domainsByName, relationsById, metadata, List.of());
		}

		public DefaultLoadedSnapshot(int magic, short version, GraphSnapshot graph,
				Map<Integer, LoadedDomain> domainsById, Map<String, LoadedDomain> domainsByName,
				Map<Integer, LoadedRelation> relationsById, Map<String, String> metadata, List<LoadedIndex> indices) {
			this.magic = magic;
			this.version = version;
			this.domainCount = domainsById != null ? domainsById.size() : 0;
			this.relationCount = relationsById != null ? relationsById.size() : 0;
			org.impulsegraph.api.meta.SnapshotHeader hdr = graph != null ? graph.getHeader() : null;
			this.timestampMs = hdr != null ? hdr.timestampMs() : System.currentTimeMillis();
			this.globalFeatures = hdr != null ? hdr.requiredFeatures() : 0L;
			this.graph = graph;
			this.domainsById = domainsById != null ? Map.copyOf(domainsById) : Map.of();
			this.domainsByName = domainsByName != null ? Map.copyOf(domainsByName) : Map.of();
			this.relationsById = relationsById != null ? Map.copyOf(relationsById) : Map.of();
			this.metadata = metadata != null ? Map.copyOf(metadata) : Map.of();
			this.indices = indices != null ? List.copyOf(indices) : List.of();
		}

		@Override
		public String getSha256Checksum() {
			return graph != null ? graph.getSha256Checksum() : "";
		}

		@Override
		public List<LoadedIndex> indices() {
			return indices;
		}

		@Override
		public int magic() {
			return magic;
		}
		@Override
		public short version() {
			return version;
		}
		@Override
		public int domainCount() {
			return domainCount;
		}
		@Override
		public int relationCount() {
			return relationCount;
		}
		@Override
		public long timestampMs() {
			return timestampMs;
		}
		@Override
		public long globalFeatures() {
			return globalFeatures;
		}
		@Override
		public LoadedDomain getDomain(int domainId) {
			return domainsById.get(domainId);
		}
		@Override
		public LoadedDomain getDomain(String name) {
			return domainsByName.get(name);
		}
		@Override
		public LoadedRelation getRelation(int relationId) {
			return relationsById.get(relationId);
		}
		@Override
		public Map<Integer, LoadedDomain> domainsById() {
			return domainsById;
		}
		@Override
		public Map<String, LoadedDomain> domainsByName() {
			return domainsByName;
		}
		@Override
		public Map<Integer, LoadedRelation> relationsById() {
			return relationsById;
		}
		@Override
		public GraphSnapshot graph() {
			return graph;
		}
		@Override
		public String getMetadata(String key) {
			return key != null ? metadata.get(key) : null;
		}
		@Override
		public Map<String, String> getMetadataMap() {
			return metadata;
		}

		@Override
		public void close() {
			if (graph != null) {
				graph.close();
			}
		}
	}

	public static Path resolveSnapshotPath(Path filePath) {
		if (filePath == null)
			return null;
		if (java.nio.file.Files.exists(filePath)) {
			return filePath;
		}

		String envDir = System.getenv("IMPULSEGRAPH_DATA_DIR");
		if (envDir == null || envDir.isBlank()) {
			envDir = System.getenv("IMPULSE_DATA_DIR");
		}

		if (envDir != null && !envDir.isBlank()) {
			Path base = Path.of(envDir);
			Path candidate1 = base.resolve(filePath);
			if (java.nio.file.Files.exists(candidate1)) {
				return candidate1;
			}

			String fileStr = filePath.toString();
			int dotPos = fileStr.indexOf('.');
			if (dotPos > 0) {
				String datasetName = fileStr.substring(0, dotPos);
				Path candidate2 = base.resolve(datasetName).resolve(filePath);
				if (java.nio.file.Files.exists(candidate2)) {
					return candidate2;
				}
			}
		}

		return filePath;
	}

	public static LoadedSnapshot loadFromManifest(Path manifestPath, OffHeapArena arena) throws IOException {
		Objects.requireNonNull(manifestPath, "manifestPath must not be null");
		Objects.requireNonNull(arena, "arena must not be null");
		org.impulsegraph.api.schema.GraphManifest manifest = ManifestYamlParser.parse(manifestPath);
		Path realManifestPath = manifestPath.toRealPath();
		Path basePath = realManifestPath.getParent();
		if (basePath == null) {
			basePath = Path.of("").toRealPath();
		}

		Map<String, LoadedSnapshot> tablespaceSnapshots = new LinkedHashMap<>();
		Map<String, Map<Integer, Integer>> tsDomainRemaps = new LinkedHashMap<>();
		Map<String, Map<Integer, Integer>> tsRelRemaps = new LinkedHashMap<>();
		Map<String, org.impulsegraph.storage.csr.RelationSnapshot> combinedRelations = new LinkedHashMap<>();
		Map<Integer, LoadedDomain> combinedDomainsById = new LinkedHashMap<>();
		Map<String, LoadedDomain> combinedDomainsByName = new LinkedHashMap<>();
		Map<Integer, LoadedRelation> combinedRelationsById = new LinkedHashMap<>();
		Map<String, String> combinedMetadata = new LinkedHashMap<>();
		List<LoadedIndex> combinedIndices = new ArrayList<>();
		short maxVersion = 9;
		int nextDomainId = 0;

		for (Map.Entry<String, org.impulsegraph.api.schema.GraphManifest.TablespaceDef> entry : manifest.tablespaces()
				.entrySet()) {
			String tsName = entry.getKey();
			String tsFile = entry.getValue().file();
			Path lexicalTsPath = basePath.resolve(tsFile).normalize();
			if (!lexicalTsPath.startsWith(basePath)) {
				throw new SecurityException("Manifest tablespace path escapes manifest directory: " + tsFile);
			}
			Path realTsPath = lexicalTsPath.toRealPath();
			if (!realTsPath.startsWith(basePath)) {
				throw new SecurityException("Manifest tablespace symlink escapes manifest directory: " + tsFile);
			}
			LoadedSnapshot ls = loadSnapshot(realTsPath, arena, false);
			tablespaceSnapshots.put(tsName, ls);
			if (ls.version() > maxVersion) {
				maxVersion = ls.version();
			}

			Map<Integer, Integer> domRemap = new LinkedHashMap<>();
			for (LoadedDomain d : ls.domainsById().values()) {
				LoadedDomain existing = combinedDomainsByName.get(d.name());
				if (existing != null) {
					if (existing.nodeCount() > 0L && d.nodeCount() > 0L && existing.nodeCount() != d.nodeCount()) {
						throw new IllegalArgumentException("Conflicting nodeCount for domain '" + d.name()
								+ "' across tablespaces: " + existing.nodeCount() + " vs " + d.nodeCount());
					}
					int unifiedId = existing.domainId();
					if (existing.attributes().isEmpty() && !d.attributes().isEmpty()) {
						LoadedDomain upgraded = d.withDomainId(unifiedId);
						combinedDomainsById.put(unifiedId, upgraded);
						combinedDomainsByName.put(d.name(), upgraded);
					}
					domRemap.put(d.domainId(), unifiedId);
				} else {
					int unifiedId = d.domainId();
					if (combinedDomainsById.containsKey(unifiedId)) {
						while (combinedDomainsById.containsKey(nextDomainId)) {
							nextDomainId++;
						}
						unifiedId = nextDomainId++;
					}
					LoadedDomain remapped = (unifiedId == d.domainId()) ? d : d.withDomainId(unifiedId);
					combinedDomainsById.put(unifiedId, remapped);
					combinedDomainsByName.put(remapped.name(), remapped);
					domRemap.put(d.domainId(), unifiedId);
				}
			}
			tsDomainRemaps.put(tsName, domRemap);
			tsRelRemaps.put(tsName, new LinkedHashMap<>());

			if (ls instanceof DefaultLoadedSnapshot dls && dls.metadata != null) {
				combinedMetadata.putAll(dls.metadata);
			}
		}

		// Refresh domain ID metadata keys to reflect unified domain IDs
		for (LoadedDomain dom : combinedDomainsById.values()) {
			combinedMetadata.put("domain." + dom.name() + ".id", String.valueOf(dom.domainId()));
			combinedMetadata.put("domain." + dom.domainId() + ".name", dom.name());
		}

		int nextRelId = 0;
		for (Map.Entry<String, org.impulsegraph.api.schema.GraphManifest.RelationDef> relEntry : manifest.relations()
				.entrySet()) {
			String logicalName = relEntry.getKey();
			if (combinedRelations.containsKey(logicalName)) {
				throw new IllegalArgumentException("Duplicate manifest relation name: '" + logicalName + "'");
			}
			String tsName = relEntry.getValue().tablespace();
			LoadedSnapshot tsSnap = tablespaceSnapshots.get(tsName);
			if (tsSnap == null) {
				throw new IllegalArgumentException(
						"Manifest relation '" + logicalName + "' references unknown tablespace '" + tsName + "'");
			}
			org.impulsegraph.api.RelationSnapshot rs = tsSnap.graph().getRelationSnapshot(logicalName);
			if (!(rs instanceof org.impulsegraph.storage.csr.RelationSnapshot concreteRs)) {
				throw new IllegalArgumentException(
						"Manifest relation '" + logicalName + "' not found in tablespace '" + tsName + "'");
			}
			int origRelId = concreteRs.getRelationId();
			int unifiedRelId = (origRelId >= 0 && !combinedRelationsById.containsKey(origRelId)) ? origRelId : -1;
			if (unifiedRelId < 0) {
				while (combinedRelationsById.containsKey(nextRelId)) {
					nextRelId++;
				}
				unifiedRelId = nextRelId++;
			}
			Map<Integer, Integer> domRemap = tsDomainRemaps.getOrDefault(tsName, Map.of());
			int unifiedSrc = domRemap.getOrDefault(concreteRs.getSrcDomainId(), concreteRs.getSrcDomainId());
			int unifiedTgt = domRemap.getOrDefault(concreteRs.getTgtDomainId(), concreteRs.getTgtDomainId());
			concreteRs.setCatalogMetadata(unifiedRelId, unifiedSrc, unifiedTgt, concreteRs.getEncodingId(),
					concreteRs.getSectionFeatures(), concreteRs.getComponentIds());
			combinedRelations.put(logicalName, concreteRs);

			if (origRelId >= 0) {
				tsRelRemaps.get(tsName).put(origRelId, unifiedRelId);
			}
			LoadedRelation origLoadedRel = (origRelId >= 0) ? tsSnap.getRelation(origRelId) : null;
			if (origLoadedRel != null) {
				combinedRelationsById.put(unifiedRelId,
						new LoadedRelation(unifiedRelId, unifiedSrc, unifiedTgt, origLoadedRel.encodingId(),
								origLoadedRel.nodeIdWidth(), origLoadedRel.edgeIndexWidth(), origLoadedRel.nodeCount(),
								origLoadedRel.edgeCount(), origLoadedRel.csrRowOffOffset(),
								origLoadedRel.csrRowOffBytes(), origLoadedRel.csrColIdxOffset(),
								origLoadedRel.csrColIdxBytes(), origLoadedRel.attributes()));
			} else {
				combinedRelationsById.put(unifiedRelId,
						new LoadedRelation(unifiedRelId, unifiedSrc, unifiedTgt, concreteRs.getEncodingId(),
								concreteRs.getNodeIdWidth(), concreteRs.getEdgeIndexWidth(),
								concreteRs.getNodeCountLong(), concreteRs.getEdgeCount(), 0L, 0L, 0L, 0L,
								concreteRs.getLoadedAttributes()));
			}
		}

		// Preserve and remap all secondary indices across tablespaces
		for (Map.Entry<String, LoadedSnapshot> tsEntry : tablespaceSnapshots.entrySet()) {
			String tsName = tsEntry.getKey();
			LoadedSnapshot ls = tsEntry.getValue();
			Map<Integer, Integer> domRemap = tsDomainRemaps.getOrDefault(tsName, Map.of());
			Map<Integer, Integer> relRemap = tsRelRemaps.getOrDefault(tsName, Map.of());
			for (LoadedIndex idx : ls.indices()) {
				int unifiedDom = domRemap.getOrDefault(idx.domainId(), idx.domainId());
				int unifiedRel = (idx.relationId() == 0xFFFF)
						? 0xFFFF
						: relRemap.getOrDefault(idx.relationId(), idx.relationId());
				LoadedIndex remappedIdx = new LoadedIndex(combinedIndices.size(), unifiedDom, unifiedRel,
						idx.attributeIndex(), idx.indexType(), idx.name(), idx.dataOffset(), idx.dataBytes(),
						idx.payloadFeatureMask(), idx.dataSegment());
				combinedIndices.add(remappedIdx);
				if (unifiedRel == 0xFFFF) {
					LoadedDomain targetDom = combinedDomainsById.get(unifiedDom);
					if (targetDom != null) {
						targetDom.attachKeyIndex(remappedIdx);
					}
				}
			}
		}

		GraphSnapshot unifiedGraph = new GraphSnapshot(arena, combinedRelations, combinedMetadata, Map.of(),
				combinedDomainsByName, combinedDomainsById.values(), combinedIndices, null, OffHeapSlice.NULL);

		return new DefaultLoadedSnapshot(SNAPSHOT_MAGIC, maxVersion, unifiedGraph, combinedDomainsById,
				combinedDomainsByName, combinedRelationsById, combinedMetadata, combinedIndices);
	}

	public static LoadedSnapshot loadSnapshot(Path filePath, OffHeapArena arena) throws IOException {
		return loadSnapshot(filePath, arena, false);
	}

	public static LoadedSnapshot loadSnapshot(Path filePath, OffHeapArena arena, boolean verifyChecksum)
			throws IOException {
		Objects.requireNonNull(filePath, "filePath must not be null");
		Objects.requireNonNull(arena, "arena must not be null");
		Path targetPath = resolveSnapshotPath(filePath);
		try (FileChannel channel = FileChannel.open(targetPath, StandardOpenOption.READ)) {
			long size = channel.size();
			OffHeapSlice segment = arena.mapReadOnly(channel, 0L, size);
			return loadSnapshot(segment, arena, verifyChecksum);
		}
	}

	public static LoadedSnapshot loadSnapshot(byte[] data, OffHeapArena arena) {
		return loadSnapshot(data, arena, false);
	}

	public static LoadedSnapshot loadSnapshot(byte[] data, OffHeapArena arena, boolean verifyChecksum) {
		Objects.requireNonNull(data, "snapshot data must not be null");
		Objects.requireNonNull(arena, "arena must not be null");
		OffHeapSlice segment = OffHeapSlice.ofArray(data);
		return loadSnapshot(segment, arena, verifyChecksum);
	}

	public static LoadedSnapshot loadSnapshot(OffHeapSlice segment, OffHeapArena arena) {
		return loadSnapshot(segment, arena, false);
	}

	public static LoadedSnapshot loadSnapshot(OffHeapSlice segment, OffHeapArena arena, boolean verifyChecksum) {
		Objects.requireNonNull(segment, "snapshot segment must not be null");
		Objects.requireNonNull(arena, "arena must not be null");

		long segSize = segment.byteSize();
		ImpulseAssert.testcase(segSize == 58);
		if (segSize < 58) {
			ImpulseAssert.checkWellFormed(false,
					() -> "snapshot file size (" + segSize + " bytes) is smaller than header");
			throw new IllegalArgumentException("snapshot file size (" + segSize + " bytes) is smaller than header");
		}

		long headerWindowLen = Math.min(segSize, 4096L);
		ByteBuffer buf = segment.asByteBuffer(0L, headerWindowLen);

		int magic = buf.getInt(0);
		if (magic != SNAPSHOT_MAGIC) {
			ImpulseAssert.checkWellFormed(false,
					() -> String.format("invalid snapshot magic 0x%X (expected 0x%X)", magic, SNAPSHOT_MAGIC));
			throw new IllegalArgumentException(
					String.format("invalid snapshot magic 0x%X (expected 0x%X)", magic, SNAPSHOT_MAGIC));
		}

		short version = buf.getShort(4);
		int ver = Short.toUnsignedInt(version);
		if (ver != 11 && ver != 0x000B && ver != 10 && ver != 0x000A && ver != 9 && ver != 0x0009 && ver != 2
				&& ver != 0x0204) {
			ImpulseAssert.checkWellFormed(false, () -> "Unsupported protocol version number: " + ver);
			throw new IllegalArgumentException("Unsupported protocol version number: " + ver);
		}

		long dataOffset = (ver >= 2) ? Integer.toUnsignedLong(buf.getInt(6)) : 58L;

		int domainCount = Short.toUnsignedInt(buf.getShort(10));
		int relationCount = Short.toUnsignedInt(buf.getShort(12));
		ImpulseAssert.testcase(domainCount == 0);
		ImpulseAssert.testcase(relationCount == 0);

		boolean isV011 = (ver == 11 || ver == 0x000B);
		boolean isV010 = (ver == 10 || ver == 0x000A);
		boolean isV010Plus = isV010 || isV011;
		boolean isV09 = (ver == 9 || ver == 0x0009);
		boolean isModern = isV010Plus || isV09;

		if (isModern) {
			int minHeaderBytes = isV010Plus ? 66 : 64;
			ImpulseAssert.testcase(segSize == minHeaderBytes);
			if (segSize < minHeaderBytes) {
				ImpulseAssert.checkWellFormed(false,
						() -> "snapshot file size (" + segSize + " bytes) is smaller than header");
				throw new IllegalArgumentException("snapshot file size (" + segSize + " bytes) is smaller than header");
			}
			long requiredFeatures = buf.getLong(22);
			if ((requiredFeatures & 0x02L) != 0L) {
				ImpulseAssert.checkWellFormed(false,
						() -> "Unsupported required_features bit IMPULSE_GLOBAL_FEAT_CRYPTO_SIGNED (0x02)");
				throw new IllegalArgumentException(
						"Unsupported required_features bit IMPULSE_GLOBAL_FEAT_CRYPTO_SIGNED (0x02): signature verification not implemented");
			}
			if ((requiredFeatures & ~5L) != 0L) {
				ImpulseAssert.checkWellFormed(false,
						() -> "Unsupported required_features bitmask: 0x" + Long.toHexString(requiredFeatures));
				throw new IllegalArgumentException(
						"Unsupported required_features bitmask: 0x" + Long.toHexString(requiredFeatures));
			}
			int expectedCrc = Short.toUnsignedInt(buf.getShort(0x3E));
			int actualCrc = computeCrc16(buf, 0, 0x3E);
			if (actualCrc != expectedCrc) {
				ImpulseAssert.checkWellFormed(false, () -> String
						.format("Header CRC-16 mismatch: expected 0x%04X, computed 0x%04X", expectedCrc, actualCrc));
				throw new IllegalArgumentException(String
						.format("Header CRC-16 mismatch: expected 0x%04X, computed 0x%04X", expectedCrc, actualCrc));
			}
			if (dataOffset < minHeaderBytes || dataOffset > segSize) {
				ImpulseAssert.checkWellFormed(false,
						() -> "Invalid header data_offset: " + dataOffset + " (segSize=" + segSize + ")");
				throw new IllegalArgumentException(
						"Invalid header data_offset: " + dataOffset + " (segSize=" + segSize + ")");
			}
		} else {
			if (dataOffset < 58L || dataOffset >= segSize) {
				ImpulseAssert.checkWellFormed(false,
						() -> "Invalid legacy header data_offset: " + dataOffset + " (segSize=" + segSize + ")");
				throw new IllegalArgumentException(
						"Invalid legacy header data_offset: " + dataOffset + " (segSize=" + segSize + ")");
			}
		}

		int indexCount = isV010Plus ? Short.toUnsignedInt(buf.getShort(0x40)) : 0;
		ImpulseAssert.testcase(indexCount > 0);

		// Determine Catalog Directory offset and window size
		long dirOffset = dataOffset;
		long maxDirBytes = segSize - dirOffset;
		if (isModern) {
			int minHeaderBytes = isV010Plus ? 66 : 64;
			long footerDirectoryOffset = buf.getLong(30);
			long footerDirectoryBytes = buf.getLong(38);
			if (footerDirectoryOffset < 0 || footerDirectoryOffset >= segSize
					|| (footerDirectoryOffset > 0 && footerDirectoryOffset < minHeaderBytes)) {
				ImpulseAssert.checkWellFormed(false, () -> "Invalid footerDirectoryOffset: " + footerDirectoryOffset);
				throw new IllegalArgumentException("Invalid footerDirectoryOffset: " + footerDirectoryOffset);
			}
			if (footerDirectoryBytes < 0 || (footerDirectoryOffset == 0 && footerDirectoryBytes != 0)
					|| (footerDirectoryOffset > 0 && footerDirectoryBytes > segSize - footerDirectoryOffset)) {
				ImpulseAssert.checkWellFormed(false, () -> "Invalid footerDirectoryBytes: " + footerDirectoryBytes
						+ " (footerDirectoryOffset=" + footerDirectoryOffset + ", segSize=" + segSize + ")");
				throw new IllegalArgumentException("Invalid footerDirectoryBytes: " + footerDirectoryBytes
						+ " (footerDirectoryOffset=" + footerDirectoryOffset + ", segSize=" + segSize + ")");
			}
			if (footerDirectoryOffset > 0) {
				dirOffset = footerDirectoryOffset;
				maxDirBytes = (footerDirectoryBytes > 0) ? footerDirectoryBytes : (segSize - dirOffset);
			} else {
				maxDirBytes = segSize - dirOffset;
			}
		}

		if (dirOffset < 0 || dirOffset >= segSize || maxDirBytes <= 0) {
			long badDirOffset = dirOffset;
			ImpulseAssert.checkWellFormed(false, () -> "Invalid catalog directory offset: " + badDirOffset);
			throw new IllegalArgumentException("Invalid catalog directory offset: " + badDirOffset);
		}

		long dirWindowLen = Math.min(maxDirBytes, 64 * 1024 * 1024L);
		ByteBuffer dirBuf = segment.asByteBuffer(dirOffset, dirWindowLen);

		Map<Integer, LoadedDomain> domainsById = new LinkedHashMap<>();
		Map<String, LoadedDomain> domainsByName = new LinkedHashMap<>();

		if (isModern) {
			// Read Shared String Table Header & Pool
			if (dirBuf.remaining() < 4) {
				ImpulseAssert.checkWellFormed(false, () -> "Truncated Section 2 string table header");
				throw new IllegalArgumentException("Truncated Section 2 string table header");
			}
			int strPoolBytes = dirBuf.getInt();
			ImpulseAssert.testcase(strPoolBytes == 1);
			if (strPoolBytes < 1 || strPoolBytes > dirBuf.remaining()) {
				ImpulseAssert.checkWellFormed(false,
						() -> "Invalid or overflowing Section 2 string_table_bytes: " + strPoolBytes);
				throw new IllegalArgumentException(
						"Invalid or overflowing Section 2 string_table_bytes: " + strPoolBytes);
			}
			byte[] poolBytes = new byte[strPoolBytes];
			dirBuf.get(poolBytes);

			if (poolBytes[0] != 0) {
				ImpulseAssert.checkWellFormed(false, () -> "Invalid String Table: byte 0 of string pool MUST be '\\0'");
				throw new IllegalArgumentException("Invalid String Table: byte 0 of string pool MUST be '\\0'");
			}
			if (poolBytes[poolBytes.length - 1] != 0) {
				ImpulseAssert.checkWellFormed(false, () -> "Unterminated trailing string in Section 2 string pool");
				throw new IllegalArgumentException("Unterminated trailing string in Section 2 string pool");
			}
			decodeStrictUtf8(poolBytes, 0, poolBytes.length, "Section 2 string pool");

			BiFunction<Integer, String, String> getString = (off, defaultVal) -> {
				if (off < 0 || off >= poolBytes.length) {
					ImpulseAssert.checkWellFormed(false, () -> "String offset out of bounds: " + off);
					throw new IllegalArgumentException("String offset out of bounds: " + off);
				}
				int end = off;
				while (end < poolBytes.length && poolBytes[end] != 0) {
					end++;
				}
				if (end >= poolBytes.length) {
					ImpulseAssert.checkWellFormed(false, () -> "Unterminated string in string pool at offset " + off);
					throw new IllegalArgumentException("Unterminated string in string pool at offset " + off);
				}
				return decodeStrictUtf8(poolBytes, off, end - off, "Section 2 string pool at offset " + off);
			};

			align128(dirBuf);

			// Read Domain Catalog Entries
			for (int i = 0; i < domainCount; i++) {
				final int domEntryIdx = i;
				if (isV010Plus) {
					if (dirBuf.remaining() < 32) {
						ImpulseAssert.checkWellFormed(false,
								() -> "Truncated v0.10/v0.11 domain catalog entry at index " + domEntryIdx);
						throw new IllegalArgumentException(
								"Truncated v0.10/v0.11 domain catalog entry at index " + domEntryIdx);
					}
					int domId = Short.toUnsignedInt(dirBuf.getShort());
					byte keyType = dirBuf.get();
					byte denseIdWidth = dirBuf.get(); // v0.11 dense_id_width (0 = legacy fallback)
					if (isV011 && denseIdWidth != 0 && denseIdWidth != 2 && denseIdWidth != 4 && denseIdWidth != 8) {
						ImpulseAssert.checkWellFormed(false,
								() -> "Unsupported domain denseIdWidth=" + denseIdWidth + " on domain " + domId);
						throw new IllegalArgumentException(
								"Unsupported domain denseIdWidth=" + denseIdWidth + " on domain " + domId);
					}
					int nameOff = dirBuf.getInt();
					long nodeCount = dirBuf.getLong();
					int attrCount = Short.toUnsignedInt(dirBuf.getShort());
					int keyAttrIndex = Short.toUnsignedInt(dirBuf.getShort());
					dirBuf.position(dirBuf.position() + 12); // reserved2

					if (domainsById.containsKey(domId)) {
						ImpulseAssert.checkWellFormed(false, () -> "Duplicate domain ID in catalog: " + domId);
						throw new IllegalArgumentException("Duplicate domain ID in catalog: " + domId);
					}
					if (nodeCount < 0) {
						ImpulseAssert.checkWellFormed(false, () -> "Negative domain nodeCount: " + nodeCount);
						throw new IllegalArgumentException("Negative domain nodeCount: " + nodeCount);
					}
					if (keyAttrIndex != 0xFFFF && keyAttrIndex >= attrCount) {
						ImpulseAssert.checkWellFormed(false, () -> "Domain keyAttrIndex (" + keyAttrIndex
								+ ") out of bounds for attrCount=" + attrCount + " on domain " + domId);
						throw new IllegalArgumentException("Domain keyAttrIndex (" + keyAttrIndex
								+ ") out of bounds for attrCount=" + attrCount + " on domain " + domId);
					}

					String domName = getString.apply(nameOff, "dom_" + domId);

					List<LoadedAttribute> domAttributes = new ArrayList<>(attrCount);
					List<OffHeapSlice> domAttrSegs = new ArrayList<>(attrCount);
					List<OffHeapSlice> domValSegs = new ArrayList<>(attrCount);
					List<OffHeapSlice> domOffsSegs = new ArrayList<>(attrCount);

					for (int a = 0; a < attrCount; a++) {
						final int attrEntryIdx = a;
						if (dirBuf.remaining() < 44) {
							ImpulseAssert.checkWellFormed(false,
									() -> "Truncated domain attribute descriptor at domain=" + domId + ", attr="
											+ attrEntryIdx);
							throw new IllegalArgumentException("Truncated domain attribute descriptor at domain="
									+ domId + ", attr=" + attrEntryIdx);
						}
						int attrNameOff = dirBuf.getInt();
						byte typeCode = dirBuf.get();
						int attrScale = Byte.toUnsignedInt(dirBuf.get()); // reserved1 (scale for DECIMAL64)
						int attrPrecision = Short.toUnsignedInt(dirBuf.getShort()); // reserved2 (precision for
																					// DECIMAL64)
						int dimension = dirBuf.getInt();
						long dataOff = dirBuf.getLong();
						long dataBytes = dirBuf.getLong();
						long offsOff = dirBuf.getLong();
						long offsBytes = dirBuf.getLong();

						validateSectionBounds("Domain attribute raw data", dataOff, dataBytes, segSize);
						validateSectionBounds("Domain attribute offsets", offsOff, offsBytes, segSize);

						boolean isNullable = (typeCode & 0x80) != 0;
						long validityOff = 0;
						long validityBytes = 0;

						if (isNullable) {
							long paddedBitmapBytes = computePaddedValidityBytes(nodeCount,
									"nullable domain attribute (domain=" + domId + ", attr=" + attrEntryIdx + ")");

							final long initialDataBytes = dataBytes;
							if (initialDataBytes < paddedBitmapBytes || (paddedBitmapBytes > 0 && dataOff == 0)) {
								ImpulseAssert.checkWellFormed(false,
										() -> "dataBytes (" + initialDataBytes + ") < paddedBitmapBytes ("
												+ paddedBitmapBytes + ") for nullable domain attribute");
								throw new IllegalArgumentException(
										"dataBytes (" + initialDataBytes + ") < paddedBitmapBytes (" + paddedBitmapBytes
												+ ") for nullable domain attribute");
							}

							validityOff = dataOff;
							validityBytes = paddedBitmapBytes;
							dataBytes -= paddedBitmapBytes;
							dataOff = (dataOff == 0L)
									? 0L
									: ((dataBytes == 0L) ? 0L : checkedAdd(dataOff, paddedBitmapBytes, "dataOff"));

							if (validityBytes > 0 || validityOff > 0) {
								validateSectionBounds("Domain attribute validity", validityOff, validityBytes, segSize);
							}
						}

						if (dataBytes > 0 || dataOff > 0) {
							validateSectionBounds("Domain attribute data", dataOff, dataBytes, segSize);
						}

						if (nodeCount > Integer.MAX_VALUE) {
							ImpulseAssert.checkWellFormed(false,
									() -> "Domain nodeCount exceeds Integer.MAX_VALUE with materialized attributes: "
											+ nodeCount);
							throw new IllegalArgumentException(
									"Domain nodeCount exceeds Integer.MAX_VALUE with materialized attributes: "
											+ nodeCount);
						}

						OffHeapSlice offsSeg = (offsOff > 0) ? segment.slice(offsOff, offsBytes) : OffHeapSlice.NULL;
						validateAttributePayload("Domain " + domId + " attribute " + attrEntryIdx, typeCode, dimension,
								attrPrecision, attrScale, nodeCount, dataOff, dataBytes, offsOff, offsBytes, offsSeg,
								true);

						String attrName = getString.apply(attrNameOff, "");
						domAttributes.add(new LoadedAttribute(attrName, typeCode, dimension, attrPrecision, attrScale,
								validityOff, validityBytes, dataOff, dataBytes, offsOff, offsBytes));

						domAttrSegs.add(
								(dataOff > 0 && dataBytes > 0) ? segment.slice(dataOff, dataBytes) : OffHeapSlice.NULL);
						domValSegs.add((isNullable && validityOff > 0 && validityBytes > 0)
								? segment.slice(validityOff, validityBytes)
								: OffHeapSlice.NULL);
						domOffsSegs.add(offsSeg);
					}

					if (nodeCount > Integer.MAX_VALUE && (relationCount == 0 || nodeCount > (1L << 40))) {
						ImpulseAssert.checkWellFormed(false,
								() -> "Domain nodeCount exceeds Integer.MAX_VALUE: " + nodeCount);
						throw new IllegalArgumentException("Domain nodeCount exceeds Integer.MAX_VALUE: " + nodeCount);
					}

					LoadedDomain domain = new LoadedDomain(domId, domName, keyType, isV011 ? denseIdWidth : (byte) 0,
							nodeCount, keyAttrIndex, domAttributes, domAttrSegs, domValSegs, domOffsSegs);
					domainsById.put(domId, domain);
					domainsByName.put(domName, domain);

				} else {
					if (dirBuf.remaining() < 16) {
						ImpulseAssert.checkWellFormed(false,
								() -> "Truncated v0.9 domain catalog entry at index " + domEntryIdx);
						throw new IllegalArgumentException(
								"Truncated v0.9 domain catalog entry at index " + domEntryIdx);
					}
					int domId = Short.toUnsignedInt(dirBuf.getShort());
					byte keyType = dirBuf.get();
					dirBuf.get(); // reserved
					int nameOff = dirBuf.getInt();
					long nodeCount = dirBuf.getLong();
					if (domainsById.containsKey(domId)) {
						ImpulseAssert.checkWellFormed(false, () -> "Duplicate domain ID in catalog: " + domId);
						throw new IllegalArgumentException("Duplicate domain ID in catalog: " + domId);
					}
					if (nodeCount < 0 || nodeCount > Integer.MAX_VALUE) {
						ImpulseAssert.checkWellFormed(false,
								() -> "Invalid domain nodeCount out of [0, Integer.MAX_VALUE]: " + nodeCount);
						throw new IllegalArgumentException(
								"Invalid domain nodeCount out of [0, Integer.MAX_VALUE]: " + nodeCount);
					}

					String domName = getString.apply(nameOff, "dom_" + domId);
					LoadedDomain domain = new LoadedDomain(domId, domName, keyType, nodeCount, 0xFFFF, List.of());
					domainsById.put(domId, domain);
					domainsByName.put(domName, domain);
				}
			}

			align128(dirBuf);

			long totalDomainNodes = 0;
			for (LoadedDomain d : domainsById.values()) {
				long next = totalDomainNodes + d.nodeCount();
				totalDomainNodes = (next < 0) ? Long.MAX_VALUE : next;
			}

			// Read Relation Directory Entries (128B in v0.9/v0.10, 192B in v0.11)
			Map<Integer, LoadedRelation> relationsById = new LinkedHashMap<>();
			Map<String, RelationSnapshot> relationSnapshots = new LinkedHashMap<>();
			Map<String, RelationSnapshot> relationAliases = new LinkedHashMap<>();
			Map<Integer, RelationSnapshot> relIdToSnapshot = new LinkedHashMap<>();
			int relEntryBytes = isV011 ? 192 : 128;

			for (int j = 0; j < relationCount; j++) {
				final int relEntryIdx = j;
				if (dirBuf.remaining() < relEntryBytes) {
					ImpulseAssert.checkWellFormed(false,
							() -> "Truncated relation directory entry at index " + relEntryIdx);
					throw new IllegalArgumentException("Truncated relation directory entry at index " + relEntryIdx);
				}
				int relId = Short.toUnsignedInt(dirBuf.getShort());
				int srcDomId = Short.toUnsignedInt(dirBuf.getShort());
				int tgtDomId = Short.toUnsignedInt(dirBuf.getShort());
				byte encodingId = dirBuf.get();
				byte rawNodeIdWidth = dirBuf.get();
				byte rawEdgeIndexWidth = dirBuf.get();
				dirBuf.position(dirBuf.position() + 3); // reserved1
				int relNameOff = dirBuf.getInt();

				long nodeCount = dirBuf.getLong();
				long edgeCount = dirBuf.getLong();
				long secFeatures = dirBuf.getLong();
				long csrRowOffOffset = dirBuf.getLong();
				long csrRowOffBytes = dirBuf.getLong();
				long csrColIdxOffset = dirBuf.getLong();
				long csrColIdxBytes = dirBuf.getLong();
				long cscRowOffOffset = dirBuf.getLong();
				long cscRowOffBytes = dirBuf.getLong();
				long cscColIdxOffset = dirBuf.getLong();
				long cscColIdxBytes = dirBuf.getLong();
				int attrCount = Short.toUnsignedInt(dirBuf.getShort());
				int res2Pos = dirBuf.position();
				dirBuf.position(res2Pos + 22); // reserved2

				long cooSrcOffset = 0L;
				long cooSrcBytes = 0L;
				long cooTgtOffset = 0L;
				long cooTgtBytes = 0L;
				long cooEdgeIdOffset = 0L;
				long cooEdgeIdBytes = 0L;
				byte cooOrder = 0;
				long cscEdgeIdOffset = 0L;
				if (isV011) {
					cooSrcOffset = dirBuf.getLong();
					cooSrcBytes = dirBuf.getLong();
					cooTgtOffset = dirBuf.getLong();
					cooTgtBytes = dirBuf.getLong();
					cooEdgeIdOffset = dirBuf.getLong();
					cooEdgeIdBytes = dirBuf.getLong();
					cooOrder = dirBuf.get();
					dirBuf.position(dirBuf.position() + 7); // reserved3
					cscEdgeIdOffset = dirBuf.getLong(); // offset 0xB8 (184)
				}

				if (relationsById.containsKey(relId)) {
					ImpulseAssert.checkWellFormed(false, () -> "Duplicate relation ID in catalog: " + relId);
					throw new IllegalArgumentException("Duplicate relation ID in catalog: " + relId);
				}
				int encUnsigned = Byte.toUnsignedInt(encodingId);
				if (encUnsigned != 0 && encUnsigned != 2 && encUnsigned != 6 && encUnsigned != 7) {
					ImpulseAssert.checkWellFormed(false,
							() -> "Unsupported encodingId " + encUnsigned + " for relation " + relId);
					throw new IllegalArgumentException(
							"Unsupported encodingId " + encUnsigned + " for relation " + relId);
				}
				if (isV010Plus) {
					if (rawNodeIdWidth != 2 && rawNodeIdWidth != 4 && rawNodeIdWidth != 8) {
						ImpulseAssert.checkWellFormed(false,
								() -> "Invalid nodeIdWidth " + rawNodeIdWidth + " for relation " + relId);
						throw new IllegalArgumentException(
								"Invalid nodeIdWidth " + rawNodeIdWidth + " for relation " + relId);
					}
					if (rawEdgeIndexWidth != 4 && rawEdgeIndexWidth != 8) {
						ImpulseAssert.checkWellFormed(false,
								() -> "Invalid edgeIndexWidth " + rawEdgeIndexWidth + " for relation " + relId);
						throw new IllegalArgumentException(
								"Invalid edgeIndexWidth " + rawEdgeIndexWidth + " for relation " + relId);
					}
				} else {
					if (rawNodeIdWidth != 0 && rawNodeIdWidth != 2 && rawNodeIdWidth != 4 && rawNodeIdWidth != 8) {
						ImpulseAssert.checkWellFormed(false,
								() -> "Invalid nodeIdWidth " + rawNodeIdWidth + " for v0.9 relation " + relId);
						throw new IllegalArgumentException(
								"Invalid nodeIdWidth " + rawNodeIdWidth + " for v0.9 relation " + relId);
					}
					if (rawEdgeIndexWidth != 0 && rawEdgeIndexWidth != 4 && rawEdgeIndexWidth != 8) {
						ImpulseAssert.checkWellFormed(false,
								() -> "Invalid edgeIndexWidth " + rawEdgeIndexWidth + " for v0.9 relation " + relId);
						throw new IllegalArgumentException(
								"Invalid edgeIndexWidth " + rawEdgeIndexWidth + " for v0.9 relation " + relId);
					}
				}
				byte nodeIdWidth = (rawNodeIdWidth == 0) ? (byte) 4 : rawNodeIdWidth;
				byte edgeIndexWidth = (rawEdgeIndexWidth == 0) ? (byte) 4 : rawEdgeIndexWidth;

				if (!domainsById.isEmpty()
						&& (!domainsById.containsKey(srcDomId) || !domainsById.containsKey(tgtDomId))) {
					ImpulseAssert.checkWellFormed(false, () -> "Relation " + relId
							+ " references undeclared domain IDs: srcDomId=" + srcDomId + ", tgtDomId=" + tgtDomId);
					throw new IllegalArgumentException("Relation " + relId
							+ " references undeclared domain IDs: srcDomId=" + srcDomId + ", tgtDomId=" + tgtDomId);
				}

				boolean isUnmaterialized64Bit = (nodeCount > Integer.MAX_VALUE && edgeCount == 0 && nodeIdWidth == 8
						&& edgeIndexWidth == 8 && csrRowOffOffset == 0 && csrColIdxOffset == 0 && cscRowOffOffset == 0
						&& cscColIdxOffset == 0 && cooSrcOffset == 0 && cooTgtOffset == 0);
				if (nodeCount < 0 || (nodeCount > Integer.MAX_VALUE && !isUnmaterialized64Bit) || edgeCount < 0
						|| edgeCount > Integer.MAX_VALUE) {
					ImpulseAssert.checkWellFormed(false,
							() -> "Relation nodeCount or edgeCount out of [0, Integer.MAX_VALUE] for relation " + relId
									+ ": nodeCount=" + nodeCount + ", edgeCount=" + edgeCount);
					throw new IllegalArgumentException(
							"Relation nodeCount or edgeCount out of [0, Integer.MAX_VALUE] for relation " + relId
									+ ": nodeCount=" + nodeCount + ", edgeCount=" + edgeCount);
				}

				validateSectionBounds("CSR row_offsets", csrRowOffOffset, csrRowOffBytes, segSize);
				validateSectionBounds("CSR col_idx", csrColIdxOffset, csrColIdxBytes, segSize);
				validateSectionBounds("CSC row_offsets", cscRowOffOffset, cscRowOffBytes, segSize);
				validateSectionBounds("CSC col_idx", cscColIdxOffset, cscColIdxBytes, segSize);
				if (isV011) {
					validateSectionBounds("COO src", cooSrcOffset, cooSrcBytes, segSize);
					validateSectionBounds("COO tgt", cooTgtOffset, cooTgtBytes, segSize);
					validateSectionBounds("COO edge_ids", cooEdgeIdOffset, cooEdgeIdBytes, segSize);
				}

				LoadedDomain srcDom = domainsById.get(srcDomId);
				LoadedDomain tgtDom = domainsById.get(tgtDomId);
				byte srcNodeIdWidth = (isV011 && srcDom != null && srcDom.denseIdWidth() != 0)
						? srcDom.denseIdWidth()
						: nodeIdWidth;
				byte tgtNodeIdWidth = (isV011 && tgtDom != null && tgtDom.denseIdWidth() != 0)
						? tgtDom.denseIdWidth()
						: nodeIdWidth;
				if ((srcDom != null && srcDom.nodeCount() > Integer.MAX_VALUE)
						|| (tgtDom != null && tgtDom.nodeCount() > Integer.MAX_VALUE)) {
					boolean srcWidthBad = srcDom != null && srcDom.nodeCount() > Integer.MAX_VALUE
							&& srcNodeIdWidth != 8;
					boolean tgtWidthBad = tgtDom != null && tgtDom.nodeCount() > Integer.MAX_VALUE
							&& tgtNodeIdWidth != 8;
					if (srcWidthBad || tgtWidthBad || edgeIndexWidth != 8 || edgeCount > 0 || csrRowOffOffset > 0
							|| csrColIdxOffset > 0 || cscRowOffOffset > 0 || cscColIdxOffset > 0 || cooSrcOffset > 0
							|| cooTgtOffset > 0) {
						ImpulseAssert.checkWellFormed(false,
								() -> "Domain nodeCount exceeds Integer.MAX_VALUE on materialized relation " + relId);
						throw new IllegalArgumentException(
								"Domain nodeCount exceeds Integer.MAX_VALUE on materialized relation " + relId);
					}
				}

				boolean isVirtualRel = isV010Plus && ((secFeatures & 0x04L) != 0L);
				int[] virtualComponentIds = new int[0];
				boolean virtualOverflowInCsrCol = false;
				if (isVirtualRel) {
					int compCnt = Short.toUnsignedInt(dirBuf.getShort(res2Pos));
					int firstTag = Short.toUnsignedInt(dirBuf.getShort(res2Pos + 2));
					if (compCnt > 0 && firstTag != 0xFFFF && compCnt <= 10) {
						virtualComponentIds = new int[compCnt];
						for (int k = 0; k < compCnt; k++) {
							virtualComponentIds[k] = Short.toUnsignedInt(dirBuf.getShort(res2Pos + 2 + k * 2));
						}
					} else if (csrColIdxOffset > 0) {
						if (csrColIdxBytes < 2 || (csrColIdxBytes & 1L) != 0L || csrColIdxBytes > 131_072L
								|| (compCnt > 0 && (long) compCnt * 2L > csrColIdxBytes)) {
							ImpulseAssert.checkWellFormed(false,
									() -> "Invalid virtual relation overflow component list for relation " + relId
											+ ": csrColIdxBytes=" + csrColIdxBytes + ", compCnt=" + compCnt);
							throw new IllegalArgumentException(
									"Invalid virtual relation overflow component list for relation " + relId
											+ ": csrColIdxBytes=" + csrColIdxBytes + ", compCnt=" + compCnt);
						}
						virtualOverflowInCsrCol = true;
						int maxSlots = (int) (csrColIdxBytes / 2L);
						int nComp = (compCnt > 0) ? compCnt : maxSlots;
						virtualComponentIds = new int[nComp];
						for (int k = 0; k < nComp; k++) {
							virtualComponentIds[k] = Short.toUnsignedInt(segment.getShortLE(csrColIdxOffset + k * 2L));
						}
					} else if (compCnt > 10 || (firstTag == 0xFFFF && compCnt > 0)) {
						ImpulseAssert.checkWellFormed(false, () -> "Virtual relation " + relId
								+ " declares overflow compCnt=" + compCnt + " without valid csrColIdxOffset");
						throw new IllegalArgumentException("Virtual relation " + relId + " declares overflow compCnt="
								+ compCnt + " without valid csrColIdxOffset");
					}
				}

				List<LoadedAttribute> attributes = new ArrayList<>(attrCount);
				for (int a = 0; a < attrCount; a++) {
					final int attrEntryIdx = a;
					if (dirBuf.remaining() < 44) {
						ImpulseAssert.checkWellFormed(false,
								() -> "Truncated relation attribute descriptor at relation=" + relId + ", attr="
										+ attrEntryIdx);
						throw new IllegalArgumentException("Truncated relation attribute descriptor at relation="
								+ relId + ", attr=" + attrEntryIdx);
					}
					int attrNameOff = dirBuf.getInt();
					byte typeCode = dirBuf.get();
					int attrScale = Byte.toUnsignedInt(dirBuf.get()); // reserved1 (scale for DECIMAL64)
					int attrPrecision = Short.toUnsignedInt(dirBuf.getShort()); // reserved2 (precision for DECIMAL64)
					int dimension = dirBuf.getInt();
					long dataOff = dirBuf.getLong();
					long dataBytes = dirBuf.getLong();
					long offsOff = dirBuf.getLong();
					long offsBytes = dirBuf.getLong();

					validateSectionBounds("Attribute raw data", dataOff, dataBytes, segSize);
					validateSectionBounds("Attribute offsets", offsOff, offsBytes, segSize);

					boolean isNullable = (typeCode & 0x80) != 0;
					long validityOff = 0;
					long validityBytes = 0;

					long expectedRows = isV010Plus
							? edgeCount
							: ((dataOff == 0 && dataBytes == 0 && edgeCount == 0)
									? 0L
									: ((edgeCount > 0) ? edgeCount : nodeCount));

					if (isNullable) {
						long numBits = expectedRows;
						long paddedBitmapBytes = computePaddedValidityBytes(numBits,
								"nullable relation attribute (relation=" + relId + ", attr=" + attrEntryIdx + ")");

						final long initialDataBytes = dataBytes;
						if (initialDataBytes < paddedBitmapBytes || (paddedBitmapBytes > 0 && dataOff == 0)) {
							ImpulseAssert.checkWellFormed(false, () -> "dataBytes (" + initialDataBytes
									+ ") < paddedBitmapBytes (" + paddedBitmapBytes + ") for nullable attribute");
							throw new IllegalArgumentException("dataBytes (" + initialDataBytes
									+ ") < paddedBitmapBytes (" + paddedBitmapBytes + ") for nullable attribute");
						}

						validityOff = dataOff;
						validityBytes = paddedBitmapBytes;
						dataBytes -= paddedBitmapBytes;
						dataOff = (dataOff == 0L)
								? 0L
								: ((dataBytes == 0L) ? 0L : checkedAdd(dataOff, paddedBitmapBytes, "dataOff"));

						if (validityBytes > 0 || validityOff > 0) {
							validateSectionBounds("Attribute validity", validityOff, validityBytes, segSize);
						}
					}

					if (dataBytes > 0 || dataOff > 0) {
						validateSectionBounds("Attribute data", dataOff, dataBytes, segSize);
					}

					OffHeapSlice offsSeg = (offsOff > 0) ? segment.slice(offsOff, offsBytes) : OffHeapSlice.NULL;
					validateAttributePayload("Relation " + relId + " attribute " + attrEntryIdx, typeCode, dimension,
							attrPrecision, attrScale, expectedRows, dataOff, dataBytes, offsOff, offsBytes, offsSeg,
							isV010Plus);

					String attrName = getString.apply(attrNameOff, "");
					attributes.add(new LoadedAttribute(attrName, typeCode, dimension, attrPrecision, attrScale,
							validityOff, validityBytes, dataOff, dataBytes, offsOff, offsBytes));
				}

				String relName = getString.apply(relNameOff, "rel_" + srcDomId + "_" + tgtDomId);
				if (relName.isEmpty()) {
					relName = "rel_" + srcDomId + "_" + tgtDomId;
				}
				if (relationSnapshots.containsKey(relName)) {
					relName = relName + "#" + relId;
				}

				OffHeapSlice offsetsSeg = (csrRowOffOffset > 0 && csrRowOffBytes > 0)
						? segment.slice(csrRowOffOffset, csrRowOffBytes)
						: OffHeapSlice.NULL;
				OffHeapSlice targetsSeg = (!virtualOverflowInCsrCol && csrColIdxOffset > 0 && csrColIdxBytes > 0)
						? segment.slice(csrColIdxOffset, csrColIdxBytes)
						: OffHeapSlice.NULL;

				OffHeapSlice cscOffsetsSeg = (cscRowOffOffset > 0 && cscRowOffBytes > 0)
						? segment.slice(cscRowOffOffset, cscRowOffBytes)
						: OffHeapSlice.NULL;
				OffHeapSlice cscTargetsSeg = (cscColIdxOffset > 0 && cscColIdxBytes > 0)
						? segment.slice(cscColIdxOffset, cscColIdxBytes)
						: OffHeapSlice.NULL;
				OffHeapSlice cscEdgeIdsSeg = OffHeapSlice.NULL;
				if (isV011 && (((secFeatures & 0x400L) != 0L) || cscEdgeIdOffset != 0L)) {
					if (isVirtualRel || (cscOffsetsSeg.isNull() && cscTargetsSeg.isNull())) {
						ImpulseAssert.checkWellFormed(false,
								() -> "CSC edge_ids present without CSC topology for relation " + relId);
						throw new IllegalArgumentException(
								"CSC edge_ids present without CSC topology for relation " + relId);
					}
					long reqCscEidBytes = checkedMultiply(edgeCount, edgeIndexWidth, "CSC edgeIdBytes");
					if (reqCscEidBytes > 0) {
						if (cscEdgeIdOffset == 0L) {
							ImpulseAssert.checkWellFormed(false, () -> "CSC edge_ids offset missing for relation "
									+ relId + " with edgeCount=" + edgeCount);
							throw new IllegalArgumentException("CSC edge_ids offset missing for relation " + relId
									+ " with edgeCount=" + edgeCount);
						}
						validateSectionBounds("CSC edge_ids", cscEdgeIdOffset, reqCscEidBytes, segSize);
						cscEdgeIdsSeg = segment.slice(cscEdgeIdOffset, reqCscEidBytes);
						if (ImpulseAssert.isAuditEnabled()) {
							for (long p = 0; p < edgeCount; p++) {
								long eid = readUnsignedAt(cscEdgeIdsSeg, p, edgeIndexWidth);
								if (Long.compareUnsigned(eid, edgeCount) >= 0) {
									ImpulseAssert.checkWellFormed(false,
											() -> "CSC edge ID out of bounds for relation " + relId + ": " + eid);
									throw new IllegalArgumentException(
											"CSC edge ID out of bounds for relation " + relId + ": " + eid);
								}
							}
						}
					} else if (cscEdgeIdOffset != 0L) {
						validateSectionBounds("CSC edge_ids", cscEdgeIdOffset, 0L, segSize);
					}
				}

				if (!isVirtualRel && edgeCount > 0) {
					if (csrRowOffOffset > 0 && csrColIdxOffset == 0) {
						ImpulseAssert.checkWellFormed(false, () -> "CSR col_idx offset missing for relation " + relId
								+ " with edgeCount=" + edgeCount);
						throw new IllegalArgumentException(
								"CSR col_idx offset missing for relation " + relId + " with edgeCount=" + edgeCount);
					}
					if (cscRowOffOffset > 0 && cscColIdxOffset == 0) {
						ImpulseAssert.checkWellFormed(false, () -> "CSC col_idx offset missing for relation " + relId
								+ " with edgeCount=" + edgeCount);
						throw new IllegalArgumentException(
								"CSC col_idx offset missing for relation " + relId + " with edgeCount=" + edgeCount);
					}
				}

				boolean hasCoo = isV011 && (((secFeatures & 0x100L) != 0L) || cooSrcOffset > 0 || cooSrcBytes > 0
						|| cooTgtOffset > 0 || cooTgtBytes > 0 || cooEdgeIdOffset > 0 || cooEdgeIdBytes > 0);
				if (isV011 && !isVirtualRel && edgeCount > 0 && offsetsSeg.isNull() && targetsSeg.isNull()
						&& cscOffsetsSeg.isNull() && cscTargetsSeg.isNull() && !hasCoo) {
					ImpulseAssert.checkWellFormed(false,
							() -> "v0.11 relation " + relId + " with edgeCount > 0 has neither CSR, CSC, nor COO");
					throw new IllegalArgumentException(
							"v0.11 relation " + relId + " with edgeCount > 0 has neither CSR, CSC, nor COO");
				}
				OffHeapSlice cooSrcSeg = OffHeapSlice.NULL;
				OffHeapSlice cooTgtSeg = OffHeapSlice.NULL;
				OffHeapSlice cooEdgeIdsSeg = OffHeapSlice.NULL;
				if (hasCoo) {
					int cooOrdUnsigned = Byte.toUnsignedInt(cooOrder);
					if (cooOrdUnsigned > 4) {
						throw new IllegalArgumentException(
								"Unsupported COO order " + cooOrdUnsigned + " for relation " + relId);
					}
					long reqCooSrcBytes = checkedMultiply(edgeCount, srcNodeIdWidth, "COO srcBytes");
					long reqCooTgtBytes = checkedMultiply(edgeCount, tgtNodeIdWidth, "COO tgtBytes");
					if (cooSrcBytes < reqCooSrcBytes || cooTgtBytes < reqCooTgtBytes) {
						throw new IllegalArgumentException("COO buffer undersized for relation " + relId);
					}
					if (edgeCount > 0 && (cooSrcOffset == 0 || cooTgtOffset == 0)) {
						throw new IllegalArgumentException("COO relation " + relId + " missing src/tgt offset");
					}
					if (cooEdgeIdOffset > 0 || cooEdgeIdBytes > 0) {
						long reqCooEidBytes = checkedMultiply(edgeCount, edgeIndexWidth, "COO edgeIdBytes");
						if (cooEdgeIdBytes < reqCooEidBytes) {
							throw new IllegalArgumentException("COO edgeId buffer undersized for relation " + relId);
						}
						if (edgeCount > 0) {
							cooEdgeIdsSeg = segment.slice(cooEdgeIdOffset, cooEdgeIdBytes);
						}
					}
					if (edgeCount > 0) {
						cooSrcSeg = segment.slice(cooSrcOffset, cooSrcBytes);
						cooTgtSeg = segment.slice(cooTgtOffset, cooTgtBytes);
						boolean isGlobalUnifiedCoo = (totalDomainNodes > 0 && nodeCount == totalDomainNodes);
						long srcBound = isGlobalUnifiedCoo
								? totalDomainNodes
								: ((srcDom != null && srcDom.nodeCount() > 0) ? srcDom.nodeCount() : nodeCount);
						long tgtBound = isGlobalUnifiedCoo
								? totalDomainNodes
								: ((tgtDom != null && tgtDom.nodeCount() > 0) ? tgtDom.nodeCount() : nodeCount);
						if (srcBound == 0 || tgtBound == 0) {
							throw new IllegalArgumentException(
									"COO relation " + relId + " has edgeCount=" + edgeCount + " with empty domain");
						}
						if (ImpulseAssert.isAuditEnabled()) {
							for (long e = 0; e < edgeCount; e++) {
								long s = readUnsignedAt(cooSrcSeg, e, srcNodeIdWidth);
								long t = readUnsignedAt(cooTgtSeg, e, tgtNodeIdWidth);
								if (srcBound > 0 && Long.compareUnsigned(s, srcBound) >= 0) {
									throw new IllegalArgumentException(
											"COO src ID out of bounds: " + Long.toUnsignedString(s));
								}
								if (tgtBound > 0 && Long.compareUnsigned(t, tgtBound) >= 0) {
									throw new IllegalArgumentException(
											"COO tgt ID out of bounds: " + Long.toUnsignedString(t));
								}
							}
						}
					}
				}

				long tgtDomainNodeCount = (tgtDom != null) ? tgtDom.nodeCount() : 0L;
				boolean isGlobalUnified = (totalDomainNodes > 0 && nodeCount == totalDomainNodes);
				long effectiveTgtBound = isGlobalUnified ? totalDomainNodes : tgtDomainNodeCount;
				auditRelationIntegrity(relId, encodingId, isVirtualRel, nodeCount, edgeCount, effectiveTgtBound,
						srcNodeIdWidth, tgtNodeIdWidth, edgeIndexWidth, offsetsSeg, targetsSeg, cscOffsetsSeg,
						cscTargetsSeg);

				List<OffHeapSlice> attrSegments = new ArrayList<>(attributes.size());
				List<OffHeapSlice> validitySegments = new ArrayList<>(attributes.size());
				List<OffHeapSlice> attrOffsetsSegments = new ArrayList<>(attributes.size());
				for (LoadedAttribute attr : attributes) {
					if (attr.dataOffset() > 0 && attr.dataBytes() > 0) {
						attrSegments.add(segment.slice(attr.dataOffset(), attr.dataBytes()));
					} else {
						attrSegments.add(OffHeapSlice.NULL);
					}
					if (attr.isNullable() && attr.validityOffset() > 0 && attr.validityBytes() > 0) {
						validitySegments.add(segment.slice(attr.validityOffset(), attr.validityBytes()));
					} else {
						validitySegments.add(OffHeapSlice.NULL);
					}
					if (attr.offsetsOffset() > 0 && attr.offsetsBytes() > 0) {
						attrOffsetsSegments.add(segment.slice(attr.offsetsOffset(), attr.offsetsBytes()));
					} else {
						attrOffsetsSegments.add(OffHeapSlice.NULL);
					}
				}

				RelationSnapshot relSnap = new RelationSnapshot(arena, nodeCount, Math.toIntExact(edgeCount),
						offsetsSeg, targetsSeg, cscOffsetsSeg, cscTargetsSeg, attrSegments, validitySegments,
						srcNodeIdWidth, tgtNodeIdWidth, edgeIndexWidth);
				relSnap.setCatalogMetadata(relId, srcDomId, tgtDomId, encodingId, secFeatures, virtualComponentIds);
				if (!cscEdgeIdsSeg.isNull()) {
					relSnap.setCscEdgeIdsSegment(cscEdgeIdsSeg);
				}
				if (hasCoo) {
					relSnap.setCooSegments(cooSrcSeg, cooTgtSeg, cooEdgeIdsSeg, cooOrder);
				}
				relSnap.setLoadedAttributes(attributes, attrOffsetsSegments);
				long effectiveTgtNodeCount;
				if (tgtDomainNodeCount > 0L) {
					effectiveTgtNodeCount = tgtDomainNodeCount;
				} else if (tgtDom != null && edgeCount == 0L) {
					effectiveTgtNodeCount = 0L;
				} else {
					effectiveTgtNodeCount = nodeCount;
				}
				relSnap.setTargetNodeCount(effectiveTgtNodeCount);
				java.util.List<String> names = new java.util.ArrayList<>(attributes.size());
				java.util.List<Byte> typeCodes = new java.util.ArrayList<>(attributes.size());
				for (LoadedAttribute attr : attributes) {
					names.add(attr.name());
					typeCodes.add(attr.typeCode());
				}
				relSnap.setAttributeNames(names);
				relSnap.setAttributeTypeCodes(typeCodes);
				relationSnapshots.put(relName, relSnap);
				relIdToSnapshot.put(relId, relSnap);
				relationAliases.putIfAbsent("rel_" + srcDomId + "_" + tgtDomId, relSnap);

				if (srcDom != null && tgtDom != null && !srcDom.name().isEmpty() && !tgtDom.name().isEmpty()) {
					String domainRelName = srcDom.name().toLowerCase() + "To"
							+ tgtDom.name().substring(0, 1).toUpperCase() + tgtDom.name().substring(1).toLowerCase();
					relationAliases.putIfAbsent(domainRelName, relSnap);
				}

				LoadedRelation rel = new LoadedRelation(relId, srcDomId, tgtDomId, encodingId, nodeIdWidth,
						edgeIndexWidth, nodeCount, edgeCount, csrRowOffOffset, csrRowOffBytes, csrColIdxOffset,
						csrColIdxBytes, attributes);
				relationsById.put(relId, rel);
			}

			for (LoadedDomain d : domainsById.values()) {
				if (d.nodeCount() > Integer.MAX_VALUE) {
					boolean has64BitRel = false;
					for (LoadedRelation lr : relationsById.values()) {
						if (lr.srcDomainId() == d.domainId() || lr.tgtDomainId() == d.domainId()) {
							has64BitRel = true;
							break;
						}
					}
					if (!has64BitRel) {
						ImpulseAssert.checkWellFormed(false, () -> "Domain " + d.domainId()
								+ " nodeCount exceeds Integer.MAX_VALUE: " + d.nodeCount());
						throw new IllegalArgumentException(
								"Domain " + d.domainId() + " nodeCount exceeds Integer.MAX_VALUE: " + d.nodeCount());
					}
				}
			}

			resolveAndValidateVirtualRelations(relIdToSnapshot);

			align128(dirBuf);

			List<LoadedIndex> loadedIndices = new ArrayList<>();
			if (isV010Plus && indexCount > 0) {
				for (int x = 0; x < indexCount; x++) {
					final int idxEntryIdx = x;
					if (dirBuf.remaining() < 64) {
						ImpulseAssert.checkWellFormed(false,
								() -> "Truncated secondary index directory entry at index " + idxEntryIdx);
						throw new IllegalArgumentException(
								"Truncated secondary index directory entry at index " + idxEntryIdx);
					}
					int idxId = dirBuf.getInt();
					int domId = Short.toUnsignedInt(dirBuf.getShort());
					int relId = Short.toUnsignedInt(dirBuf.getShort());
					int attrIdx = Short.toUnsignedInt(dirBuf.getShort());
					byte idxType = dirBuf.get();
					dirBuf.get(); // reserved1
					int idxNameOff = dirBuf.getInt();
					long dataOff = dirBuf.getLong();
					long dataBytes = dirBuf.getLong();
					long featureMask = dirBuf.getLong();
					dirBuf.position(dirBuf.position() + 24); // reserved_padding

					int idxTypeUnsigned = Byte.toUnsignedInt(idxType);
					if (idxTypeUnsigned < 1 || idxTypeUnsigned > 8) {
						ImpulseAssert.checkWellFormed(false,
								() -> "Unknown secondary index type " + idxTypeUnsigned + " for index " + idxId);
						throw new IllegalArgumentException(
								"Unknown secondary index type " + idxTypeUnsigned + " for index " + idxId);
					}
					if (relId == 0xFFFF) {
						LoadedDomain targetDom = domainsById.get(domId);
						if (targetDom == null) {
							ImpulseAssert.checkWellFormed(false,
									() -> "Secondary index " + idxId + " references nonexistent domain ID " + domId);
							throw new IllegalArgumentException(
									"Secondary index " + idxId + " references nonexistent domain ID " + domId);
						}
						if (attrIdx >= targetDom.attributes().size() && !(idxTypeUnsigned == 4 && attrIdx == 0)) {
							ImpulseAssert.checkWellFormed(false,
									() -> "Secondary index " + idxId + " attrIdx " + attrIdx
											+ " out of bounds for domain " + domId + " (attrCount="
											+ targetDom.attributes().size() + ")");
							throw new IllegalArgumentException(
									"Secondary index " + idxId + " attrIdx " + attrIdx + " out of bounds for domain "
											+ domId + " (attrCount=" + targetDom.attributes().size() + ")");
						}
					} else {
						LoadedRelation targetRel = relationsById.get(relId);
						if (targetRel == null) {
							ImpulseAssert.checkWellFormed(false,
									() -> "Secondary index " + idxId + " references nonexistent relation ID " + relId);
							throw new IllegalArgumentException(
									"Secondary index " + idxId + " references nonexistent relation ID " + relId);
						}
						if (attrIdx >= targetRel.attributes().size()) {
							ImpulseAssert.checkWellFormed(false,
									() -> "Secondary index " + idxId + " attrIdx " + attrIdx
											+ " out of bounds for relation " + relId + " (attrCount="
											+ targetRel.attributes().size() + ")");
							throw new IllegalArgumentException(
									"Secondary index " + idxId + " attrIdx " + attrIdx + " out of bounds for relation "
											+ relId + " (attrCount=" + targetRel.attributes().size() + ")");
						}
					}

					validateSectionBounds("Index data", dataOff, dataBytes, segSize);
					OffHeapSlice idxSeg = dataBytes > 0 ? segment.slice(dataOff, dataBytes) : OffHeapSlice.NULL;
					String idxName = getString.apply(idxNameOff, "idx_" + idxId);
					LoadedIndex loadedIdx = new LoadedIndex(idxId, domId, relId, attrIdx, idxType, idxName, dataOff,
							dataBytes, featureMask, idxSeg);
					loadedIndices.add(loadedIdx);
					if (relId == 0xFFFF) {
						LoadedDomain targetDom = domainsById.get(domId);
						if (targetDom != null) {
							targetDom.attachKeyIndex(loadedIdx);
						}
					}
				}
			}

			ParsedFooter parsedFooter = parseMetadataFooter(segment, segSize);
			Map<String, String> metadata = parsedFooter.metadata();
			if (verifyChecksum) {
				verifySnapshotPayloadChecksum(segment, segSize, parsedFooter);
			}
			for (LoadedDomain dom : domainsById.values()) {
				metadata.put("domain." + dom.name() + ".id", String.valueOf(dom.domainId()));
				metadata.put("domain." + dom.domainId() + ".name", dom.name());
			}
			byte[] uuidBytes = new byte[16];
			for (int u = 0; u < 16; u++) {
				uuidBytes[u] = buf.get(0x2E + u);
			}
			org.impulsegraph.api.meta.SnapshotHeader headerMeta = new org.impulsegraph.api.meta.SnapshotHeader(magic,
					ver, dataOffset, domainCount, relationCount, loadedIndices.size(), buf.getLong(14), buf.getLong(22),
					buf.getLong(30), buf.getLong(38), segSize, Short.toUnsignedInt(buf.getShort(0x3E)), uuidBytes);
			GraphSnapshot graph = new GraphSnapshot(arena, relationSnapshots, metadata, relationAliases, domainsByName,
					domainsById.values(), loadedIndices, headerMeta, segment);

			for (Map.Entry<Integer, RelationSnapshot> entry : relIdToSnapshot.entrySet()) {
				String json = metadata.get("impulse.stats.relation." + entry.getKey() + ".out_degree");
				if (json != null) {
					entry.getValue().injectMetadata(json);
				}
			}
			return new DefaultLoadedSnapshot(SNAPSHOT_MAGIC, (short) ver, graph, domainsById, domainsByName,
					relationsById, metadata, loadedIndices);

		} else {
			// Legacy v2.4 parsing
			for (int i = 0; i < domainCount; i++) {
				final int domEntryIdx = i;
				if (dirBuf.remaining() < 64) {
					ImpulseAssert.checkWellFormed(false,
							() -> "Truncated legacy v2.4 domain catalog entry at index " + domEntryIdx);
					throw new IllegalArgumentException(
							"Truncated legacy v2.4 domain catalog entry at index " + domEntryIdx);
				}
				int domId = Short.toUnsignedInt(dirBuf.getShort());
				byte keyType = dirBuf.get();
				dirBuf.get();
				long dNodeCount = dirBuf.getLong();
				dirBuf.getLong();
				dirBuf.getLong();
				dirBuf.getLong();
				dirBuf.getLong();
				int nameOff = dirBuf.getInt();
				int nameLen = Short.toUnsignedInt(dirBuf.getShort());
				dirBuf.position(dirBuf.position() + 14);

				if (dNodeCount < 0 || dNodeCount > Integer.MAX_VALUE) {
					ImpulseAssert.checkWellFormed(false,
							() -> "Invalid legacy domain nodeCount out of [0, Integer.MAX_VALUE]: " + dNodeCount);
					throw new IllegalArgumentException(
							"Invalid legacy domain nodeCount out of [0, Integer.MAX_VALUE]: " + dNodeCount);
				}
				if (nameLen > 0 && (nameOff <= 0 || (long) nameOff + (long) nameLen > segSize)) {
					ImpulseAssert.checkWellFormed(false, () -> "Legacy domain name out of bounds: nameOff=" + nameOff
							+ ", nameLen=" + nameLen + ", segSize=" + segSize);
					throw new IllegalArgumentException("Legacy domain name out of bounds: nameOff=" + nameOff
							+ ", nameLen=" + nameLen + ", segSize=" + segSize);
				}

				String domName = "dom_" + domId;
				if (nameLen > 0 && nameOff > 0) {
					domName = decodeStrictUtf8(segment.asByteBuffer(nameOff, nameLen),
							"legacy domain name at offset " + nameOff);
				}

				LoadedDomain domain = new LoadedDomain(domId, domName, keyType, dNodeCount);
				domainsById.put(domId, domain);
				domainsByName.put(domName, domain);
			}

			align64(dirBuf);

			Map<Integer, LoadedRelation> relationsById = new HashMap<>();
			Map<String, RelationSnapshot> relationSnapshots = new HashMap<>();
			Map<Integer, RelationSnapshot> relIdToSnapshot = new HashMap<>();

			for (int j = 0; j < relationCount; j++) {
				final int relEntryIdx = j;
				int entrySize = (ver == 0x0204) ? 128 : 109;
				if (dirBuf.remaining() < entrySize) {
					ImpulseAssert.checkWellFormed(false,
							() -> "Truncated legacy v2.4 relation directory entry at index " + relEntryIdx);
					throw new IllegalArgumentException(
							"Truncated legacy v2.4 relation directory entry at index " + relEntryIdx);
				}
				int entryStart = dirBuf.position();

				int srcDomId = Short.toUnsignedInt(dirBuf.getShort());
				int tgtDomId = Short.toUnsignedInt(dirBuf.getShort());
				byte encodingId = dirBuf.get();
				long nodeCount = dirBuf.getLong();
				long edgeCount = dirBuf.getLong();
				long reqFeat = dirBuf.getLong();
				long compatFeat = dirBuf.getLong();
				long csrRowOffOffset = dirBuf.getLong();
				long csrRowOffBytes = dirBuf.getLong();
				long csrColIdxOffset = dirBuf.getLong();
				long csrColIdxBytes = dirBuf.getLong();

				int relId = j;
				dirBuf.position(entryStart + entrySize);

				if (nodeCount < 0 || nodeCount > Integer.MAX_VALUE || edgeCount < 0 || edgeCount > Integer.MAX_VALUE) {
					ImpulseAssert.checkWellFormed(false,
							() -> "Legacy relation nodeCount or edgeCount out of [0, Integer.MAX_VALUE]: " + nodeCount
									+ ", " + edgeCount);
					throw new IllegalArgumentException(
							"Legacy relation nodeCount or edgeCount out of [0, Integer.MAX_VALUE]: " + nodeCount + ", "
									+ edgeCount);
				}
				if (csrRowOffOffset < 0 || csrRowOffBytes < 0 || (csrRowOffOffset == 0 && csrRowOffBytes > 0)
						|| (csrRowOffOffset > 0
								&& (csrRowOffOffset > segSize || csrRowOffBytes > segSize - csrRowOffOffset))) {
					ImpulseAssert.checkWellFormed(false, () -> "Legacy CSR row_offsets out of bounds: offset="
							+ csrRowOffOffset + ", bytes=" + csrRowOffBytes);
					throw new IllegalArgumentException("Legacy CSR row_offsets out of bounds: offset=" + csrRowOffOffset
							+ ", bytes=" + csrRowOffBytes);
				}
				if (csrColIdxOffset < 0 || csrColIdxBytes < 0 || (csrColIdxOffset == 0 && csrColIdxBytes > 0)
						|| (csrColIdxOffset > 0
								&& (csrColIdxOffset > segSize || csrColIdxBytes > segSize - csrColIdxOffset))) {
					ImpulseAssert.checkWellFormed(false, () -> "Legacy CSR col_idx out of bounds: offset="
							+ csrColIdxOffset + ", bytes=" + csrColIdxBytes);
					throw new IllegalArgumentException("Legacy CSR col_idx out of bounds: offset=" + csrColIdxOffset
							+ ", bytes=" + csrColIdxBytes);
				}

				LoadedDomain srcDom = domainsById.get(srcDomId);
				LoadedDomain tgtDom = domainsById.get(tgtDomId);
				String relName = "rel_" + relId + "_"
						+ (srcDom != null ? srcDom.name().toLowerCase() : "dom_" + srcDomId) + "To"
						+ (tgtDom != null ? capitalize(tgtDom.name()) : "Dom_" + tgtDomId);

				OffHeapSlice offsetsSeg = (csrRowOffOffset > 0 && csrRowOffBytes > 0)
						? segment.slice(csrRowOffOffset, csrRowOffBytes)
						: OffHeapSlice.NULL;
				OffHeapSlice targetsSeg = (csrColIdxOffset > 0 && csrColIdxBytes > 0)
						? segment.slice(csrColIdxOffset, csrColIdxBytes)
						: OffHeapSlice.NULL;

				long tgtDomainNodeCount = (tgtDom != null) ? tgtDom.nodeCount() : 0L;
				auditRelationIntegrity(relId, encodingId, false, nodeCount, edgeCount, tgtDomainNodeCount, (byte) 4,
						(byte) 4, (byte) 4, offsetsSeg, targetsSeg, OffHeapSlice.NULL, OffHeapSlice.NULL);

				RelationSnapshot relSnap = new RelationSnapshot(arena, Math.toIntExact(nodeCount),
						Math.toIntExact(edgeCount), offsetsSeg, targetsSeg);
				relationSnapshots.put(relName, relSnap);
				relIdToSnapshot.put(relId, relSnap);

				LoadedRelation rel = new LoadedRelation(relId, srcDomId, tgtDomId, encodingId, (byte) 4, (byte) 4,
						nodeCount, edgeCount, csrRowOffOffset, csrRowOffBytes, csrColIdxOffset, csrColIdxBytes,
						List.of());
				relationsById.put(relId, rel);
			}

			ParsedFooter parsedFooter = parseMetadataFooter(segment, segSize);
			Map<String, String> metadata = parsedFooter.metadata();
			if (verifyChecksum) {
				if (parsedFooter.hasFooter()) {
					verifySnapshotPayloadChecksum(segment, segSize, parsedFooter);
				} else {
					verifyLegacyHeaderChecksum(segment, segSize, dataOffset);
				}
			}
			for (LoadedDomain dom : domainsById.values()) {
				metadata.put("domain." + dom.name() + ".id", String.valueOf(dom.domainId()));
				metadata.put("domain." + dom.domainId() + ".name", dom.name());
			}
			GraphSnapshot graph = new GraphSnapshot(arena, relationSnapshots, metadata, Map.of(), domainsByName);

			for (Map.Entry<Integer, RelationSnapshot> entry : relIdToSnapshot.entrySet()) {
				String json = metadata.get("impulse.stats.relation." + entry.getKey() + ".out_degree");
				if (json != null) {
					entry.getValue().injectMetadata(json);
				}
			}
			return new DefaultLoadedSnapshot(SNAPSHOT_MAGIC, (short) ver, graph, domainsById, domainsByName,
					relationsById, metadata, List.of());
		}
	}

	static long computePaddedValidityBytes(long numBits, String context) {
		if (numBits < 0) {
			ImpulseAssert.checkWellFormed(false, () -> "Negative bit count for " + context + ": " + numBits);
			throw new IllegalArgumentException("Negative bit count for " + context + ": " + numBits);
		}
		if (numBits == 0L) {
			return 0L;
		}
		try {
			long words = Math.addExact(numBits, 63L) / 64L;
			long rawBitmapBytes = Math.multiplyExact(words, 8L);
			return Math.addExact(rawBitmapBytes, 127L) & ~127L;
		} catch (ArithmeticException ex) {
			ImpulseAssert.checkWellFormed(false,
					() -> "Validity bitmap byte count overflow for " + context + ": numBits=" + numBits);
			throw new IllegalArgumentException(
					"Validity bitmap byte count overflow for " + context + ": numBits=" + numBits, ex);
		}
	}

	private static long checkedAdd(long a, long b, String context) {
		try {
			return Math.addExact(a, b);
		} catch (ArithmeticException ex) {
			ImpulseAssert.checkWellFormed(false, () -> "Integer overflow in " + context + ": " + a + " + " + b);
			throw new IllegalArgumentException("Integer overflow in " + context + ": " + a + " + " + b, ex);
		}
	}

	private static long checkedMultiply(long a, long b, String context) {
		try {
			return Math.multiplyExact(a, b);
		} catch (ArithmeticException ex) {
			ImpulseAssert.checkWellFormed(false, () -> "Integer overflow in " + context + ": " + a + " * " + b);
			throw new IllegalArgumentException("Integer overflow in " + context + ": " + a + " * " + b, ex);
		}
	}

	private static void validateAttributePayload(String context, byte rawTypeCode, int dimension, int precision,
			int scale, long rowCount, long dataOff, long dataBytes, long offsOff, long offsBytes, OffHeapSlice offsSeg,
			boolean isV010) {
		byte baseCode = (byte) (rawTypeCode & 0x7F);
		if (baseCode == 0x15) {
			if (precision < 1 || precision > 18 || scale < 0 || scale > precision) {
				ImpulseAssert.checkWellFormed(false, () -> context + " DECIMAL64 invalid precision/scale: precision="
						+ precision + ", scale=" + scale);
				throw new IllegalArgumentException(
						context + " DECIMAL64 invalid precision/scale: precision=" + precision + ", scale=" + scale);
			}
		}
		if (baseCode == 0x0F) {
			if (dimension < 1) {
				ImpulseAssert.checkWellFormed(false,
						() -> context + " BOOL attribute has invalid dimension: " + dimension);
				throw new IllegalArgumentException(context + " BOOL attribute has invalid dimension: " + dimension);
			}
			if (rowCount > 0) {
				long totalBits = checkedMultiply(rowCount, dimension, context + " BOOL totalBits");
				long reqDataBytes = checkedAdd(totalBits, 7L, context + " BOOL reqDataBytes") / 8L;
				if (dataOff <= 0 || dataBytes < reqDataBytes) {
					ImpulseAssert.checkWellFormed(false, () -> context + " BOOL payload undersized: dataBytes="
							+ dataBytes + ", required>=" + reqDataBytes);
					throw new IllegalArgumentException(context + " BOOL payload undersized: dataBytes=" + dataBytes
							+ ", required>=" + reqDataBytes);
				}
			}
			return;
		}
		boolean fixedDim0x0C = (baseCode == 0x0C && dimension >= 2 && offsOff == 0 && offsBytes == 0);
		boolean isVarLength = !fixedDim0x0C
				&& (baseCode == 0x0B || baseCode == 0x0C || (baseCode == 0x09 && (offsOff > 0 || offsBytes > 0)));

		if (isVarLength) {
			if (rowCount > 0 || offsOff > 0 || offsBytes > 0) {
				long reqOffsBytes = checkedMultiply(checkedAdd(rowCount, 1L, context + " rowCount+1"), 4L,
						context + " offsets bytes");
				if (offsOff <= 0 || offsSeg == null || offsSeg.isNull() || offsBytes < reqOffsBytes
						|| offsSeg.byteSize() < reqOffsBytes) {
					ImpulseAssert.checkWellFormed(false, () -> context + " variable-length offsets undersized: actual="
							+ offsBytes + ", expected>=" + reqOffsBytes);
					throw new IllegalArgumentException(context + " variable-length offsets undersized: actual="
							+ offsBytes + ", expected>=" + reqOffsBytes);
				}
				long firstOff = Integer.toUnsignedLong(offsSeg.getIntAtIndexLE(0L));
				if (firstOff != 0L) {
					ImpulseAssert.checkWellFormed(false, () -> context + " offsets[0] != 0: " + firstOff);
					throw new IllegalArgumentException(context + " offsets[0] != 0: " + firstOff);
				}
				long lastOff = Integer.toUnsignedLong(offsSeg.getIntAtIndexLE(rowCount));
				if (lastOff > dataBytes || (lastOff > 0 && dataOff <= 0)) {
					ImpulseAssert.checkWellFormed(false, () -> context + " offsets[rowCount] (" + lastOff
							+ ") exceeds dataBytes (" + dataBytes + ")");
					throw new IllegalArgumentException(
							context + " offsets[rowCount] (" + lastOff + ") exceeds dataBytes (" + dataBytes + ")");
				}
				if (ImpulseAssert.isAuditEnabled()) {
					long prev = firstOff;
					for (long r = 1; r <= rowCount; r++) {
						long curr = Integer.toUnsignedLong(offsSeg.getIntAtIndexLE(r));
						if (curr < prev || curr > dataBytes) {
							long badR = r;
							long badPrev = prev;
							ImpulseAssert.checkWellFormed(false, () -> context + " non-monotonic offsets at index "
									+ badR + " (" + badPrev + " -> " + curr + ")");
							throw new IllegalArgumentException(context + " non-monotonic offsets at index " + badR
									+ " (" + badPrev + " -> " + curr + ")");
						}
						prev = curr;
					}
				}
			}
			return;
		}

		int minBaseBytes = switch (baseCode) {
			case 0x01, 0x11, 0x0A -> 1;
			case 0x02, 0x12, 0x05 -> 2;
			case 0x03, 0x13, 0x06 -> 4;
			case 0x07 -> isV010 ? 8 : 4;
			case 0x04, 0x14, 0x08, 0x09, 0x0D, 0x15 -> 8;
			case 0x0C -> (dimension == 16) ? 1 : 4; // UUID128 (16B) vs fixed f32[D] embedding (4B * D)
			case 0x0E -> 16;
			default -> -1;
		};
		if (minBaseBytes < 0) {
			ImpulseAssert.checkWellFormed(false, () -> context + " has unknown attribute typeCode: 0x"
					+ Integer.toHexString(Byte.toUnsignedInt(baseCode)));
			throw new IllegalArgumentException(context + " has unknown attribute typeCode: 0x"
					+ Integer.toHexString(Byte.toUnsignedInt(baseCode)));
		}
		if (dimension < 1) {
			ImpulseAssert.checkWellFormed(false,
					() -> context + " fixed-width attribute has invalid dimension: " + dimension);
			throw new IllegalArgumentException(context + " fixed-width attribute has invalid dimension: " + dimension);
		}
		long elemBytes = checkedMultiply(minBaseBytes, dimension, context + " elemBytes");
		if (rowCount > 0) {
			long reqDataBytes = checkedMultiply(rowCount, elemBytes, context + " reqDataBytes");
			if (dataOff <= 0 || dataBytes < reqDataBytes) {
				ImpulseAssert.checkWellFormed(false, () -> context + " fixed-width payload undersized: dataBytes="
						+ dataBytes + ", required>=" + reqDataBytes);
				throw new IllegalArgumentException(context + " fixed-width payload undersized: dataBytes=" + dataBytes
						+ ", required>=" + reqDataBytes);
			}
		}
	}

	private static void resolveAndValidateVirtualRelations(Map<Integer, RelationSnapshot> relIdToSnapshot) {
		for (RelationSnapshot relSnap : relIdToSnapshot.values()) {
			int[] compIds = relSnap.getComponentIds();
			if (compIds.length > 0) {
				List<RelationSnapshot> resolved = new ArrayList<>(compIds.length);
				for (int cid : compIds) {
					if (cid == relSnap.getRelationId()) {
						ImpulseAssert.checkWellFormed(false, () -> "Cyclic virtual super-relation self-loop detected: R"
								+ relSnap.getRelationId() + " -> R" + cid);
						throw new IllegalArgumentException("Cyclic virtual super-relation self-loop detected: R"
								+ relSnap.getRelationId() + " -> R" + cid);
					}
					RelationSnapshot child = relIdToSnapshot.get(cid);
					if (child == null) {
						ImpulseAssert.checkWellFormed(false, () -> "Virtual super-relation R" + relSnap.getRelationId()
								+ " references nonexistent child relation ID " + cid);
						throw new IllegalArgumentException("Virtual super-relation R" + relSnap.getRelationId()
								+ " references nonexistent child relation ID " + cid);
					}
					resolved.add(child);
				}
				relSnap.setComponentRelations(resolved.toArray(new RelationSnapshot[0]));
			}
		}

		// 3-color DFS cycle, depth (<= 16), and leaf-expansion (<= 65536) validation
		Map<Integer, Integer> color = new HashMap<>();
		Map<Integer, Long> leafMemo = new HashMap<>();
		for (RelationSnapshot relSnap : relIdToSnapshot.values()) {
			if (relSnap.getComponentIds().length > 0) {
				validateVirtualDagDfs(relSnap, relIdToSnapshot, color, leafMemo, 0);
			}
		}
	}

	private static long validateVirtualDagDfs(RelationSnapshot curr, Map<Integer, RelationSnapshot> relIdToSnapshot,
			Map<Integer, Integer> color, Map<Integer, Long> leafMemo, int depth) {
		if (depth > 16) {
			ImpulseAssert.checkWellFormed(false,
					() -> "Virtual super-relation nesting depth exceeds 16 at R" + curr.getRelationId());
			throw new IllegalArgumentException(
					"Virtual super-relation nesting depth exceeds 16 at R" + curr.getRelationId());
		}
		int id = curr.getRelationId();
		int state = color.getOrDefault(id, 0);
		if (state == 1) {
			ImpulseAssert.checkWellFormed(false, () -> "Cyclic virtual super-relation detected involving R" + id);
			throw new IllegalArgumentException("Cyclic virtual super-relation detected involving R" + id);
		}
		if (state == 2) {
			return leafMemo.getOrDefault(id, 1L);
		}
		int[] compIds = curr.getComponentIds();
		if (compIds.length == 0) {
			color.put(id, 2);
			leafMemo.put(id, 1L);
			return 1L;
		}
		color.put(id, 1);
		long totalLeaves = 0L;
		for (int cid : compIds) {
			RelationSnapshot child = relIdToSnapshot.get(cid);
			totalLeaves = checkedAdd(totalLeaves,
					validateVirtualDagDfs(child, relIdToSnapshot, color, leafMemo, depth + 1),
					"virtual relation leaf expansion");
			if (totalLeaves > 65_536L) {
				ImpulseAssert.checkWellFormed(false,
						() -> "Virtual super-relation leaf expansion exceeds 65536 at R" + id);
				throw new IllegalArgumentException("Virtual super-relation leaf expansion exceeds 65536 at R" + id);
			}
		}
		color.put(id, 2);
		leafMemo.put(id, totalLeaves);
		return totalLeaves;
	}

	private record ParsedFooter(Map<String, String> metadata, boolean hasFooter, long footerStart,
			byte[] legacySha256) {
	}

	private static ParsedFooter parseMetadataFooter(OffHeapSlice segment, long segSize) {
		Map<String, String> meta = new HashMap<>();
		if (segSize < 16)
			return new ParsedFooter(meta, false, segSize, null);

		long trailerPos = segSize - 16;
		long footerLen = segment.getLongLE(trailerPos);
		int magic = segment.getIntLE(trailerPos + 12);

		if (magic == SNAPSHOT_MAGIC) {
			ImpulseAssert.testcase(footerLen == 20L);
			if (footerLen < 20L || footerLen > segSize || footerLen > 64 * 1024 * 1024L) {
				ImpulseAssert.checkWellFormed(false,
						() -> "Invalid metadata footer length: " + footerLen + " (segSize=" + segSize + ")");
				throw new IllegalArgumentException(
						"Invalid metadata footer length: " + footerLen + " (segSize=" + segSize + ")");
			}
			long metaStart = segSize - footerLen;
			long metaBytes = footerLen - 16;

			ByteBuffer buf = segment.asByteBuffer(metaStart, metaBytes);
			if (buf.remaining() < 4) {
				ImpulseAssert.checkWellFormed(false, () -> "Truncated metadata footer entry count");
				throw new IllegalArgumentException("Truncated metadata footer entry count");
			}
			int count = buf.getInt();
			if (count < 0) {
				ImpulseAssert.checkWellFormed(false, () -> "Negative metadata footer entry count: " + count);
				throw new IllegalArgumentException("Negative metadata footer entry count: " + count);
			}
			for (int k = 0; k < count; k++) {
				final int entryIdx = k;
				if (buf.remaining() < 2) {
					ImpulseAssert.checkWellFormed(false,
							() -> "Truncated metadata footer key length at entry " + entryIdx);
					throw new IllegalArgumentException("Truncated metadata footer key length at entry " + entryIdx);
				}
				int klen = Short.toUnsignedInt(buf.getShort());
				if (buf.remaining() < klen) {
					ImpulseAssert.checkWellFormed(false,
							() -> "Truncated metadata footer key bytes at entry " + entryIdx + " (klen=" + klen + ")");
					throw new IllegalArgumentException(
							"Truncated metadata footer key bytes at entry " + entryIdx + " (klen=" + klen + ")");
				}
				byte[] kb = new byte[klen];
				buf.get(kb);
				String key = decodeStrictUtf8(kb, 0, klen, "metadata footer key at entry " + entryIdx);

				if (buf.remaining() < 4) {
					ImpulseAssert.checkWellFormed(false,
							() -> "Truncated metadata footer value length at entry " + entryIdx);
					throw new IllegalArgumentException("Truncated metadata footer value length at entry " + entryIdx);
				}
				int vlen = buf.getInt();
				if (vlen < 0 || buf.remaining() < vlen) {
					ImpulseAssert.checkWellFormed(false, () -> "Invalid or overflowing metadata footer vlen=" + vlen
							+ " at entry " + entryIdx + " (remaining=" + buf.remaining() + ")");
					throw new IllegalArgumentException("Invalid or overflowing metadata footer vlen=" + vlen
							+ " at entry " + entryIdx + " (remaining=" + buf.remaining() + ")");
				}
				byte[] vb = new byte[vlen];
				buf.get(vb);
				String val = new String(vb, StandardCharsets.UTF_8);

				meta.put(key, val);
			}
			byte[] legacySha256 = null;
			if (buf.remaining() >= 32) {
				byte[] candidate = new byte[32];
				buf.get(candidate);
				boolean anyNonZero = false;
				for (byte b : candidate) {
					if (b != 0) {
						anyNonZero = true;
						break;
					}
				}
				if (anyNonZero) {
					legacySha256 = candidate;
				}
			}
			return new ParsedFooter(meta, true, metaStart, legacySha256);
		}
		return new ParsedFooter(meta, false, segSize, null);
	}

	private static void align128(ByteBuffer buf) {
		int rem = buf.position() % 128;
		if (rem != 0) {
			int pad = 128 - rem;
			if (buf.remaining() < pad) {
				ImpulseAssert.checkWellFormed(false, () -> "Truncated catalog 128-byte alignment padding: remaining="
						+ buf.remaining() + ", required=" + pad);
				throw new IllegalArgumentException("Truncated catalog 128-byte alignment padding: remaining="
						+ buf.remaining() + ", required=" + pad);
			}
			buf.position(buf.position() + pad);
		}
	}

	private static void align64(ByteBuffer buf) {
		int rem = buf.position() % 64;
		if (rem != 0) {
			int pad = 64 - rem;
			if (buf.remaining() < pad) {
				ImpulseAssert.checkWellFormed(false, () -> "Truncated catalog 64-byte alignment padding: remaining="
						+ buf.remaining() + ", required=" + pad);
				throw new IllegalArgumentException("Truncated catalog 64-byte alignment padding: remaining="
						+ buf.remaining() + ", required=" + pad);
			}
			buf.position(buf.position() + pad);
		}
	}

	private static int computeCrc16(ByteBuffer buf, int off, int len) {
		int crc = 0xFFFF;
		for (int i = off; i < off + len; i++) {
			crc ^= (buf.get(i) & 0xFF) << 8;
			for (int j = 0; j < 8; j++) {
				if ((crc & 0x8000) != 0) {
					crc = (crc << 1) ^ 0x1021;
				} else {
					crc <<= 1;
				}
			}
		}
		return crc & 0xFFFF;
	}

	private static String decodeStrictUtf8(byte[] bytes, int offset, int length, String context) {
		return decodeStrictUtf8(ByteBuffer.wrap(bytes, offset, length), context);
	}

	private static String decodeStrictUtf8(ByteBuffer buffer, String context) {
		try {
			CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
					.onUnmappableCharacter(CodingErrorAction.REPORT);
			return decoder.decode(buffer).toString();
		} catch (CharacterCodingException ex) {
			ImpulseAssert.checkWellFormed(false, () -> "Invalid UTF-8 in " + context + ": " + ex.getMessage());
			throw new IllegalArgumentException("Invalid UTF-8 in " + context + ": " + ex.getMessage(), ex);
		}
	}

	private static void validateSectionBounds(String sectionName, long offset, long lengthBytes, long segSize) {
		if (offset < 0 || lengthBytes < 0 || (offset == 0 && lengthBytes > 0)
				|| (offset > 0 && (offset < 4096L || offset > segSize || lengthBytes > segSize - offset))) {
			ImpulseAssert.checkWellFormed(false, () -> sectionName + " section out of bounds: offset=" + offset
					+ ", bytes=" + lengthBytes + ", segSize=" + segSize);
			throw new IllegalArgumentException(sectionName + " section out of bounds: offset=" + offset + ", bytes="
					+ lengthBytes + ", segSize=" + segSize);
		}
		if (offset > 0 && (offset & 127L) != 0L) {
			ImpulseAssert.checkWellFormed(false, () -> sectionName + " offset not 128-byte aligned: offset=" + offset);
			throw new IllegalArgumentException(sectionName + " offset not 128-byte aligned: offset=" + offset);
		}
	}

	private static void auditRelationIntegrity(int relId, byte encodingId, boolean isVirtualRel, long nodeCount,
			long edgeCount, long tgtDomainNodeCount, byte srcNodeIdWidth, byte tgtNodeIdWidth, byte edgeIndexWidth,
			OffHeapSlice offsetsSeg, OffHeapSlice targetsSeg, OffHeapSlice cscOffsetsSeg, OffHeapSlice cscTargetsSeg) {
		if (isVirtualRel) {
			return;
		}
		if (edgeIndexWidth != 4 && edgeIndexWidth != 8) {
			ImpulseAssert.checkWellFormed(false,
					() -> "Invalid edgeIndexWidth (must be 4 or 8) for relation " + relId + ": " + edgeIndexWidth);
			throw new IllegalArgumentException(
					"Invalid edgeIndexWidth (must be 4 or 8) for relation " + relId + ": " + edgeIndexWidth);
		}
		if (srcNodeIdWidth != 2 && srcNodeIdWidth != 4 && srcNodeIdWidth != 8) {
			ImpulseAssert.checkWellFormed(false,
					() -> "Invalid srcNodeIdWidth (must be 2, 4, or 8) for relation " + relId + ": " + srcNodeIdWidth);
			throw new IllegalArgumentException(
					"Invalid srcNodeIdWidth (must be 2, 4, or 8) for relation " + relId + ": " + srcNodeIdWidth);
		}
		if (tgtNodeIdWidth != 2 && tgtNodeIdWidth != 4 && tgtNodeIdWidth != 8) {
			ImpulseAssert.checkWellFormed(false,
					() -> "Invalid tgtNodeIdWidth (must be 2, 4, or 8) for relation " + relId + ": " + tgtNodeIdWidth);
			throw new IllegalArgumentException(
					"Invalid tgtNodeIdWidth (must be 2, 4, or 8) for relation " + relId + ": " + tgtNodeIdWidth);
		}
		int offWidth = edgeIndexWidth;
		int srcWidth = srcNodeIdWidth;
		int tgtWidth = tgtNodeIdWidth;
		long sentinel = (tgtWidth == 2) ? 0xFFFFL : (tgtWidth == 8 ? -1L : 0xFFFFFFFFL);
		long srcSentinel = (srcWidth == 2) ? 0xFFFFL : (srcWidth == 8 ? -1L : 0xFFFFFFFFL);
		boolean flatForward = offsetsSeg.isNull() && !targetsSeg.isNull();
		boolean flatReverse = cscOffsetsSeg.isNull() && !cscTargetsSeg.isNull();

		long reqOffsetsBytes = checkedMultiply(checkedAdd(nodeCount, 1L, "CSR nodeCount+1"), offWidth,
				"CSR reqOffsetsBytes");
		long cooSrcBytes = checkedMultiply(edgeCount, srcWidth, "COO srcBytes");
		boolean isRawCoo = (Byte.toUnsignedInt(encodingId) == 6) && !offsetsSeg.isNull()
				&& offsetsSeg.byteSize() == cooSrcBytes && offsetsSeg.byteSize() != reqOffsetsBytes;

		if (isRawCoo) {
			if (ImpulseAssert.isAuditEnabled()) {
				for (long e = 0; e < edgeCount; e++) {
					long src = readUnsignedAt(offsetsSeg, e, srcWidth);
					if (nodeCount > 0 && Long.compareUnsigned(src, nodeCount) >= 0) {
						long badE = e;
						ImpulseAssert.checkWellFormed(false, () -> "COO source dense ID out of bounds at e=" + badE
								+ ": " + Long.toUnsignedString(src) + " (nodeCount=" + nodeCount + ")");
						throw new IllegalArgumentException("COO source dense ID out of bounds at e=" + badE + ": "
								+ Long.toUnsignedString(src) + " (nodeCount=" + nodeCount + ")");
					}
				}
			}
		} else if (!offsetsSeg.isNull()) {
			if (offsetsSeg.byteSize() < reqOffsetsBytes) {
				ImpulseAssert.checkWellFormed(false, () -> "CSR row_offsets segment undersized for relation " + relId
						+ ": actual=" + offsetsSeg.byteSize() + ", expected=" + reqOffsetsBytes);
				throw new IllegalArgumentException("CSR row_offsets segment undersized for relation " + relId
						+ ": actual=" + offsetsSeg.byteSize() + ", expected=" + reqOffsetsBytes);
			}
			long firstOff = readUnsignedAt(offsetsSeg, 0, offWidth);
			if (firstOff != 0L) {
				ImpulseAssert.checkWellFormed(false,
						() -> "CSR row_offsets[0] != 0 for relation " + relId + ": " + firstOff);
				throw new IllegalArgumentException("CSR row_offsets[0] != 0 for relation " + relId + ": " + firstOff);
			}
			long lastOff = readUnsignedAt(offsetsSeg, nodeCount, offWidth);
			if (lastOff != edgeCount) {
				ImpulseAssert.checkWellFormed(false, () -> "CSR row_offsets[nodeCount] (" + lastOff + ") != edgeCount ("
						+ edgeCount + ") for relation " + relId);
				throw new IllegalArgumentException("CSR row_offsets[nodeCount] (" + lastOff + ") != edgeCount ("
						+ edgeCount + ") for relation " + relId);
			}
			if (ImpulseAssert.isAuditEnabled()) {
				long prev = firstOff;
				for (long u = 1; u <= nodeCount; u++) {
					long curr = readUnsignedAt(offsetsSeg, u, offWidth);
					if (Long.compareUnsigned(curr, prev) < 0 || Long.compareUnsigned(curr, edgeCount) > 0) {
						long badU = u;
						long badPrev = prev;
						ImpulseAssert.checkWellFormed(false, () -> "Non-monotonic CSR row_offsets at u=" + badU + " ("
								+ badPrev + " -> " + curr + ") for relation " + relId);
						throw new IllegalArgumentException("Non-monotonic CSR row_offsets at u=" + badU + " (" + badPrev
								+ " -> " + curr + ") for relation " + relId);
					}
					prev = curr;
				}
			}
		}

		if (!offsetsSeg.isNull() && edgeCount > 0 && targetsSeg.isNull()) {
			ImpulseAssert.checkWellFormed(false,
					() -> "CSR col_idx targets segment missing for relation " + relId + " with edgeCount=" + edgeCount);
			throw new IllegalArgumentException(
					"CSR col_idx targets segment missing for relation " + relId + " with edgeCount=" + edgeCount);
		}

		long flatFwdSlots = flatForward ? nodeCount : edgeCount;
		long reqTargetsBytes = checkedMultiply(flatFwdSlots, tgtWidth, "CSR reqTargetsBytes");
		if (!targetsSeg.isNull()) {
			if (targetsSeg.byteSize() < reqTargetsBytes) {
				ImpulseAssert.checkWellFormed(false, () -> "CSR col_idx targets segment undersized for relation "
						+ relId + ": actual=" + targetsSeg.byteSize() + ", expected=" + reqTargetsBytes);
				throw new IllegalArgumentException("CSR col_idx targets segment undersized for relation " + relId
						+ ": actual=" + targetsSeg.byteSize() + ", expected=" + reqTargetsBytes);
			}
			if (ImpulseAssert.isAuditEnabled()) {
				for (long e = 0; e < flatFwdSlots; e++) {
					long tgt = readUnsignedAt(targetsSeg, e, tgtWidth);
					if (flatForward && tgt == sentinel) {
						continue;
					}
					if (tgtDomainNodeCount > 0 && Long.compareUnsigned(tgt, tgtDomainNodeCount) >= 0) {
						long badE = e;
						ImpulseAssert.checkWellFormed(false,
								() -> "CSR target dense ID out of bounds at e=" + badE + ": "
										+ Long.toUnsignedString(tgt) + " (tgtDomainNodeCount=" + tgtDomainNodeCount
										+ ")");
						throw new IllegalArgumentException("CSR target dense ID out of bounds at e=" + badE + ": "
								+ Long.toUnsignedString(tgt) + " (tgtDomainNodeCount=" + tgtDomainNodeCount + ")");
					}
				}
			}
		}

		if (!cscOffsetsSeg.isNull()) {
			long segmentNodes = Math.max(0L, (cscOffsetsSeg.byteSize() / (long) offWidth) - 1L);
			long effectiveTgt = (tgtDomainNodeCount > 0) ? tgtDomainNodeCount : ((edgeCount == 0L) ? 0L : segmentNodes);
			long reqCscOffsetsBytes = checkedMultiply(checkedAdd(effectiveTgt, 1L, "CSC effectiveTgt+1"), offWidth,
					"CSC reqCscOffsetsBytes");
			if (cscOffsetsSeg.byteSize() < reqCscOffsetsBytes) {
				ImpulseAssert.checkWellFormed(false, () -> "CSC row_offsets segment undersized for relation " + relId
						+ ": actual=" + cscOffsetsSeg.byteSize() + ", expected=" + reqCscOffsetsBytes);
				throw new IllegalArgumentException("CSC row_offsets segment undersized for relation " + relId
						+ ": actual=" + cscOffsetsSeg.byteSize() + ", expected=" + reqCscOffsetsBytes);
			}
			if (edgeCount > 0 && cscTargetsSeg.isNull()) {
				ImpulseAssert.checkWellFormed(false, () -> "CSC col_idx targets segment missing for relation " + relId
						+ " with edgeCount=" + edgeCount);
				throw new IllegalArgumentException(
						"CSC col_idx targets segment missing for relation " + relId + " with edgeCount=" + edgeCount);
			}
			long firstCsc = readUnsignedAt(cscOffsetsSeg, 0, offWidth);
			long lastCsc = readUnsignedAt(cscOffsetsSeg, effectiveTgt, offWidth);
			if (firstCsc != 0L || lastCsc != edgeCount) {
				ImpulseAssert.checkWellFormed(false, () -> "Invalid CSC row_offsets bounds for relation " + relId
						+ ": first=" + firstCsc + ", last=" + lastCsc + ", edgeCount=" + edgeCount);
				throw new IllegalArgumentException("Invalid CSC row_offsets bounds for relation " + relId + ": first="
						+ firstCsc + ", last=" + lastCsc + ", edgeCount=" + edgeCount);
			}
			if (ImpulseAssert.isAuditEnabled()) {
				long prev = firstCsc;
				for (long v = 1; v <= effectiveTgt; v++) {
					long curr = readUnsignedAt(cscOffsetsSeg, v, offWidth);
					if (Long.compareUnsigned(curr, prev) < 0 || Long.compareUnsigned(curr, edgeCount) > 0) {
						long badV = v;
						long badPrev = prev;
						ImpulseAssert.checkWellFormed(false, () -> "Non-monotonic CSC row_offsets at v=" + badV + " ("
								+ badPrev + " -> " + curr + ") for relation " + relId);
						throw new IllegalArgumentException("Non-monotonic CSC row_offsets at v=" + badV + " (" + badPrev
								+ " -> " + curr + ") for relation " + relId);
					}
					prev = curr;
				}
			}
		}

		long flatRevSlots = flatReverse
				? ((tgtDomainNodeCount > 0)
						? tgtDomainNodeCount
						: ((edgeCount == 0L) ? 0L : cscTargetsSeg.byteSize() / srcWidth))
				: edgeCount;
		long reqCscTargetsBytes = checkedMultiply(flatRevSlots, srcWidth, "CSC reqCscTargetsBytes");
		if (!cscTargetsSeg.isNull()) {
			if (cscTargetsSeg.byteSize() < reqCscTargetsBytes) {
				ImpulseAssert.checkWellFormed(false, () -> "CSC targets segment undersized for relation " + relId
						+ ": actual=" + cscTargetsSeg.byteSize() + ", expected=" + reqCscTargetsBytes);
				throw new IllegalArgumentException("CSC targets segment undersized for relation " + relId + ": actual="
						+ cscTargetsSeg.byteSize() + ", expected=" + reqCscTargetsBytes);
			}
			if (ImpulseAssert.isAuditEnabled()) {
				for (long e = 0; e < flatRevSlots; e++) {
					long src = readUnsignedAt(cscTargetsSeg, e, srcWidth);
					if (flatReverse && src == srcSentinel) {
						continue;
					}
					if (nodeCount > 0 && Long.compareUnsigned(src, nodeCount) >= 0) {
						long badE = e;
						ImpulseAssert.checkWellFormed(false, () -> "CSC source dense ID out of bounds at e=" + badE
								+ ": " + Long.toUnsignedString(src) + " (nodeCount=" + nodeCount + ")");
						throw new IllegalArgumentException("CSC source dense ID out of bounds at e=" + badE + ": "
								+ Long.toUnsignedString(src) + " (nodeCount=" + nodeCount + ")");
					}
				}
			}
		}
	}

	private static long readUnsignedAt(OffHeapSlice seg, long index, int widthBytes) {
		return seg.readUnsignedWidthLE(index, widthBytes);
	}

	private static void verifyLegacyHeaderChecksum(OffHeapSlice segment, long segSize, long dataOffset) {
		if (segSize < 62L || dataOffset > segSize) {
			ImpulseAssert.checkWellFormed(false, () -> "Legacy snapshot too small for header SHA-256 verification");
			throw new IllegalStateException("Legacy snapshot too small for header SHA-256 verification");
		}
		byte[] expected = segment.toByteArray(30L, 32);
		byte[] actual = computeSha256Range(segment, dataOffset, segSize);
		if (!java.security.MessageDigest.isEqual(expected, actual)) {
			ImpulseAssert.checkWellFormed(false, () -> "Legacy snapshot SHA-256 checksum mismatch");
			throw new IllegalStateException("Legacy snapshot SHA-256 checksum mismatch");
		}
	}

	private static void verifySnapshotPayloadChecksum(OffHeapSlice segment, long segSize, ParsedFooter footer) {
		if (footer == null || !footer.hasFooter()) {
			ImpulseAssert.checkWellFormed(false,
					() -> "Snapshot SHA-256 verification failed: missing footer block and payload digest");
			throw new IllegalArgumentException(
					"Snapshot SHA-256 verification failed: missing footer block and payload digest");
		}
		Map<String, String> metadata = footer.metadata();
		String expectedHex = metadata.get("impulse.sha256");
		if (expectedHex == null) {
			expectedHex = metadata.get("sha256");
		}
		byte[] expectedDigest = null;
		if (expectedHex != null) {
			String trimmed = expectedHex.trim();
			if (trimmed.length() != 64) {
				ImpulseAssert.checkWellFormed(false,
						() -> "Snapshot SHA-256 metadata digest malformed (expected 64 hex chars, got "
								+ trimmed.length() + ")");
				throw new IllegalArgumentException(
						"Snapshot SHA-256 metadata digest malformed (expected 64 hex chars, got " + trimmed.length()
								+ ")");
			}
			try {
				expectedDigest = java.util.HexFormat.of().parseHex(trimmed);
			} catch (IllegalArgumentException ex) {
				ImpulseAssert.checkWellFormed(false,
						() -> "Snapshot SHA-256 metadata digest contains invalid hex: " + ex.getMessage());
				throw new IllegalArgumentException(
						"Snapshot SHA-256 metadata digest contains invalid hex: " + ex.getMessage(), ex);
			}
		} else if (footer.legacySha256() != null) {
			expectedDigest = footer.legacySha256();
		} else {
			ImpulseAssert.checkWellFormed(false,
					() -> "Snapshot SHA-256 verification failed: no 'impulse.sha256' metadata key or legacy 32-byte digest present in footer");
			throw new IllegalArgumentException(
					"Snapshot SHA-256 verification failed: no 'impulse.sha256' metadata key or legacy 32-byte digest present in footer");
		}

		long payloadEnd = footer.footerStart();
		byte[] actualDigest = computeSha256Range(segment, 0L, payloadEnd);
		if (!java.security.MessageDigest.isEqual(expectedDigest, actualDigest)) {
			String exp = java.util.HexFormat.of().formatHex(expectedDigest);
			String actual = java.util.HexFormat.of().formatHex(actualDigest);
			ImpulseAssert.checkWellFormed(false,
					() -> "Snapshot SHA-256 checksum mismatch: expected=" + exp + ", actual=" + actual);
			throw new IllegalArgumentException(
					"Snapshot SHA-256 checksum mismatch: expected=" + exp + ", actual=" + actual);
		}
	}

	private static byte[] computeSha256Range(OffHeapSlice segment, long startOffset, long endOffset) {
		try {
			java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
			byte[] chunk = new byte[65536];
			long off = startOffset;
			while (off < endOffset) {
				int len = (int) Math.min(chunk.length, endOffset - off);
				segment.copyToByteArray(off, chunk, 0, len);
				md.update(chunk, 0, len);
				off += len;
			}
			return md.digest();
		} catch (java.security.NoSuchAlgorithmException e) {
			throw new IllegalStateException("SHA-256 MessageDigest unavailable", e);
		}
	}

	private static String capitalize(String s) {
		if (s == null || s.isEmpty())
			return "";
		return Character.toUpperCase(s.charAt(0)) + s.substring(1);
	}
}
