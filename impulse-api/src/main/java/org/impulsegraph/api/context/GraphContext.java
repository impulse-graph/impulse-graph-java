package org.impulsegraph.api.context;

import org.impulsegraph.api.ImpulseGraphSnapshot;
import org.impulsegraph.api.meta.DomainMeta;
import org.impulsegraph.api.meta.SnapshotHeader;
import org.impulsegraph.api.spi.ImpulseEngineRegistry;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Thread-safe, virtual-thread-safe logical query context over one or more
 * physical {@link ImpulseGraphSnapshot}s.
 *
 * <p>
 * Owns:
 * <ul>
 * <li>Active snapshot epoch &amp; blue/green atomic swap manager</li>
 * <li>Lock-free bounded MSSQL-style proc/plan cache (pinned + ad-hoc
 * plans)</li>
 * <li>Bounded {@code Semaphore}-guarded VM workspace pool (plus optional
 * caller-owned {@link QueryWorkspace})</li>
 * </ul>
 */
public interface GraphContext extends AutoCloseable {

	static GraphContext open(Path snapshotPath) {
		return open(snapshotPath, GraphContextConfig.defaults());
	}

	static GraphContext open(Path snapshotPath, GraphContextConfig config) {
		Objects.requireNonNull(snapshotPath, "snapshotPath must not be null");
		Objects.requireNonNull(config, "config must not be null");
		return ImpulseEngineRegistry.getProvider().createContext(snapshotPath, config);
	}

	static GraphContext of(ImpulseGraphSnapshot snapshot) {
		return of(snapshot, GraphContextConfig.defaults());
	}

	static GraphContext of(ImpulseGraphSnapshot snapshot, GraphContextConfig config) {
		Objects.requireNonNull(snapshot, "snapshot must not be null");
		Objects.requireNonNull(config, "config must not be null");
		return ImpulseEngineRegistry.getProvider().createContext(snapshot, false, config);
	}

	// --- Logical catalog inspection (immutable metadata; federation-ready) ---

	long generation();

	List<SnapshotHeader> snapshotHeaders();

	List<DomainMeta> domains();

	DomainMeta domainMeta(String name);

	Set<String> relationNames();

	GraphContextConfig config();

	// --- Epoch-pinned sessions & caller-owned workspaces ---

	GraphSession openSession();

	QueryWorkspace allocateWorkspace();

	// --- Explicit per-language auto-cached execution ---

	QueryResult execute(QueryLanguage language, String source, QueryParams params);

	QueryResult execute(QueryLanguage language, String source, QueryParams params, QueryWorkspace workspace);

	default QueryResult impCypher(String query) {
		return impCypher(query, QueryParams.empty());
	}

	default QueryResult impCypher(String query, QueryParams params) {
		return execute(QueryLanguage.IMP_CYPHER, query, params);
	}

	default QueryResult impCypher(String query, QueryParams params, QueryWorkspace workspace) {
		return execute(QueryLanguage.IMP_CYPHER, query, params, workspace);
	}

	default QueryResult impK(String script) {
		return impK(script, QueryParams.empty());
	}

	default QueryResult impK(String script, QueryParams params) {
		return execute(QueryLanguage.IMPK, script, params);
	}

	default QueryResult impK(String script, QueryParams params, QueryWorkspace workspace) {
		return execute(QueryLanguage.IMPK, script, params, workspace);
	}

	/** Returns a typed fluent facade over all 16 {@code OP_GRAPH_KERNEL} subops. */
	default GraphKernels kernels() {
		return new GraphKernels(this::impK);
	}

	default QueryResult impLog(String program) {
		return impLog(program, QueryParams.empty());
	}

	default QueryResult impLog(String program, QueryParams params) {
		return execute(QueryLanguage.IMPLOG, program, params);
	}

	default QueryResult impLog(String program, QueryParams params, QueryWorkspace workspace) {
		return execute(QueryLanguage.IMPLOG, program, params, workspace);
	}

	default QueryResult impScheme(String sexpr) {
		return impScheme(sexpr, QueryParams.empty());
	}

	default QueryResult impScheme(String sexpr, QueryParams params) {
		return execute(QueryLanguage.IMPSCHEME, sexpr, params);
	}

	default QueryResult impScheme(String sexpr, QueryParams params, QueryWorkspace workspace) {
		return execute(QueryLanguage.IMPSCHEME, sexpr, params, workspace);
	}

	// --- Proc-cache pinning & inspection ---

	void pin(QueryLanguage language, String source, Map<String, String> paramTypes);

	default void pin(QueryLanguage language, String source) {
		pin(language, source, Map.of());
	}

	int pinnedPlanCount();

	int cachedPlanCount();

	void clearPlanCache();

	// --- Blue/green atomic swap ---

	void swap(Path nextSnapshotPath) throws InterruptedException;

	void swap(ImpulseGraphSnapshot nextSnapshot, boolean closePreviousOnDrain) throws InterruptedException;

	@Override
	void close();
}
