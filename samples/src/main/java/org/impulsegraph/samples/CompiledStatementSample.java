package org.impulsegraph.samples;

import org.impulsegraph.api.context.GraphContext;
import org.impulsegraph.api.context.QueryLanguage;
import org.impulsegraph.api.context.QueryParams;
import org.impulsegraph.api.context.QueryResult;
import org.impulsegraph.api.statement.RowReader;

import java.nio.file.Path;

/**
 * Demonstrates auto-cached explicit-language query execution via
 * {@link GraphContext} (replacing deprecated {@code snap.prepare(...)}).
 */
public class CompiledStatementSample {

	public static void main(String[] args) throws Exception {
		Path snapshotFile = Path.of("datasets/hetionet.imps");

		try (GraphContext ctx = GraphContext.open(snapshotFile)) {
			String cypher = """
					MATCH (c:Compound)-[:TREATS]->(d:Disease)
					WHERE c.id = $seed
					RETURN d
					""";

			// Pin critical query so blue/green swaps fail fast if schema changes
			ctx.pin(QueryLanguage.IMP_CYPHER, cypher);

			// 1. Execute with seed 0 (hits proc cache)
			QueryResult r1 = ctx.impCypher(cypher, QueryParams.builder().bindNode("seed", 0L).build());
			try (RowReader rows = r1.rows()) {
				int count = 0;
				while (rows.next()) {
					long diseaseId = rows.getNodeId(0);
					System.out.printf("Row %d: Disease Node ID = %d%n", ++count, diseaseId);
				}
				System.out.printf("Discovered %d matching diseases.%n", count);
			}

			// 2. Re-execute with seed 5 (lock-free proc-cache hit, no recompilation)
			QueryResult r2 = ctx.impCypher(cypher, QueryParams.builder().bindNode("seed", 5L).build());
			System.out.printf("Second query execution results count: %d%n", r2.count());
		}
	}
}
