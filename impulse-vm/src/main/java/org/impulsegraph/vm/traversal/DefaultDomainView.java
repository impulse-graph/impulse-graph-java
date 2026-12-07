package org.impulsegraph.vm.traversal;

import org.impulsegraph.api.ImpulseGraphSnapshot;
import org.impulsegraph.api.bitset.ImpulseBitSet;
import org.impulsegraph.api.context.GraphContext;
import org.impulsegraph.api.context.QueryLanguage;
import org.impulsegraph.api.context.QueryParams;
import org.impulsegraph.api.context.QueryResult;
import org.impulsegraph.api.memory.OffHeapSlice;
import org.impulsegraph.api.traversal.DomainView;
import org.impulsegraph.api.traversal.MultiLaneBuilder;
import org.impulsegraph.api.traversal.Traversal;

import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Domain Anchor Context implementation.
 */
public class DefaultDomainView implements DomainView {

	private static final java.util.Map<ImpulseGraphSnapshot, java.util.concurrent.ConcurrentHashMap<String, java.lang.ref.WeakReference<DomainView>>> DOMAIN_CACHE = java.util.Collections
			.synchronizedMap(new java.util.WeakHashMap<>());

	private record CachedSnapshotDomains(java.lang.ref.WeakReference<ImpulseGraphSnapshot> snapshotRef,
			java.util.concurrent.ConcurrentHashMap<String, java.lang.ref.WeakReference<DomainView>> domainMap) {
	}

	private static volatile CachedSnapshotDomains lastSnapshotDomains;

	public static DomainView getOrCreate(ImpulseGraphSnapshot snapshot, String domainName, int domainId,
			long nodeCount) {
		Objects.requireNonNull(snapshot, "snapshot must not be null");
		CachedSnapshotDomains cached = lastSnapshotDomains;
		java.util.concurrent.ConcurrentHashMap<String, java.lang.ref.WeakReference<DomainView>> domainMap;
		if (cached != null && cached.snapshotRef().get() == snapshot) {
			domainMap = cached.domainMap();
		} else {
			domainMap = DOMAIN_CACHE.computeIfAbsent(snapshot, k -> new java.util.concurrent.ConcurrentHashMap<>());
			lastSnapshotDomains = new CachedSnapshotDomains(new java.lang.ref.WeakReference<>(snapshot), domainMap);
		}
		String key = (domainName != null) ? domainName : "default";
		java.lang.ref.WeakReference<DomainView> existingRef = domainMap.get(key);
		DomainView existing = (existingRef != null) ? existingRef.get() : null;
		if (existing != null) {
			return existing;
		}
		java.lang.ref.WeakReference<DomainView> createdRef = domainMap.compute(key, (k, prevRef) -> {
			DomainView prev = (prevRef != null) ? prevRef.get() : null;
			if (prev != null) {
				return prevRef;
			}
			long resolvedCount = nodeCount;
			if (resolvedCount < 0) {
				resolvedCount = snapshot.getNodeCount(domainName);
				if (resolvedCount <= 0 && !snapshot.getAllRelationSnapshots().isEmpty()) {
					var firstRel = snapshot.getRelationSnapshot(0);
					if (firstRel == null) {
						firstRel = snapshot.getAllRelationSnapshots().values().iterator().next();
					}
					if (firstRel != null) {
						resolvedCount = firstRel.getNodeCount();
					}
				}
			}
			return new java.lang.ref.WeakReference<>(
					new DefaultDomainView(snapshot, k, domainId, Math.max(0L, resolvedCount)));
		});
		return createdRef.get();
	}

	private final ImpulseGraphSnapshot snapshot;
	private final String domainName;
	private final int domainId;
	private final long nodeCount;

	public DefaultDomainView(ImpulseGraphSnapshot snapshot, String domainName, int domainId, long nodeCount) {
		this.snapshot = Objects.requireNonNull(snapshot, "snapshot must not be null");
		this.domainName = (domainName != null) ? domainName : "node";
		this.domainId = domainId;
		this.nodeCount = nodeCount;
	}

	@Override
	public String domainName() {
		return domainName;
	}

	@Override
	public int domainId() {
		return domainId;
	}

	@Override
	public long nodeCount() {
		return nodeCount;
	}

