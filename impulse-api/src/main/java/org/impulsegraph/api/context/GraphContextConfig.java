package org.impulsegraph.api.context;

import java.time.Duration;
import java.util.Objects;

/**
 * Immutable configuration for {@link GraphContext}.
 */
public record GraphContextConfig(int maxCachedPlans, int maxWorkspaces, Duration workspaceAcquireTimeout,
		SwapPolicy swapPolicy, Duration drainTimeout, long defaultGasLimit) {

	/**
	 * Policy governing proc-cache recompilation during a blue/green
	 * {@link GraphContext#swap(java.nio.file.Path)} transition.
	 */
	public enum SwapPolicy {
		/**
		 * Eagerly recompile all pinned plans before cutover (aborting the swap if any
		 * pinned plan fails); eagerly recompile unpinned ad-hoc plans and evict any
		 * ad-hoc plan whose referenced schema was removed.
		 */
		EAGER_STRICT,
		/**
		 * Eagerly recompile all pinned and ad-hoc cached plans before cutover; abort
		 * the swap if any cached plan fails to recompile.
		 */
		EAGER_ALL_STRICT,
		/**
		 * Eagerly recompile pinned plans (aborting on failure) and evict all unpinned
		 * ad-hoc plans so they recompile lazily on first hit in the new epoch.
		 */
		LAZY_EVICT
	}

	public static final int DEFAULT_MAX_CACHED_PLANS = 1024;
	public static final Duration DEFAULT_WORKSPACE_ACQUIRE_TIMEOUT = Duration.ofSeconds(5);
	public static final Duration DEFAULT_DRAIN_TIMEOUT = Duration.ofSeconds(30);
	public static final long DEFAULT_GAS_LIMIT = 100_000L;

	public GraphContextConfig {
		if (maxCachedPlans < 0) {
			throw new IllegalArgumentException("maxCachedPlans must be >= 0, got " + maxCachedPlans);
		}
		if (maxWorkspaces <= 0) {
			throw new IllegalArgumentException("maxWorkspaces must be > 0, got " + maxWorkspaces);
		}
		Objects.requireNonNull(workspaceAcquireTimeout, "workspaceAcquireTimeout must not be null");
		if (workspaceAcquireTimeout.isNegative()) {
			throw new IllegalArgumentException("workspaceAcquireTimeout must be >= 0");
		}
		Objects.requireNonNull(swapPolicy, "swapPolicy must not be null");
		Objects.requireNonNull(drainTimeout, "drainTimeout must not be null");
		if (drainTimeout.isNegative()) {
			throw new IllegalArgumentException("drainTimeout must be >= 0");
		}
		if (defaultGasLimit <= 0L) {
			throw new IllegalArgumentException("defaultGasLimit must be > 0, got " + defaultGasLimit);
		}
	}

	public static GraphContextConfig defaults() {
		int defaultWorkspaces = Math.max(4, Runtime.getRuntime().availableProcessors() * 2);
		return new GraphContextConfig(DEFAULT_MAX_CACHED_PLANS, defaultWorkspaces, DEFAULT_WORKSPACE_ACQUIRE_TIMEOUT,
				SwapPolicy.EAGER_STRICT, DEFAULT_DRAIN_TIMEOUT, DEFAULT_GAS_LIMIT);
	}

	public static Builder builder() {
		return new Builder(defaults());
	}

	public static final class Builder {
		private int maxCachedPlans;
		private int maxWorkspaces;
		private Duration workspaceAcquireTimeout;
		private SwapPolicy swapPolicy;
		private Duration drainTimeout;
		private long defaultGasLimit;

		private Builder(GraphContextConfig base) {
			this.maxCachedPlans = base.maxCachedPlans;
			this.maxWorkspaces = base.maxWorkspaces;
			this.workspaceAcquireTimeout = base.workspaceAcquireTimeout;
			this.swapPolicy = base.swapPolicy;
			this.drainTimeout = base.drainTimeout;
			this.defaultGasLimit = base.defaultGasLimit;
		}

		public Builder maxCachedPlans(int maxCachedPlans) {
			this.maxCachedPlans = maxCachedPlans;
			return this;
		}

		public Builder maxWorkspaces(int maxWorkspaces) {
			this.maxWorkspaces = maxWorkspaces;
			return this;
		}

		public Builder workspaceAcquireTimeout(Duration timeout) {
			this.workspaceAcquireTimeout = timeout;
			return this;
		}

		public Builder swapPolicy(SwapPolicy swapPolicy) {
			this.swapPolicy = swapPolicy;
			return this;
		}

		public Builder drainTimeout(Duration drainTimeout) {
			this.drainTimeout = drainTimeout;
			return this;
		}

		public Builder defaultGasLimit(long defaultGasLimit) {
			this.defaultGasLimit = defaultGasLimit;
			return this;
		}

		public GraphContextConfig build() {
			return new GraphContextConfig(maxCachedPlans, maxWorkspaces, workspaceAcquireTimeout, swapPolicy,
					drainTimeout, defaultGasLimit);
		}
	}
}
