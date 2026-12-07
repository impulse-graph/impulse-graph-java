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
import java.lang.foreign.Arena;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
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
 * <li>Lock-free bounded proc/plan cache ({@link ConcurrentHashMap} + FIFO
 * trim)</li>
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
			Map<String, Integer> paramNameToId, List<OutputColumnMeta> outputSchema, int startDomainId, int finalFReg,
			boolean scalarResult, boolean allowLegacySeedSlot0) {
	}

	private static final class ActiveEpoch {
		final long generation;
		final ImpulseGraphSnapshot snapshot;
		final Arena ownedArena; // non-null when GraphContext opened the snapshot itself
		final AtomicBoolean closeSnapshotOnRetire;
		final ImpulseSnapshotView view;
		final int[] domainCards;
		final int maxDomainCard;
		final ImpulseInterpreter.SnapshotBinding binding;

		// Lock-free proc cache: pinned plans are exempt from LRU/FIFO eviction
		final ConcurrentHashMap<PlanKey, BoundPlan> pinnedPlans = new ConcurrentHashMap<>();
		final ConcurrentHashMap<PlanKey, BoundPlan> adHocPlans = new ConcurrentHashMap<>();
		final ConcurrentLinkedQueue<PlanKey> adHocOrder = new ConcurrentLinkedQueue<>();

		// Refcount-driven epoch lifecycle (ReentrantLock+Condition avoids Java 21
		// vthread carrier pinning)
		final AtomicInteger inFlight = new AtomicInteger(0);
		final AtomicBoolean retiring = new AtomicBoolean(false);
		final AtomicBoolean resourcesClosed = new AtomicBoolean(false);
		final ReentrantLock drainLock = new ReentrantLock();
		final Condition drainCondition = drainLock.newCondition();

		ActiveEpoch(long generation, ImpulseGraphSnapshot snapshot, Arena ownedArena, boolean closeSnapshotOnRetire) {
			this.generation = generation;
			this.snapshot = Objects.requireNonNull(snapshot, "snapshot must not be null");
			this.ownedArena = ownedArena;
			this.closeSnapshotOnRetire = new AtomicBoolean(closeSnapshotOnRetire);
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
			if (closeSnapshotOnRetire.get()) {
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
		Arena arena = Arena.ofShared();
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

	private GraphContextImpl(ImpulseGraphSnapshot initialSnapshot, Arena ownedArena, boolean closeSnapshotOnRetire,
			GraphContextConfig config) {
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
				BoundPlan existing = ep.adHocPlans.remove(k);
				return existing != null ? existing : compilePlan(ep, k);
			});
			ep.adHocPlans.remove(key);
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
		return ep.pinnedPlans.size() + ep.adHocPlans.size();
	}

	@Override
	public void clearPlanCache() {
		ActiveEpoch ep = activeEpoch.get();
		ep.adHocPlans.clear();
		ep.adHocOrder.clear();
	}

	@Override
	public void swap(Path nextSnapshotPath) throws InterruptedException {
		Objects.requireNonNull(nextSnapshotPath, "nextSnapshotPath must not be null");
		if (closed.get()) {
			throw new IllegalStateException("GraphContext is closed");
		}
		Arena nextArena = Arena.ofShared();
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

	private static void closeCandidate(ImpulseGraphSnapshot snap, Arena arena, boolean closeSnap) {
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

	private void swapInternal(ImpulseGraphSnapshot nextSnapshot, Arena nextOwnedArena, boolean closeNewOnRetire,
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

			if (overrideClosePreviousOnDrain != null) {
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
		blue.retireAndAwaitDrain(config.drainTimeout().toNanos());
	}

	private void recompileForSwap(ActiveEpoch blue, ActiveEpoch green) {
		// 1. Pinned plans ALWAYS recompile eagerly (abort swap on any failure)
		for (PlanKey key : blue.pinnedPlans.keySet()) {
			green.pinnedPlans.put(key, compilePlan(green, key));
		}

		// 2. Unpinned ad-hoc plans follow SwapPolicy
		if (config.swapPolicy() == GraphContextConfig.SwapPolicy.LAZY_EVICT) {
			return;
		}
		List<PlanKey> adHocKeys = new ArrayList<>(blue.adHocPlans.keySet());
		for (PlanKey key : adHocKeys) {
			if (green.pinnedPlans.containsKey(key)) {
				continue;
			}
			try {
				BoundPlan recompiled = compilePlan(green, key);
				green.adHocPlans.put(key, recompiled);
				green.adHocOrder.offer(key);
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
			if (!qwi.tryAcquireUse()) {
				throw new IllegalStateException(
						"QueryWorkspace is already in use by another concurrent query execution");
			}
			acquiredCallerWs = qwi;
			try {
				ws = qwi.unwrapFor(ep.maxDomainCard);
			} catch (Throwable t) {
				qwi.releaseUse();
				throw t;
			}
		}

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

			return DefaultQueryResult.materialize(ws, ep.generation, plan.startDomainId(), plan.finalFReg(),
					plan.scalarResult(), plan.outputSchema(), ep.maxDomainCard);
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
		Map<String, String> referencedParamTypes = normalizeAndFilterParamTypes(language, source, paramTypes);
		PlanKey key = new PlanKey(language, source, referencedParamTypes);
		BoundPlan hit = ep.pinnedPlans.get(key);
		if (hit != null) {
			return hit;
		}
		hit = ep.adHocPlans.get(key);
		if (hit != null) {
			return hit;
		}
		if (config.maxCachedPlans() == 0) {
			return compilePlan(ep, key);
		}
		BoundPlan compiled = compilePlan(ep, key);
		BoundPlan prev = ep.adHocPlans.putIfAbsent(key, compiled);
		if (prev != null) {
			return prev;
		}
		ep.adHocOrder.offer(key);
		trimAdHocCache(ep);
		return compiled;
	}

	private void trimAdHocCache(ActiveEpoch ep) {
		int cap = config.maxCachedPlans();
		while (ep.adHocPlans.size() > cap) {
			PlanKey oldest = ep.adHocOrder.poll();
			if (oldest == null) {
				break;
			}
			ep.adHocPlans.remove(oldest);
		}
	}

	private BoundPlan compilePlan(ActiveEpoch ep, PlanKey key) {
		ImpulseQueryCompiler compiler = ImpulseCompilerRegistry.getCompiler();
		ImpulseQueryCompiler.CompiledPlanSpec spec = compiler.compile(key.language(), key.source(), ep.snapshot,
				key.paramTypes());
		ImpulseImpbContainer container = ImpulseImpbContainer.decode(spec.impbBytes());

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
		return new BoundPlan(container, jit, spec.paramNameToId(), spec.outputSchema(), spec.startDomainId(),
				spec.finalFReg(), spec.scalarResult(), spec.allowLegacySeedSlot0());
	}

	private static Map<String, String> normalizeAndFilterParamTypes(QueryLanguage language, String source,
			Map<String, String> paramTypes) {
		if (paramTypes == null || paramTypes.isEmpty()) {
			return Map.of();
		}
		Map<String, String> filtered = new java.util.LinkedHashMap<>();
		for (Map.Entry<String, String> e : paramTypes.entrySet()) {
			String pname = QueryParams.normalizeName(e.getKey());
			if (containsParamReference(source, pname) || (language == QueryLanguage.IMPLOG && "$seed".equals(pname))) {
				filtered.put(pname, e.getValue());
			}
		}
		return filtered.isEmpty() ? Map.of() : filtered;
	}

	private static boolean containsParamReference(String source, String pname) {
		int idx = 0;
		int pLen = pname.length();
		int sLen = source.length();
		while ((idx = source.indexOf(pname, idx)) >= 0) {
			int end = idx + pLen;
			boolean boundaryAfter = (end == sLen)
					|| !(Character.isLetterOrDigit(source.charAt(end)) || source.charAt(end) == '_');
			if (boundaryAfter) {
				return true;
			}
			idx = end;
		}
		return false;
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
			if (plan.allowLegacySeedSlot0() && slot == 0 && isSeedKind(bv.kind())) {
				ws.params.put(0, toFrontierEntry(bv, plan.startDomainId()));
			} else {
				ws.params.put(slot, toParamEntry(bv, plan.startDomainId()));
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
