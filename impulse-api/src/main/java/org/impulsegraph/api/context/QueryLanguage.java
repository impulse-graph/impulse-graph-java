package org.impulsegraph.api.context;

/**
 * Explicit query language discriminator for {@link GraphContext} execution.
 * Impulse never guesses query languages from string heuristics.
 */
public enum QueryLanguage {
	/**
	 * openCypher declarative graph query language ({@code MATCH ... RETURN ...}).
	 */
	IMP_CYPHER,
	/** ImpK array, vector, and 64-lane SpMM DSL ({@code .impk}). */
	IMPK,
	/** ImpLog declarative Datalog and ReBAC logic DSL ({@code .implog}). */
	IMPLOG,
	/** ImpScheme canonical v0.11 S-expression IR ({@code .impscm}). */
	IMPSCHEME
}
