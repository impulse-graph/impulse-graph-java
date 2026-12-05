package org.impulsegraph.api.context;

import java.time.Duration;

/**
 * Thrown when a {@link GraphContext}'s bounded workspace bulkhead cannot grant
 * an execution permit within
 * {@link GraphContextConfig#workspaceAcquireTimeout()}.
 */
public final class WorkspaceAcquireTimeoutException extends RuntimeException {

	private final Duration timeout;
	private final int maxWorkspaces;

	public WorkspaceAcquireTimeoutException(Duration timeout, int maxWorkspaces) {
		super("Timed out after " + timeout + " waiting to acquire a VM workspace (maxWorkspaces=" + maxWorkspaces
				+ ")");
		this.timeout = timeout;
		this.maxWorkspaces = maxWorkspaces;
	}

	public Duration timeout() {
		return timeout;
	}

	public int maxWorkspaces() {
		return maxWorkspaces;
	}
}
