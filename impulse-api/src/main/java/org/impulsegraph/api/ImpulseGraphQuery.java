package org.impulsegraph.api;

import org.impulsegraph.api.context.QueryLanguage;
import org.impulsegraph.api.spi.ImpulseCompilerRegistry;
import org.impulsegraph.api.spi.ImpulseQueryCompiler;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Strongly-typed, serializable representation of a graph query (e.g.
 * reachability, transitive closure, set algebra, neighborhood extraction).
 *
 * <p>
 * Queries are immutable ImpScheme v0.11 pipelines with no reference to any
 * graph instance.
 * </p>
 *
 * @param <R>
 *            Return type of the query result (e.g. ImpulseBitSet, long[],
 *            Double, Long)
 */
public interface ImpulseGraphQuery<R> {

	/**
	 * Obtains a new {@link ImpulseQueryBuilder} instance to construct a query
	 * pipeline.
	 */
	static <R> ImpulseQueryBuilder<R> builder() {
		return new ImpulseQueryBuilder<>();
	}

	/**
	 * Executes this query against a target {@link ImpulseGraphSnapshot} with the
	 * specified input seed or frontier.
	 */
	R execute(ImpulseGraphSnapshot snapshot, Object input);

	/**
	 * Returns the canonical ImpScheme ({@code .impscm}) S-expression text
	 * representing this query.
	 */
	String toImpScheme();

	/**
	 * Returns the string name or structural operation description of this query.
	 */
	String getOperationName();

	/**
	 * Returns the immutable map of bound parameters for this query.
	 */
	default Map<String, Object> getParameters() {
		return Map.of();
	}

	/**
	 * Returns the immutable ordered list of canonical S-expression step strings in
	 * this query pipeline.
	 */
	default List<String> getSteps() {
		return List.of();
	}

	/**
	 * Returns a human-readable ImpScheme S-expression text representation of this
	 * query.
	 */
	default String exportAst() {
		String scm = toImpScheme();
		return scm != null ? scm : "()";
	}

	/**
	 * Compiles and disassembles this query into Impulse VM v0.11 bytecode assembly
	 * format ({@code .impas}) via {@link ImpulseCompilerRegistry}.
	 */
	default String disassemble(ImpulseGraphSnapshot snapshot) {
		Objects.requireNonNull(snapshot, "snapshot must not be null");
		ImpulseQueryCompiler compiler = ImpulseCompilerRegistry.getCompiler();
		ImpulseQueryCompiler.CompiledPlanSpec plan = compiler.compile(QueryLanguage.IMPSCHEME, toImpScheme(), snapshot,
				Map.of());
		return compiler.disassemble(plan.impbBytes());
	}
}
