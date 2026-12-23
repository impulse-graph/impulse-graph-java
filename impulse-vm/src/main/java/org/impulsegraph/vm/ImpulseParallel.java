package org.impulsegraph.vm;

import org.impulsegraph.api.memory.OffHeapSlice;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Deterministic intra-instruction parallel execution utility for
 * {@code OP_SET_MAX_DOP}.
 *
 * <p>
 * Uses {@link ForkJoinPool#commonPool()} with dynamic chunk-stealing,
 * calling-thread participation, zero steady-state heap allocations via
 * thread-local reusable dispatch state, confined-arena fallback, and strict
 * worker exception propagation.
 */
final class ImpulseParallel {

	private static final int HW_CORES = Math.max(1, Runtime.getRuntime().availableProcessors());
	private static final VarHandle INT_ARRAY_VH = MethodHandles.arrayElementVarHandle(int[].class);
	private static final VarHandle LONG_ARRAY_VH = MethodHandles.arrayElementVarHandle(long[].class);
	/**
	 * Never-started sentinel thread used to test whether an FFM segment is shared
	 * (multi-thread accessible).
	 */
	private static final Thread OTHER_THREAD_SENTINEL = new Thread("impulse-shared-check");

	private static final class DispatchState {
		final AtomicInteger cursor = new AtomicInteger(0);
		final AtomicInteger remaining = new AtomicInteger(0);
		final AtomicReference<Throwable> error = new AtomicReference<>(null);
		final WorkerRunnable[] workers;
		volatile int totalItems;
		volatile int chunkSize;
		volatile ChunkTask task;

		DispatchState() {
			int maxHelpers = Math.max(1, HW_CORES - 1);
			this.workers = new WorkerRunnable[maxHelpers];
			for (int i = 0; i < maxHelpers; i++) {
				this.workers[i] = new WorkerRunnable(this, i + 1);
			}
		}
	}

	private static final class WorkerRunnable implements Runnable {
		final DispatchState state;
		final int wid;

		WorkerRunnable(DispatchState state, int wid) {
			this.state = state;
			this.wid = wid;
		}

		@Override
		public void run() {
			DispatchState st = this.state;
			try {
				int total = st.totalItems;
				int chunk = st.chunkSize;
				ChunkTask t = st.task;
				while (st.error.get() == null) {
					int lo = st.cursor.getAndAdd(chunk);
					if (lo >= total) {
						break;
					}
					int hi = Math.min(total, lo + chunk);
					t.run(wid, lo, hi);
				}
			} catch (Throwable ex) {
				st.error.compareAndSet(null, ex);
			} finally {
				if (st.remaining.decrementAndGet() == 0) {
					synchronized (st) {
						st.notifyAll();
					}
				}
			}
		}
	}

	private static final ThreadLocal<DispatchState> DISPATCH = ThreadLocal.withInitial(DispatchState::new);

	private ImpulseParallel() {
	}

	static int effectiveDop(ImpulseWorkspace ws) {
		int req = Math.max(ws.maxDop, ws.geometry.maxDop());
		if (req <= 1) {
			return 1;
		}
		return Math.min(req, HW_CORES);
	}

	private static boolean isSliceShared(OffHeapSlice slice) {
		return slice == null || slice.isNull() || slice.segment().isAccessibleBy(OTHER_THREAD_SENTINEL);
	}

	/**
	 * Returns effective DOP for a relation kernel, falling back to 1 when the
	 * relation's off-heap segments belong to a thread-confined FFM arena.
	 */
	static int effectiveDop(ImpulseWorkspace ws, ImpulseSnapshotView.RelView rel) {
		int dop = effectiveDop(ws);
		if (dop <= 1 || rel == null) {
			return 1;
		}
		if (!isSliceShared(rel.csrRowOffsetsSeg) || !isSliceShared(rel.csrColTargetsSeg)
				|| !isSliceShared(rel.cscRowOffsetsSeg) || !isSliceShared(rel.cscColSourcesSeg)) {
			return 1;
		}
		return dop;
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

	static long atomicLoadLong(long[] arr, int idx) {
		return (long) LONG_ARRAY_VH.getOpaque(arr, idx);
	}

	static void atomicStoreLong(long[] arr, int idx, long val) {
		LONG_ARRAY_VH.setOpaque(arr, idx, val);
	}

	static void atomicStoreReleaseInt(int[] arr, int idx, int val) {
		INT_ARRAY_VH.setRelease(arr, idx, val);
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
		int helpers = Math.min(effDop - 1, HW_CORES - 1);
		if (helpers <= 0) {
			task.run(0, 0, totalItems);
			return;
		}
		DispatchState st = DISPATCH.get();
		st.cursor.set(0);
		st.error.set(null);
		st.totalItems = totalItems;
		st.chunkSize = chunkSize;
		st.task = task;
		st.remaining.set(helpers);

		ForkJoinPool pool = ForkJoinPool.commonPool();
		for (int i = 0; i < helpers; i++) {
			pool.execute(st.workers[i]);
		}

		// Calling thread participates as worker 0
		try {
			while (st.error.get() == null) {
				int lo = st.cursor.getAndAdd(chunkSize);
				if (lo >= totalItems) {
					break;
				}
				int hi = Math.min(totalItems, lo + chunkSize);
				task.run(0, lo, hi);
			}
		} catch (Throwable ex) {
			st.error.compareAndSet(null, ex);
		}

		boolean interrupted = false;
		if (st.remaining.get() > 0) {
			synchronized (st) {
				while (st.remaining.get() > 0) {
					try {
						st.wait();
					} catch (InterruptedException e) {
						interrupted = true;
					}
				}
			}
		}
		st.task = null;
		if (interrupted) {
			Thread.currentThread().interrupt();
		}
		Throwable err = st.error.getAndSet(null);
		if (err != null) {
			if (err instanceof RuntimeException re) {
				throw re;
			}
			if (err instanceof Error e) {
				throw e;
			}
			throw new RuntimeException(err);
		}
	}
}
