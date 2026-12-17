package org.impulsegraph.vm.context;

import org.impulsegraph.api.Decimal64;
import org.impulsegraph.api.ImpulseGraphSnapshot;
import org.impulsegraph.api.OutputColumnMeta;
import org.impulsegraph.api.bitset.ImpulseBitSet;
import org.impulsegraph.api.context.FrontierHandle;
import org.impulsegraph.api.context.GraphContext;
import org.impulsegraph.api.context.GraphContextConfig;
import org.impulsegraph.api.context.GraphSession;
import org.impulsegraph.api.context.QueryLanguage;
import org.impulsegraph.api.context.QueryParams;
import org.impulsegraph.api.context.QueryResult;
import org.impulsegraph.api.context.QueryWorkspace;
import org.impulsegraph.api.context.StaleEpochException;
import org.impulsegraph.api.context.WorkspaceAcquireTimeoutException;
import org.impulsegraph.api.memory.OffHeapArena;
import org.impulsegraph.api.memory.OffHeapSlice;
import org.impulsegraph.api.sidecar.DomainSidecar;
import org.impulsegraph.api.metrics.ImpulseMetricsRegistry;
import org.impulsegraph.api.meta.DomainMeta;
import org.impulsegraph.api.meta.SnapshotHeader;
import org.impulsegraph.api.spi.ImpulseCompilerRegistry;
import org.impulsegraph.api.spi.ImpulseQueryCompiler;
import org.impulsegraph.storage.csr.BinarySnapshotLoader;
import org.impulsegraph.vm.ImpulseImpbContainer;
import org.impulsegraph.vm.ImpulseInterpreter;
import org.impulsegraph.vm.ImpulseIsaTables;
import org.impulsegraph.vm.ImpulseMethodHandleCompiler;
import org.impulsegraph.vm.ImpulseSnapshotAdapter;
import org.impulsegraph.vm.ImpulseSnapshotView;
import org.impulsegraph.vm.ImpulseVector;
import org.impulsegraph.vm.ImpulseWorkspace;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Thread-safe, virtual-thread-safe {@link GraphContext} implementation with:
 * <ul>
 * <li>Single-flight cold compilation and bounded access-order LRU ad-hoc plan
 * cache</li>
 * <li>Pinned vs. ad-hoc plan separation with {@code EAGER_STRICT} blue/green
 * swap</li>
 * <li>Refcount-driven {@code ActiveEpoch} retirement and safe {@link #close()}
 * draining</li>
 * <li>Bounded {@link Semaphore}-guarded {@link ImpulseWorkspace} bulkhead
 * pool</li>
 * </ul>
 */
public final class GraphContextImpl implements GraphContext {

	private record PlanKey(QueryLanguage language, String source, Map<String, String> paramTypes) {
		PlanKey {
			Objects.requireNonNull(language, "language must not be null");
			Objects.requireNonNull(source, "source must not be null");
			paramTypes = paramTypes != null ? Map.copyOf(paramTypes) : Map.of();
		}
	}

	private record BoundPlan(ImpulseImpbContainer container, ImpulseMethodHandleCompiler.CompiledProgram jitProgram,
			Map<String, Integer> paramNameToId, Map<Integer, Integer> frontierParamDomainIds,
			List<OutputColumnMeta> outputSchema, int startDomainId, int finalFReg, boolean scalarResult,
			boolean allowLegacySeedSlot0) {
	}

	private static final class ActiveEpoch {
		final long generation;
		final ImpulseGraphSnapshot snapshot;
		final OffHeapArena ownedArena; // non-null when GraphContext opened the snapshot itself
		final AtomicBoolean closeSnapshotOnRetire;
		final ImpulseSnapshotView view;
		final int[] domainCards;
		final int maxDomainCard;
		final ImpulseInterpreter.SnapshotBinding binding;

		// Lock-free pinned plan cache (exempt from LRU eviction)
		final ConcurrentHashMap<PlanKey, BoundPlan> pinnedPlans = new ConcurrentHashMap<>();
		// Single-flight deduplication for concurrent cold compiles
		final ConcurrentHashMap<PlanKey, CompletableFuture<BoundPlan>> inFlightCompiles = new ConcurrentHashMap<>();
		// Virtual-thread-safe bounded access-order LRU cache for ad-hoc plans
		final ReentrantLock adHocLock = new ReentrantLock();
		final LinkedHashMap<PlanKey, BoundPlan> adHocLru = new LinkedHashMap<>(16, 0.75f, true);

		// Refcount-driven epoch lifecycle (ReentrantLock+Condition avoids Java 21
		// vthread carrier pinning)
		final AtomicInteger inFlight = new AtomicInteger(0);
		final AtomicBoolean retiring = new AtomicBoolean(false);
		final AtomicBoolean resourcesClosed = new AtomicBoolean(false);
		final ReentrantLock drainLock = new ReentrantLock();
		final Condition drainCondition = drainLock.newCondition();

		ActiveEpoch(long generation, ImpulseGraphSnapshot snapshot, OffHeapArena ownedArena,
				boolean closeSnapshotOnRetire) {
			this.generation = generation;
			this.snapshot = Objects.requireNonNull(snapshot, "snapshot must not be null");
			this.ownedArena = ownedArena;
			this.closeSnapshotOnRetire = new AtomicBoolean(closeSnapshotOnRetire || ownedArena != null);
			this.view = ImpulseSnapshotAdapter.from(snapshot);
			this.domainCards = new int[view.domainCards.length];
			int maxCard = 64;
			for (int i = 0; i < domainCards.length; i++) {
				domainCards[i] = (int) Math.min(view.domainCards[i], Integer.MAX_VALUE);
				if (domainCards[i] > maxCard) {
					maxCard = domainCards[i];
				}
			}
			this.maxDomainCard = maxCard;
			this.binding = new ImpulseInterpreter.SnapshotBinding(domainCards, view);
		}

		BoundPlan getAdHoc(PlanKey key) {
			adHocLock.lock();
			try {
				return adHocLru.get(key);
			} finally {
				adHocLock.unlock();
			}
		}

		BoundPlan removeAdHoc(PlanKey key) {
			adHocLock.lock();
			try {
				return adHocLru.remove(key);
			} finally {
				adHocLock.unlock();
			}
		}

		void putAdHoc(PlanKey key, BoundPlan plan, int maxCapacity) {
			if (maxCapacity <= 0) {
				return;
			}
			adHocLock.lock();
			try {
				if (pinnedPlans.containsKey(key)) {
					adHocLru.remove(key);
					return;
				}
				adHocLru.put(key, plan);
				while (adHocLru.size() > maxCapacity) {
					Iterator<PlanKey> it = adHocLru.keySet().iterator();
					if (!it.hasNext()) {
						break;
					}
					it.next();
					it.remove();
				}
			} finally {
				adHocLock.unlock();
			}
		}

		int adHocSize() {
			adHocLock.lock();
			try {
				return adHocLru.size();
			} finally {
				adHocLock.unlock();
			}
		}

		void clearAdHoc() {
			adHocLock.lock();
			try {
				adHocLru.clear();
			} finally {
				adHocLock.unlock();
			}
		}

		List<PlanKey> snapshotAdHocKeysOldestFirst() {
			adHocLock.lock();
			try {
				return new ArrayList<>(adHocLru.keySet());
			} finally {
				adHocLock.unlock();
			}
		}

		boolean tryPin() {
			while (true) {
				if (retiring.get()) {
					return false;
				}
				int cur = inFlight.get();
				if (inFlight.compareAndSet(cur, cur + 1)) {
					if (retiring.get()) {
						unpin();
						return false;
					}
					return true;
				}
			}
		}

		void unpin() {
			int rem = inFlight.decrementAndGet();
			if (rem == 0 && retiring.get()) {
				drainLock.lock();
				try {
					drainCondition.signalAll();
				} finally {
					drainLock.unlock();
				}
				closeResourcesIfRetired();
			}
		}

		boolean retireAndAwaitDrain(long timeoutNs) throws InterruptedException {
			retiring.set(true);
			if (inFlight.get() == 0) {
				closeResourcesIfRetired();
				return true;
			}
			long remainingNs = Math.max(0L, timeoutNs);
			drainLock.lock();
			try {
				while (inFlight.get() > 0) {
					if (remainingNs <= 0L) {
						return false;
					}
					remainingNs = drainCondition.awaitNanos(remainingNs);
				}
			} finally {
				drainLock.unlock();
			}
			closeResourcesIfRetired();
			return true;
		}

		void closeResourcesIfRetired() {
			if (!retiring.get() || inFlight.get() > 0) {
				return;
			}
			if (!resourcesClosed.compareAndSet(false, true)) {
				return;
			}
			// Always close an internally allocated arena and its snapshot so
			// open(Path) + swap(next, false) can never leak the owned OffHeapArena.
			if (closeSnapshotOnRetire.get() || ownedArena != null) {
				try {
					snapshot.close();
				} catch (Exception ignored) {
					// Best-effort close on retired snapshot
				}
				if (ownedArena != null) {
					try {
						ownedArena.close();
					} catch (Exception ignored) {
						// Arena may already be closed by snapshot.close()
					}
				}
			}
		}
	}

	private final GraphContextConfig config;
	private final AtomicLong generationSeq = new AtomicLong(1L);
	private final AtomicReference<ActiveEpoch> activeEpoch;
	private final AtomicBoolean closed = new AtomicBoolean(false);
	private final ReentrantLock swapLock = new ReentrantLock();

	// Bounded Semaphore bulkhead + lock-free workspace pool (zero ThreadLocal)
	private final Semaphore workspacePermits;
	private final ConcurrentLinkedQueue<ImpulseWorkspace> workspacePool = new ConcurrentLinkedQueue<>();

	public static GraphContextImpl open(Path snapshotPath, GraphContextConfig config) {
		Objects.requireNonNull(snapshotPath, "snapshotPath must not be null");
		Objects.requireNonNull(config, "config must not be null");
		OffHeapArena arena = OffHeapArena.ofShared();
		try {
			ImpulseGraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(snapshotPath, arena).graph();
			return new GraphContextImpl(snap, arena, true, config);
		} catch (IOException e) {
			arena.close();
			throw new UncheckedIOException("Failed to open snapshot: " + snapshotPath, e);
		} catch (Throwable t) {
			arena.close();
			throw t;
		}
	}

	public static GraphContextImpl wrap(ImpulseGraphSnapshot snapshot, boolean ownsSnapshot,
			GraphContextConfig config) {
		Objects.requireNonNull(snapshot, "snapshot must not be null");
		Objects.requireNonNull(config, "config must not be null");
		return new GraphContextImpl(snapshot, null, ownsSnapshot, config);
	}

	private GraphContextImpl(ImpulseGraphSnapshot initialSnapshot, OffHeapArena ownedArena,
			boolean closeSnapshotOnRetire, GraphContextConfig config) {
		this.config = config;
		this.workspacePermits = new Semaphore(config.maxWorkspaces());
		this.activeEpoch = new AtomicReference<>(
				new ActiveEpoch(generationSeq.get(), initialSnapshot, ownedArena, closeSnapshotOnRetire));
	}

	private ActiveEpoch pinActiveEpoch() {
		while (true) {
			if (closed.get()) {
				throw new IllegalStateException("GraphContext is closed");
			}
			ActiveEpoch ep = activeEpoch.get();
			if (ep.tryPin()) {
				if (closed.get()) {
					ep.unpin();
					throw new IllegalStateException("GraphContext is closed");
				}
				return ep;
			}
			Thread.onSpinWait();
		}
	}

	@Override
	public long generation() {
		return activeEpoch.get().generation;
	}

	@Override
	public List<SnapshotHeader> snapshotHeaders() {
		ActiveEpoch ep = pinActiveEpoch();
		try {
			SnapshotHeader hdr = ep.snapshot.getHeader();
			return hdr != null ? List.of(hdr) : List.of();
		} finally {
			ep.unpin();
		}
	}

	@Override
	public List<DomainMeta> domains() {
		ActiveEpoch ep = pinActiveEpoch();
		try {
			List<DomainMeta> list = ep.snapshot.getDomains();
			return list != null ? List.copyOf(list) : List.of();
		} finally {
			ep.unpin();
		}
	}

	@Override
	public DomainMeta domainMeta(String name) {
		ActiveEpoch ep = pinActiveEpoch();
		try {
			return ep.snapshot.getDomainMeta(name);
		} finally {
			ep.unpin();
		}
	}

	@Override
	public Set<String> relationNames() {
		ActiveEpoch ep = pinActiveEpoch();
		try {
			Set<String> names = ep.snapshot.getRelationNames();
			return names != null ? Set.copyOf(names) : Set.of();
		} finally {
			ep.unpin();
		}
	}

	@Override
	public GraphContextConfig config() {
		return config;
	}

	@Override
	public GraphSession openSession() {
		ActiveEpoch ep = pinActiveEpoch();
		return new GraphSessionImpl(ep);
	}

	@Override
	public QueryWorkspace allocateWorkspace() {
		ActiveEpoch ep = pinActiveEpoch();
		try {
			return new QueryWorkspaceImpl(ep.maxDomainCard);
		} finally {
			ep.unpin();
		}
	}

	@Override
	public QueryResult execute(QueryLanguage language, String source, QueryParams params) {
		return execute(language, source, params, null);
	}

	@Override
	public QueryResult execute(QueryLanguage language, String source, QueryParams params, QueryWorkspace workspace) {
		ActiveEpoch ep = pinActiveEpoch();
		try {
			return executeOnEpoch(ep, language, source, params, workspace);
		} finally {
			ep.unpin();
		}
	}

	@Override
	public void pin(QueryLanguage language, String source, Map<String, String> paramTypes) {
		Objects.requireNonNull(language, "language must not be null");
		Objects.requireNonNull(source, "source must not be null");
		Map<String, String> normalized = normalizeAndFilterParamTypes(language, source, paramTypes);
		PlanKey key = new PlanKey(language, source, normalized);
		swapLock.lock();
		try {
			if (closed.get()) {
				throw new IllegalStateException("GraphContext is closed");
			}
			ActiveEpoch ep = activeEpoch.get();
			ep.pinnedPlans.computeIfAbsent(key, k -> {
				BoundPlan existing = ep.removeAdHoc(k);
				return existing != null ? existing : compilePlan(ep, k);
			});
			ep.removeAdHoc(key);
		} finally {
			swapLock.unlock();
		}
	}

	@Override
	public int pinnedPlanCount() {
		return activeEpoch.get().pinnedPlans.size();
	}

	@Override
	public int cachedPlanCount() {
		ActiveEpoch ep = activeEpoch.get();
		return ep.pinnedPlans.size() + ep.adHocSize();
	}

	@Override
	public void clearPlanCache() {
		ActiveEpoch ep = activeEpoch.get();
		ep.clearAdHoc();
	}

	@Override
	public void swap(Path nextSnapshotPath) throws InterruptedException {
		Objects.requireNonNull(nextSnapshotPath, "nextSnapshotPath must not be null");
		if (closed.get()) {
			throw new IllegalStateException("GraphContext is closed");
		}
		OffHeapArena nextArena = OffHeapArena.ofShared();
		ImpulseGraphSnapshot nextSnap;
		try {
			nextSnap = BinarySnapshotLoader.loadSnapshot(nextSnapshotPath, nextArena).graph();
		} catch (IOException e) {
			nextArena.close();
			throw new UncheckedIOException("Failed to open swap snapshot: " + nextSnapshotPath, e);
		} catch (Throwable t) {
			nextArena.close();
			throw t;
		}
		swapInternal(nextSnap, nextArena, true, null);
	}

	@Override
	public void swap(ImpulseGraphSnapshot nextSnapshot, boolean closePreviousOnDrain) throws InterruptedException {
		Objects.requireNonNull(nextSnapshot, "nextSnapshot must not be null");
		if (closed.get()) {
			throw new IllegalStateException("GraphContext is closed");
		}
		swapInternal(nextSnapshot, null, false, Boolean.valueOf(closePreviousOnDrain));
	}

	private static void closeCandidate(ImpulseGraphSnapshot snap, OffHeapArena arena, boolean closeSnap) {
		if (closeSnap && snap != null) {
			try {
				snap.close();
			} catch (Exception ignored) {
			}
		}
		if (arena != null) {
			try {
				arena.close();
			} catch (Exception ignored) {
			}
		}
	}

	private void swapInternal(ImpulseGraphSnapshot nextSnapshot, OffHeapArena nextOwnedArena, boolean closeNewOnRetire,
			Boolean overrideClosePreviousOnDrain) throws InterruptedException {
		swapLock.lock();
		ActiveEpoch blue;
		ActiveEpoch green;
		try {
			if (closed.get()) {
				closeCandidate(nextSnapshot, nextOwnedArena, closeNewOnRetire);
				throw new IllegalStateException("GraphContext is closed");
			}
			blue = activeEpoch.get();
			long nextGen = generationSeq.incrementAndGet();
			try {
				green = new ActiveEpoch(nextGen, nextSnapshot, nextOwnedArena, closeNewOnRetire);
				recompileForSwap(blue, green);
			} catch (Throwable t) {
				// Abort swap cleanly without touching live blue epoch
				closeCandidate(nextSnapshot, nextOwnedArena, closeNewOnRetire);
				throw t;
			}

			if (overrideClosePreviousOnDrain != null && blue.ownedArena == null) {
				blue.closeSnapshotOnRetire.set(overrideClosePreviousOnDrain);
			}
			// Atomic cutover: all subsequent queries see greenEpoch
			activeEpoch.set(green);
		} finally {
			swapLock.unlock();
		}

		// Retire blueEpoch outside swapLock; if drainTimeout expires, refcount-driven
		// retirement still closes blueEpoch automatically when the last session
		// finishes.
		ImpulseMetricsRegistry metrics = ImpulseMetricsRegistry.getInstance();
		boolean trackMetrics = (metrics != ImpulseMetricsRegistry.NoopMetricsRegistry.INSTANCE);
		if (trackMetrics) {
			metrics.recordSnapshotSwap();
		}
		long drainStart = trackMetrics ? System.nanoTime() : 0L;
		blue.retireAndAwaitDrain(config.drainTimeout().toNanos());
		if (trackMetrics) {
			metrics.recordSnapshotDrain(System.nanoTime() - drainStart);
		}
	}

	private void recompileForSwap(ActiveEpoch blue, ActiveEpoch green) {
		// 1. Pinned plans ALWAYS recompile eagerly (abort swap on any failure)
		for (PlanKey key : blue.pinnedPlans.keySet()) {
			green.pinnedPlans.put(key, compilePlan(green, key));
		}

		// 2. Unpinned ad-hoc plans follow SwapPolicy and maxCachedPlans cap
		int maxCap = config.maxCachedPlans();
		if (config.swapPolicy() == GraphContextConfig.SwapPolicy.LAZY_EVICT || maxCap <= 0) {
			return;
		}
		List<PlanKey> adHocKeys = blue.snapshotAdHocKeysOldestFirst();
		int startIdx = Math.max(0, adHocKeys.size() - maxCap);
		for (int i = startIdx; i < adHocKeys.size(); i++) {
			PlanKey key = adHocKeys.get(i);
			if (green.pinnedPlans.containsKey(key)) {
				continue;
			}
			try {
				BoundPlan recompiled = compilePlan(green, key);
				green.putAdHoc(key, recompiled, maxCap);
			} catch (RuntimeException ex) {
				if (config.swapPolicy() == GraphContextConfig.SwapPolicy.EAGER_ALL_STRICT) {
					throw new IllegalStateException(
							"Blue/green swap aborted under EAGER_ALL_STRICT: cached plan failed to recompile: "
									+ ex.getMessage(),
							ex);
				}
				// EAGER_STRICT: evict broken ad-hoc plan without blocking swap
			}
		}
	}

	@Override
	public void close() {
		ActiveEpoch ep;
		swapLock.lock();
		try {
			if (!closed.compareAndSet(false, true)) {
				return;
			}
			ep = activeEpoch.get();
		} finally {
			swapLock.unlock();
		}
		try {
			ep.retireAndAwaitDrain(config.drainTimeout().toNanos());
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		} finally {
			workspacePool.clear();
		}
	}

	private QueryResult executeOnEpoch(ActiveEpoch ep, QueryLanguage language, String source, QueryParams params,
			QueryWorkspace callerWorkspace) {
		Objects.requireNonNull(language, "language must not be null");
		Objects.requireNonNull(source, "source must not be null");
		QueryParams effectiveParams = (params != null) ? params : QueryParams.empty();

		// Validate epoch-tagged FrontierHandles up front before borrowing a workspace
		for (QueryParams.BoundValue bv : effectiveParams.entries().values()) {
			if (bv.kind() == QueryParams.Kind.FRONTIER) {
				FrontierHandle fh = (FrontierHandle) bv.value();
				if (fh.epochGeneration() != ep.generation) {
					throw new StaleEpochException(fh.epochGeneration(), ep.generation);
				}
			}
		}

		BoundPlan plan = resolveOrCompilePlan(ep, language, source, effectiveParams.paramTypeSignature());

		ImpulseWorkspace ws;
		QueryWorkspaceImpl acquiredCallerWs = null;
		boolean borrowedFromPool = (callerWorkspace == null);
		if (borrowedFromPool) {
			ws = borrowWorkspace(ep.maxDomainCard);
		} else {
			if (!(callerWorkspace instanceof QueryWorkspaceImpl qwi)) {
				throw new IllegalArgumentException(
						"Unsupported QueryWorkspace implementation: " + callerWorkspace.getClass().getName());
			}
			ws = qwi.acquireFor(ep.maxDomainCard);
			acquiredCallerWs = qwi;
		}

		ImpulseMetricsRegistry metrics = ImpulseMetricsRegistry.getInstance();
		boolean trackMetrics = (metrics != ImpulseMetricsRegistry.NoopMetricsRegistry.INSTANCE);
		long execStart = trackMetrics ? System.nanoTime() : 0L;
		try {
			ws.resetAllWithBindings();
			plan.container().loadIntoWorkspace(ws);
			bindParams(ws, plan, effectiveParams, ep);

			int status;
			ImpulseMethodHandleCompiler.CompiledProgram jit = plan.jitProgram();
			if (jit != null && jit.isValid()) {
				status = jit.execute(ws, config.defaultGasLimit());
			} else {
				status = ImpulseInterpreter.executePreValidated(plan.container().codeWords, ep.binding, ws,
						config.defaultGasLimit());
			}

			if (status != ImpulseIsaTables.IMPULSE_VM_OK) {
				throw new IllegalStateException("ImpulseVM execution failed: status=" + status + " at pc=" + ws.pc
						+ " (gasLimit=" + config.defaultGasLimit() + ")");
			}

			DefaultQueryResult res = DefaultQueryResult.materialize(ws, ep.generation, plan.startDomainId(),
					plan.finalFReg(), plan.scalarResult(), plan.outputSchema(), ep.maxDomainCard);
			if (trackMetrics) {
				metrics.recordQueryExecution(System.nanoTime() - execStart);
			}
			return res;
		} catch (RuntimeException | Error e) {
			if (trackMetrics) {
				metrics.recordQueryError("execute");
			}
			throw e;
		} finally {
			ws.params.clear();
			if (borrowedFromPool) {
				releaseWorkspace(ws);
			} else if (acquiredCallerWs != null) {
				acquiredCallerWs.releaseUse();
			}
		}
	}

	private BoundPlan resolveOrCompilePlan(ActiveEpoch ep, QueryLanguage language, String source,
			Map<String, String> paramTypes) {
		ImpulseMetricsRegistry metrics = ImpulseMetricsRegistry.getInstance();
		boolean trackMetrics = (metrics != ImpulseMetricsRegistry.NoopMetricsRegistry.INSTANCE);
		Map<String, String> referencedParamTypes = normalizeAndFilterParamTypes(language, source, paramTypes);
		PlanKey key = new PlanKey(language, source, referencedParamTypes);
		BoundPlan hit = ep.pinnedPlans.get(key);
		if (hit != null) {
			if (trackMetrics) {
				metrics.recordCacheHit();
			}
			return hit;
		}
		int maxCap = config.maxCachedPlans();
		if (maxCap > 0) {
			hit = ep.getAdHoc(key);
			if (hit != null) {
				if (trackMetrics) {
					metrics.recordCacheHit();
				}
				return hit;
			}
		}

		// Single-flight cold compilation: concurrent identical misses share one compile
		CompletableFuture<BoundPlan> created = new CompletableFuture<>();
		CompletableFuture<BoundPlan> inFlight = ep.inFlightCompiles.putIfAbsent(key, created);
		if (inFlight != null) {
			if (trackMetrics) {
				metrics.recordCacheHit();
			}
			return joinCompile(inFlight);
		}
		try {
			BoundPlan doubleCheck = ep.pinnedPlans.get(key);
			if (doubleCheck == null && maxCap > 0) {
				doubleCheck = ep.getAdHoc(key);
			}
			BoundPlan compiled;
			if (doubleCheck != null) {
				if (trackMetrics) {
					metrics.recordCacheHit();
				}
				compiled = doubleCheck;
			} else {
				if (trackMetrics) {
					if (metrics.getOffHeapMemoryBytes() == 0L) {
						metrics.setOffHeapMemoryBytes(ep.snapshot.getOffHeapMemorySizeBytes());
					}
					metrics.recordCacheMiss();
				}
				compiled = compilePlan(ep, key);
				if (maxCap > 0 && !ep.pinnedPlans.containsKey(key)) {
					ep.putAdHoc(key, compiled, maxCap);
				}
			}
			created.complete(compiled);
			return compiled;
		} catch (Throwable t) {
			created.completeExceptionally(t);
			throw t;
		} finally {
			ep.inFlightCompiles.remove(key, created);
		}
	}

	private static BoundPlan joinCompile(CompletableFuture<BoundPlan> future) {
		try {
			return future.join();
		} catch (CompletionException ce) {
			Throwable cause = ce.getCause();
			if (cause instanceof RuntimeException re) {
				throw re;
			}
			if (cause instanceof Error err) {
				throw err;
			}
			throw ce;
		}
	}

	private BoundPlan compilePlan(ActiveEpoch ep, PlanKey key) {
		ImpulseMetricsRegistry metrics = ImpulseMetricsRegistry.getInstance();
		boolean trackMetrics = (metrics != ImpulseMetricsRegistry.NoopMetricsRegistry.INSTANCE);
		long compileStart = trackMetrics ? System.nanoTime() : 0L;
		try {
			ImpulseQueryCompiler compiler = ImpulseCompilerRegistry.getCompiler();
			ImpulseQueryCompiler.CompiledPlanSpec spec = compiler.compile(key.language(), key.source(), ep.snapshot,
					key.paramTypes());
			ImpulseImpbContainer container = ImpulseImpbContainer.decode(spec.impbBytes());
			Map<Integer, Integer> frontierParamDoms = extractFrontierParamDomainIds(container.codeWords);

			ImpulseMethodHandleCompiler.CompiledProgram jit = null;
			try {
				ImpulseMethodHandleCompiler.CompiledProgram candidate = ImpulseMethodHandleCompiler
						.compileValidated(container.codeWords, ep.binding);
				if (candidate != null && candidate.isValid()) {
					jit = candidate;
				}
			} catch (RuntimeException ignored) {
				// Fall back cleanly to ImpulseInterpreter.executePreValidated
			}
			if (trackMetrics) {
				metrics.recordQueryCompile(System.nanoTime() - compileStart);
			}
			return new BoundPlan(container, jit, spec.paramNameToId(), frontierParamDoms, spec.outputSchema(),
					spec.startDomainId(), spec.finalFReg(), spec.scalarResult(), spec.allowLegacySeedSlot0());
		} catch (RuntimeException | Error e) {
			if (trackMetrics) {
				metrics.recordQueryError("compile");
			}
			throw e;
		}
	}

	static Map<Integer, Integer> extractFrontierParamDomainIds(long[] codeWords) {
		Map<Integer, Integer> map = null;
		for (int i = 0; i < codeWords.length; i++) {
			long w = codeWords[i];
			int op = (int) (w & 0xFFL);
			int sub = (int) ((w >>> 8) & 0xFL);
			int fl = (int) ((w >>> 12) & 0xFL);
			if (op == ImpulseIsaTables.OP_LOAD_PARAM && sub == ImpulseIsaTables.SUBOP_LOAD_PARAM_FRONTIER) {
				int imm = (int) (w >>> 32);
				int pid = imm & 0xFFFF;
				int domId = (imm >>> 16) & 0xFFFF;
				if (map == null) {
					map = new LinkedHashMap<>();
				}
				map.putIfAbsent(pid, domId);
			}
			if ((fl & ImpulseIsaTables.FLAG_EXTENDED) != 0) {
				i++;
			}
		}
		return map != null ? Map.copyOf(map) : Map.of();
	}

	private static Map<String, String> normalizeAndFilterParamTypes(QueryLanguage language, String source,
			Map<String, String> paramTypes) {
		if (paramTypes == null || paramTypes.isEmpty()) {
			return Map.of();
		}
		Map<String, String> filtered = new LinkedHashMap<>();
		for (Map.Entry<String, String> e : paramTypes.entrySet()) {
			String pname = QueryParams.normalizeName(e.getKey());
			if (containsParamReference(language, source, pname)
					|| (language == QueryLanguage.IMPLOG && "$seed".equals(pname))) {
				filtered.put(pname, e.getValue());
			}
		}
		return filtered.isEmpty() ? Map.of() : filtered;
	}

	/**
	 * Comment- and string-literal-aware scan for parameter references
	 * ({@code $name}) so text inside quoted literals, backticked identifiers, or
	 * language comments does not pollute the plan cache key.
	 */
	static boolean containsParamReference(QueryLanguage language, String source, String pname) {
		int pLen = pname.length();
		int sLen = source.length();
		if (pLen == 0 || sLen < pLen) {
			return false;
		}
		int i = 0;
		while (i < sLen) {
			char c = source.charAt(i);
			// Double-quoted string literal across all 4 query languages
			if (c == '"') {
				i = skipQuoted(source, i, '"');
				continue;
			}
			// Single-quoted string literal in Cypher, ImpK, ImpLog (ImpScheme uses ' as
			// quote syntax)
			if (c == '\'' && language != QueryLanguage.IMPSCHEME) {
				i = skipQuoted(source, i, '\'');
				continue;
			}
			// Backtick-quoted identifier in Cypher
			if (c == '`' && language == QueryLanguage.IMP_CYPHER) {
				i++;
				while (i < sLen) {
					if (source.charAt(i) == '`') {
						if (i + 1 < sLen && source.charAt(i + 1) == '`') {
							i += 2;
							continue;
						}
						i++;
						break;
					}
					i++;
				}
				continue;
			}
			// Language-specific comments
			if (language == QueryLanguage.IMPSCHEME && c == ';') {
				i = skipToEol(source, i);
				continue;
			}
			if (language != QueryLanguage.IMPSCHEME && c == '/' && i + 1 < sLen) {
				char next = source.charAt(i + 1);
				if (next == '/') {
					i = skipToEol(source, i + 2);
					continue;
				}
				if (next == '*') {
					int end = source.indexOf("*/", i + 2);
					i = (end >= 0) ? end + 2 : sLen;
					continue;
				}
			}
			if ((language == QueryLanguage.IMPK || language == QueryLanguage.IMPLOG) && c == '#') {
				i = skipToEol(source, i + 1);
				continue;
			}
			if (language == QueryLanguage.IMPLOG && c == '%') {
				i = skipToEol(source, i + 1);
				continue;
			}

			if (c == pname.charAt(0) && source.regionMatches(i, pname, 0, pLen)) {
				boolean boundaryBefore = (i == 0) || !isIdentChar(source.charAt(i - 1));
				int end = i + pLen;
				boolean boundaryAfter = (end == sLen) || !isIdentChar(source.charAt(end));
				if (boundaryBefore && boundaryAfter) {
					return true;
				}
			}
			i++;
		}
		return false;
	}

	private static boolean isIdentChar(char c) {
		return Character.isLetterOrDigit(c) || c == '_' || c == '$';
	}

	private static int skipToEol(String s, int i) {
		int nl = s.indexOf('\n', i);
		return nl >= 0 ? nl + 1 : s.length();
	}

	private static int skipQuoted(String s, int start, char quote) {
		int n = s.length();
		int i = start + 1;
		while (i < n) {
			char ch = s.charAt(i);
			if (ch == '\\') {
				i += 2;
				continue;
			}
			if (ch == quote) {
				if (quote == '\'' && i + 1 < n && s.charAt(i + 1) == '\'') {
					i += 2;
					continue;
				}
				return i + 1;
			}
			i++;
		}
		return n;
	}

	private ImpulseWorkspace borrowWorkspace(int requiredMaxDomainCard) {
		try {
			long timeoutNs = config.workspaceAcquireTimeout().toNanos();
			if (!workspacePermits.tryAcquire(timeoutNs, TimeUnit.NANOSECONDS)) {
				throw new WorkspaceAcquireTimeoutException(config.workspaceAcquireTimeout(), config.maxWorkspaces());
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IllegalStateException("Interrupted while waiting for a VM workspace", e);
		}
		try {
			ImpulseWorkspace ws = workspacePool.poll();
			if (ws == null || ws.maxDomainCard < requiredMaxDomainCard) {
				ws = new ImpulseWorkspace(Math.max(64, requiredMaxDomainCard));
			}
			return ws;
		} catch (Throwable t) {
			workspacePermits.release();
			throw t;
		}
	}

	private void releaseWorkspace(ImpulseWorkspace ws) {
		try {
			if (!closed.get() && ws != null) {
				workspacePool.offer(ws);
			}
		} finally {
			workspacePermits.release();
		}
	}

	private static void bindParams(ImpulseWorkspace ws, BoundPlan plan, QueryParams params, ActiveEpoch ep) {
		if (params.isEmpty()) {
			if (plan.allowLegacySeedSlot0()) {
				ws.params.put(0, new ImpulseWorkspace.ParamFrontier(plan.startDomainId(), new long[0]));
			}
			return;
		}

		Map<String, Integer> nameToId = plan.paramNameToId();
		boolean usedLegacySlot0 = false;

		for (Map.Entry<String, QueryParams.BoundValue> e : params.entries().entrySet()) {
			String name = e.getKey(); // normalized "$foo"
			QueryParams.BoundValue bv = e.getValue();
			Integer slot = nameToId.get(name);
			if (slot == null && name.startsWith("$")) {
				slot = nameToId.get(name.substring(1));
			}
			if (slot == null) {
				if (plan.allowLegacySeedSlot0() && !usedLegacySlot0 && isSeedKind(bv.kind())) {
					ws.params.put(0, toFrontierEntry(bv, plan.startDomainId()));
					usedLegacySlot0 = true;
					continue;
				}
				throw new IllegalArgumentException(
						"Bound parameter '" + name + "' is not declared or supported by this compiled query (declared: "
								+ nameToId.keySet() + ")");
			}
			int slotDomainId = plan.frontierParamDomainIds().getOrDefault(slot, plan.startDomainId());
			if (plan.allowLegacySeedSlot0() && slot == 0 && isSeedKind(bv.kind())) {
				ws.params.put(0, toFrontierEntry(bv, slotDomainId));
			} else {
				ws.params.put(slot, toParamEntry(bv, slotDomainId));
			}
		}
		if (plan.allowLegacySeedSlot0() && !ws.params.containsKey(0)) {
			ws.params.put(0, new ImpulseWorkspace.ParamFrontier(plan.startDomainId(), new long[0]));
		}
	}

	private static boolean isSeedKind(QueryParams.Kind kind) {
		return kind == QueryParams.Kind.NODE || kind == QueryParams.Kind.NODES || kind == QueryParams.Kind.FRONTIER
				|| kind == QueryParams.Kind.BITSET;
	}

	private static ImpulseWorkspace.ParamFrontier toFrontierEntry(QueryParams.BoundValue bv, int defaultDomainId) {
		return switch (bv.kind()) {
			case NODE -> new ImpulseWorkspace.ParamFrontier(defaultDomainId, new long[]{(Long) bv.value()});
			case NODES -> new ImpulseWorkspace.ParamFrontier(defaultDomainId, (long[]) bv.value());
			case FRONTIER -> {
				FrontierHandle fh = (FrontierHandle) bv.value();
				yield new ImpulseWorkspace.ParamFrontier(fh.domainId(), bitSetToLongs(fh.bitset()));
			}
			case BITSET ->
				new ImpulseWorkspace.ParamFrontier(defaultDomainId, bitSetToLongs((ImpulseBitSet) bv.value()));
			default -> throw new IllegalArgumentException("Expected seed/frontier kind, got " + bv.kind());
		};
	}

	private static ImpulseWorkspace.ParamEntry toParamEntry(QueryParams.BoundValue bv, int defaultDomainId) {
		return switch (bv.kind()) {
			case NODE -> new ImpulseWorkspace.ParamScalar(ImpulseIsaTables.SCALAR_U64, true, (Long) bv.value());
			case NODES, FRONTIER, BITSET -> toFrontierEntry(bv, defaultDomainId);
			case BOOL -> new ImpulseWorkspace.ParamScalar(ImpulseIsaTables.SCALAR_BOOL_3VL, true,
					((Boolean) bv.value()) ? 1L : 0L);
			case INT ->
				new ImpulseWorkspace.ParamScalar(ImpulseIsaTables.SCALAR_I64, true, ((Integer) bv.value()).longValue());
			case LONG -> new ImpulseWorkspace.ParamScalar(ImpulseIsaTables.SCALAR_I64, true, (Long) bv.value());
			case FLOAT -> new ImpulseWorkspace.ParamScalar(ImpulseIsaTables.SCALAR_F64, true,
					Double.doubleToRawLongBits(((Float) bv.value()).doubleValue()));
			case DOUBLE -> new ImpulseWorkspace.ParamScalar(ImpulseIsaTables.SCALAR_F64, true,
					Double.doubleToRawLongBits((Double) bv.value()));
			case DECIMAL64 -> new ImpulseWorkspace.ParamScalar(ImpulseIsaTables.SCALAR_I64, true,
					((Decimal64) bv.value()).unscaled());
			case STRING -> new ImpulseWorkspace.ParamStr((String) bv.value());
			case BOOL_VECTOR -> new ImpulseWorkspace.ParamVec(buildBoolVec((boolean[]) bv.value()));
			case INT_VECTOR -> new ImpulseWorkspace.ParamVec(buildIntVec((int[]) bv.value()));
			case LONG_VECTOR -> new ImpulseWorkspace.ParamVec(buildLongVec((long[]) bv.value()));
			case FLOAT_VECTOR -> new ImpulseWorkspace.ParamVec(buildFloatVec((float[]) bv.value()));
			case DOUBLE_VECTOR -> new ImpulseWorkspace.ParamVec(buildDoubleVec((double[]) bv.value()));
			case DECIMAL64_VECTOR -> new ImpulseWorkspace.ParamVec(buildDecimalVec((Decimal64[]) bv.value()));
			case STRING_VECTOR -> new ImpulseWorkspace.ParamVec(buildStringVec((String[]) bv.value()));
			case SIDECAR -> buildSidecarParam((DomainSidecar) bv.value(), defaultDomainId);
		};
	}

	private static ImpulseWorkspace.ParamEntry buildSidecarParam(DomainSidecar sc, int defaultDomainId) {
		int len = (int) sc.count();
		OffHeapSlice data = sc.dataSlice();
		return switch (sc.dtype()) {
			case F32 -> {
				ImpulseVector v = new ImpulseVector();
				v.elemTag = ImpulseVector.TAG_F64;
				v.length = len;
				v.f32RoSlice = (len > 0) ? data : null;
				v.f32NanAsNull = (sc.nanPolicy() == DomainSidecar.NanPolicy.AS_NULL);
				v.validBitsSlice = sc.validBitsSlice();
				yield new ImpulseWorkspace.ParamVec(v);
			}
			case F64 -> {
				ImpulseVector v = new ImpulseVector();
				v.elemTag = ImpulseVector.TAG_F64;
				v.length = len;
				v.f64RoSlice = (len > 0) ? data : null;
				v.f32NanAsNull = (sc.nanPolicy() == DomainSidecar.NanPolicy.AS_NULL);
				v.validBitsSlice = sc.validBitsSlice();
				yield new ImpulseWorkspace.ParamVec(v);
			}
			case I64, U64 -> {
				ImpulseVector v = new ImpulseVector();
				v.elemTag = (sc.dtype() == DomainSidecar.Dtype.U64) ? ImpulseVector.TAG_U64 : ImpulseVector.TAG_I64;
				v.length = len;
				v.i64RoSlice = (len > 0) ? data : null;
				v.validBitsSlice = sc.validBitsSlice();
				yield new ImpulseWorkspace.ParamVec(v);
			}
			case FRONTIER_BITSET -> {
				int nw = (len > 0) ? ((len + 63) >>> 6) : 0;
				int card = 0;
				for (int wi = 0; wi < nw; wi++) {
					card += Long.bitCount(data.getLongLE((long) wi << 3));
				}
				long[] ids = new long[card];
				int k = 0;
				for (int wi = 0; wi < nw; wi++) {
					long w = data.getLongLE((long) wi << 3);
					long base = (long) wi << 6;
					while (w != 0L) {
						int b = Long.numberOfTrailingZeros(w);
						ids[k++] = base + b;
						w &= (w - 1L);
					}
				}
				yield new ImpulseWorkspace.ParamFrontier(defaultDomainId, ids);
			}
			case FRONTIER_U32 -> {
				long[] ids = new long[len];
				for (int i = 0; i < len; i++) {
					ids[i] = Integer.toUnsignedLong(data.getIntLE((long) i << 2));
				}
				yield new ImpulseWorkspace.ParamFrontier(defaultDomainId, ids);
			}
			case FRONTIER_U64 -> {
				long[] ids = new long[len];
				for (int i = 0; i < len; i++) {
					ids[i] = data.getLongLE((long) i << 3);
				}
				yield new ImpulseWorkspace.ParamFrontier(defaultDomainId, ids);
			}
			case I8, I16, I32, U8, U16, U32 -> throw new IllegalArgumentException(
					"Narrow integer sidecar dtype " + sc.dtype() + " must be mounted via CompositeSnapshotBuilder");
		};
	}

	private static long[] bitSetToLongs(ImpulseBitSet bs) {
		int card = (int) bs.cardinality();
		long[] out = new long[card];
		int idx = 0;
		for (int u = bs.nextSetBit(0); u >= 0 && idx < card; u = bs.nextSetBit(u + 1)) {
			out[idx++] = u;
		}
		return out;
	}

	private static ImpulseVector buildBoolVec(boolean[] arr) {
		ImpulseVector v = new ImpulseVector();
		v.elemTag = ImpulseVector.TAG_BOOL_3VL;
		v.length = arr.length;
		int words = (arr.length + 63) >>> 6;
		v.boolDataBits = new long[words];
		for (int i = 0; i < arr.length; i++) {
			if (arr[i]) {
				v.boolDataBits[i >>> 6] |= (1L << i);
			}
		}
		return v;
	}

	private static ImpulseVector buildIntVec(int[] arr) {
		ImpulseVector v = new ImpulseVector();
		v.elemTag = ImpulseVector.TAG_I64;
		v.length = arr.length;
		v.i64Data = new long[arr.length];
		for (int i = 0; i < arr.length; i++) {
			v.i64Data[i] = arr[i];
		}
		return v;
	}

	private static ImpulseVector buildLongVec(long[] arr) {
		ImpulseVector v = new ImpulseVector();
		v.elemTag = ImpulseVector.TAG_I64;
		v.length = arr.length;
		v.i64Data = arr.clone();
		return v;
	}

	private static ImpulseVector buildFloatVec(float[] arr) {
		ImpulseVector v = new ImpulseVector();
		v.elemTag = ImpulseVector.TAG_F64;
		v.length = arr.length;
		v.f64Data = new double[arr.length];
		for (int i = 0; i < arr.length; i++) {
			v.f64Data[i] = arr[i];
		}
		return v;
	}

	private static ImpulseVector buildDoubleVec(double[] arr) {
		ImpulseVector v = new ImpulseVector();
		v.elemTag = ImpulseVector.TAG_F64;
		v.length = arr.length;
		v.f64Data = arr.clone();
		return v;
	}

	private static ImpulseVector buildDecimalVec(Decimal64[] arr) {
		ImpulseVector v = new ImpulseVector();
		v.elemTag = ImpulseVector.TAG_I64;
		v.length = arr.length;
		v.i64Data = new long[arr.length];
		int words = (arr.length + 63) >>> 6;
		long[] valid = null;
		for (int i = 0; i < arr.length; i++) {
			if (arr[i] != null) {
				v.i64Data[i] = arr[i].unscaled();
				if (valid != null) {
					valid[i >>> 6] |= (1L << i);
				}
			} else {
				if (valid == null) {
					valid = new long[words];
					for (int j = 0; j < i; j++) {
						valid[j >>> 6] |= (1L << j);
					}
				}
			}
		}
		v.validBits = valid;
		return v;
	}

	private static ImpulseVector buildStringVec(String[] arr) {
		ImpulseVector v = new ImpulseVector();
		v.elemTag = ImpulseVector.TAG_STR;
		v.length = arr.length;
		v.strData = arr.clone();
		int words = (arr.length + 63) >>> 6;
		long[] valid = null;
		for (int i = 0; i < arr.length; i++) {
			if (arr[i] != null) {
				if (valid != null) {
					valid[i >>> 6] |= (1L << i);
				}
			} else if (valid == null) {
				valid = new long[words];
				for (int j = 0; j < i; j++) {
					valid[j >>> 6] |= (1L << j);
				}
			}
		}
		v.validBits = valid;
		return v;
	}

	private final class GraphSessionImpl implements GraphSession {
		private final ActiveEpoch pinnedEpoch;
		private final AtomicBoolean sessionClosed = new AtomicBoolean(false);
		private final AtomicInteger sessionRefs = new AtomicInteger(1);

		GraphSessionImpl(ActiveEpoch pinnedEpoch) {
			this.pinnedEpoch = pinnedEpoch;
		}

		private void acquireRef() {
			while (true) {
				if (sessionClosed.get()) {
					throw new IllegalStateException("GraphSession is already closed");
				}
				int cur = sessionRefs.get();
				if (cur <= 0) {
					throw new IllegalStateException("GraphSession is already closed");
				}
				if (sessionRefs.compareAndSet(cur, cur + 1)) {
					return;
				}
			}
		}

		private void releaseRef() {
			if (sessionRefs.decrementAndGet() == 0) {
				pinnedEpoch.unpin();
			}
		}

		@Override
		public long generation() {
			acquireRef();
			try {
				return pinnedEpoch.generation;
			} finally {
				releaseRef();
			}
		}

		@Override
		public List<DomainMeta> domains() {
			acquireRef();
			try {
				List<DomainMeta> list = pinnedEpoch.snapshot.getDomains();
				return list != null ? List.copyOf(list) : List.of();
			} finally {
				releaseRef();
			}
		}

		@Override
		public DomainMeta domainMeta(String name) {
			acquireRef();
			try {
				return pinnedEpoch.snapshot.getDomainMeta(name);
			} finally {
				releaseRef();
			}
		}

		@Override
		public Set<String> relationNames() {
			acquireRef();
			try {
				Set<String> names = pinnedEpoch.snapshot.getRelationNames();
				return names != null ? Set.copyOf(names) : Set.of();
			} finally {
				releaseRef();
			}
		}

		@Override
		public QueryResult execute(QueryLanguage language, String source, QueryParams params) {
			acquireRef();
			try {
				return executeOnEpoch(pinnedEpoch, language, source, params, null);
			} finally {
				releaseRef();
			}
		}

		@Override
		public QueryResult execute(QueryLanguage language, String source, QueryParams params,
				QueryWorkspace workspace) {
			acquireRef();
			try {
				return executeOnEpoch(pinnedEpoch, language, source, params, workspace);
			} finally {
				releaseRef();
			}
		}

		@Override
		public void close() {
			if (sessionClosed.compareAndSet(false, true)) {
				releaseRef();
			}
		}
	}
}
