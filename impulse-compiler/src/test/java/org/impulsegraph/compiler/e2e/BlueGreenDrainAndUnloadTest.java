package org.impulsegraph.compiler.e2e;

import org.impulsegraph.api.ImpulseGraphSnapshot;
import org.impulsegraph.api.bitset.ImpulseBitSet;
import org.impulsegraph.api.context.GraphContext;
import org.impulsegraph.api.context.QueryLanguage;
import org.impulsegraph.api.context.QueryParams;
import org.impulsegraph.api.memory.OffHeapArena;
import org.impulsegraph.api.memory.OffHeapSlice;
import org.impulsegraph.storage.csr.GraphSnapshot;
import org.impulsegraph.storage.csr.RelationSnapshot;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

public class BlueGreenDrainAndUnloadTest {

	private static final String QUERY_SCM = "(query (param $u (id \"USER\")) "
			+ "(let ((f0 (seed \"USER\" $u)) (f1 (walk :fwd \"userToGroup\" f0))) "
			+ "(collect :frontier-bitset \"result\" f1)))";

	@Test
	public void testActiveQueryTrackingAndDrain() throws Exception {
		OffHeapArena arena = OffHeapArena.ofShared();
		OffHeapSlice offsets = E2eTestHelper.allocateInts(arena, 0, 1, 1);
		OffHeapSlice targets = E2eTestHelper.allocateInts(arena, 5);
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

	@Test
	public void testConcurrentZeroDelaySwapsAndDrainUnload() throws Exception {
		OffHeapArena arenaA = OffHeapArena.ofShared();
		int[] offA = new int[22];
		for (int i = 1; i < offA.length; i++) {
			offA[i] = 1;
		}
		OffHeapSlice offsetsA = E2eTestHelper.allocateInts(arenaA, offA);
		OffHeapSlice targetsA = E2eTestHelper.allocateInts(arenaA, 10);
		RelationSnapshot relA = new RelationSnapshot(arenaA, 21, 1, offsetsA, targetsA);
		ImpulseGraphSnapshot snapshotA = E2eTestHelper.snapshotWithDomain(arenaA, "USER", 21L,
				Map.of("userToGroup", relA));

		OffHeapArena arenaB = OffHeapArena.ofShared();
		int[] offB = new int[22];
		for (int i = 1; i < offB.length; i++) {
			offB[i] = 1;
		}
		OffHeapSlice offsetsB = E2eTestHelper.allocateInts(arenaB, offB);
		OffHeapSlice targetsB = E2eTestHelper.allocateInts(arenaB, 20);
		RelationSnapshot relB = new RelationSnapshot(arenaB, 21, 1, offsetsB, targetsB);
		ImpulseGraphSnapshot snapshotB = E2eTestHelper.snapshotWithDomain(arenaB, "USER", 21L,
				Map.of("userToGroup", relB));

		try (GraphContext ctx = GraphContext.of(snapshotA)) {
			ctx.pin(QueryLanguage.IMPSCHEME, QUERY_SCM);
			QueryParams params = QueryParams.builder().bindNode("u", 0L).build();

			int numThreads = 8;
			ExecutorService executor = Executors.newFixedThreadPool(numThreads);
			AtomicBoolean running = new AtomicBoolean(true);
			CountDownLatch startLatch = new CountDownLatch(1);
			AtomicReference<Throwable> failure = new AtomicReference<>();

			for (int i = 0; i < numThreads; i++) {
				executor.submit(() -> {
					try {
						startLatch.await();
						while (running.get()) {
							ImpulseBitSet res = ctx.impScheme(QUERY_SCM, params).toBitSet();
							assertNotNull(res);
							assertTrue(res.get(10) || res.get(20));
						}
					} catch (Throwable t) {
						failure.compareAndSet(null, t);
					}
				});
			}

			startLatch.countDown();

			for (int swap = 0; swap < 50; swap++) {
				ImpulseGraphSnapshot target = (swap % 2 == 0) ? snapshotB : snapshotA;
				ctx.swap(target, false);
				Thread.sleep(2);
			}

			running.set(false);
			executor.shutdown();
			assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
			assertNull(failure.get(), () -> "Query execution failed during blue/green swap: " + failure.get());

			// Swap finally to Snapshot B so Snapshot A is completely detached
			ctx.swap(snapshotB, false);

			assertTrue(snapshotA.awaitDrained(2, TimeUnit.SECONDS));
			snapshotA.drainAndClose(2, TimeUnit.SECONDS);
			assertFalse(arenaA.isAlive(), "Snapshot A arena MUST be closed");

			// Verify Snapshot B continues to operate cleanly
			ImpulseBitSet finalRes = ctx.impScheme(QUERY_SCM, params).toBitSet();
			assertTrue(finalRes.get(20), "Final query on Snapshot B must reach target 20");
		}

		snapshotB.drainAndClose(2, TimeUnit.SECONDS);
		assertFalse(arenaB.isAlive(), "Snapshot B arena MUST be closed");
	}
}
