package org.impulsegraph.storage.csr;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import org.impulsegraph.api.memory.OffHeapArena;
import org.impulsegraph.api.memory.OffHeapSlice;

/**
 * High-performance off-heap multi-relation graph container holding relation
 * snapshots across domain types.
 */
public class GraphSnapshot
		implements
			org.impulsegraph.api.ImpulseGraphSnapshot,
			AutoCloseable,
			org.impulsegraph.storage.stats.StatisticsView {

	private final OffHeapArena arena;
	private final boolean ownsArena;
	private final Map<String, RelationSnapshot> relationMap;
	private final Map<String, RelationSnapshot> aliasMap;
	private final Map<String, org.impulsegraph.api.RelationSnapshot> unmodifiableRelationMap;
	private final RelationSnapshot[] relationsById;
	private final int maxNodeCount;
	private final Object graphStatsLock = new Object();
	private volatile org.impulsegraph.api.stats.GraphStatistics cachedGraphStats;
	private final Map<String, String> metadata = new ConcurrentHashMap<>();
	private final Map<String, BinarySnapshotLoader.LoadedDomain> domainMap;
	private final Map<Integer, BinarySnapshotLoader.LoadedDomain> domainIdMap;
	private final List<BinarySnapshotLoader.LoadedIndex> secondaryIndices;
	private final org.impulsegraph.api.meta.SnapshotHeader header;
	private final OffHeapSlice rootSegment;
	private final List<org.impulsegraph.api.meta.DomainMeta> domainMetas;
	private final Map<String, org.impulsegraph.api.meta.DomainMeta> domainMetaByName;
	private final Map<Integer, org.impulsegraph.api.meta.DomainMeta> domainMetaById;
	private final List<org.impulsegraph.api.meta.IndexMeta> indexMetas;
	private final Object sha256Lock = new Object();
	private volatile String cachedSha256;

	OffHeapArena arenaInternal() {
		return arena;
	}

	Map<String, RelationSnapshot> relationMapInternal() {
		return relationMap;
	}

	Map<String, RelationSnapshot> aliasMapInternal() {
		return aliasMap;
	}

	Map<String, BinarySnapshotLoader.LoadedDomain> domainMapInternal() {
		return domainMap;
	}

	List<BinarySnapshotLoader.LoadedIndex> secondaryIndicesInternal() {
		return secondaryIndices;
	}

	OffHeapSlice rootSegmentInternal() {
		return rootSegment;
	}

	org.impulsegraph.api.meta.SnapshotHeader headerInternal() {
		return header;
	}

	public GraphSnapshot(OffHeapArena arena, Map<String, RelationSnapshot> snapshots) {
		this(arena, snapshots, Map.of(), Map.of());
	}

	public GraphSnapshot(OffHeapArena arena, Map<String, RelationSnapshot> snapshots, Map<String, String> metadata) {
		this(arena, snapshots, metadata, Map.of());
	}

	public GraphSnapshot(OffHeapArena arena, Map<String, RelationSnapshot> snapshots, Map<String, String> metadata,
			Map<String, RelationSnapshot> aliases) {
		this(arena, snapshots, metadata, aliases, Map.of());
	}

	public GraphSnapshot(OffHeapArena arena, Map<String, RelationSnapshot> snapshots, Map<String, String> metadata,
			Map<String, RelationSnapshot> aliases, Map<String, BinarySnapshotLoader.LoadedDomain> domains) {
		this(arena, snapshots, metadata, aliases, domains, List.of());
	}

	public GraphSnapshot(OffHeapArena arena, Map<String, RelationSnapshot> snapshots, Map<String, String> metadata,
			Map<String, RelationSnapshot> aliases, Map<String, BinarySnapshotLoader.LoadedDomain> domains,
			List<BinarySnapshotLoader.LoadedIndex> secondaryIndices) {
		this(arena, snapshots, metadata, aliases, domains, secondaryIndices, null, null);
	}

	public GraphSnapshot(OffHeapArena arena, Map<String, RelationSnapshot> snapshots, Map<String, String> metadata,
			Map<String, RelationSnapshot> aliases, Map<String, BinarySnapshotLoader.LoadedDomain> domains,
			List<BinarySnapshotLoader.LoadedIndex> secondaryIndices, org.impulsegraph.api.meta.SnapshotHeader header,
			OffHeapSlice rootSegment) {
		this(arena, snapshots, metadata, aliases, domains, domains != null ? domains.values() : List.of(),
				secondaryIndices, header, rootSegment);
	}

	public GraphSnapshot(OffHeapArena arena, Map<String, RelationSnapshot> snapshots, Map<String, String> metadata,
			Map<String, RelationSnapshot> aliases, Map<String, BinarySnapshotLoader.LoadedDomain> domains,
			java.util.Collection<BinarySnapshotLoader.LoadedDomain> orderedDomains,
			List<BinarySnapshotLoader.LoadedIndex> secondaryIndices, org.impulsegraph.api.meta.SnapshotHeader header,
			OffHeapSlice rootSegment) {
		this(arena, true, snapshots, metadata, aliases, domains, orderedDomains, secondaryIndices, header, rootSegment);
	}

	GraphSnapshot(OffHeapArena arena, boolean ownsArena, Map<String, RelationSnapshot> snapshots,
			Map<String, String> metadata, Map<String, RelationSnapshot> aliases,
			Map<String, BinarySnapshotLoader.LoadedDomain> domains,
			java.util.Collection<BinarySnapshotLoader.LoadedDomain> orderedDomains,
			List<BinarySnapshotLoader.LoadedIndex> secondaryIndices, org.impulsegraph.api.meta.SnapshotHeader header,
			OffHeapSlice rootSegment) {
		this.arena = Objects.requireNonNull(arena, "Arena must not be null");
		this.ownsArena = ownsArena;
		this.header = header;
		this.rootSegment = rootSegment != null ? rootSegment : OffHeapSlice.NULL;
		this.secondaryIndices = (secondaryIndices != null && !secondaryIndices.isEmpty())
				? List.copyOf(secondaryIndices)
				: List.of();
		if (this.secondaryIndices.isEmpty()) {
			this.indexMetas = List.of();
		} else {
			java.util.List<org.impulsegraph.api.meta.IndexMeta> im = new java.util.ArrayList<>(
					this.secondaryIndices.size());
			for (BinarySnapshotLoader.LoadedIndex idx : this.secondaryIndices) {
				im.add(idx.toIndexMeta());
			}
			this.indexMetas = Collections.unmodifiableList(im);
		}
		this.aliasMap = (aliases != null && !aliases.isEmpty())
				? Collections.unmodifiableMap(new java.util.LinkedHashMap<>(aliases))
				: Map.of();
		this.domainMap = (domains != null && !domains.isEmpty())
				? Collections.unmodifiableMap(new java.util.LinkedHashMap<>(domains))
				: Map.of();
		java.util.Collection<BinarySnapshotLoader.LoadedDomain> domainSource = (orderedDomains != null
				&& !orderedDomains.isEmpty()) ? orderedDomains : this.domainMap.values();
		Map<Integer, BinarySnapshotLoader.LoadedDomain> idMap = new java.util.LinkedHashMap<>();
		java.util.List<org.impulsegraph.api.meta.DomainMeta> dm = new java.util.ArrayList<>(domainSource.size());
		Map<String, org.impulsegraph.api.meta.DomainMeta> dmByName = new java.util.LinkedHashMap<>();
		Map<Integer, org.impulsegraph.api.meta.DomainMeta> dmById = new java.util.LinkedHashMap<>();
		int maxDomNodes = 0;
		for (BinarySnapshotLoader.LoadedDomain d : domainSource) {
			if (d != null) {
				idMap.put(d.domainId(), d);
				org.impulsegraph.api.meta.DomainMeta meta = d.toDomainMeta();
				dm.add(meta);
				dmByName.put(meta.name(), meta);
				dmById.put(meta.domainId(), meta);
				if (d.nodeCount() > 0 && d.nodeCount() <= Integer.MAX_VALUE) {
					maxDomNodes = Math.max(maxDomNodes, (int) d.nodeCount());
				}
			}
		}
		this.domainIdMap = Collections.unmodifiableMap(idMap);
		this.domainMetas = Collections.unmodifiableList(dm);
		this.domainMetaByName = Collections.unmodifiableMap(dmByName);
		this.domainMetaById = Collections.unmodifiableMap(dmById);
		if (snapshots == null || snapshots.isEmpty()) {
			this.relationMap = Map.of();
			this.unmodifiableRelationMap = Map.of();
			this.relationsById = new RelationSnapshot[0];
			this.maxNodeCount = maxDomNodes;
		} else {
			java.util.LinkedHashMap<String, RelationSnapshot> copy = new java.util.LinkedHashMap<>(snapshots);
			this.relationMap = Collections.unmodifiableMap(copy);
			this.unmodifiableRelationMap = Collections.unmodifiableMap(copy);
			int maxSlot = copy.size() - 1;
			for (Map.Entry<String, RelationSnapshot> entry : copy.entrySet()) {
				String key = entry.getKey();
				if (key != null && key.startsWith("rel_")) {
					int idx = parseNonNegativeSlot(key.substring(4));
					if (idx > maxSlot) {
						maxSlot = idx;
					}
				}
				RelationSnapshot rel = entry.getValue();
				if (rel != null && rel.getRelationId() > maxSlot && rel.getRelationId() < 65536) {
					maxSlot = rel.getRelationId();
				}
			}
			RelationSnapshot[] arr = new RelationSnapshot[maxSlot + 1];
			java.util.List<RelationSnapshot> unassigned = new java.util.ArrayList<>();
			int maxNodes = maxDomNodes;
			// Pass 1: assign explicit relationId >= 0 (or explicit rel_<N> key slots) first
			// so unassigned fallback entries never clobber slot 0 or any explicit slot.
			for (Map.Entry<String, RelationSnapshot> entry : copy.entrySet()) {
				String key = entry.getKey();
				RelationSnapshot rel = entry.getValue();
				if (rel == null) {
					continue;
				}
				rel.setOwnsArena(false);
				long rNodes = rel.getNodeCountLong();
				if (rNodes > 0L && rNodes <= Integer.MAX_VALUE) {
					maxNodes = Math.max(maxNodes, (int) rNodes);
				}
				long rTgtNodes = rel.getTargetNodeCountLong();
				if (rTgtNodes > 0L && rTgtNodes <= Integer.MAX_VALUE) {
					maxNodes = Math.max(maxNodes, (int) rTgtNodes);
				}
				int slot = rel.getRelationId();
				if (slot < 0 && key != null && key.startsWith("rel_")) {
					slot = parseNonNegativeSlot(key.substring(4));
				}
				if (slot >= 0 && slot < arr.length) {
					arr[slot] = rel;
				} else if (slot < 0) {
					unassigned.add(rel);
				}
			}
			// Pass 2: place unassigned relationId < 0 entries strictly into free slots.
			int nextFallbackSlot = 0;
			for (RelationSnapshot rel : unassigned) {
				while (nextFallbackSlot < arr.length && arr[nextFallbackSlot] != null) {
					nextFallbackSlot++;
				}
				if (nextFallbackSlot >= arr.length) {
					arr = java.util.Arrays.copyOf(arr, nextFallbackSlot + 1);
				}
				int slot = nextFallbackSlot++;
				rel.setCatalogMetadata(slot, rel.getSrcDomainId(), rel.getTgtDomainId(), rel.getEncodingId(),
						rel.getSectionFeatures(), rel.getComponentIds());
				arr[slot] = rel;
			}
			this.relationsById = arr;
			this.maxNodeCount = maxNodes;
		}
		if (metadata != null) {
			this.metadata.putAll(metadata);
		}
	}

	public List<BinarySnapshotLoader.LoadedIndex> getSecondaryIndices() {
		return secondaryIndices;
	}

	public boolean hasSecondaryIndex(int domainId, int attributeIndex) {
		for (BinarySnapshotLoader.LoadedIndex idx : secondaryIndices) {
			if (idx.relationId() == 0xFFFF && idx.domainId() == domainId && idx.attributeIndex() == attributeIndex) {
				return true;
			}
		}
		return false;
	}

	/**
	 * Returns {@code true} iff a node-level range secondary index ({@code 0x01}
	 * Permutation or {@code 0x02} ZoneMap, {@code relationId == 0xFFFF}) exists for
	 * {@code (domainId, attributeIndex)}. Excludes non-range index types
	 * ({@code 0x03..0x08}) so compilers do not false-positive into
	 * {@code OP_INDEX_SCAN}.
	 */
	public boolean hasRangeSecondaryIndex(int domainId, int attributeIndex) {
		for (BinarySnapshotLoader.LoadedIndex idx : secondaryIndices) {
			if (idx.relationId() == 0xFFFF && idx.domainId() == domainId && idx.attributeIndex() == attributeIndex
					&& (idx.indexType() == DefaultSnapshotBuilder.INDEX_TYPE_PERMUTATION
							|| idx.indexType() == DefaultSnapshotBuilder.INDEX_TYPE_ZONE_MAP)) {
				return true;
			}
		}
		return false;
	}

	private static int parseNonNegativeSlot(String s) {
		if (s == null || s.isEmpty()) {
			return -1;
		}
		int val = 0;
		for (int i = 0; i < s.length(); i++) {
			char c = s.charAt(i);
			if (c < '0' || c > '9') {
				return -1;
			}
			val = val * 10 + (c - '0');
			if (val >= 65536) {
				return -1;
			}
		}
		return val;
	}

	@Override
	public int getEstimatedOutDegreePercentile(int relationId, double percentile) {
		if (!Double.isFinite(percentile) || percentile < 0.0 || percentile > 1.0) {
			return -1;
		}
		String json = metadata.get("impulse.stats.relation." + relationId + ".out_degree");
		if (json == null) {
			json = metadata.get("stats.out_degree." + relationId);
		}
		if (json == null || json.isEmpty()) {
			return -1;
		}
		int pctInt = (int) Math.round(percentile * 100.0);
		int val = parseOutDegreeJsonField(json, "p" + pctInt);
		if (val >= 0) {
			return val;
		}
		val = parseOutDegreeJsonField(json, "pct_" + pctInt);
		if (val >= 0) {
			return val;
		}
		if (pctInt == 100) {
			val = parseOutDegreeJsonField(json, "max");
			if (val >= 0) {
				return val;
			}
		}
		return -1;
	}

	private static int parseOutDegreeJsonField(String json, String fieldName) {
		String quoted = "\"" + fieldName + "\"";
		int from = 0;
		int len = json.length();
		while (from < len) {
			int idx = json.indexOf(quoted, from);
			if (idx < 0) {
				return -1;
			}
			int pos = idx + quoted.length();
			while (pos < len && Character.isWhitespace(json.charAt(pos))) {
				pos++;
			}
			if (pos >= len || json.charAt(pos) != ':') {
				from = idx + quoted.length();
				continue;
			}
			pos++;
			while (pos < len && Character.isWhitespace(json.charAt(pos))) {
				pos++;
			}
			int valStart = pos;
			while (pos < len) {
				char c = json.charAt(pos);
				if (c == ',' || c == '}' || Character.isWhitespace(c)) {
					break;
				}
				pos++;
			}
			if (valStart == pos) {
				return -1;
			}
			String raw = json.substring(valStart, pos);
			try {
				int iv = Integer.parseInt(raw);
				return iv >= 0 ? iv : -1;
			} catch (NumberFormatException ignored) {
				try {
					double dv = Double.parseDouble(raw);
					if (Double.isFinite(dv) && dv >= 0.0 && dv <= Integer.MAX_VALUE) {
						return (int) Math.round(dv);
					}
					return -1;
				} catch (NumberFormatException e) {
					return -1;
				}
			}
		}
		return -1;
	}

	@Override
	public long getEstimatedDomainCount(int domainId) {
		// If exact count is available via relation map, we could return it.
		// For CBO stats, we look for numeric stat if tracked.
		return -1;
	}

	@Override
	public String getRawStatisticJson(String metadataKey) {
		return metadata.get(metadataKey);
	}

	public RelationSnapshot getRelationSnapshot(String relationName) {
		if (relationName == null)
			return null;
		RelationSnapshot snapshot = relationMap.get(relationName);
		if (snapshot != null)
			return snapshot;
		snapshot = aliasMap.get(relationName);
		if (snapshot != null)
			return snapshot;

		String targetNorm = relationName.replaceFirst("^rel_\\d+_", "").toLowerCase();

		for (Map.Entry<String, RelationSnapshot> entry : relationMap.entrySet()) {
			String key = entry.getKey();
			if (key.equalsIgnoreCase(relationName)) {
				return entry.getValue();
			}
			String keyNorm = key.replaceFirst("^rel_\\d+_", "").toLowerCase();
			if (keyNorm.equals(targetNorm)) {
				return entry.getValue();
			}
		}
		return null;
	}

	@Override
	public RelationSnapshot getRelationSnapshot(int relationId) {
		return (relationId >= 0 && relationId < relationsById.length) ? relationsById[relationId] : null;
	}

	@Override
	public int getMaxNodeCount() {
		return maxNodeCount;
	}

	@Override
	public Map<String, org.impulsegraph.api.RelationSnapshot> getAllRelationSnapshots() {
		return unmodifiableRelationMap;
	}

	private volatile long cachedOffHeapBytes = -1L;

	public long getOffHeapMemorySizeBytes() {
		long cached = this.cachedOffHeapBytes;
		if (cached >= 0L) {
			return cached;
		}
		long total = 0;
		for (RelationSnapshot snapshot : relationMap.values()) {
			if (snapshot != null) {
				total += snapshot.getMemoryFootprintBytes();
			}
		}
		this.cachedOffHeapBytes = total;
		return total;
	}

	@Override
	public org.impulsegraph.api.stats.GraphStatistics getGraphStatistics() {
		org.impulsegraph.api.stats.GraphStatistics stats = this.cachedGraphStats;
		if (stats != null) {
			return stats;
		}
		synchronized (graphStatsLock) {
			stats = this.cachedGraphStats;
			if (stats != null) {
				return stats;
			}
			Map<String, org.impulsegraph.api.stats.RelationStatistics> relStats = new java.util.LinkedHashMap<>();
			for (Map.Entry<String, RelationSnapshot> entry : relationMap.entrySet()) {
				String key = entry.getKey();
				RelationSnapshot rel = entry.getValue();
				if (key != null && rel != null) {
					org.impulsegraph.api.stats.RelationStatistics rs = rel.getStatistics();
					if (rs != null) {
						relStats.put(key, rs);
					}
				}
			}
			stats = new org.impulsegraph.api.stats.GraphStatistics(relStats);
			this.cachedGraphStats = stats;
			return stats;
		}
	}

	@Override
	public int getRelationCount() {
		return relationMap.size();
	}

	@Override
	public java.util.Set<String> getRelationNames() {
		return relationMap.keySet();
	}

	public BinarySnapshotLoader.LoadedDomain getDomain(String domainName) {
		if (domainName == null) {
			return null;
		}
		BinarySnapshotLoader.LoadedDomain exact = domainMap.get(domainName);
		if (exact != null) {
			return exact;
		}
		for (Map.Entry<String, BinarySnapshotLoader.LoadedDomain> entry : domainMap.entrySet()) {
			if (entry.getKey().equalsIgnoreCase(domainName)) {
				return entry.getValue();
			}
		}
		return null;
	}

	public BinarySnapshotLoader.LoadedDomain getDomain(int domainId) {
		return domainIdMap.get(domainId);
	}

	@Override
	public java.util.Set<String> getDomainNames() {
		if (!domainMap.isEmpty()) {
			return domainMap.keySet();
		}
		return metadata.keySet().stream().filter(k -> k.startsWith("domain.") && k.endsWith(".id"))
				.map(k -> k.substring(7, k.length() - 3)).collect(java.util.stream.Collectors.toSet());
	}

	@Override
	public String getDomainName(int domainId) {
		BinarySnapshotLoader.LoadedDomain dom = domainIdMap.get(domainId);
		if (dom != null) {
			return dom.name();
		}
		return metadata.get("domain." + domainId + ".name");
	}

	@Override
	public java.util.List<String> getDomainAttributeNames(String domainName) {
		BinarySnapshotLoader.LoadedDomain dom = getDomain(domainName);
		if (dom == null || dom.attributes().isEmpty()) {
			return java.util.List.of();
		}
		java.util.List<String> names = new java.util.ArrayList<>(dom.attributes().size());
		for (BinarySnapshotLoader.LoadedAttribute a : dom.attributes()) {
			names.add(a.name());
		}
		return Collections.unmodifiableList(names);
	}

	@Override
	public java.util.List<OffHeapSlice> getDomainAttributeSegments(String domainName) {
		BinarySnapshotLoader.LoadedDomain dom = getDomain(domainName);
		return dom != null ? dom.attributeSegments() : java.util.List.of();
	}

	@Override
	public OffHeapSlice getDomainAttributeSegment(String domainName, String attrName) {
		BinarySnapshotLoader.LoadedDomain dom = getDomain(domainName);
		return dom != null ? dom.getAttributeSegment(attrName) : OffHeapSlice.NULL;
	}

	@Override
	public org.impulsegraph.api.Decimal64 getDomainAttributeDecimal64(String domainName, String attrName, long nodeId) {
		return readDomainDecimal64Internal(domainName, attrName, nodeId, -1, -1);
	}

	@Override
	public org.impulsegraph.api.Decimal64 getDomainAttributeDecimal64(String domainName, String attrName, long nodeId,
			int expectedPrecision, int expectedScale) {
		org.impulsegraph.api.Decimal64.validatePrecisionScale(expectedPrecision, expectedScale);
		return readDomainDecimal64Internal(domainName, attrName, nodeId, expectedPrecision, expectedScale);
	}

	private org.impulsegraph.api.Decimal64 readDomainDecimal64Internal(String domainName, String attrName, long nodeId,
			int expectedPrecision, int expectedScale) {
		Objects.requireNonNull(domainName, "domainName must not be null");
		Objects.requireNonNull(attrName, "attrName must not be null");
		BinarySnapshotLoader.LoadedDomain dom = getDomain(domainName);
		if (dom == null) {
			throw new IllegalArgumentException("Domain not found: " + domainName);
		}
		long nodeCount = dom.nodeCount();
		if (nodeId < 0L || nodeId >= nodeCount) {
			throw new IllegalArgumentException("nodeId " + nodeId + " out of bounds for domain '" + domainName
					+ "' (nodeCount=" + nodeCount + ")");
		}
		BinarySnapshotLoader.LoadedAttribute attr = dom.getAttribute(attrName);
		if (attr == null) {
			throw new IllegalArgumentException("Attribute '" + attrName + "' not found on domain '" + domainName + "'");
		}
		if (attr.typeCode() != (byte) 0x15) {
			throw new IllegalArgumentException("Attribute '" + domainName + "." + attrName
					+ "' is not DECIMAL64 (typeCode=0x" + Integer.toHexString(attr.typeCode() & 0xFF) + ")");
		}
		if (expectedPrecision >= 0 && (attr.precision() != expectedPrecision || attr.scale() != expectedScale)) {
			throw new IllegalArgumentException(
					"Attribute '" + domainName + "." + attrName + "' has DECIMAL(" + attr.precision() + ", "
							+ attr.scale() + "), expected DECIMAL(" + expectedPrecision + ", " + expectedScale + ")");
		}
		if (attr.isNullable()) {
			OffHeapSlice valSeg = dom.getValiditySegment(attrName);
			if (valSeg == null || valSeg.isNull() || valSeg.byteSize() <= (nodeId >>> 3)) {
				throw new IllegalStateException("Validity bitmap unavailable for nullable DECIMAL64 attribute '"
						+ domainName + "." + attrName + "'");
			}
			byte b = valSeg.getByte(nodeId >>> 3);
			if ((b & (1 << (int) (nodeId & 7L))) == 0) {
				return null;
			}
		}
		OffHeapSlice dataSeg = dom.getAttributeSegment(attrName);
		if (dataSeg == null || dataSeg.isNull() || dataSeg.byteSize() < (nodeId + 1L) * 8L) {
			throw new IllegalStateException(
					"Attribute segment unavailable for '" + domainName + "." + attrName + "' at nodeId=" + nodeId);
		}
		long unscaled = dataSeg.getLongAtIndexLE(nodeId);
		return new org.impulsegraph.api.Decimal64(unscaled, attr.precision(), attr.scale());
	}

	@Override
	public int getDomainKeyAttrIndex(String domainName) {
		BinarySnapshotLoader.LoadedDomain dom = getDomain(domainName);
		return dom != null ? dom.keyAttrIndex() : 0xFFFF;
	}

	@Override
	public org.impulsegraph.api.schema.GraphSchema getSchema(String domainName) {
		// Schema extraction not fully implemented without manifest context, returning
		// empty for now
		// A complete implementation would parse the catalog attributes.
		return new org.impulsegraph.api.schema.GraphSchema(java.util.List.of(), java.util.List.of());
	}

	public long getNodeCount(String domainName) {
		if (domainName != null) {
			BinarySnapshotLoader.LoadedDomain dom = getDomain(domainName);
			if (dom != null && dom.nodeCount() > 0) {
				return dom.nodeCount();
			}
			String meta = metadata.get("domain." + domainName + ".nodeCount");
			if (meta != null) {
				try {
					return Long.parseLong(meta);
				} catch (NumberFormatException ignored) {
				}
			}
		}
		return 0;
	}

	@Override
	public long getEdgeCount(String relationName) {
		RelationSnapshot rel = getRelationSnapshot(relationName);
		return rel != null ? rel.getEdgeCount() : 0;
	}

	@Override
	public OffHeapSlice getRelationTargetsSegment(String relationName) {
		RelationSnapshot rel = getRelationSnapshot(relationName);
		return rel != null ? rel.getColumnTargetsSegment() : null;
	}

	public OffHeapSlice getRootSegment() {
		return rootSegment;
	}

	@Override
	public org.impulsegraph.api.meta.SnapshotHeader getHeader() {
		return header;
	}

	@Override
	public long getFileSizeBytes() {
		if (header != null) {
			return header.fileSizeBytes();
		}
		return (rootSegment != null && !rootSegment.isNull()) ? rootSegment.byteSize() : 0L;
	}

	@Override
	public List<org.impulsegraph.api.meta.DomainMeta> getDomains() {
		return domainMetas;
	}

	@Override
	public org.impulsegraph.api.meta.DomainMeta getDomainMeta(String domainName) {
		if (domainName == null) {
			return null;
		}
		org.impulsegraph.api.meta.DomainMeta exact = domainMetaByName.get(domainName);
		if (exact != null) {
			return exact;
		}
		BinarySnapshotLoader.LoadedDomain dom = getDomain(domainName);
		return dom != null ? domainMetaById.get(dom.domainId()) : null;
	}

	@Override
	public org.impulsegraph.api.meta.DomainMeta getDomainMeta(int domainId) {
		return domainMetaById.get(domainId);
	}

	@Override
	public List<org.impulsegraph.api.meta.IndexMeta> getSecondaryIndexMetas() {
		return indexMetas;
	}

	@Override
	public String getSha256Checksum() {
		String cached = this.cachedSha256;
		if (cached != null) {
			return cached;
		}
		if (rootSegment == null || rootSegment.isNull() || rootSegment.byteSize() <= 0L) {
			return "";
		}
		synchronized (sha256Lock) {
			cached = this.cachedSha256;
			if (cached != null) {
				return cached;
			}
			enterQuery();
			try {
				if (!rootSegment.isAlive()) {
					throw new IllegalStateException("Snapshot is closed");
				}
				java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
				long total = rootSegment.byteSize();
				byte[] chunk = new byte[65536];
				for (long off = 0L; off < total; off += chunk.length) {
					int len = (int) Math.min(chunk.length, total - off);
					rootSegment.copyToByteArray(off, chunk, 0, len);
					md.update(chunk, 0, len);
				}
				String hex = java.util.HexFormat.of().formatHex(md.digest());
				this.cachedSha256 = hex;
				return hex;
			} catch (java.security.NoSuchAlgorithmException e) {
				throw new IllegalStateException("SHA-256 unavailable", e);
			} finally {
				exitQuery();
			}
		}
	}

	@Override
	public String getMetadata(String key) {
		return key != null ? metadata.get(key) : null;
	}

	@Override
	public Map<String, String> getMetadataMap() {
		return Collections.unmodifiableMap(metadata);
	}

	private final java.util.concurrent.atomic.AtomicLong activeQueryCount = new java.util.concurrent.atomic.AtomicLong(
			0L);
	private final java.util.concurrent.atomic.AtomicBoolean retiring = new java.util.concurrent.atomic.AtomicBoolean(
			false);
	private final java.util.concurrent.atomic.AtomicBoolean arenaClosed = new java.util.concurrent.atomic.AtomicBoolean(
			false);

	public boolean isAlive() {
		return !retiring.get() && !arenaClosed.get() && (arena == null || arena.isAlive());
	}

	public void enterQuery() {
		if (retiring.get() || arenaClosed.get()) {
			throw new IllegalStateException("Snapshot is draining or closed");
		}
		activeQueryCount.incrementAndGet();
		if (retiring.get() || arenaClosed.get()) {
			long rem = activeQueryCount.decrementAndGet();
			if (rem == 0L && retiring.get()) {
				closeArenaOnce();
			}
			throw new IllegalStateException("Snapshot is draining or closed");
		}
	}

	public void exitQuery() {
		long prev = activeQueryCount.getAndUpdate(v -> v > 0L ? v - 1L : 0L);
		if (prev == 0L) {
			throw new IllegalStateException("exitQuery() called with activeQueryCount == 0");
		}
		if (prev == 1L && retiring.get()) {
			closeArenaOnce();
		}
	}

	@Override
	public long getActiveQueryCount() {
		return Math.max(0L, activeQueryCount.get());
	}

	@Override
	public boolean isDrained() {
		return activeQueryCount.get() <= 0L;
	}

	@Override
	public boolean awaitDrained(long timeout, java.util.concurrent.TimeUnit unit) throws InterruptedException {
		long deadlineNanos = System.nanoTime() + unit.toNanos(timeout);
		while (activeQueryCount.get() > 0L) {
			if (System.nanoTime() - deadlineNanos >= 0L) {
				return activeQueryCount.get() <= 0L;
			}
			Thread.onSpinWait();
			Thread.sleep(1);
		}
		return true;
	}

	@Override
	public void drainAndClose(long timeout, java.util.concurrent.TimeUnit unit) throws InterruptedException {
		retiring.set(true);
		if (!awaitDrained(timeout, unit)) {
			throw new IllegalStateException("Timed out waiting for in-flight queries to drain before closing snapshot");
		}
		closeArenaOnce();
	}

	@Override
	public void close() {
		retiring.set(true);
		if (activeQueryCount.get() == 0L) {
			closeArenaOnce();
		}
	}

	private void closeArenaOnce() {
		if (!ownsArena) {
			return;
		}
		if (arena != null && arenaClosed.compareAndSet(false, true)) {
			try {
				if (arena.isAlive()) {
					arena.close();
				}
			} catch (UnsupportedOperationException ignored) {
				// Auto or global arenas are managed by the GC/runtime
			} catch (RuntimeException | Error t) {
				if (arena.isAlive()) {
					arenaClosed.set(false);
				}
				throw t;
			}
		}
	}
}
