package org.impulsegraph.builder;

import org.impulsegraph.api.memory.OffHeapSlice;
import org.impulsegraph.builder.spi.EdgeChunkIterator;
import org.impulsegraph.builder.spi.RelationDataSource;

import java.util.List;

/**
 * Convenient test edge source backed by in-memory edge pairs.
 */
public final class SimpleEdgeSource implements RelationDataSource {

	public record Edge(long src, long tgt) {
	}

	private final List<Edge> edges;

	public SimpleEdgeSource(List<Edge> edges) {
		this.edges = List.copyOf(edges);
	}

	@Override
	public long getEdgeCount() {
		return edges.size();
	}

	@Override
	public EdgeChunkIterator getEdges() {
		return new EdgeChunkIterator() {
			private int index = 0;

			@Override
			public boolean hasNext() {
				return index < edges.size();
			}

			@Override
			public int nextChunk(OffHeapSlice srcIds, OffHeapSlice tgtIds, int limit) {
				int count = 0;
				int sWidth = limit > 0 ? (int) (srcIds.byteSize() / limit) : 4;
				int tWidth = limit > 0 ? (int) (tgtIds.byteSize() / limit) : 4;
				while (index < edges.size() && count < limit) {
					Edge e = edges.get(index++);
					srcIds.writeUnsignedWidthLE(count, sWidth, e.src());
					tgtIds.writeUnsignedWidthLE(count, tWidth, e.tgt());
					count++;
				}
				return count;
			}
		};
	}
}
