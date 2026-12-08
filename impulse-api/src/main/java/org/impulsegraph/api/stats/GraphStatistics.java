package org.impulsegraph.api.stats;

import java.util.Map;
import java.util.Objects;

/**
 * Immutable aggregator holding statistics across all relations and attributes
 * in a graph snapshot.
 */
public final class GraphStatistics {
	private final Map<String, RelationStatistics> relationStatsMap;
	private final Map<String, AttributeStatistics> attributeStatsMap;

	public GraphStatistics() {
		this.relationStatsMap = Map.of();
		this.attributeStatsMap = Map.of();
	}

	public GraphStatistics(Map<String, RelationStatistics> statsMap) {
		this.relationStatsMap = Map.copyOf(Objects.requireNonNull(statsMap, "statsMap must not be null"));
		this.attributeStatsMap = Map.of();
	}

	public GraphStatistics(Map<String, RelationStatistics> statsMap, Map<String, AttributeStatistics> attrMap) {
		this.relationStatsMap = Map.copyOf(Objects.requireNonNull(statsMap, "statsMap must not be null"));
		this.attributeStatsMap = Map.copyOf(Objects.requireNonNull(attrMap, "attrMap must not be null"));
	}

	public RelationStatistics getRelationStatistics(String relationName) {
		if (relationName == null)
			return null;
		return relationStatsMap.get(relationName);
	}

	public Map<String, RelationStatistics> getAllRelationStatistics() {
		return relationStatsMap;
	}

	public AttributeStatistics getAttributeStatistics(String attributeKey) {
		if (attributeKey == null)
			return null;
		AttributeStatistics stats = attributeStatsMap.get(attributeKey);
		if (stats != null)
			return stats;

		// Try case-insensitive or stripped lookup
		for (Map.Entry<String, AttributeStatistics> entry : attributeStatsMap.entrySet()) {
			if (entry.getKey().equalsIgnoreCase(attributeKey) || entry.getKey().endsWith("." + attributeKey)
					|| entry.getKey().endsWith("_" + attributeKey)) {
				return entry.getValue();
			}
		}
		return null;
	}

	public Map<String, AttributeStatistics> getAllAttributeStatistics() {
		return attributeStatsMap;
	}
}
