package org.impulsegraph.vm.context;

import org.impulsegraph.api.context.QueryWorkspace;
import org.impulsegraph.vm.ImpulseWorkspace;

/**
 * Caller-owned {@link QueryWorkspace} wrapper around an
 * {@link ImpulseWorkspace}.
 */
final class QueryWorkspaceImpl implements QueryWorkspace {

	private ImpulseWorkspace workspace;
	private volatile boolean closed = false;
	private final java.util.concurrent.atomic.AtomicBoolean inUse = new java.util.concurrent.atomic.AtomicBoolean(
			false);

	QueryWorkspaceImpl(int maxDomainCard) {
		this.workspace = new ImpulseWorkspace(Math.max(64, maxDomainCard));
	}

	ImpulseWorkspace unwrapFor(int requiredMaxDomainCard) {
		if (closed) {
			throw new IllegalStateException("QueryWorkspace is already closed");
		}
		if (workspace.maxDomainCard < requiredMaxDomainCard) {
			workspace = new ImpulseWorkspace(requiredMaxDomainCard);
		}
		return workspace;
	}

	boolean tryAcquireUse() {
		return inUse.compareAndSet(false, true);
	}

	void releaseUse() {
		inUse.set(false);
	}

	@Override
	public int maxDomainCard() {
		return workspace != null ? workspace.maxDomainCard : 0;
	}

	@Override
	public void reset() {
		if (!closed && workspace != null) {
			workspace.resetAllWithBindings();
		}
	}

	@Override
	public void close() {
		if (!closed) {
			closed = true;
			if (workspace != null) {
				workspace.resetAllWithBindings();
				workspace = null;
			}
		}
	}
}
