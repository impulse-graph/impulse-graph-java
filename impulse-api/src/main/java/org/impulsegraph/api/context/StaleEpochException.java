package org.impulsegraph.api.context;

/**
 * Thrown when an epoch-scoped handle (such as a {@link FrontierHandle}) from a
 * previous snapshot generation is bound against a {@link GraphContext} or
 * {@link GraphSession} executing on a different generation after a blue/green
 * swap.
 */
public final class StaleEpochException extends IllegalStateException {

	private final long handleGeneration;
	private final long activeGeneration;

	public StaleEpochException(long handleGeneration, long activeGeneration) {
		super("Stale frontier handle from epoch generation " + handleGeneration
				+ " cannot be used on active epoch generation " + activeGeneration
				+ "; use GraphContext.openSession() for multi-step frontier workflows");
		this.handleGeneration = handleGeneration;
		this.activeGeneration = activeGeneration;
	}

	public long handleGeneration() {
		return handleGeneration;
	}

	public long activeGeneration() {
		return activeGeneration;
	}
}