	@Override
	public Traversal<ImpulseBitSet> all() {
		return new DefaultTraversal<>(snapshot, domainName, null);
	}

	@Override
	public List<String> attributeNames() {
		return snapshot.getDomainAttributeNames(domainName);
	}

	@Override
	public List<OffHeapSlice> attributeSegments() {
		return snapshot.getDomainAttributeSegments(domainName);
	}

	@Override
	public OffHeapSlice attributeSegment(String attributeName) {
		return snapshot.getDomainAttributeSegment(domainName, attributeName);
	}

	@Override
	public OffHeapSlice attributeSegment(int attributeIndex) {
		if (snapshot instanceof org.impulsegraph.storage.csr.GraphSnapshot gs) {
			org.impulsegraph.storage.csr.BinarySnapshotLoader.LoadedDomain dom = gs.getDomain(domainName);
			if (dom != null) {
				return dom.getAttributeSegment(attributeIndex);
			}
		}
		return OffHeapSlice.NULL;
	}

	@Override
	public int keyAttrIndex() {
		return snapshot.getDomainKeyAttrIndex(domainName);
	}

	@Override
	public long toDenseId(String key) {
		if (key == null)
			return -1;

		// 1. Resolution via domain key attribute if available
		if (snapshot instanceof org.impulsegraph.storage.csr.GraphSnapshot gs) {
			org.impulsegraph.storage.csr.BinarySnapshotLoader.LoadedDomain dom = gs.getDomain(domainName);
			if (dom != null && dom.keyAttrIndex() != 0xFFFF) {
				long id = dom.resolveDenseId(key);
				if (id >= 0) {
					return id;
				}
			}
		}

		// Check if snapshot metadata contains key mapping
		String metaKey = "domain." + domainName + ".key." + key;
		String metaVal = snapshot.getMetadata(metaKey);
		if (metaVal != null) {
			try {
				long val = Long.parseLong(metaVal);
				if (val >= 0 && (nodeCount <= 0 || val < nodeCount))
					return val;
			} catch (NumberFormatException ignored) {
			}
		}

		java.util.Map<String, String> metaMap = snapshot.getMetadataMap();
		if (metaMap != null) {
			String prefix1 = "domain." + domainName + ".id.";
			String prefix2 = "key." + domainName + ".";
			for (java.util.Map.Entry<String, String> entry : metaMap.entrySet()) {
				if (key.equals(entry.getValue())) {
					String k = entry.getKey();
					String numStr = null;
					if (k.startsWith(prefix1)) {
						numStr = k.substring(prefix1.length());
					} else if (k.startsWith(prefix2)) {
						numStr = k.substring(prefix2.length());
					}
					if (numStr != null) {
						try {
							long val = Long.parseLong(numStr);
							if (val >= 0 && (nodeCount <= 0 || val < nodeCount))
								return val;
						} catch (NumberFormatException ignored) {
						}
					}
				}
			}
		}

		// Fallback 1: Parse direct numeric integer
		try {
			long val = Long.parseLong(key);
			if (val >= 0 && (nodeCount <= 0 || val < nodeCount))
				return val;
		} catch (NumberFormatException ignored) {
		}

		// Fallback 2: Parse domain prefix (e.g. "User_42", "User#42", "Compound_10")
		int sep = Math.max(key.lastIndexOf('_'), key.lastIndexOf('#'));
		if (sep >= 0 && sep < key.length() - 1) {
			try {
				long val = Long.parseLong(key.substring(sep + 1));
				if (val >= 0 && (nodeCount <= 0 || val < nodeCount))
					return val;
			} catch (NumberFormatException ignored) {
			}
		}

		return -1;
	}

	@Override
	public String toKey(long denseId) {
		// 1. O(1) array lookup via KeyAttrIndex (§5.1)
		if (snapshot instanceof org.impulsegraph.storage.csr.GraphSnapshot gs) {
			org.impulsegraph.storage.csr.BinarySnapshotLoader.LoadedDomain dom = gs.getDomain(domainName);
			if (dom != null && dom.keyAttrIndex() != 0xFFFF) {
				String resolved = dom.resolveKey(denseId);
				if (resolved != null) {
					return resolved;
				}
			}
		}

		String metaKey = "domain." + domainName + ".id." + denseId;
		String metaVal = snapshot.getMetadata(metaKey);
		if (metaVal != null && !metaVal.isBlank())
			return metaVal;
		metaVal = snapshot.getMetadata("key." + domainName + "." + denseId);
		if (metaVal != null && !metaVal.isBlank())
			return metaVal;
		return domainName + "_" + denseId;
	}

