package org.impulsegraph.api;

import java.util.List;
import java.util.Map;
import java.util.Set;
import org.impulsegraph.api.memory.OffHeapArena;
import org.impulsegraph.api.memory.OffHeapSlice;
import org.impulsegraph.api.meta.DomainMeta;
import org.impulsegraph.api.meta.IndexMeta;
import org.impulsegraph.api.meta.SnapshotHeader;

/**
 * Read-only binary snapshot interface for querying immutable graph snapshots.
 * Backed by memory-mapped off-heap files conforming to C-ABI Binary Snapshot
 * Spec v0.9.0.
 */
public interface ImpulseGraphSnapshot extends AutoCloseable {

	/**
	 * Magic header constant ("IMPS").
	 */
	int MAGIC = 0x494D5053;

	/**
	 * Major spec version.
	 */
	short SPEC_VERSION_MAJOR = 0;

	/**
	 * Minor spec version.
	 */
	short SPEC_VERSION_MINOR = 11;

	/**
	 * Returns the parsed Page 0 binary snapshot header metadata, or null for
	 * synthetic/programmatic snapshots.
	 */
	default SnapshotHeader getHeader() {
		return null;
	}

	/**
	 * Returns the total mapped byte size of the backing {@code .imps} snapshot
	 * file, or 0 if unavailable.
	 */
	default long getFileSizeBytes() {
		SnapshotHeader hdr = getHeader();
		return hdr != null ? hdr.fileSizeBytes() : 0L;
	}

	/**
	 * Returns immutable metadata descriptors for all node domains in this snapshot.
	 */
	default List<DomainMeta> getDomains() {
		return List.of();
	}

	/**
	 * Returns the immutable metadata descriptor for the named domain, or null if
	 * not found.
	 */
	default DomainMeta getDomainMeta(String domainName) {
		if (domainName == null) {
			return null;
		}
		for (DomainMeta d : getDomains()) {
			if (domainName.equals(d.name())) {
				return d;
			}
		}
		return null;
	}

	/**
	 * Returns the immutable metadata descriptor for the given numeric domain ID, or
	 * null if not found.
	 */
	default DomainMeta getDomainMeta(int domainId) {
		for (DomainMeta d : getDomains()) {
			if (d.domainId() == domainId) {
				return d;
			}
		}
		return null;
	}

	/**
	 * Returns immutable metadata descriptors for all Section 2.6 secondary indices
	 * in this snapshot.
	 */
	default List<IndexMeta> getSecondaryIndexMetas() {
		return List.of();
	}

	/**
	 * Returns the total count of relations stored in this snapshot.
	 */
	int getRelationCount();

	/**
	 * Returns the set of all relation names present in this snapshot.
	 */
	Set<String> getRelationNames();

	/**
	 * Returns the node count for a specific entity/domain type.
	 */
	long getNodeCount(String domainName);

	/**
	 * Returns the edge count for a specific relation.
	 */
	long getEdgeCount(String relationName);

	/**
	 * Obtains the off-heap {@link OffHeapSlice} for the given relation's target
	 * array.
	 */
	OffHeapSlice getRelationTargetsSegment(String relationName);

	/**
	 * Obtains the {@link RelationSnapshot} for the given relation.
	 */
	RelationSnapshot getRelationSnapshot(String relationName);

	/**
	 * Obtains the {@link RelationSnapshot} for the given 0-indexed physical
	 * relation ID without string allocation or map lookup.
	 */
	default RelationSnapshot getRelationSnapshot(int relationId) {
		if (relationId < 0) {
			return null;
		}
		Map<String, RelationSnapshot> all = getAllRelationSnapshots();
		if (all == null || all.isEmpty()) {
			return null;
		}
		boolean anyPositiveId = false;
		for (RelationSnapshot rel : all.values()) {
			if (rel != null) {
				int id = rel.getRelationId();
				if (id > 0) {
					anyPositiveId = true;
				}
				if (id == relationId) {
					return rel;
				}
			}
		}
		// Fallback to positional index only when relation IDs are unset (e.g., mocks
		// returning -1 or 0).
		if (!anyPositiveId) {
			int idx = 0;
			for (RelationSnapshot rel : all.values()) {
				if (idx++ == relationId) {
					return rel;
				}
			}
		}
		return null;
	}

