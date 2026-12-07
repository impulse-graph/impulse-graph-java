package org.impulsegraph.compiler.e2e;

import org.impulsegraph.api.ImpulseGraphSnapshot;
import org.impulsegraph.api.context.GraphContext;
import org.impulsegraph.api.context.QueryParams;
import org.impulsegraph.api.context.QueryResult;
import org.impulsegraph.api.memory.OffHeapArena;
import org.impulsegraph.api.metrics.ImpulseMetricsRegistry;
import org.impulsegraph.api.metrics.PrometheusMetricsExporter;
import org.impulsegraph.storage.csr.RelationSnapshot;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.*;

class VirtualThreadPoolAndMetricsTest {

	@AfterEach
	void cleanup() {
		ImpulseMetricsRegistry.resetToNoop();
	}

	@Test
	void graphContextCacheHitsMissesAndOffHeapPreserved() throws Exception {
		PrometheusMetricsExporter exporter = PrometheusMetricsExporter.enable();
		exporter.setOffHeapMemoryBytes(1_234_567L);

		String scm = "(query (param $u (id \"Node\")) "
				+ "(let ((f0 (seed \"Node\" $u)) (f1 (walk :fwd \"testRel\" f0))) "
				+ "(collect :scalar \"c\" (cardinality f1))))";

		try (OffHeapArena arena = OffHeapArena.ofShared()) {
			RelationSnapshot rel = new RelationSnapshot(arena, 3, 3, new int[]{0, 2, 3, 3}, new int[]{1, 2, 2});
			ImpulseGraphSnapshot snap = E2eTestHelper.snapshotWithDomain(arena, "Node", 3L, Map.of("testRel", rel));

			try (GraphContext ctx = GraphContext.of(snap)) {
				QueryParams params = QueryParams.builder().bindNode("u", 0L).build();
				for (int i = 0; i < 10; i++) {
					QueryResult res = ctx.impScheme(scm, params);
					assertEquals(2L, res.count());
				}

				assertEquals(1L, exporter.getCacheMisses());
				assertEquals(9L, exporter.getCacheHits());
				assertEquals(1_234_567L, exporter.getOffHeapMemoryBytes());

				String scraped = exporter.scrapeMetrics();
				assertTrue(scraped.contains("impulse_query_compile_seconds_count 1\n"), scraped);
				assertTrue(scraped.contains("impulse_query_execution_seconds_count 10\n"), scraped);
				assertTrue(scraped.contains("impulse_query_execution_seconds_bucket{le=\"0.05000\"}"), scraped);
				assertTrue(scraped.contains("impulse_query_execution_seconds_bucket{le=\"0.25000\"}"), scraped);
				assertTrue(scraped.contains("impulse_query_errors_total{stage=\"compile\"} 0\n"), scraped);
				assertTrue(scraped.contains("impulse_query_errors_total{stage=\"execute\"} 0\n"), scraped);
				assertTrue(scraped.contains("impulse_memory_direct_used_bytes "), scraped);
				assertTrue(scraped.contains("impulse_memory_direct_capacity_bytes "), scraped);

				// Virtual thread concurrency safety check
				try (var exec = Executors.newVirtualThreadPerTaskExecutor()) {
					List<Future<Long>> futures = new ArrayList<>();
					for (int t = 0; t < 16; t++) {
						futures.add(exec.submit(() -> ctx.impScheme(scm, params).count()));
					}
					for (Future<Long> f : futures) {
						assertEquals(2L, f.get());
					}
				}
			}
		}
	}
}