	@Override
	public Traversal<ImpulseBitSet> from(long nodeId) {
		if (snapshot instanceof org.impulsegraph.storage.csr.GraphSnapshot gs) {
			var dom = gs.getDomain(domainName);
			if (dom != null && (nodeId < 0 || nodeId >= dom.nodeCount())) {
				return new DefaultTraversal<>(snapshot, domainName, new long[0]);
			}
		}
		return new DefaultTraversal<>(snapshot, domainName, nodeId);
	}

	@Override
	public Traversal<ImpulseBitSet> from(long... nodeIds) {
		if (nodeIds != null && snapshot instanceof org.impulsegraph.storage.csr.GraphSnapshot gs) {
			var dom = gs.getDomain(domainName);
			if (dom != null) {
				long maxN = dom.nodeCount();
				boolean anyInvalid = false;
				int validCount = 0;
				for (long id : nodeIds) {
					if (id >= 0 && id < maxN) {
						validCount++;
					} else {
						anyInvalid = true;
					}
				}
				if (anyInvalid) {
					long[] filtered = new long[validCount];
					int pos = 0;
					for (long id : nodeIds) {
						if (id >= 0 && id < maxN) {
							filtered[pos++] = id;
						}
					}
					return new DefaultTraversal<>(snapshot, domainName, filtered);
				}
			}
		}
		return new DefaultTraversal<>(snapshot, domainName, nodeIds);
	}

	@Override
	public Traversal<ImpulseBitSet> from(ImpulseBitSet bitset) {
		return new DefaultTraversal<>(snapshot, domainName, bitset);
	}

	@Override
	public MultiLaneBuilder multiLane() {
		return new DefaultMultiLaneBuilder(snapshot, this);
	}

	@Override
	public Traversal<ImpulseBitSet> vectorSearch(String indexOrAttr, float[] queryVector, int topK) {
		if (queryVector == null || queryVector.length == 0 || topK <= 0) {
			return from(new long[0]);
		}
		String attrName = (indexOrAttr != null && !indexOrAttr.isBlank())
				? indexOrAttr
				: DefaultMultiLaneResult.findNodeEmbeddingAttr(snapshot, domainName);
		if (attrName == null || attrName.isBlank()) {
			throw new UnsupportedOperationException(
					"vectorSearch requires a node embedding attribute on domain '" + domainName + "'");
		}
		String resolvedDom = resolveDomainName();
		String scm = "(query (param $__qvec (vec f64)) (param $__k i64) (collect :vec \"ids\" (vector-ann \""
				+ escapeScm(resolvedDom) + "\" \"" + escapeScm(attrName) + "\" $__qvec $__k)))";
		QueryParams params = QueryParams.builder().bindFloatVector("__qvec", queryVector).bindLong("__k", topK).build();
		try (GraphContext ctx = GraphContext.of(snapshot)) {
			QueryResult qr = ctx.execute(QueryLanguage.IMPSCHEME, scm, params);
			return from(qr.toNodeVector());
		}
	}

	private String resolveDomainName() {
		Set<String> doms = snapshot.getDomainNames();
		if (doms == null || doms.isEmpty()) {
			return domainName;
		}
		if (doms.contains(domainName)) {
			return domainName;
		}
		for (String d : doms) {
			if (d.equalsIgnoreCase(domainName)) {
				return d;
			}
		}
		if (doms.size() == 1) {
			return doms.iterator().next();
		}
		return domainName;
	}

	private static String escapeScm(String s) {
		if (s == null || s.isEmpty()) {
			return "";
		}
		StringBuilder sb = new StringBuilder(s.length() + 4);
		for (int i = 0; i < s.length(); i++) {
			char c = s.charAt(i);
			switch (c) {
				case '\\' -> sb.append("\\\\");
				case '"' -> sb.append("\\\"");
				case '\n' -> sb.append("\\n");
				case '\r' -> sb.append("\\r");
				case '\t' -> sb.append("\\t");
				case '\0' -> sb.append("\\0");
				default -> sb.append(c);
			}
		}
		return sb.toString();
	}
}
