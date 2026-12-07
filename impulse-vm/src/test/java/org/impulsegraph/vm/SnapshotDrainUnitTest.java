package org.impulsegraph.vm;

import org.impulsegraph.api.ImpulseGraphSnapshot;
import org.impulsegraph.api.memory.OffHeapArena;
import org.impulsegraph.api.memory.OffHeapSlice;
import org.impulsegraph.storage.csr.GraphSnapshot;
import org.impulsegraph.storage.csr.RelationSnapshot;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

public class SnapshotDrainUnitTest {

	@Test
	public void testActiveQueryTrackingAndDrain() throws Exception {
		OffHeapArena arena = OffHeapArena.ofShared();
		OffHeapSlice offsets = TestSegmentHelper.allocateInts(arena, 0, 1, 1);
		OffHeapSlice targets = TestSegmentHelper.allocateInts(arena, 5);
		RelationSnapshot rel = new RelationSnapshot(arena, 2, 1, offsets, targets);
		ImpulseGraphSnapshot snapshot = new GraphSnapshot(arena, Map.of("userToGroup", rel));

		assertEquals(0, snapshot.getActiveQueryCount());
		assertTrue(snapshot.isDrained());

		snapshot.enterQuery();
		assertEquals(1, snapshot.getActiveQueryCount());
		assertFalse(snapshot.isDrained());

		snapshot.enterQuery();
		assertEquals(2, snapshot.getActiveQueryCount());

		snapshot.exitQuery();
		assertEquals(1, snapshot.getActiveQueryCount());

		snapshot.exitQuery();
		assertEquals(0, snapshot.getActiveQueryCount());
		assertTrue(snapshot.isDrained());

		snapshot.drainAndClose(1, TimeUnit.SECONDS);
		assertFalse(arena.isAlive(), "Arena MUST be closed after drainAndClose");
	}
}
