package org.impulsegraph.vm;

import org.impulsegraph.api.ImpulseGraphSnapshot;
import org.impulsegraph.api.memory.OffHeapArena;
import org.impulsegraph.api.memory.OffHeapSlice;
import org.impulsegraph.storage.csr.GraphSnapshot;
import org.impulsegraph.storage.csr.ImpulseEngineMBean;
import org.impulsegraph.storage.csr.ImpulseHealthIndicator;
import org.impulsegraph.storage.csr.RelationSnapshot;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

public class EnterpriseInstrumentationUnitTest {

	@Test
	public void testEnterpriseJmxMBeanRegistration() {
		try (OffHeapArena arena = OffHeapArena.ofShared()) {
			OffHeapSlice offsets = TestSegmentHelper.allocateInts(arena, 0, 1, 1);
			OffHeapSlice targets = TestSegmentHelper.allocateInts(arena, 10);
			RelationSnapshot rel = new RelationSnapshot(arena, 2, 1, offsets, targets);
			ImpulseGraphSnapshot graph = new GraphSnapshot(arena, Map.of("userToGroup", rel));

			ImpulseEngineMBean mbean = new ImpulseEngineMBean((GraphSnapshot) graph);
			assertNotNull(mbean);
			assertEquals(1, mbean.getRelationCount());
			assertTrue(mbean.getOffHeapMemorySizeBytes() > 0);
		}
	}

	@Test
	public void testKubernetesHealthIndicator() {
		try (OffHeapArena arena = OffHeapArena.ofShared()) {
			ImpulseGraphSnapshot graph = new GraphSnapshot(arena, Map.of());
			ImpulseHealthIndicator indicator = new ImpulseHealthIndicator((GraphSnapshot) graph);

			ImpulseHealthIndicator.HealthReport report = indicator.getHealth();
			assertNotNull(report);
			assertEquals(ImpulseHealthIndicator.Status.UP, report.status());
			assertTrue((Boolean) report.details().get("snapshotLoaded"));
		}
	}
}
