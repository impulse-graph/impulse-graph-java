package org.impulsegraph.vm.context;

import java.util.concurrent.atomic.AtomicInteger;
import org.impulsegraph.api.context.QueryWorkspace;
import org.impulsegraph.vm.ImpulseWorkspace;

/**
 * Caller-owned {@link QueryWorkspace} wrapper around an
 * {@link ImpulseWorkspace} with an atomic 3-state concurrency guard
 * ({@code IDLE | IN_USE | CLOSED}).
 */
final class QueryWorkspaceImpl implements QueryWorkspace {

	private static final int STATE_IDLE = 0;
	private static final int STATE_IN_USE = 1;
	private static final int STATE_CLOSED = 2;

	private volatile ImpulseWorkspace workspace;
	private final AtomicInteger state = new AtomicInteger(STATE_IDLE);

	QueryWorkspaceImpl(int maxDomainCard) {
		this.workspace = new ImpulseWorkspace(Math.max(64, maxDomainCard));
	}

	/**
	 * Atomically transitions {@code IDLE -> IN_USE} and returns the underlying
	 * {@link ImpulseWorkspace}, growing it if needed. Throws
	 * {@link IllegalStateException} if already closed or concurrently in use.
	 */
	ImpulseWorkspace acquireFor(int requiredMaxDomainCard) {
		int cur = state.compareAndExchange(STATE_IDLE, STATE_IN_USE);
		if (cur == STATE_CLOSED) {
			throw new IllegalStateException("QueryWorkspace is already closed");
		}
		if (cur == STATE_IN_USE) {
			throw new IllegalStateException(
					"QueryWorkspace is already in use by another concurrent query; allocate one workspace per thread");
		}
		ImpulseWorkspace ws = this.workspace;
		if (ws == null) {
			state.set(STATE_CLOSED);
			throw new IllegalStateException("QueryWorkspace is already closed");
		}
		if (ws.maxDomainCard < requiredMaxDomainCard) {
			ws = new ImpulseWorkspace(requiredMaxDomainCard);
			this.workspace = ws;
		}
		return ws;
	}

	boolean tryAcquireUse() {
		return state.compareAndSet(STATE_IDLE, STATE_IN_USE);
	}

	ImpulseWorkspace unwrapFor(int requiredMaxDomainCard) {
		if (state.get() == STATE_CLOSED) {
			throw new IllegalStateException("QueryWorkspace is already closed");
		}
		ImpulseWorkspace ws = this.workspace;
		if (ws == null) {
			throw new IllegalStateException("QueryWorkspace is already closed");
		}
		if (ws.maxDomainCard < requiredMaxDomainCard) {
			ws = new ImpulseWorkspace(requiredMaxDomainCard);
			this.workspace = ws;
		}
		return ws;
	}

	void releaseUse() {
		state.compareAndSet(STATE_IN_USE, STATE_IDLE);
	}

	@Override
	public int maxDomainCard() {
		ImpulseWorkspace ws = this.workspace;
		return (ws != null && state.get() != STATE_CLOSED) ? ws.maxDomainCard : 0;
	}

	@Override
	public void reset() {
		int cur = state.compareAndExchange(STATE_IDLE, STATE_IN_USE);
		if (cur == STATE_CLOSED) {
			return;
		}
		if (cur == STATE_IN_USE) {
			throw new IllegalStateException("Cannot reset() QueryWorkspace while a query is executing on it");
		}
		try {
			ImpulseWorkspace ws = this.workspace;
			if (ws != null) {
				ws.resetAllWithBindings();
			}
		} finally {
			state.compareAndSet(STATE_IN_USE, STATE_IDLE);
		}
	}

	@Override
	public void close() {
		int cur = state.compareAndExchange(STATE_IDLE, STATE_CLOSED);
		if (cur == STATE_CLOSED) {
			return;
		}
		if (cur == STATE_IN_USE) {
			throw new IllegalStateException("Cannot close() QueryWorkspace while a query is executing on it");
		}
		ImpulseWorkspace ws = this.workspace;
		this.workspace = null;
		if (ws != null) {
			ws.resetAllWithBindings();
		}
	}
}
