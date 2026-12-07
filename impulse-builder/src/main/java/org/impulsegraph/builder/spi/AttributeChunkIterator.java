package org.impulsegraph.builder.spi;

import org.impulsegraph.api.memory.OffHeapSlice;

/**
 * Zero-allocation chunk iterator for streaming attribute values directly into
 * vector-aligned off-heap memory slices.
 */
public interface AttributeChunkIterator {

	/**
	 * Returns true if more attribute values remain to be streamed.
	 */
	boolean hasNext();

	/**
	 * Writes up to {@code limit} non-null values (little-endian) into the provided
	 * off-heap {@link OffHeapSlice}.
	 *
	 * @param destination
	 *            vector-aligned off-heap memory slice
	 * @param limit
	 *            maximum number of values to write
	 * @return number of values actually populated
	 */
	int nextChunk(OffHeapSlice destination, int limit);

	/**
	 * Writes up to {@code limit} values (little-endian) into {@code destination}
	 * and records per-element validity in {@code validityBits[0 .. count - 1]}
	 * ({@code true} = valid value, {@code false} = NULL).
	 *
	 * <p>
	 * Iterators backing {@link org.impulsegraph.builder.api.Nullability#NULLABLE}
	 * attributes MUST override this method so validity bitmaps reflect real null
	 * flags rather than fabricated all-valid masks.
	 *
	 * @param destination
	 *            vector-aligned off-heap memory slice
	 * @param validityBits
	 *            pre-cleared boolean array of length at least {@code limit}
	 * @param limit
	 *            maximum number of values to write
	 * @return number of values actually populated
	 */
	default int nextChunk(OffHeapSlice destination, boolean[] validityBits, int limit) {
		throw new UnsupportedOperationException(
				"AttributeChunkIterator for a NULLABLE attribute must override nextChunk(OffHeapSlice, boolean[], int) to supply explicit validity bits");
	}
}
