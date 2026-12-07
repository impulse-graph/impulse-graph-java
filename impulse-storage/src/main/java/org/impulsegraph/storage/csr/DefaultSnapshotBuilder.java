package org.impulsegraph.storage.csr;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.*;

import org.impulsegraph.api.memory.OffHeapArena;
import org.impulsegraph.api.memory.OffHeapSlice;

import static org.impulsegraph.spec.v0_9.ImpulseLayoutsV0_9.SPEC_MAGIC;
import static org.impulsegraph.spec.v0_11.ImpulseLayoutsV0_11.SPEC_VERSION_PACKED;

public final class DefaultSnapshotBuilder {

	private final Map<String, String> metadata = new HashMap<>();
	private Boolean includeCscOverride = null;
	private Boolean includeCooOverride = null;
	private short targetVersion = SPEC_VERSION_PACKED;

	public DefaultSnapshotBuilder() {
	}

	public static byte[] writeSnapshotBytes(GraphSnapshot graph) {
		return new DefaultSnapshotBuilder()
				.build(new BinarySnapshotLoader.DefaultLoadedSnapshot(SPEC_MAGIC, (short) SPEC_VERSION_PACKED, graph,
						Map.of(), Map.of(), Map.of(), graph != null ? graph.getMetadataMap() : Map.of()));
	}

	public static class DomainAttributeEntry {
		private final String name;
		private final byte typeCode;
		private final int dimension;
		private final int precision;
		private final int scale;
		private final byte[] data;
		private final byte[] offsets;
		private final byte[] validity;

		public DomainAttributeEntry(String name, byte typeCode, int dimension, byte[] data, byte[] offsets,
				byte[] validity) {
			this(name, typeCode, dimension, 0, 0, data, offsets, validity);
		}

		public DomainAttributeEntry(String name, byte typeCode, int dimension, int precision, int scale, byte[] data,
				byte[] offsets, byte[] validity) {
			this.name = Objects.requireNonNull(name, "attribute name cannot be null");
			this.typeCode = typeCode;
			this.dimension = dimension;
			this.precision = precision;
			this.scale = scale;
			this.data = data != null ? data : new byte[0];
			this.offsets = offsets != null ? offsets : new byte[0];
			this.validity = validity != null ? validity : new byte[0];
		}

		public String name() {
			return name;
		}
		public byte typeCode() {
			return typeCode;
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
		public byte[] data() {
			return data;
		}
		public byte[] offsets() {
			return offsets;
		}
		public byte[] validity() {
			return validity;
		}
	}

	public static class DomainEntry {
		private final int domainId;
		private final String name;
		private final byte keyType;
		private final byte denseIdWidth;
		private final long nodeCount;
		private final int keyAttrIndex;
		private final List<DomainAttributeEntry> attributes;

		public DomainEntry(int domainId, String name, byte keyType, long nodeCount) {
			this(domainId, name, keyType, (byte) 0, nodeCount, 0xFFFF, new ArrayList<>());
		}

		public DomainEntry(int domainId, String name, byte keyType, long nodeCount, int keyAttrIndex,
				List<DomainAttributeEntry> attributes) {
			this(domainId, name, keyType, (byte) 0, nodeCount, keyAttrIndex, attributes);
		}

		public DomainEntry(int domainId, String name, byte keyType, byte denseIdWidth, long nodeCount, int keyAttrIndex,
				List<DomainAttributeEntry> attributes) {
			this.domainId = domainId;
			this.name = name;
			this.keyType = keyType;
			this.denseIdWidth = denseIdWidth;
			this.nodeCount = nodeCount;
			this.keyAttrIndex = keyAttrIndex;
			this.attributes = attributes != null ? new ArrayList<>(attributes) : new ArrayList<>();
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
		public int keyAttrIndex() {
			return keyAttrIndex;
		}
		public List<DomainAttributeEntry> attributes() {
			return attributes;
		}
	}

	public static final byte INDEX_TYPE_PERMUTATION = 0x01;
	public static final byte INDEX_TYPE_ZONE_MAP = 0x02;
	public static final int DEFAULT_ZONE_MAP_PAGE_SIZE = 1024;
	public static final long ZONE_MAP_FEAT_EXACT_I64 = 1L;
	public static final long PERM_FEAT_NULLS_LAST = 1L;

	public record SecondaryIndexEntry(int domainId, int relationId, int attributeIndex, byte indexType, String name,
			byte[] payload, long featureMask) {
	}

	private final List<DomainEntry> customDomains = new ArrayList<>();
	private final Map<String, int[]> customRelationDomains = new HashMap<>();
	private final List<SecondaryIndexEntry> customIndices = new ArrayList<>();

	public DefaultSnapshotBuilder withVersion(short version) {
		this.targetVersion = version;
		return this;
	}

	public DefaultSnapshotBuilder withDomain(int domainId, String name, byte keyType, long nodeCount) {
		return withDomain(domainId, name, keyType, nodeCount, 0xFFFF, new ArrayList<>());
	}

	public DefaultSnapshotBuilder withDomain(int domainId, String name, byte keyType, long nodeCount,
			int keyAttrIndex) {
		return withDomain(domainId, name, keyType, nodeCount, keyAttrIndex, new ArrayList<>());
	}

	public DefaultSnapshotBuilder withDomain(int domainId, String name, byte keyType, long nodeCount, int keyAttrIndex,
			List<DomainAttributeEntry> attributes) {
		customDomains.add(new DomainEntry(domainId, name, keyType, nodeCount, keyAttrIndex, attributes));
		withMetadata("domain." + name + ".nodeCount", String.valueOf(nodeCount));
		return this;
	}

	public DefaultSnapshotBuilder withDomainDenseIdWidth(int domainId, byte denseIdWidth) {
		if (denseIdWidth != 0 && denseIdWidth != 2 && denseIdWidth != 4 && denseIdWidth != 8) {
			throw new IllegalArgumentException("Unsupported denseIdWidth: " + denseIdWidth);
		}
		DomainEntry dom = findDomain(domainId);
		if (dom == null) {
			throw new IllegalArgumentException("Domain ID not found: " + domainId);
		}
		customDomains.set(customDomains.indexOf(dom), new DomainEntry(dom.domainId(), dom.name(), dom.keyType(),
				denseIdWidth, dom.nodeCount(), dom.keyAttrIndex(), dom.attributes()));
		return this;
	}

	public DefaultSnapshotBuilder withDomainAttribute(int domainId, String name, byte typeCode, byte[] data) {
		return withDomainAttribute(domainId, name, typeCode, 1, data, null, null);
	}

	public DefaultSnapshotBuilder withDomainAttribute(String domainName, String name, byte typeCode, byte[] data) {
		DomainEntry dom = findDomain(domainName);
		if (dom == null) {
			throw new IllegalArgumentException("Domain name not found: " + domainName);
		}
		return withDomainAttribute(dom.domainId(), name, typeCode, 1, data, null, null);
	}

	public DefaultSnapshotBuilder withDomainAttribute(int domainId, String name, byte typeCode, int dimension,
			byte[] data, byte[] offsets, byte[] validity) {
		return withDomainAttribute(domainId, name, typeCode, dimension, 0, 0, data, offsets, validity);
	}

	public DefaultSnapshotBuilder withDomainAttribute(int domainId, String name, byte typeCode, int dimension,
			int precision, int scale, byte[] data, byte[] offsets, byte[] validity) {
		DomainEntry dom = findDomain(domainId);
		if (dom == null) {
			throw new IllegalArgumentException("Domain ID not found: " + domainId);
		}
		dom.attributes()
				.add(new DomainAttributeEntry(name, typeCode, dimension, precision, scale, data, offsets, validity));
		return this;
	}

