package org.impulsegraph.api.context;

import org.impulsegraph.api.meta.DomainMeta;

import java.util.List;
import java.util.Set;

/**
 * Epoch-pinned execution session created by {@link GraphContext#openSession()}.
 *
 * <p>
 * All queries executed on a {@code GraphSession} run against the exact same
 * snapshot generation, ensuring dense node IDs and {@link FrontierHandle}s
 * remain consistent across multi-step pipelines even while concurrent
 * blue/green {@link GraphContext#swap(java.nio.file.Path)} calls occur.
 *
 * <p>
 * Always close sessions promptly (e.g. via try-with-resources or Kotlin
 * {@code withSession { ... }}) so retired epochs can drain and release their
 * off-heap {@code Arena}s.
 */
public interface GraphSession extends AutoCloseable {

	long generation();

	List<DomainMeta> domains();

	DomainMeta domainMeta(String name);

	Set<String> relationNames();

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

	/**
	 * Returns a typed fluent facade over all 16 {@code OP_GRAPH_KERNEL} subops
	 * pinned to this session's epoch.
	 */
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

	@Override
	void close();
}
