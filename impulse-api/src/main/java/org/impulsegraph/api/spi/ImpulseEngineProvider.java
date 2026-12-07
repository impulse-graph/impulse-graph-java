package org.impulsegraph.api.spi;

import org.impulsegraph.api.ImpulseGraphSnapshot;
import org.impulsegraph.api.memory.OffHeapArena;
import org.impulsegraph.api.statement.ImpulseStatement;
import org.impulsegraph.api.traversal.DomainView;

/**
 * Service Provider Interface (SPI) for instantiating execution engine
 * components.
 */
public interface ImpulseEngineProvider {

	/**
	 * Creates or obtains a domain view anchor for initiating fluent graph
	 * traversals.
	 *
	 * @param snapshot
	 *            the graph snapshot context
	 * @param domainName
	 *            domain name
	 * @param domainId
	 *            domain numeric identifier
	 * @param nodeCount
	 *            domain entity node count
	 * @return the domain view instance
	 */
	DomainView createDomainView(ImpulseGraphSnapshot snapshot, String domainName, int domainId, long nodeCount);

	/**
	 * Prepares a parameterized graph statement for repeated query execution.
	 *
	 * @param snapshot
	 *            the graph snapshot context
	 * @param query
	 *            the query text
	 * @return the compiled or prepared statement
	 */
	ImpulseStatement createStatement(ImpulseGraphSnapshot snapshot, String query);

	/**
	 * Loads a graph snapshot from a file path using the specified off-heap arena.
	 *
	 * @param path
	 *            the file path
	 * @param arena
	 *            the off-heap arena for memory allocation
	 * @return the loaded snapshot
	 */
	default ImpulseGraphSnapshot loadSnapshot(java.nio.file.Path path, OffHeapArena arena) {
		throw new UnsupportedOperationException("Not implemented by this engine provider");
	}

	/**
	 * Creates a managed {@link org.impulsegraph.api.context.GraphContext} backed by
	 * a snapshot loaded from {@code path}.
	 */
	default org.impulsegraph.api.context.GraphContext createContext(java.nio.file.Path path,
			org.impulsegraph.api.context.GraphContextConfig config) {
		throw new UnsupportedOperationException("Not implemented by this engine provider");
	}

	/**
	 * Creates a {@link org.impulsegraph.api.context.GraphContext} wrapping an
	 * existing {@link ImpulseGraphSnapshot}.
	 */
	default org.impulsegraph.api.context.GraphContext createContext(ImpulseGraphSnapshot snapshot, boolean ownsSnapshot,
			org.impulsegraph.api.context.GraphContextConfig config) {
		throw new UnsupportedOperationException("Not implemented by this engine provider");
	}
}
