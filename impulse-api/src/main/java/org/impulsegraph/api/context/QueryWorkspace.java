package org.impulsegraph.api.context;

/**
 * Optional caller-owned VM execution workspace handle allocated via
 * {@link GraphContext#allocateWorkspace()}.
 *
 * <p>
 * Passing a {@code QueryWorkspace} to
 * {@link GraphContext#execute(QueryLanguage, String, QueryParams, QueryWorkspace)}
 * bypasses the context's pooled workspace semaphore for deterministic memory
 * ownership and zero pool contention. A single {@code QueryWorkspace} instance
 * is <strong>not</strong> thread-safe and must only be used by one executing
 * query at a time.
 */
public interface QueryWorkspace extends AutoCloseable {

	/**
	 * Returns the domain cardinality capacity this workspace is currently sized
	 * for.
	 */
	int maxDomainCard();

	/**
	 * Resets transient workspace state for reuse.
	 */
	void reset();

	@Override
	void close();
}
