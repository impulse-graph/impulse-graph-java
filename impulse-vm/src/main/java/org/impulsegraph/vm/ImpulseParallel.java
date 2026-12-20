package org.impulsegraph.vm;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Deterministic intra-instruction parallel execution utility for
 * {@code OP_SET_MAX_DOP}.
 *
 * <p>
 * Uses {@link ForkJoinPool#commonPool()} with dynamic chunk-stealing and
 * calling-thread participation (zero per-query thread spawning, zero
 * third-party dependencies).
 */
final class ImpulseParallel {

	private static final int HW_CORES = Math.max(1, Runtime.getRuntime().availableProcessors());
	private static final VarHandle INT_ARRAY_VH = MethodHandles.arrayElementVarHandle(int[].class);
	private static final VarHandle LONG_ARRAY_VH = MethodHandles.arrayElementVarHandle(long[].class);

	private ImpulseParallel() {
	}

	static int effectiveDop(ImpulseWorkspace ws) {
		int req = Math.max(ws.maxDop, ws.geometry.maxDop());
		if (req <= 1) {
			return 1;
		}
		return Math.min(req, HW_CORES);
	}

	static int atomicLoadInt(int[] arr, int idx) {
		return (int) INT_ARRAY_VH.getOpaque(arr, idx);
	}

	static void atomicStoreInt(int[] arr, int idx, int val) {
		INT_ARRAY_VH.setOpaque(arr, idx, val);
	}

	static boolean atomicCasInt(int[] arr, int idx, int expected, int desired) {
		return INT_ARRAY_VH.compareAndSet(arr, idx, expected, desired);
	}

	static void atomicAddLong(long[] arr, int idx, long delta) {
		LONG_ARRAY_VH.getAndAdd(arr, idx, delta);
	}

	@FunctionalInterface
	interface ChunkTask {
		void run(int workerId, int lo, int hi);
	}

	static void parallelForChunks(int effDop, int totalItems, int chunkSize, ChunkTask task) {
		if (totalItems <= 0) {
			return;
		}
		if (effDop <= 1 || totalItems <= chunkSize) {
			task.run(0, 0, totalItems);
			return;
		}
		int helpers = effDop - 1;
		AtomicInteger cursor = new AtomicInteger(0);
		CountDownLatch latch = new CountDownLatch(helpers);
		ForkJoinPool pool = ForkJoinPool.commonPool();

		for (int w = 1; w <= helpers; w++) {
			final int wid = w;
			pool.execute(() -> {
				try {
					while (true) {
						int lo = cursor.getAndAdd(chunkSize);
						if (lo >= totalItems) {
							break;
						}
						int hi = Math.min(totalItems, lo + chunkSize);
						task.run(wid, lo, hi);
					}
				} finally {
					latch.countDown();
				}
			});
		}

		// Calling thread participates as worker 0
		while (true) {
			int lo = cursor.getAndAdd(chunkSize);
			if (lo >= totalItems) {
				break;
			}
			int hi = Math.min(totalItems, lo + chunkSize);
			task.run(0, lo, hi);
		}

		boolean interrupted = false;
		while (true) {
			try {
				latch.await();
				break;
			} catch (InterruptedException e) {
				interrupted = true;
			}
		}
		if (interrupted) {
			Thread.currentThread().interrupt();
		}
	}
}