	public DefaultSnapshotBuilder withDomainSecondaryIndex(int domainId, int attributeIndex, byte indexType,
			String name, byte[] payload, long featureMask) {
		customIndices.add(new SecondaryIndexEntry(domainId, 0xFFFF, attributeIndex, indexType,
				name != null ? name : ("idx_" + domainId + "_" + attributeIndex),
				payload != null ? payload : new byte[0], featureMask));
		return this;
	}

	public DefaultSnapshotBuilder withDomainZoneMapIndex(int domainId, String attrName) {
		return withDomainZoneMapIndex(domainId, attrName, DEFAULT_ZONE_MAP_PAGE_SIZE);
	}

	public DefaultSnapshotBuilder withDomainZoneMapIndex(int domainId, String attrName, int pageSize) {
		if (pageSize <= 0) {
			throw new IllegalArgumentException("ZoneMap pageSize must be > 0, got " + pageSize);
		}
		DomainEntry dom = findDomain(domainId);
		if (dom == null) {
			throw new IllegalArgumentException("Domain ID not found: " + domainId);
		}
		int attrIdx = -1;
		DomainAttributeEntry attr = null;
		for (int i = 0; i < dom.attributes().size(); i++) {
			if (dom.attributes().get(i).name().equals(attrName)) {
				attrIdx = i;
				attr = dom.attributes().get(i);
				break;
			}
		}
		if (attr == null) {
			throw new IllegalArgumentException(
					"Attribute '" + attrName + "' not found on domain " + dom.name() + " (" + domainId + ")");
		}
		int n = Math.toIntExact(dom.nodeCount());
		byte[] payload = buildZoneMapPayload(attr.typeCode(), n, attr.data(), attr.validity(), pageSize);
		int baseType = attr.typeCode() & 0x7F;
		long featMask = (baseType == 0x15 || baseType == 0x04 || baseType == 0x03) ? ZONE_MAP_FEAT_EXACT_I64 : 0L;
		return withDomainSecondaryIndex(domainId, attrIdx, INDEX_TYPE_ZONE_MAP, "idx_zm_" + dom.name() + "_" + attrName,
				payload, featMask);
	}

	public DefaultSnapshotBuilder withDomainPermutationIndex(int domainId, String attrName) {
		DomainEntry dom = findDomain(domainId);
		if (dom == null) {
			throw new IllegalArgumentException("Domain ID not found: " + domainId);
		}
		int attrIdx = -1;
		DomainAttributeEntry attr = null;
		for (int i = 0; i < dom.attributes().size(); i++) {
			if (dom.attributes().get(i).name().equals(attrName)) {
				attrIdx = i;
				attr = dom.attributes().get(i);
				break;
			}
		}
		if (attr == null) {
			throw new IllegalArgumentException(
					"Attribute '" + attrName + "' not found on domain " + dom.name() + " (" + domainId + ")");
		}
		int n = Math.toIntExact(dom.nodeCount());
		byte[] payload = buildPermutationPayload(attr.typeCode(), n, attr.data(), attr.validity());
		return withDomainSecondaryIndex(domainId, attrIdx, INDEX_TYPE_PERMUTATION,
				"idx_perm_" + dom.name() + "_" + attrName, payload, PERM_FEAT_NULLS_LAST);
	}

	private static boolean isBitValid(byte[] validity, boolean nullable, int idx) {
		if (!nullable) {
			return true;
		}
		if (validity == null || (idx >>> 3) >= validity.length) {
			return false;
		}
		return (validity[idx >>> 3] & (1 << (idx & 7))) != 0;
	}

	private static byte[] buildZoneMapPayload(byte typeCode, int n, byte[] data, byte[] validity, int pageSize) {
		int baseType = typeCode & 0x7F;
		boolean nullable = (typeCode & 0x80) != 0;
		if (baseType != 0x03 && baseType != 0x04 && baseType != 0x06 && baseType != 0x07 && baseType != 0x15) {
			throw new IllegalArgumentException(
					"ZoneMap unsupported for attribute base type 0x" + Integer.toHexString(baseType));
		}
		int pageCount = (n == 0) ? 0 : (int) (((long) n + pageSize - 1L) / pageSize);
		ByteBuffer out = ByteBuffer.allocate(24 + pageCount * 16).order(ByteOrder.LITTLE_ENDIAN);
		out.putLong(n);
		out.putInt(pageSize);
		out.putInt(pageCount);
		out.put(typeCode);
		out.put(new byte[7]);
		if (n == 0) {
			return out.array();
		}
		if (data == null) {
			throw new IllegalArgumentException("Attribute data cannot be null for non-empty domain (n=" + n + ")");
		}

		ByteBuffer src = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
		boolean exactI64 = (baseType == 0x03 || baseType == 0x04 || baseType == 0x15);
		for (int p = 0; p < pageCount; p++) {
			int start = p * pageSize;
			int end = Math.min(start + pageSize, n);
			if (exactI64) {
				long minV = Long.MAX_VALUE;
				long maxV = Long.MIN_VALUE;
				for (int i = start; i < end; i++) {
					if (!isBitValid(validity, nullable, i)) {
						continue;
					}
					long v = (baseType == 0x03) ? src.getInt(i * 4) : src.getLong(i * 8);
					if (v < minV)
						minV = v;
					if (v > maxV)
						maxV = v;
				}
				out.putLong(minV);
				out.putLong(maxV);
			} else {
				double minV = Double.MAX_VALUE;
				double maxV = -Double.MAX_VALUE;
				for (int i = start; i < end; i++) {
					if (!isBitValid(validity, nullable, i)) {
						continue;
					}
					double v = (baseType == 0x06) ? src.getFloat(i * 4) : src.getDouble(i * 8);
					if (Double.isNaN(v)) {
						continue;
					}
					if (v < minV)
						minV = v;
					if (v > maxV)
						maxV = v;
				}
				out.putDouble(minV);
				out.putDouble(maxV);
			}
		}
		return out.array();
	}

