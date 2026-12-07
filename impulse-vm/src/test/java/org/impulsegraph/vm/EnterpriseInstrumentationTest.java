package org.impulsegraph.vm;
import org.impulsegraph.api.ImpulseGraphSnapshot;

import org.impulsegraph.storage.csr.GraphSnapshot;
import org.impulsegraph.storage.csr.RelationSnapshot;

import org.impulsegraph.api.ArgType;
import org.impulsegraph.api.ImpulseGraphQuery;
import org.impulsegraph.api.ReturnType;
import org.impulsegraph.api.metrics.ImpulseMetricsRegistry;
import org.impulsegraph.api.metrics.PrometheusMetricsExporter;
import org.impulsegraph.storage.csr.GraphSnapshot;
import org.impulsegraph.storage.csr.ImpulseEngineMBean;
import org.impulsegraph.storage.csr.ImpulseHealthIndicator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import org.impulsegraph.api.memory.OffHeapArena;
import org.impulsegraph.api.memory.OffHeapSlice;
import org.impulsegraph.api.bitset.ImpulseBitSet;
import org.impulsegraph.api.bitset.OffHeapBitSet;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

public class EnterpriseInstrumentationTest {

	@AfterEach
	public void resetMetrics() {
		ImpulseMetricsRegistry.resetToNoop();
	}

	@Test
	public void testZeroOverheadNoopRegistryDefault() {
		try (OffHeapArena arena = OffHeapArena.ofShared()) {
			ImpulseGraphSnapshot graph = new GraphSnapshot(arena, Map.of());
			ImpulseGraphQuery<ImpulseBitSet> query = ImpulseGraphQuery.<ImpulseBitSet>builder()
					.input("USER", ArgType.SINGLE_NODE).collect(ReturnType.ROARING_BITSET);

			// Execute query with default NOOP registry (zero overhead, pure JIT inlined)
			ImpulseBitSet result = query.execute(graph, new long[0]);
			assertNotNull(result);
			assertSame(ImpulseMetricsRegistry.NoopMetricsRegistry.INSTANCE, ImpulseMetricsRegistry.getInstance());
		}
	}

	@Test
	public void testOptInPrometheusMetricsExporter() {
		PrometheusMetricsExporter exporter = PrometheusMetricsExporter.enable();

		try (OffHeapArena arena = OffHeapArena.ofShared()) {
			OffHeapSlice offsets = TestSegmentHelper.allocateInts(arena, 0, 1, 1);
			OffHeapSlice targets = TestSegmentHelper.allocateInts(arena, 10);
			RelationSnapshot rel = new org.impulsegraph.storage.csr.RelationSnapshot(arena, 2, 1, offsets, targets);
			ImpulseGraphSnapshot graph = new GraphSnapshot(arena, Map.of("userToGroup", rel));

			ImpulseGraphQuery<ImpulseBitSet> query = ImpulseGraphQuery.<ImpulseBitSet>builder()
					.input("USER", ArgType.SINGLE_NODE).walkEdge("userToGroup").collect(ReturnType.ROARING_BITSET);

			// Execute query to record metrics
			query.execute(graph, 0);
			ImpulseMetricsRegistry.getInstance().recordSnapshotSwap();

			String metricsScrape = exporter.scrapeMetrics();
			assertNotNull(metricsScrape);
			assertTrue(metricsScrape.contains("impulse_query_execution_seconds_bucket"));
			assertTrue(metricsScrape.contains("impulse_memory_offheap_bytes"));
			assertTrue(metricsScrape.contains("impulse_query_cache_requests_total"));
			assertTrue(metricsScrape.contains("impulse_snapshot_swaps_total 1"));
		}
	}

	@Test
	public void testEnterpriseJmxMBeanRegistration() {
		try (OffHeapArena arena = OffHeapArena.ofShared()) {
			OffHeapSlice offsets = TestSegmentHelper.allocateInts(arena, 0, 1, 1);
			OffHeapSlice targets = TestSegmentHelper.allocateInts(arena, 10);
			RelationSnapshot rel = new org.impulsegraph.storage.csr.RelationSnapshot(arena, 2, 1, offsets, targets);
			ImpulseGraphSnapshot graph = new GraphSnapshot(arena, Map.of("userToGroup", rel));

			ImpulseEngineMBean mbean = new ImpulseEngineMBean((org.impulsegraph.storage.csr.GraphSnapshot) graph);
			assertNotNull(mbean);
			assertEquals(1, mbean.getRelationCount());
			assertTrue(mbean.getOffHeapMemorySizeBytes() > 0);
		}
	}

	@Test
	public void testKubernetesHealthIndicator() {
		try (OffHeapArena arena = OffHeapArena.ofShared()) {
			ImpulseGraphSnapshot graph = new GraphSnapshot(arena, Map.of());
			ImpulseHealthIndicator indicator = new ImpulseHealthIndicator(
					(org.impulsegraph.storage.csr.GraphSnapshot) graph);

			ImpulseHealthIndicator.HealthReport report = indicator.getHealth();
			assertNotNull(report);
			assertEquals(ImpulseHealthIndicator.Status.UP, report.status());
			assertTrue((Boolean) report.details().get("snapshotLoaded"));
		}
	}
}
