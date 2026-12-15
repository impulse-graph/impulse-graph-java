package org.impulsegraph.api.multilane;

import java.util.Objects;

/**
 * Specification for a single lane in an {@code N}-lane (including {@code N > 64}) counterfactual batch.
 */
public record CounterfactualLaneSpec(
        CounterfactualPolarity polarity,
        long[] seedNodes,
        long[] edgeIds,
        String label) {

    public CounterfactualLaneSpec {
        Objects.requireNonNull(polarity, "polarity must not be null");
        seedNodes = (seedNodes == null) ? new long[0] : seedNodes.clone();
        edgeIds = (edgeIds == null) ? new long[0] : edgeIds.clone();
        label = (label == null) ? "" : label;
    }

    public static CounterfactualLaneSpec baseline(String label) {
        return new CounterfactualLaneSpec(CounterfactualPolarity.BASELINE, null, null, label);
    }

    public static CounterfactualLaneSpec negative(long[] trippedEdgeIds, String label) {
        return new CounterfactualLaneSpec(CounterfactualPolarity.NEGATIVE, null, trippedEdgeIds, label);
    }

    public static CounterfactualLaneSpec positive(long[] enabledCandidateEdgeIds, String label) {
        return new CounterfactualLaneSpec(CounterfactualPolarity.POSITIVE, null, enabledCandidateEdgeIds, label);
    }
}
