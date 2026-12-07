package org.impulsegraph.vm.provider;

import org.impulsegraph.api.ImpulseGraphSnapshot;
import org.impulsegraph.api.context.GraphContext;
import org.impulsegraph.api.context.GraphContextConfig;
import org.impulsegraph.api.spi.ImpulseEngineProvider;
import org.impulsegraph.api.statement.ImpulseStatement;
import org.impulsegraph.api.traversal.DomainView;
import org.impulsegraph.vm.context.GraphContextImpl;
import org.impulsegraph.vm.statement.ImpulseStatementImpl;
import org.impulsegraph.vm.traversal.DefaultDomainView;

/**
 * Default VM execution engine provider implementation registered via
 * ServiceLoader.
 */
public class DefaultImpulseEngineProvider implements ImpulseEngineProvider {

	@Override
	public DomainView createDomainView(ImpulseGraphSnapshot snapshot, String domainName, int domainId, long nodeCount) {
		return DefaultDomainView.getOrCreate(snapshot, domainName, domainId, nodeCount);
	}

	@Override
	public ImpulseStatement createStatement(ImpulseGraphSnapshot snapshot, String query) {
		return new ImpulseStatementImpl(snapshot, query);
	}

	@Override
	public ImpulseGraphSnapshot loadSnapshot(java.nio.file.Path path, org.impulsegraph.api.memory.OffHeapArena arena) {
		try {
			return org.impulsegraph.storage.csr.BinarySnapshotLoader.loadSnapshot(path, arena).graph();
		} catch (java.io.IOException e) {
			throw new java.io.UncheckedIOException(e);
		}
	}

	@Override
	public GraphContext createContext(java.nio.file.Path path, GraphContextConfig config) {
		return GraphContextImpl.open(path, config);
	}

	@Override
	public GraphContext createContext(ImpulseGraphSnapshot snapshot, boolean ownsSnapshot, GraphContextConfig config) {
		return GraphContextImpl.wrap(snapshot, ownsSnapshot, config);
	}
}