	private static byte[] buildPermutationPayload(byte typeCode, int n, byte[] data, byte[] validity) {
		int baseType = typeCode & 0x7F;
		boolean nullable = (typeCode & 0x80) != 0;
		if (baseType != 0x03 && baseType != 0x04 && baseType != 0x06 && baseType != 0x07 && baseType != 0x08
				&& baseType != 0x09 && baseType != 0x15) {
			throw new IllegalArgumentException(
					"Permutation unsupported for attribute base type 0x" + Integer.toHexString(baseType));
		}
		if (n == 0) {
			ByteBuffer out = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN);
			out.putLong(0L);
			out.put(typeCode);
			out.put(new byte[7]);
			return out.array();
		}
		if (data == null) {
			throw new IllegalArgumentException("Attribute data cannot be null for non-empty domain (n=" + n + ")");
		}
		Integer[] perm = new Integer[n];
		for (int i = 0; i < n; i++) {
			perm[i] = i;
		}
		ByteBuffer src = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
		if (baseType == 0x03 || baseType == 0x04 || baseType == 0x15) {
			Arrays.sort(perm, (a, b) -> {
				boolean va = isBitValid(validity, nullable, a);
				boolean vb = isBitValid(validity, nullable, b);
				if (va != vb) {
					return va ? -1 : 1; // NULLs sort deterministically last
				}
				if (!va) {
					return Integer.compare(a, b);
				}
				long xa = (baseType == 0x03) ? src.getInt(a * 4) : src.getLong(a * 8);
				long xb = (baseType == 0x03) ? src.getInt(b * 4) : src.getLong(b * 8);
				int cmp = Long.compare(xa, xb);
				return cmp != 0 ? cmp : Integer.compare(a, b);
			});
		} else if (baseType == 0x08 || baseType == 0x09) {
			Arrays.sort(perm, (a, b) -> {
				boolean va = isBitValid(validity, nullable, a);
				boolean vb = isBitValid(validity, nullable, b);
				if (va != vb) {
					return va ? -1 : 1; // NULLs sort deterministically last
				}
				if (!va) {
					return Integer.compare(a, b);
				}
				long xa = src.getLong(a * 8);
				long xb = src.getLong(b * 8);
				int cmp = Long.compareUnsigned(xa, xb);
				return cmp != 0 ? cmp : Integer.compare(a, b);
			});
		} else {
			Arrays.sort(perm, (a, b) -> {
				boolean va = isBitValid(validity, nullable, a);
				boolean vb = isBitValid(validity, nullable, b);
				double xa = va ? ((baseType == 0x06) ? src.getFloat(a * 4) : src.getDouble(a * 8)) : Double.NaN;
				double xb = vb ? ((baseType == 0x06) ? src.getFloat(b * 4) : src.getDouble(b * 8)) : Double.NaN;
				boolean na = !va || Double.isNaN(xa);
				boolean nb = !vb || Double.isNaN(xb);
				if (na != nb) {
					return na ? 1 : -1;
				}
				if (na) {
					return Integer.compare(a, b);
				}
				int cmp = Double.compare(xa, xb);
				return cmp != 0 ? cmp : Integer.compare(a, b);
			});
		}
		ByteBuffer out = ByteBuffer.allocate(16 + n * 4).order(ByteOrder.LITTLE_ENDIAN);
		out.putLong(n);
		out.put(typeCode);
		out.put(new byte[7]);
		for (int i = 0; i < n; i++) {
			out.putInt(perm[i]);
		}
		return out.array();
	}

	public DefaultSnapshotBuilder withDomainStringAttribute(int domainId, String name, List<String> values) {
		int n = (values != null) ? values.size() : 0;
		ByteBuffer offsetsBuf = ByteBuffer.allocate((n + 1) * 4).order(ByteOrder.LITTLE_ENDIAN);
		ByteArrayOutputStream dataOut = new ByteArrayOutputStream();
		if (values != null) {
			for (String v : values) {
				offsetsBuf.putInt(dataOut.size());
				if (v != null) {
					byte[] b = v.getBytes(StandardCharsets.UTF_8);
					dataOut.write(b, 0, b.length);
				}
			}
		}
		offsetsBuf.putInt(dataOut.size());
		return withDomainAttribute(domainId, name, (byte) 0x0B, 0, dataOut.toByteArray(), offsetsBuf.array(), null);
	}

	public DefaultSnapshotBuilder withDomainKeyAttribute(int domainId, String name, byte keyType, List<String> keys) {
		DomainEntry dom = findDomain(domainId);
		if (dom == null) {
			throw new IllegalArgumentException("Domain ID not found: " + domainId);
		}
		int keyAttrIdx = dom.attributes().size();
		if (keyType == 0x0B) { // VAR_STRING
			withDomainStringAttribute(domainId, name, keys);
		} else if (keyType == 0x04) { // INT64
			ByteBuffer buf = ByteBuffer.allocate(keys.size() * 8).order(ByteOrder.LITTLE_ENDIAN);
			for (String k : keys) {
				buf.putLong(Long.parseLong(k));
			}
			withDomainAttribute(domainId, name, (byte) 0x04, 1, buf.array(), null, null);
		} else if (keyType == 0x03) { // INT32
			ByteBuffer buf = ByteBuffer.allocate(keys.size() * 4).order(ByteOrder.LITTLE_ENDIAN);
			for (String k : keys) {
				buf.putInt(Integer.parseInt(k));
			}
			withDomainAttribute(domainId, name, (byte) 0x03, 1, buf.array(), null, null);
		} else if (keyType == 0x0C) { // UUID128 (RFC 4122 network byte order = BIG_ENDIAN)
			ByteBuffer buf = ByteBuffer.allocate(keys.size() * 16).order(ByteOrder.BIG_ENDIAN);
			for (String k : keys) {
				UUID u = UUID.fromString(k);
				buf.putLong(u.getMostSignificantBits());
				buf.putLong(u.getLeastSignificantBits());
			}
			withDomainAttribute(domainId, name, (byte) 0x0C, 16, buf.array(), null, null);
		}
		customDomains.set(customDomains.indexOf(dom), new DomainEntry(dom.domainId(), dom.name(), keyType,
				dom.denseIdWidth(), dom.nodeCount(), keyAttrIdx, dom.attributes()));
		withDomainKeys(dom.name(), keys);
		return this;
	}

	private DomainEntry findDomain(int domainId) {
		for (DomainEntry dom : customDomains) {
			if (dom.domainId() == domainId)
				return dom;
		}
		return null;
	}

	private DomainEntry findDomain(String name) {
		for (DomainEntry dom : customDomains) {
			if (dom.name().equalsIgnoreCase(name))
				return dom;
		}
		return null;
	}

	public DefaultSnapshotBuilder withRelationDomain(String relName, int srcDomainId, int tgtDomainId) {
		customRelationDomains.put(relName, new int[]{srcDomainId, tgtDomainId});
		return this;
	}

	public DefaultSnapshotBuilder withDomainKey(String domainName, String key, long denseId) {
		withMetadata("domain." + domainName + ".key." + key, String.valueOf(denseId));
		withMetadata("domain." + domainName + ".id." + denseId, key);
		return this;
	}

	public DefaultSnapshotBuilder withDomainKeys(String domainName, List<String> keys) {
		if (keys != null) {
			for (int i = 0; i < keys.size(); i++) {
				String key = keys.get(i);
				withDomainKey(domainName, key, i);
			}
		}
		return this;
	}

	public DefaultSnapshotBuilder withMetadata(String key, String value) {
		metadata.put(key, value);
		return this;
	}

	public DefaultSnapshotBuilder withCsc(boolean include) {
		this.includeCscOverride = include;
		return this;
	}

	public DefaultSnapshotBuilder withCoo(boolean include) {
		this.includeCooOverride = include;
		return this;
	}

	public static OffHeapSlice[] computeCscSegments(OffHeapArena arena, int nodeCount, int edgeCount,
			OffHeapSlice csrRowOffsets, OffHeapSlice csrColumnTargets) {
		OffHeapSlice[] withEids = computeCscSegmentsWithEdgeIds(arena, nodeCount, edgeCount, csrRowOffsets,
				csrColumnTargets);
		return new OffHeapSlice[]{withEids[0], withEids[1]};
	}

	public static OffHeapSlice[] computeCscSegmentsWithEdgeIds(OffHeapArena arena, int nodeCount, int edgeCount,
			OffHeapSlice csrRowOffsets, OffHeapSlice csrColumnTargets) {
		return computeCscSegmentsWithEdgeIds(arena, nodeCount, nodeCount, edgeCount, (byte) 4, (byte) 4, (byte) 4,
				csrRowOffsets, csrColumnTargets);
	}