	/**
	 * Returns the maximum node count across all domains and relations in this
	 * snapshot, or {@code 0} when the snapshot has no domains or relations.
	 */
	default int getMaxNodeCount() {
		int max = 0;
		List<DomainMeta> domains = getDomains();
		if (domains != null) {
			for (DomainMeta domain : domains) {
				if (domain != null && domain.nodeCount() > 0L) {
					max = Math.max(max, (int) Math.min(domain.nodeCount(), Integer.MAX_VALUE));
				}
			}
		}
		Map<String, RelationSnapshot> all = getAllRelationSnapshots();
		if (all != null) {
			for (RelationSnapshot rel : all.values()) {
				if (rel != null) {
					max = Math.max(max, Math.max(0, rel.getNodeCount()));
					if (rel.hasCsc()) {
						max = Math.max(max, Math.max(0, rel.getCscNodeCount()));
					}
				}
			}
		}
		return max;
	}

	/**
	 * Returns a map of all relation snapshots.
	 */
	Map<String, RelationSnapshot> getAllRelationSnapshots();

	/**
	 * Returns the set of all domain names present in this snapshot.
	 */
	Set<String> getDomainNames();

	/**
	 * Looks up a domain name by its numeric identifier.
	 * 
	 * @return the domain name, or null if not found
	 */
	String getDomainName(int domainId);

	/**
	 * Returns the source domain name for the given relation, or null if unknown.
	 */
	default String getRelationSourceDomainName(String relationName) {
		RelationSnapshot rel = getRelationSnapshot(relationName);
		if (rel != null && rel.getRelationId() >= 0) {
			return getDomainName(rel.getSrcDomainId());
		}
		return null;
	}

	/**
	 * Returns the target domain name for the given relation, or null if unknown.
	 */
	default String getRelationTargetDomainName(String relationName) {
		RelationSnapshot rel = getRelationSnapshot(relationName);
		if (rel != null && rel.getRelationId() >= 0) {
			return getDomainName(rel.getTgtDomainId());
		}
		return null;
	}

	/**
	 * Returns the list of attribute names defined for the given domain.
	 */
	default java.util.List<String> getDomainAttributeNames(String domainName) {
		return java.util.List.of();
	}

	/**
	 * Returns the off-heap {@link OffHeapSlice} for the given domain attribute.
	 */
	default OffHeapSlice getDomainAttributeSegment(String domainName, String attributeName) {
		return OffHeapSlice.NULL;
	}

	/**
	 * Returns the list of off-heap {@link OffHeapSlice}s for all attributes in the
	 * given domain.
	 */
	default java.util.List<OffHeapSlice> getDomainAttributeSegments(String domainName) {
		return java.util.List.of();
	}

	/**
	 * Reads a {@code DECIMAL64} ({@code 0x15} non-null or {@code 0x95} nullable)
	 * domain attribute value for {@code nodeId}, validating domain existence,
	 * {@code nodeId} bounds, attribute type, and nullable validity bitmap.
	 *
	 * @return the exact {@link Decimal64} with stored {@code (precision, scale)},
	 *         or {@code null} if nullable and NULL
	 */
	default Decimal64 getDomainAttributeDecimal64(String domainName, String attributeName, long nodeId) {
		throw new UnsupportedOperationException("getDomainAttributeDecimal64 not implemented by this snapshot");
	}

	/**
	 * Reads a {@code DECIMAL64} domain attribute value for {@code nodeId},
	 * additionally verifying that the snapshot's stored {@code (precision, scale)}
	 * matches {@code (expectedPrecision, expectedScale)}.
	 */
	default Decimal64 getDomainAttributeDecimal64(String domainName, String attributeName, long nodeId,
			int expectedPrecision, int expectedScale) {
		throw new UnsupportedOperationException("getDomainAttributeDecimal64 not implemented by this snapshot");
	}

	/**
	 * Returns the 0-indexed attribute index holding the primary key column for the
	 * given domain, or 0xFFFF if none.
	 */
	default int getDomainKeyAttrIndex(String domainName) {
		return 0xFFFF;
	}

	/**
	 * Returns the schema/metadata for a given domain, or null if not present.
	 */
	org.impulsegraph.api.schema.GraphSchema getSchema(String domainName);
	org.impulsegraph.api.stats.GraphStatistics getGraphStatistics();

	void enterQuery();
	void exitQuery();

	/**
	 * Returns the total off-heap memory footprint of this snapshot in bytes.
	 */
	long getOffHeapMemorySizeBytes();

	/**
	 * Returns the SHA-256 checksum hex string calculated over the snapshot
	 * sections.
	 */
	String getSha256Checksum();

	/**
	 * Returns the value for a custom metadata key, or null if not present.
	 */
	String getMetadata(String key);

