package org.impulsegraph.api.context;

import org.impulsegraph.api.bitset.ImpulseBitSet;

import java.util.Objects;

/**
 * Immutable, epoch-tagged frontier handle produced by
 * {@link QueryResult#toFrontier()}.
 *
 * <p>
 * Dense node IDs are local to a specific snapshot generation. Binding a
 * {@code FrontierHandle} to a {@link GraphContext} after a blue/green swap
 * fails fast with {@link StaleEpochException}. For multi-step frontier
 * pipelines, run inside {@link GraphContext#openSession()}.
 */
public record FrontierHandle(long epochGeneration, int domainId, ImpulseBitSet bitset) {

	public FrontierHandle {
		Objects.requireNonNull(bitset, "bitset must not be null");
		bitset = org.impulsegraph.api.bitset.OffHeapBitSet.heapCopy(bitset);
	}

	@Override
	public ImpulseBitSet bitset() {
		return org.impulsegraph.api.bitset.OffHeapBitSet.heapCopy(bitset);
	}

	public long cardinality() {
		return bitset.cardinality();
	}

	@Override
	public boolean equals(Object o) {
		if (this == o) {
			return true;
		}
		if (!(o instanceof FrontierHandle other)) {
			return false;
		}
		return epochGeneration == other.epochGeneration && domainId == other.domainId
				&& bitset.cardinality() == other.bitset.cardinality() && bitset.isSubsetOf(other.bitset);
	}

	@Override
	public int hashCode() {
		int h = Long.hashCode(epochGeneration);
		h = 31 * h + Integer.hashCode(domainId);
		int bh = 1;
		for (int u = bitset.nextSetBit(0); u >= 0; u = (u == Integer.MAX_VALUE) ? -1 : bitset.nextSetBit(u + 1)) {
			bh = 31 * bh + u;
		}
		return 31 * h + bh;
	}
}
