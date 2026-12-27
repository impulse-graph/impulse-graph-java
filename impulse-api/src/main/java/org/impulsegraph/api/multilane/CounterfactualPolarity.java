package org.impulsegraph.api.multilane;

/**
 * Polarity of an individual counterfactual lane in a batched multi-lane
 * execution ({@code N > 64}).
 */
public enum CounterfactualPolarity {
	/** Unperturbed baseline graph. */
	BASELINE,
	/**
	 * Subtractive / outage counterfactual: {@code edgeIds} are removed in this
	 * lane.
	 */
	NEGATIVE,
	/**
	 * Additive / hypothesis counterfactual: {@code edgeIds} are enabled from the
	 * candidate-gated pool.
	 */
	POSITIVE
}