	/**
	 * Returns an unmodifiable map of all custom metadata key-value pairs stored in
	 * this snapshot.
	 */
	Map<String, String> getMetadataMap();

	/**
	 * Returns the count of queries currently executing against this graph snapshot.
	 */
	default long getActiveQueryCount() {
		return 0;
	}

	/**
	 * Checks if all queries executing against this snapshot have drained (active
	 * count == 0).
	 */
	default boolean isDrained() {
		return getActiveQueryCount() == 0;
	}

	/**
	 * Awaits all in-flight queries executing against this snapshot to drain, up to
	 * the specified timeout.
	 *
	 * @return true if all queries drained; false if timeout expired
	 * @throws UnsupportedOperationException
	 *             if this snapshot implementation does not implement drain tracking
	 */
	default boolean awaitDrained(long timeout, java.util.concurrent.TimeUnit unit) throws InterruptedException {
		throw new UnsupportedOperationException("awaitDrained not implemented by " + getClass().getName());
	}

	/**
	 * Awaits all in-flight queries to drain and closes the underlying off-heap
	 * graph resources.
	 */
	default void drainAndClose(long timeout, java.util.concurrent.TimeUnit unit) throws InterruptedException {
		if (!awaitDrained(timeout, unit)) {
			throw new IllegalStateException("Timed out waiting for in-flight queries to drain before closing snapshot");
		}
		close();
	}

	/**
	 * Binds an explicit domain anchor context for initiating traversals.
	 */
	default org.impulsegraph.api.traversal.DomainView domain(String domainName) {
		return org.impulsegraph.api.spi.ImpulseEngineRegistry.getProvider().createDomainView(this, domainName, 0, -1L);
	}

	/**
	 * Traverses from a single scalar seed node ID on domain 0 (or default single
	 * domain).
	 */
	default org.impulsegraph.api.traversal.Traversal<org.impulsegraph.api.bitset.ImpulseBitSet> traverse(long seed) {
		Set<String> doms = getDomainNames();
		if (doms != null && doms.size() > 1) {
			throw new IllegalStateException(
					"Ambiguous traverse(long) on multi-domain snapshot; call snapshot.domain(\"<Domain>\").from(...)");
		}
		String dom = (doms != null && doms.size() == 1) ? doms.iterator().next() : "default";
		return domain(dom).from(seed);
	}

	/**
	 * Traverses from batch seed node IDs on domain 0 (or default single domain).
	 */
	default org.impulsegraph.api.traversal.Traversal<org.impulsegraph.api.bitset.ImpulseBitSet> traverse(
			long... seeds) {
		Set<String> doms = getDomainNames();
		if (doms != null && doms.size() > 1) {
			throw new IllegalStateException(
					"Ambiguous traverse(long...) on multi-domain snapshot; call snapshot.domain(\"<Domain>\").from(...)");
		}
		String dom = (doms != null && doms.size() == 1) ? doms.iterator().next() : "default";
		return domain(dom).from(seeds);
	}

	/**
	 * Wraps this physical snapshot in a logical
	 * {@link org.impulsegraph.api.context.GraphContext} for explicit-language query
	 * execution ({@code impCypher}, {@code impK}, {@code impLog},
	 * {@code impScheme}).
	 */
	default org.impulsegraph.api.context.GraphContext asContext() {
		return org.impulsegraph.api.context.GraphContext.of(this);
	}

	/**
	 * Prepares a parameterized graph query statement for repeated execution.
	 *
	 * @deprecated Since 0.11.0. Use
	 *             {@link org.impulsegraph.api.context.GraphContext}
	 *             ({@code impCypher}, {@code impK}, {@code impLog},
	 *             {@code impScheme}) instead.
	 */
	@Deprecated(since = "0.11.0")
	default org.impulsegraph.api.statement.ImpulseStatement prepare(String query) {
		return org.impulsegraph.api.spi.ImpulseEngineRegistry.getProvider().createStatement(this, query);
	}

	/**
	 * Convenience static method to load a snapshot from a file path using an
	 * automatic GC-managed Arena. WARNING: Intended for scripting and short-lived
	 * tools. Multi-GB snapshots in long-running processes should use explicitly
	 * managed Arenas to prevent virtual memory exhaustion.
	 */
	static ImpulseGraphSnapshot load(java.nio.file.Path path) {
		return org.impulsegraph.api.spi.ImpulseEngineRegistry.getProvider().loadSnapshot(path, OffHeapArena.ofAuto());
	}

	@Override
	void close();
}