	public static OffHeapSlice[] computeCscSegmentsWithEdgeIds(OffHeapArena arena, int srcNodeCount, int tgtNodeCount,
			int edgeCount, byte srcIdWidth, byte tgtIdWidth, byte edgeIdxWidth, OffHeapSlice csrRowOffsets,
			OffHeapSlice csrColumnTargets) {
		if (tgtNodeCount <= 0) {
			return new OffHeapSlice[]{OffHeapSlice.NULL, OffHeapSlice.NULL, OffHeapSlice.NULL};
		}

		int srcW = (srcIdWidth == 2) ? 2 : (srcIdWidth == 8 ? 8 : 4);
		int tgtW = (tgtIdWidth == 2) ? 2 : (tgtIdWidth == 8 ? 8 : 4);
		int offW = (edgeIdxWidth == 8) ? 8 : 4;

		boolean hasCsrRows = csrRowOffsets != null && !csrRowOffsets.isNull();
		boolean hasCsrCols = csrColumnTargets != null && !csrColumnTargets.isNull();
		if (edgeCount == 0 || srcNodeCount <= 0) {
			OffHeapSlice zeroRowOffSeg = arena.allocate((long) (tgtNodeCount + 1) * offW, 8L);
			zeroRowOffSeg.fill((byte) 0);
			OffHeapSlice emptySeg = arena.allocate(0L, 8L);
			return new OffHeapSlice[]{zeroRowOffSeg, emptySeg, emptySeg};
		}
		if (!hasCsrRows || !hasCsrCols) {
			return new OffHeapSlice[]{OffHeapSlice.NULL, OffHeapSlice.NULL, OffHeapSlice.NULL};
		}

		int maxEdgesBySeg = (int) Math.min(Integer.MAX_VALUE, csrColumnTargets.byteSize() / tgtW);
		int numEdges = (edgeCount >= 0 && edgeCount <= maxEdgesBySeg) ? edgeCount : maxEdgesBySeg;

		OffHeapSlice cscRowOffSeg = arena.allocate((long) (tgtNodeCount + 1) * offW, 8L);
		OffHeapSlice cscColIdxSeg = arena.allocate((long) numEdges * srcW, 8L);
		OffHeapSlice cscEdgeIdSeg = arena.allocate((long) numEdges * offW, 8L);

		int[] inDegrees = new int[tgtNodeCount];
		for (int i = 0; i < numEdges; i++) {
			long target = csrColumnTargets.readUnsignedWidthLE(i, tgtW);
			if (target >= 0 && target < tgtNodeCount) {
				inDegrees[(int) target]++;
			}
		}

		long accum = 0L;
		for (int n = 0; n < tgtNodeCount; n++) {
			cscRowOffSeg.writeUnsignedWidthLE(n, offW, accum);
			accum += inDegrees[n];
		}
		cscRowOffSeg.writeUnsignedWidthLE(tgtNodeCount, offW, accum);

		long[] currentOffsets = new long[tgtNodeCount];
		for (int n = 0; n < tgtNodeCount; n++) {
			currentOffsets[n] = cscRowOffSeg.readUnsignedWidthLE(n, offW);
		}

		for (int u = 0; u < srcNodeCount; u++) {
			long startIdx = csrRowOffsets.readUnsignedWidthLE(u, offW);
			long endIdx = csrRowOffsets.readUnsignedWidthLE(u + 1L, offW);
			if (startIdx < 0 || endIdx < startIdx || endIdx > numEdges) {
				continue;
			}
			for (long edgeIdx = startIdx; edgeIdx < endIdx; edgeIdx++) {
				long v = csrColumnTargets.readUnsignedWidthLE(edgeIdx, tgtW);
				if (v >= 0 && v < tgtNodeCount) {
					long insertPos = currentOffsets[(int) v]++;
					cscColIdxSeg.writeUnsignedWidthLE(insertPos, srcW, u);
					cscEdgeIdSeg.writeUnsignedWidthLE(insertPos, offW, edgeIdx);
				}
			}
		}

		return new OffHeapSlice[]{cscRowOffSeg, cscColIdxSeg, cscEdgeIdSeg};
	}

	private static byte[] sliceToByteArray(OffHeapSlice slice) {
		if (slice == null || slice.isNull() || slice.byteSize() == 0L) {
			return new byte[0];
		}
		return slice.toByteArray(0L, Math.toIntExact(slice.byteSize()));
	}

	public static byte[][] computeCscBytes(int nodeCount, int edgeCount, OffHeapSlice csrRowOffsets,
			OffHeapSlice csrColumnTargets) {
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			OffHeapSlice[] segs = computeCscSegments(arena, nodeCount, edgeCount, csrRowOffsets, csrColumnTargets);
			if (segs[0].isNull()) {
				return new byte[][]{new byte[0], new byte[0]};
			}
			return new byte[][]{sliceToByteArray(segs[0]), sliceToByteArray(segs[1])};
		}
	}

	public static byte[][] computeCscBytesWithEdgeIds(int nodeCount, int edgeCount, OffHeapSlice csrRowOffsets,
			OffHeapSlice csrColumnTargets) {
		return computeCscBytesWithEdgeIds(nodeCount, nodeCount, edgeCount, (byte) 4, (byte) 4, (byte) 4, csrRowOffsets,
				csrColumnTargets);
	}

