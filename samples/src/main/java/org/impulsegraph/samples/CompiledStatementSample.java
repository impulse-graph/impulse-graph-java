package org.impulsegraph.samples;

import org.impulsegraph.api.context.GraphContext;
import org.impulsegraph.api.context.QueryLanguage;
import org.impulsegraph.api.context.QueryParams;
import org.impulsegraph.api.context.QueryResult;
import org.impulsegraph.api.memory.OffHeapSlice;
import org.impulsegraph.api.statement.RowReader;
import org.impulsegraph.builder.api.CompressionScheme;
import org.impulsegraph.builder.api.DomainDefinition;
import org.impulsegraph.builder.api.PrimitiveWidth;
import org.impulsegraph.builder.api.RelationDefinition;
import org.impulsegraph.builder.api.SnapshotBuilder;
import org.impulsegraph.builder.api.Topology;
import org.impulsegraph.builder.spi.EdgeChunkIterator;
import org.impulsegraph.builder.spi.RelationDataSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * Demonstrates auto-cached, pinned explicit-language query execution via
 * {@link GraphContext}.
 */
public class CompiledStatementSample {

	public static void main(String[] args) throws Exception {
		Path snapshotFile = (args.length > 0 && Files.exists(Path.of(args[0])))
				? Path.of(args[0])
				: createSampleSnapshot();
		boolean deleteOnExit = args.length == 0 || !Files.exists(Path.of(args[0]));

		try (GraphContext ctx = GraphContext.open(snapshotFile)) {
			String cypher = """
					MATCH (c:Compound)-[:TREATS]->(d:Disease)
					WHERE c.id = $seed
					RETURN d
					""";

			// Pin critical query with matching parameter types so executions hit the pinned
			// plan without recompiling an ad-hoc duplicate
			ctx.pin(QueryLanguage.IMP_CYPHER, cypher, Map.of("$seed", "NODE"));

			// 1. Execute with seed 0 (hits pinned plan in proc cache)
			QueryResult r1 = ctx.impCypher(cypher, QueryParams.builder().bindNode("seed", 0L).build());
			try (RowReader rows = r1.rows()) {
				int count = 0;
				while (rows.next()) {
					long diseaseId = rows.getNodeId(0);
					System.out.printf("Row %d: Disease Node ID = %d%n", ++count, diseaseId);
				}
				if (count == 0) {
					throw new IllegalStateException("Expected non-empty disease matches for seed 0");
				}
				System.out.printf("Discovered %d matching disease(s) for seed 0.%n", count);
			}

			// 2. Re-execute with seed 5 (hits the same pinned plan; cachedPlanCount stays
			// 1)
			QueryResult r2 = ctx.impCypher(cypher, QueryParams.builder().bindNode("seed", 5L).build());
			if (r2.count() == 0) {
				throw new IllegalStateException("Expected non-empty disease matches for seed 5");
			}
			if (ctx.pinnedPlanCount() != 1 || ctx.cachedPlanCount() != 1) {
				throw new IllegalStateException("Expected pinned plan cache hit without duplicate ad-hoc entry: pinned="
						+ ctx.pinnedPlanCount() + ", cached=" + ctx.cachedPlanCount());
			}
			System.out.printf("Second execution (seed 5): %d result(s); pinnedPlans=%d, cachedPlans=%d.%n", r2.count(),
					ctx.pinnedPlanCount(), ctx.cachedPlanCount());
		} finally {
			if (deleteOnExit) {
				Files.deleteIfExists(snapshotFile);
			}
		}
	}

	private static Path createSampleSnapshot() throws IOException {
		Path temp = Files.createTempFile("impulse-compiled-stmt-sample-", ".imps");
		DomainDefinition compoundDomain = DomainDefinition.builder(6L).idWidth(PrimitiveWidth.UINT32).build();
		DomainDefinition diseaseDomain = DomainDefinition.builder(4L).idWidth(PrimitiveWidth.UINT32).build();

		// Compound 0 -> Disease 0, 2; Compound 5 -> Disease 1, 3
		List<long[]> edges = List.of(new long[]{0, 0}, new long[]{0, 2}, new long[]{5, 1}, new long[]{5, 3});
		RelationDataSource edgeSource = new RelationDataSource() {
			@Override
			public long getEdgeCount() {
				return edges.size();
			}

			@Override
			public EdgeChunkIterator getEdges() {
				return new EdgeChunkIterator() {
					private int idx = 0;

					@Override
					public boolean hasNext() {
						return idx < edges.size();
					}

					@Override
					public int nextChunk(OffHeapSlice srcIds, OffHeapSlice tgtIds, int limit) {
						int count = 0;
						while (idx < edges.size() && count < limit) {
							long[] e = edges.get(idx++);
							srcIds.setIntAtIndexLE(count, (int) e[0]);
							tgtIds.setIntAtIndexLE(count, (int) e[1]);
							count++;
						}
						return count;
					}
				};
			}
		};

		RelationDefinition treats = RelationDefinition.builder("Compound", "Disease")
				.addTopology(Topology.CSR, CompressionScheme.RAW).dataSource(edgeSource).build();

		SnapshotBuilder.create().withVersion((short) 11).addDomain("Compound", compoundDomain)
				.addDomain("Disease", diseaseDomain).addRelation("TREATS", treats)
				.addFooterMetadata("app", "CompiledStatementSample").writeTo(temp);
		return temp;
	}
}
