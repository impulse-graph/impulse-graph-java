package org.impulsegraph.samples;

import org.impulsegraph.api.ImpulseGraphSnapshot;
import org.impulsegraph.api.context.GraphContext;
import org.impulsegraph.api.context.QueryParams;
import org.impulsegraph.api.context.QueryResult;
import org.impulsegraph.api.memory.OffHeapArena;
import org.impulsegraph.api.memory.OffHeapSlice;
import org.impulsegraph.builder.api.CompressionScheme;
import org.impulsegraph.builder.api.DomainDefinition;
import org.impulsegraph.builder.api.PrimitiveWidth;
import org.impulsegraph.builder.api.RelationDefinition;
import org.impulsegraph.builder.api.SnapshotBuilder;
import org.impulsegraph.builder.api.Topology;
import org.impulsegraph.builder.spi.EdgeChunkIterator;
import org.impulsegraph.builder.spi.RelationDataSource;
import org.impulsegraph.storage.csr.BinarySnapshotLoader;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Demonstrates building an immutable v0.11 {@code .imps} graph snapshot using
 * the streaming {@link SnapshotBuilder} API with {@link OffHeapSlice} chunks,
 * then verifying it via both {@link BinarySnapshotLoader} and
 * {@link GraphContext}.
 */
public class SnapshotBuilderSample {

	public static void main(String[] args) throws Exception {
		boolean deleteOnExit = args.length == 0;
		Path targetSnapshot = deleteOnExit
				? Files.createTempFile("impulse-snapshot-builder-sample-", ".imps")
				: Path.of(args[0]);
		if (targetSnapshot.getParent() != null) {
			Files.createDirectories(targetSnapshot.getParent());
		}

		try {
			// 1. Define Domains (independent 0-indexed dense ID spaces)
			DomainDefinition userDomain = DomainDefinition.builder(5L).idWidth(PrimitiveWidth.UINT32).build();
			DomainDefinition groupDomain = DomainDefinition.builder(15L).idWidth(PrimitiveWidth.UINT32).build();

			// 2. Define Edges (User 0 -> Group 10, User 1 -> Group 10, User 0 -> Group 12)
			List<long[]> edges = List.of(new long[]{0, 10}, new long[]{0, 12}, new long[]{1, 10});

			RelationDataSource edgeSource = new RelationDataSource() {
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
							while (index < edges.size() && count < limit) {
								long[] e = edges.get(index++);
								srcIds.setIntAtIndexLE(count, (int) e[0]);
								tgtIds.setIntAtIndexLE(count, (int) e[1]);
								count++;
							}
							return count;
						}
					};
				}
			};

			RelationDefinition userToGroup = RelationDefinition.builder("User", "Group")
					.addTopology(Topology.CSR, CompressionScheme.RAW).addTopology(Topology.CSC, CompressionScheme.RAW)
					.dataSource(edgeSource).build();

			// 3. Build and stream a v0.11 snapshot directly to disk
			SnapshotBuilder.create().withVersion((short) 11).addDomain("User", userDomain)
					.addDomain("Group", groupDomain).addRelation("userToGroup", userToGroup)
					.addFooterMetadata("app", "SnapshotBuilderSample").writeTo(targetSnapshot);

			System.out.printf("Binary snapshot v0.11 written to %s (%d bytes).%n", targetSnapshot,
					Files.size(targetSnapshot));

			// 4. Load back off-heap via OffHeapArena and verify fluent traversal
			try (OffHeapArena arena = OffHeapArena.ofShared()) {
				BinarySnapshotLoader.LoadedSnapshot loaded = BinarySnapshotLoader.loadSnapshot(targetSnapshot, arena,
						true);
				ImpulseGraphSnapshot snap = loaded.getGraph();
				List<Long> user0Targets = snap.domain("User").from(0).out("userToGroup").toList();
				if (loaded.version() != 11 || user0Targets.size() != 2) {
					throw new IllegalStateException("Unexpected snapshot verification result: version="
							+ loaded.version() + ", targets=" + user0Targets);
				}
				System.out.printf("Loaded verified v%d snapshot: %d relation(s), User 0 targets=%s%n", loaded.version(),
						snap.getRelationCount(), user0Targets);
			}

			// 5. Open and verify via GraphContext (openCypher over the generated snapshot)
			try (GraphContext ctx = GraphContext.open(targetSnapshot)) {
				QueryResult result = ctx.impCypher(
						"MATCH (u:User)-[:userToGroup]->(g:Group) WHERE u.id = $seed RETURN g",
						QueryParams.builder().bindNode("seed", 0L).build());
				if (result.count() != 2L) {
					throw new IllegalStateException("Expected 2 groups for User 0, got " + result.count());
				}
				System.out.printf("GraphContext verified: %d relation(s), User 0 matched %d group(s).%n",
						ctx.relationNames().size(), result.count());
			}
		} finally {
			if (deleteOnExit) {
				Files.deleteIfExists(targetSnapshot);
			}
		}
	}
}