	public static byte[][] computeCscBytesWithEdgeIds(int srcNodeCount, int tgtNodeCount, int edgeCount,
			byte srcIdWidth, byte tgtIdWidth, byte edgeIdxWidth, OffHeapSlice csrRowOffsets,
			OffHeapSlice csrColumnTargets) {
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			OffHeapSlice[] segs = computeCscSegmentsWithEdgeIds(arena, srcNodeCount, tgtNodeCount, edgeCount,
					srcIdWidth, tgtIdWidth, edgeIdxWidth, csrRowOffsets, csrColumnTargets);
			if (segs[0].isNull()) {
				return new byte[][]{new byte[0], new byte[0], new byte[0]};
			}
			return new byte[][]{sliceToByteArray(segs[0]), sliceToByteArray(segs[1]), sliceToByteArray(segs[2])};
		}
	}

	public byte[] build(BinarySnapshotLoader.LoadedSnapshot loaded) {
		List<String> relNames = (loaded != null && loaded.graph() != null)
				? new ArrayList<>(new java.util.TreeSet<>(loaded.graph().getAllRelationSnapshots().keySet()))
				: List.of();
		int relationCount = relNames.size();

		int dataOffset = 4096;

		// Resolve domain list
		List<DomainEntry> domainList = new ArrayList<>(this.customDomains);
		if (domainList.isEmpty() && loaded != null && loaded.domainsById() != null && !loaded.domainsById().isEmpty()) {
			for (BinarySnapshotLoader.LoadedDomain ld : loaded.domainsById().values()) {
				List<DomainAttributeEntry> domAttrs = new ArrayList<>();
				for (int a = 0; a < ld.attributes().size(); a++) {
					BinarySnapshotLoader.LoadedAttribute la = ld.attributes().get(a);
					OffHeapSlice dSeg = ld.getAttributeSegment(a);
					OffHeapSlice oSeg = ld.getOffsetsSegment(a);
					OffHeapSlice vSeg = ld.getValiditySegment(a);
					byte[] dBytes = sliceToByteArray(dSeg);
					byte[] oBytes = sliceToByteArray(oSeg);
					byte[] vBytes = sliceToByteArray(vSeg);
					byte rawTypeCode = la.isNullable() ? (byte) (la.typeCode() | 0x80) : la.typeCode();
					domAttrs.add(new DomainAttributeEntry(la.name(), rawTypeCode, la.dimension(), la.precision(),
							la.scale(), dBytes, oBytes, vBytes));
				}
				domainList.add(new DomainEntry(ld.domainId(), ld.name(), ld.keyType(), ld.denseIdWidth(),
						ld.nodeCount(), ld.keyAttrIndex(), domAttrs));
			}
		}
		if (domainList.isEmpty()) {
			domainList.add(new DomainEntry(0, "User", (byte) 0x03, 0L));
		}
		int domainCount = domainList.size();

		// Build Shared String Table
		ByteArrayOutputStream stringPoolOut = new ByteArrayOutputStream();
		stringPoolOut.write(0); // Offset 0 = empty string ""
		Map<String, Integer> stringMap = new HashMap<>();
		stringMap.put("", 0);

		java.util.function.Function<String, Integer> getOrAddString = (str) -> {
			if (str == null || str.isEmpty())
				return 0;
			if (stringMap.containsKey(str))
				return stringMap.get(str);
			int off = stringPoolOut.size();
			byte[] sb = str.getBytes(StandardCharsets.UTF_8);
			stringPoolOut.write(sb, 0, sb.length);
			stringPoolOut.write(0); // null terminator
			stringMap.put(str, off);
			return off;
		};

		for (DomainEntry dom : domainList) {
			getOrAddString.apply(dom.name());
			for (DomainAttributeEntry a : dom.attributes()) {
				getOrAddString.apply(a.name());
			}
		}

		List<Integer> relNameOffsets = new ArrayList<>();
		for (String rName : relNames) {
			relNameOffsets.add(getOrAddString.apply(rName));
			RelationSnapshot relSnap = loaded != null && loaded.graph() != null
					? loaded.graph().getRelationSnapshot(rName)
					: null;
			if (relSnap != null) {
				int attrCount = relSnap.getAttributeSegments().size();
				for (int a = 0; a < attrCount; a++) {
					String attrName = relSnap.getAttributeName(a);
					getOrAddString.apply(attrName != null ? attrName : ("attr_" + a));
				}
			}
		}

		List<Integer> idxNameOffsets = new ArrayList<>();
		int indexCount = (targetVersion >= 10) ? customIndices.size() : 0;
		for (int i = 0; i < indexCount; i++) {
			idxNameOffsets.add(getOrAddString.apply(customIndices.get(i).name()));
		}

		// Calculate Section 2 Directory Table layout length
		int poolBytes = stringPoolOut.size();
		int alignedStrTableBytes = (4 + poolBytes + 127) & ~127;

		int rawDomTableBytes = 0;
		for (DomainEntry dom : domainList) {
			rawDomTableBytes += (targetVersion >= 10) ? (32 + dom.attributes().size() * 44) : 16;
		}
		int alignedDomTableBytes = (rawDomTableBytes + 127) & ~127;

		int totalRelAttrDescBytes = 0;
		for (String rName : relNames) {
			RelationSnapshot relSnap = loaded != null && loaded.graph() != null
					? loaded.graph().getRelationSnapshot(rName)
					: null;
			if (relSnap != null) {
				totalRelAttrDescBytes += relSnap.getAttributeSegments().size() * 44;
			}
		}
		int relEntryBytes = (targetVersion >= 11) ? 192 : 128;
		int rawRelTableBytes = relationCount * relEntryBytes + totalRelAttrDescBytes;
		int alignedRelTableBytes = (rawRelTableBytes + 127) & ~127;

		int alignedIndexTableBytes = (indexCount > 0) ? ((indexCount * 64 + 127) & ~127) : 0;

		int totalDirLen = alignedStrTableBytes + alignedDomTableBytes + alignedRelTableBytes + alignedIndexTableBytes;
		int alignedDirLen = (totalDirLen + 4095) & ~4095;
		long payloadBaseOffset = dataOffset + alignedDirLen;

		ByteArrayOutputStream payloadOut = new ByteArrayOutputStream();

		// Layout Domain Attribute Payloads & Build Descriptors
		Map<Integer, List<byte[]>> domainAttrDescriptors = new HashMap<>();
		if (targetVersion >= 10) {
			for (DomainEntry dom : domainList) {
				List<byte[]> descs = new ArrayList<>();
				for (DomainAttributeEntry a : dom.attributes()) {
					try {
						align128Out(payloadOut);
						long currentPayloadOffset = payloadBaseOffset + payloadOut.size();

						int aNameOff = getOrAddString.apply(a.name());
						byte typeCode = a.typeCode();
						boolean isNullable = (typeCode & 0x80) != 0;
						long validityOff = 0;
						long validityBytes = 0;

						if (isNullable) {
							long numBits = dom.nodeCount();
							long rawBitmapBytes = ((numBits + 63) / 64) * 8;
							int paddedBitmapBytes = (int) ((rawBitmapBytes + 127) & ~127L);

							byte[] valData = new byte[paddedBitmapBytes];
							if (a.validity() != null && a.validity().length > 0) {
								System.arraycopy(a.validity(), 0, valData, 0,
										Math.min(a.validity().length, valData.length));
							}
							validityOff = currentPayloadOffset;
							validityBytes = paddedBitmapBytes;
							payloadOut.write(valData);
							currentPayloadOffset = payloadBaseOffset + payloadOut.size();
						}

						align128Out(payloadOut);
						currentPayloadOffset = payloadBaseOffset + payloadOut.size();

						long dataOff = 0;
						long dataBytes = 0;
						if (a.data() != null && a.data().length > 0) {
							dataOff = currentPayloadOffset;
							dataBytes = a.data().length;
							payloadOut.write(a.data());
							align128Out(payloadOut);
							currentPayloadOffset = payloadBaseOffset + payloadOut.size();
						}

						long offsOff = 0;
						long offsBytes = 0;
						if (a.offsets() != null && a.offsets().length > 0) {
							offsOff = currentPayloadOffset;
							offsBytes = a.offsets().length;
							payloadOut.write(a.offsets());
							align128Out(payloadOut);
						}

						ByteBuffer descBuf = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
						descBuf.putInt(aNameOff);
						descBuf.put(typeCode);
						descBuf.put((byte) a.scale()); // reserved1 (scale for DECIMAL64)
						descBuf.putShort((short) a.precision()); // reserved2 (precision for DECIMAL64)
						descBuf.putInt(a.dimension());
						if (isNullable) {
							descBuf.putLong(validityOff);
							descBuf.putLong(validityBytes + dataBytes);
						} else {
							descBuf.putLong(dataOff);
							descBuf.putLong(dataBytes);
						}
						descBuf.putLong(offsOff);
						descBuf.putLong(offsBytes);
						descs.add(descBuf.array());

					} catch (IOException e) {
						throw new RuntimeException(e);
					}
				}
				domainAttrDescriptors.put(dom.domainId(), descs);
			}
		}

		// Layout Relation Payloads & Build Descriptors
		List<byte[]> relEntries = new ArrayList<>();
		int relIdx = 0;
		for (String rName : relNames) {
			try {
				align4kOut(payloadOut);

				RelationSnapshot relSnap = loaded != null && loaded.graph() != null
						? loaded.graph().getRelationSnapshot(rName)
						: null;

				int[] doms = customRelationDomains.get(rName);
				if (doms == null) {
					doms = (relSnap != null && relSnap.getRelationId() >= 0)
							? new int[]{relSnap.getSrcDomainId(), relSnap.getTgtDomainId()}
							: new int[]{0, 0};
				}
				DomainEntry srcDomEntry = null;
				DomainEntry tgtDomEntry = null;
				for (DomainEntry de : domainList) {
					if (de.domainId() == doms[0]) {
						srcDomEntry = de;
					}
					if (de.domainId() == doms[1]) {
						tgtDomEntry = de;
					}
				}
				byte relNodeW = (relSnap != null && relSnap.getNodeIdWidth() > 0) ? relSnap.getNodeIdWidth() : (byte) 4;
				byte relEdgeW = (relSnap != null && relSnap.getEdgeIndexWidth() > 0)
						? relSnap.getEdgeIndexWidth()
						: (byte) 4;
				byte srcW = (targetVersion >= 11 && srcDomEntry != null && srcDomEntry.denseIdWidth() != 0)
						? srcDomEntry.denseIdWidth()
						: (relSnap != null ? relSnap.getSrcNodeIdWidth() : relNodeW);
				byte tgtW = (targetVersion >= 11 && tgtDomEntry != null && tgtDomEntry.denseIdWidth() != 0)
						? tgtDomEntry.denseIdWidth()
						: relNodeW;
				int srcNodeCount = relSnap != null ? relSnap.getNodeCount() : 0;
				int tgtNodeCount = (tgtDomEntry != null && tgtDomEntry.nodeCount() > 0L)
						? Math.toIntExact(tgtDomEntry.nodeCount())
						: (relSnap != null ? relSnap.getTargetNodeCount() : srcNodeCount);

				// Row Offsets
				OffHeapSlice rowSeg = relSnap != null ? relSnap.getRowOffsetsSegment() : OffHeapSlice.NULL;
				byte[] rowBytes = sliceToByteArray(rowSeg);
				long csrRowOffOffset = 0L;
				long csrRowOffBytes = rowBytes.length;
				if (csrRowOffBytes > 0) {
					align128Out(payloadOut);
					csrRowOffOffset = payloadBaseOffset + payloadOut.size();
					payloadOut.write(rowBytes);
				}

				// Column Indices
				OffHeapSlice colSeg = relSnap != null ? relSnap.getColumnTargetsSegment() : OffHeapSlice.NULL;
				byte[] colBytes = sliceToByteArray(colSeg);
				long csrColIdxOffset = 0L;
				long csrColIdxBytes = colBytes.length;
				if (csrColIdxBytes > 0) {
					align128Out(payloadOut);
					csrColIdxOffset = payloadBaseOffset + payloadOut.size();
					payloadOut.write(colBytes);
				}

				// CSC Segments evaluation
				boolean sourceHasCsc = relSnap != null && relSnap.hasCsc();
				boolean includeCsc = (includeCscOverride != null) ? includeCscOverride : sourceHasCsc;

				long cscRowOffOffset = 0L;
				long cscRowOffBytes = 0L;
				long cscColIdxOffset = 0L;
				long cscColIdxBytes = 0L;
				long cscEdgeIdOffset = 0L;
				long cscEdgeIdBytes = 0L;

				if (includeCsc) {
					byte[] cscRowBytes = new byte[0];
					byte[] cscColBytes = new byte[0];
					byte[] cscEidBytes = new byte[0];

					if (sourceHasCsc) {
						OffHeapSlice cscRowSeg = relSnap.getCscRowOffsetsSegment();
						OffHeapSlice cscColSeg = relSnap.getCscColumnTargetsSegment();
						OffHeapSlice cscEidSeg = relSnap.getCscEdgeIdsSegment();
						cscRowBytes = sliceToByteArray(cscRowSeg);
						cscColBytes = sliceToByteArray(cscColSeg);
						cscEidBytes = sliceToByteArray(cscEidSeg);
					} else if (relSnap != null) {
						byte[][] comp = computeCscBytesWithEdgeIds(srcNodeCount, tgtNodeCount,
								(int) relSnap.getEdgeCount(), srcW, tgtW, relEdgeW, rowSeg, colSeg);
						cscRowBytes = comp[0];
						cscColBytes = comp[1];
						cscEidBytes = comp[2];
					}

					if (cscRowBytes.length > 0) {
						align128Out(payloadOut);
						cscRowOffOffset = payloadBaseOffset + payloadOut.size();
						payloadOut.write(cscRowBytes);
						cscRowOffBytes = cscRowBytes.length;

						if (cscColBytes.length > 0) {
							align128Out(payloadOut);
							cscColIdxOffset = payloadBaseOffset + payloadOut.size();
							payloadOut.write(cscColBytes);
							cscColIdxBytes = cscColBytes.length;
						}

						if (targetVersion >= 11 && cscEidBytes.length > 0) {
							align128Out(payloadOut);
							cscEdgeIdOffset = payloadBaseOffset + payloadOut.size();
							payloadOut.write(cscEidBytes);
							cscEdgeIdBytes = cscEidBytes.length;
						}
					}
				}

				// COO Segments evaluation (Spec v0.11.0)
				long cooSrcOffset = 0L;
				long cooSrcBytes = 0L;
				long cooTgtOffset = 0L;
				long cooTgtBytes = 0L;
				long cooEdgeIdOffset = 0L;
				long cooEdgeIdBytes = 0L;
				byte cooOrder = 0;
				boolean sourceHasCoo = relSnap != null && relSnap.hasCoo();
				boolean includeCoo = (targetVersion >= 11)
						&& ((includeCooOverride != null) ? includeCooOverride : sourceHasCoo);
				if (includeCoo && relSnap != null) {
					byte[] cooSrcArr = new byte[0];
					byte[] cooTgtArr = new byte[0];
					byte[] cooEidArr = new byte[0];
					if (sourceHasCoo) {
						cooSrcArr = sliceToByteArray(relSnap.getCooSrcSegment());
						cooTgtArr = sliceToByteArray(relSnap.getCooTgtSegment());
						cooEidArr = sliceToByteArray(relSnap.getCooEdgeIdsSegment());
						cooOrder = relSnap.getCooOrder();
					} else if (relSnap.hasCsr() && relSnap.getEdgeCount() > 0) {
						int nSrc = srcNodeCount;
						int nE = (int) relSnap.getEdgeCount();
						byte[] sBytes = new byte[Math.multiplyExact(nE, srcW)];
						byte[] tBytes = new byte[Math.multiplyExact(nE, tgtW)];
						byte[] eBytes = new byte[Math.multiplyExact(nE, relEdgeW)];
						OffHeapSlice sSlice = OffHeapSlice.ofArray(sBytes);
						OffHeapSlice tSlice = OffHeapSlice.ofArray(tBytes);
						OffHeapSlice eSlice = OffHeapSlice.ofArray(eBytes);
						long outIdx = 0L;
						for (int u = 0; u < nSrc; u++) {
							long start = rowSeg.readUnsignedWidthLE(u, relEdgeW);
							long end = rowSeg.readUnsignedWidthLE(u + 1L, relEdgeW);
							for (long e = start; e < end; e++) {
								long tgt = colSeg.readUnsignedWidthLE(e, tgtW);
								sSlice.writeUnsignedWidthLE(outIdx, srcW, u);
								tSlice.writeUnsignedWidthLE(outIdx, tgtW, tgt);
								eSlice.writeUnsignedWidthLE(outIdx, relEdgeW, e);
								outIdx++;
							}
						}
						cooSrcArr = sBytes;
						cooTgtArr = tBytes;
						cooEidArr = eBytes;
						cooOrder = 2; // SRC_TGT
					}
					if (cooSrcArr.length > 0 && cooTgtArr.length > 0) {
						align128Out(payloadOut);
						cooSrcOffset = payloadBaseOffset + payloadOut.size();
						payloadOut.write(cooSrcArr);
						cooSrcBytes = cooSrcArr.length;

						align128Out(payloadOut);
						cooTgtOffset = payloadBaseOffset + payloadOut.size();
						payloadOut.write(cooTgtArr);
						cooTgtBytes = cooTgtArr.length;

						if (cooEidArr.length > 0) {
							align128Out(payloadOut);
							cooEdgeIdOffset = payloadBaseOffset + payloadOut.size();
							payloadOut.write(cooEidArr);
							cooEdgeIdBytes = cooEidArr.length;
						}
					}
				}

				byte encodingId = 0x00; // RAW
				long nodeCount = srcNodeCount;
				long edgeCount = relSnap != null ? (int) relSnap.getEdgeCount() : 0;

				List<OffHeapSlice> attrSegs = relSnap != null ? relSnap.getAttributeSegments() : List.of();
				List<OffHeapSlice> valSegs = relSnap != null ? relSnap.getValiditySegments() : List.of();
				List<OffHeapSlice> offsSegs = relSnap != null ? relSnap.getOffsetsSegments() : List.of();
				int attrCount = attrSegs.size();
				ByteBuffer attrDescsBuf = ByteBuffer.allocate(attrCount * 44).order(ByteOrder.LITTLE_ENDIAN);

				List<BinarySnapshotLoader.LoadedAttribute> loadedRelAttrs = relSnap != null
						? relSnap.getLoadedAttributes()
						: List.of();
				for (int a = 0; a < attrCount; a++) {
					String attrName = relSnap.getAttributeName(a);
					int attrNameOff = getOrAddString.apply(attrName != null ? attrName : ("attr_" + a));
					BinarySnapshotLoader.LoadedAttribute loadedAttr = (a < loadedRelAttrs.size())
							? loadedRelAttrs.get(a)
							: null;
					byte typeCode = relSnap.getAttributeTypeCode(a);
					if (typeCode == 0) {
						typeCode = 0x06; // default float32
					}
					OffHeapSlice valSeg = (a < valSegs.size()) ? valSegs.get(a) : OffHeapSlice.NULL;
					boolean hasValidity = valSeg != null && !valSeg.isNull() && valSeg.byteSize() > 0;
					if (hasValidity) {
						typeCode = (byte) (typeCode | 0x80);
					}

					align128Out(payloadOut);
					long attrDataOff = payloadBaseOffset + payloadOut.size();
					long attrDataBytes = 0L;

					if (hasValidity) {
						long numBits = (edgeCount > 0) ? edgeCount : nodeCount;
						long rawBitmapBytes = ((numBits + 63) / 64) * 8;
						int paddedBitmapBytes = (int) ((rawBitmapBytes + 127) & ~127L);
						byte[] valBytes = sliceToByteArray(valSeg);
						byte[] paddedVal = new byte[Math.max(paddedBitmapBytes, valBytes.length)];
						System.arraycopy(valBytes, 0, paddedVal, 0, valBytes.length);
						payloadOut.write(paddedVal);
						attrDataBytes += paddedVal.length;
					}

					OffHeapSlice dataSeg = attrSegs.get(a);
					if (dataSeg != null && !dataSeg.isNull() && dataSeg.byteSize() > 0) {
						byte[] dataBytes = sliceToByteArray(dataSeg);
						payloadOut.write(dataBytes);
						attrDataBytes += dataBytes.length;
					}

					long attrOffsOffset = 0L;
					long attrOffsBytes = 0L;
					OffHeapSlice attrOffsSeg = (a < offsSegs.size()) ? offsSegs.get(a) : OffHeapSlice.NULL;
					if (attrOffsSeg != null && !attrOffsSeg.isNull() && attrOffsSeg.byteSize() > 0) {
						align128Out(payloadOut);
						attrOffsOffset = payloadBaseOffset + payloadOut.size();
						byte[] offsBytes = sliceToByteArray(attrOffsSeg);
						payloadOut.write(offsBytes);
						attrOffsBytes = offsBytes.length;
					}

					int attrScale = (loadedAttr != null) ? loadedAttr.scale() : 0;
					int attrPrecision = (loadedAttr != null) ? loadedAttr.precision() : 0;
					int attrDimension = (loadedAttr != null && loadedAttr.dimension() > 0) ? loadedAttr.dimension() : 1;

					attrDescsBuf.putInt(attrNameOff);
					attrDescsBuf.put(typeCode);
					attrDescsBuf.put((byte) attrScale); // reserved1 (scale for DECIMAL64)
					attrDescsBuf.putShort((short) attrPrecision); // reserved2 (precision for DECIMAL64)
					attrDescsBuf.putInt(attrDimension); // dimension
					attrDescsBuf.putLong(attrDataBytes > 0 ? attrDataOff : 0L);
					attrDescsBuf.putLong(attrDataBytes);
					attrDescsBuf.putLong(attrOffsOffset);
					attrDescsBuf.putLong(attrOffsBytes);
				}

				// Relation Entry (128B in v0.9/v0.10, 192B in v0.11) + Attribute Descriptors
				// (44 Bytes each)
				int rNameOff = relNameOffsets.get(relIdx);
				ByteBuffer relBuf = ByteBuffer.allocate(relEntryBytes + attrCount * 44).order(ByteOrder.LITTLE_ENDIAN);
				relBuf.putShort((short) relIdx); // relation_id
				relBuf.putShort((short) doms[0]); // src_domain_id
				relBuf.putShort((short) doms[1]); // tgt_domain_id
				relBuf.put(encodingId); // encoding_id = RAW (0)
				relBuf.put(relNodeW); // node_id_width
				relBuf.put(relEdgeW); // edge_index_width
				relBuf.put(new byte[3]); // reserved1
				relBuf.putInt(rNameOff); // name_offset

				long sectionFeatures = (cscRowOffBytes > 0) ? 1L : 0L;
				if (targetVersion >= 11 && cscEdgeIdBytes > 0) {
					sectionFeatures |= 0x400L; // IMPULSE_SECTION_FEAT_CSC_EDGE_IDS
				}
				if (includeCoo) {
					sectionFeatures |= 0x100L; // IMPULSE_SECTION_FEAT_HAS_COO
					if (cooEdgeIdBytes > 0) {
						sectionFeatures |= 0x200L; // IMPULSE_SECTION_FEAT_COO_EXPLICIT_EDGE_IDS
					}
				}

				relBuf.putLong(nodeCount);
				relBuf.putLong(edgeCount);
				relBuf.putLong(sectionFeatures);
				relBuf.putLong(csrRowOffOffset);
				relBuf.putLong(csrRowOffBytes);
				relBuf.putLong(csrColIdxOffset);
				relBuf.putLong(csrColIdxBytes);
				relBuf.putLong(cscRowOffOffset);
				relBuf.putLong(cscRowOffBytes);
				relBuf.putLong(cscColIdxOffset);
				relBuf.putLong(cscColIdxBytes);
				relBuf.putShort((short) attrCount); // attr_count
				relBuf.put(new byte[22]); // reserved2
				if (targetVersion >= 11) {
					relBuf.putLong(cooSrcOffset);
					relBuf.putLong(cooSrcBytes);
					relBuf.putLong(cooTgtOffset);
					relBuf.putLong(cooTgtBytes);
					relBuf.putLong(cooEdgeIdOffset);
					relBuf.putLong(cooEdgeIdBytes);
					relBuf.put(cooOrder);
					relBuf.put(new byte[7]); // reserved3
					relBuf.putLong(cscEdgeIdOffset); // offset 0xB8 (184)
				}
				if (attrCount > 0) {
					relBuf.put(attrDescsBuf.array());
				}

				relEntries.add(relBuf.array());
				relIdx++;
			} catch (IOException e) {
				throw new RuntimeException(e);
			}
		}

		// Layout Secondary Index Payloads & Build 64B Descriptors
		List<byte[]> indexEntries = new ArrayList<>();
		for (int i = 0; i < indexCount; i++) {
			SecondaryIndexEntry idx = customIndices.get(i);
			try {
				align128Out(payloadOut);
				long idxDataOff = payloadBaseOffset + payloadOut.size();
				byte[] payload = idx.payload();
				long idxDataBytes = payload.length;
				if (idxDataBytes > 0) {
					payloadOut.write(payload);
					align128Out(payloadOut);
				}
				ByteBuffer idxBuf = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN);
				idxBuf.putInt(i); // index_id
				idxBuf.putShort((short) idx.domainId()); // domain_id
				idxBuf.putShort((short) idx.relationId()); // relation_id (0xFFFF for node domain)
				idxBuf.putShort((short) idx.attributeIndex()); // attribute_index
				idxBuf.put(idx.indexType()); // index_type
				idxBuf.put((byte) 0); // reserved1
				idxBuf.putInt(idxNameOffsets.get(i)); // name_offset
				idxBuf.putLong(idxDataOff); // data_offset
				idxBuf.putLong(idxDataBytes); // data_bytes
				idxBuf.putLong(idx.featureMask()); // payload_feature_mask
				idxBuf.put(new byte[24]); // reserved_padding
				indexEntries.add(idxBuf.array());
			} catch (IOException e) {
				throw new RuntimeException(e);
			}
		}

		// 2. Build Section 2 Directory Table
		ByteArrayOutputStream dirTableOut = new ByteArrayOutputStream();
		try {
			ByteBuffer strHdrBuf = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN);
			strHdrBuf.putInt(poolBytes);
			dirTableOut.write(strHdrBuf.array());
			dirTableOut.write(stringPoolOut.toByteArray());

			align128Out(dirTableOut);

			// Write Domain Catalog Entries
			for (DomainEntry dom : domainList) {
				int domNameOff = getOrAddString.apply(dom.name());
				if (targetVersion >= 10) {
					List<byte[]> descs = domainAttrDescriptors.getOrDefault(dom.domainId(), List.of());
					ByteBuffer domBuf = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN);
					domBuf.putShort((short) dom.domainId());
					domBuf.put(dom.keyType());
					domBuf.put(targetVersion >= 11 ? dom.denseIdWidth() : (byte) 0); // dense_id_width (v0.11)
					domBuf.putInt(domNameOff);
					domBuf.putLong(dom.nodeCount());
					domBuf.putShort((short) descs.size()); // attr_count
					domBuf.putShort((short) dom.keyAttrIndex()); // key_attr_index
					domBuf.put(new byte[12]); // reserved2
					dirTableOut.write(domBuf.array());

					for (byte[] d : descs) {
						dirTableOut.write(d);
					}
				} else {
					ByteBuffer domBuf = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN);
					domBuf.putShort((short) dom.domainId());
					domBuf.put(dom.keyType());
					domBuf.put((byte) 0); // reserved
					domBuf.putInt(domNameOff); // name_offset
					domBuf.putLong(dom.nodeCount());// node_count
					dirTableOut.write(domBuf.array());
				}
			}

			align128Out(dirTableOut);

			for (byte[] entryBytes : relEntries) {
				dirTableOut.write(entryBytes, 0, entryBytes.length);
			}

			align128Out(dirTableOut);

			for (byte[] idxEntryBytes : indexEntries) {
				dirTableOut.write(idxEntryBytes, 0, idxEntryBytes.length);
			}
			if (!indexEntries.isEmpty()) {
				align128Out(dirTableOut);
			}
			align4kOut(dirTableOut);

		} catch (IOException e) {
			throw new RuntimeException(e);
		}

		ByteArrayOutputStream finalOut = new ByteArrayOutputStream();

		// 1. Write Header Page 0 (4096 Bytes)
		ByteBuffer hdrBuf = ByteBuffer.allocate(4096).order(ByteOrder.LITTLE_ENDIAN);
		hdrBuf.putInt(SPEC_MAGIC); // magic
		hdrBuf.putShort(targetVersion); // version = 10 (or 9)
		hdrBuf.putInt(dataOffset); // data_offset = 4096
		hdrBuf.putShort((short) domainCount); // domain_count
		hdrBuf.putShort((short) relationCount); // relation_count
		hdrBuf.putLong(1700000000000L); // timestamp_ms
		hdrBuf.putLong(1L); // required_features (4KB_PAGE_ALIGNED)
		hdrBuf.putLong(0L); // footer_directory_offset
		hdrBuf.putLong(0L); // footer_directory_bytes
		hdrBuf.put(new byte[16]); // snapshot_uuid

		// CRC-16 over bytes 0..61
		byte[] hdrBytes = hdrBuf.array();
		short crc = (short) computeCrc16(hdrBytes, 0, 0x3E);
		hdrBuf.putShort(0x3E, crc);

		if (targetVersion >= 10) {
			hdrBuf.putShort(0x40, (short) indexCount);
		}

		try {
			finalOut.write(hdrBuf.array());
			finalOut.write(dirTableOut.toByteArray());
			finalOut.write(payloadOut.toByteArray());

			// Write Footer Block
			align4kOut(finalOut);
			int footerStart = finalOut.size();

			Map<String, String> mergedMetadata = new LinkedHashMap<>(this.metadata);
			if (loaded != null && loaded.getMetadataMap() != null) {
				for (var e : loaded.getMetadataMap().entrySet()) {
					mergedMetadata.putIfAbsent(e.getKey(), e.getValue());
				}
			}
			// Canonical §6.3 payload SHA-256 over [0, footerStart)
			try {
				java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
				md.update(finalOut.toByteArray(), 0, footerStart);
				mergedMetadata.put("impulse.sha256", java.util.HexFormat.of().formatHex(md.digest()));
			} catch (java.security.NoSuchAlgorithmException e) {
				throw new IllegalStateException("SHA-256 MessageDigest unavailable", e);
			}

			ByteBuffer metaBuf = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN);
			metaBuf.putInt(mergedMetadata.size());
			finalOut.write(metaBuf.array());

			for (Map.Entry<String, String> kv : mergedMetadata.entrySet()) {
				byte[] kb = kv.getKey().getBytes(StandardCharsets.UTF_8);
				ByteBuffer kBuf = ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN);
				kBuf.putShort((short) kb.length);
				finalOut.write(kBuf.array());
				finalOut.write(kb);

				byte[] vb = kv.getValue().getBytes(StandardCharsets.UTF_8);
				ByteBuffer vBuf = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN);
				vBuf.putInt(vb.length);
				finalOut.write(vBuf.array());
				finalOut.write(vb);
			}

			long footerLen = finalOut.size() + 16 - footerStart;
			ByteBuffer trailerBuf = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN);
			trailerBuf.putLong(footerLen);
			trailerBuf.putInt(targetVersion);
			trailerBuf.putInt(SPEC_MAGIC);
			finalOut.write(trailerBuf.array());

		} catch (IOException e) {
			throw new RuntimeException(e);
		}

		return finalOut.toByteArray();
	}

	private static void align128Out(ByteArrayOutputStream out) throws IOException {
		int rem = out.size() % 128;
		if (rem != 0) {
			out.write(new byte[128 - rem]);
		}
	}

	private static void align4kOut(ByteArrayOutputStream out) throws IOException {
		int rem = out.size() % 4096;
		if (rem != 0) {
			out.write(new byte[4096 - rem]);
		}
	}

	private static int computeCrc16(byte[] data, int off, int len) {
		int crc = 0xFFFF;
		for (int i = off; i < off + len; i++) {
			crc ^= (data[i] & 0xFF) << 8;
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
}
