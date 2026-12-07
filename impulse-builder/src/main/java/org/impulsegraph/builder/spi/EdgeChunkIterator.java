package org.impulsegraph.builder.spi;

import org.impulsegraph.api.memory.OffHeapSlice;

/**
 * Zero-allocation chunk iterator for streaming graph edges.
 */
public interface EdgeChunkIterator extends AutoCloseable {

	/**
	 * Returns true if more edges remain in this stream.
	 */
	boolean hasNext();

	/**
	 * Populates the provided parallel off-heap memory slices with little-endian
	 * edge pairs.
	 *
	 * @param srcIds
	 *            slice receiving source node IDs formatted to the source domain's
	 *            primitive width (little-endian)
	 * @param tgtIds
	 *            slice receiving target node IDs formatted to the target domain's
	 *            primitive width (little-endian)
	 * @param limit
	 *            maximum number of edges to populate
	 * @return count of edges actually populated
	 */
	int nextChunk(OffHeapSlice srcIds, OffHeapSlice tgtIds, int limit);

	@Override
	default void close() throws Exception {
	}
}
