package org.impulsegraph.api;

import org.impulsegraph.api.bitset.ImpulseBitSet;
import org.impulsegraph.api.context.GraphContext;
import org.impulsegraph.api.context.QueryLanguage;
import org.impulsegraph.api.context.QueryParams;
import org.impulsegraph.api.context.QueryResult;
import org.impulsegraph.api.spi.ImpulseCompilerRegistry;
import org.impulsegraph.api.spi.ImpulseQueryCompiler;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

/**
 * Fluent builder for constructing immutable {@link ImpulseGraphQuery} pipelines
 * lowered onto canonical ImpScheme v0.11 ({@code .impscm}) and compiled via
 * {@link ImpulseCompilerRegistry}.
 *
 * @param <R>
 *            Expected return type of the query pipeline result.
 */
public class ImpulseQueryBuilder<R> {

	private enum StepKind {
		WALK_FWD, WALK_REV, WALK_BOTH, WALK_OUT_UNION, WALK_IN_UNION, WALK_BOTH_UNION, WALK_FWD_CEL, WALK_REV_CEL, WALK_FWD_ATTR, WALK_FWD_LABEL, WALK_STATE, FILTER_CEL, FILTER_NODE_ATTR, PROJECT_STATE, PROJECT_EXPR, VECTOR_RERANK, REPEAT, REPEAT_UNTIL_STABLE, ISLAND_DETECT, REBAC_CHECK, MOTIF_MATCH_3, REDUCE_SUM, REDUCE_MAX, REDUCE_MIN, REDUCE_ARGMAX, REDUCE_ARGMIN, REDUCE_FIRST, COLLECT
	}

	private record Step(StepKind kind, String rel, List<String> rels, String attr, String op, double numVal,
			String expr, int count, int aux1, int aux2, float[] vec, ReturnType returnType, List<Step> subSteps) {

		Step {
			rels = rels != null ? List.copyOf(rels) : List.of();
			vec = vec != null ? Arrays.copyOf(vec, vec.length) : null;
			subSteps = subSteps != null ? List.copyOf(subSteps) : List.of();
		}

		String toDisplaySexp() {
			return switch (kind) {
				case WALK_FWD -> "(walk :fwd \"" + escapeScm(rel) + "\")";
				case WALK_REV -> "(walk :rev \"" + escapeScm(rel) + "\")";
				case WALK_BOTH -> "(walk :both \"" + escapeScm(rel) + "\")";
				case WALK_OUT_UNION -> "(walk-union :fwd " + joinQuoted(rels) + ")";
				case WALK_IN_UNION -> "(walk-union :rev " + joinQuoted(rels) + ")";
				case WALK_BOTH_UNION -> "(walk-union :both " + joinQuoted(rels) + ")";
				case WALK_FWD_CEL -> "(walk :fwd \"" + escapeScm(rel) + "\" (cel \"" + escapeScm(expr) + "\"))";
				case WALK_REV_CEL -> "(walk :rev \"" + escapeScm(rel) + "\" (cel \"" + escapeScm(expr) + "\"))";
				case WALK_FWD_ATTR -> "(walk :fwd \"" + escapeScm(rel) + "\" (filter-attr \"" + escapeScm(attr) + "\" "
						+ op + " " + numVal + "))";
				case WALK_FWD_LABEL -> "(walk :fwd \"" + escapeScm(rel) + "\" \"" + escapeScm(expr) + "\")";
				case WALK_STATE -> "(walk-edge-state \"" + escapeScm(rel) + "\" \"" + escapeScm(expr) + "\")";
				case FILTER_CEL -> "(filter (cel \"" + escapeScm(expr) + "\"))";
				case FILTER_NODE_ATTR -> "(filter-node \"" + escapeScm(attr) + "\" " + op + " " + numVal + ")";
				case PROJECT_STATE -> "(project (cel \"" + escapeScm(expr) + "\"))";
				case PROJECT_EXPR ->
					"(project-expression \"" + escapeScm(attr) + "\" " + op + " \"" + escapeScm(expr) + "\")";
				case VECTOR_RERANK -> "(vector-rerank " + aux1 + " " + aux2 + ")";
				case REPEAT -> "(repeat " + count + " " + renderProgram(subSteps) + ")";
				case REPEAT_UNTIL_STABLE -> "(repeat-until-stable " + renderProgram(subSteps) + ")";
				case ISLAND_DETECT -> "(island-detect " + aux1 + " " + aux2 + ")";
				case REBAC_CHECK -> "(rebac-check \"" + escapeScm(expr) + "\")";
				case MOTIF_MATCH_3 -> "(motif-match-3)";
				case REDUCE_SUM -> "(reduce :sum)";
				case REDUCE_MAX -> "(reduce :max)";
				case REDUCE_MIN -> "(reduce :min)";
				case REDUCE_ARGMAX -> "(reduce :argmax)";
				case REDUCE_ARGMIN -> "(reduce :argmin)";
				case REDUCE_FIRST -> "(reduce :first)";
				case COLLECT -> "(collect :" + returnType.name().toLowerCase() + ")";
			};
		}
	}

	private String entityType;
	private ArgType inputArgType;
	private final List<Step> steps = new ArrayList<>();
	private final Map<String, Object> parameters = new LinkedHashMap<>();

	/**
	 * Default constructor for creating an uninitialized QueryBuilder.
	 */
	public ImpulseQueryBuilder() {
	}

	/**
	 * Define the input seed entity type and argument type for the query pipeline.
	 */
	public ImpulseQueryBuilder<R> input(String entityType, ArgType argType) {
		this.entityType = Objects.requireNonNull(entityType, "entityType must not be null");
		this.inputArgType = Objects.requireNonNull(argType, "argType must not be null");
		return this;
	}

	/**
	 * Bind a named parameter value (e.g. "@P1", "FRUIT" or "@minVoltage", 0.95).
	 */
	public ImpulseQueryBuilder<R> bindParameter(String name, Object value) {
		Objects.requireNonNull(name, "parameter name must not be null");
		Objects.requireNonNull(value, "parameter value must not be null");
		validateUserParamName(name);
		this.parameters.put(name, value);
		return this;
	}

	/**
	 * Bind multiple named parameters.
	 */
	public ImpulseQueryBuilder<R> bindParameters(Map<String, Object> params) {
		if (params != null) {
			params.forEach((k, v) -> {
				Objects.requireNonNull(k, "parameter name must not be null");
				Objects.requireNonNull(v, "parameter value must not be null");
				validateUserParamName(k);
				this.parameters.put(k, v);
			});
		}
		return this;
	}

	private static String validateUserParamName(String rawKey) {
		String trimmed = rawKey.trim();
		String clean = (trimmed.startsWith("@") || trimmed.startsWith("$")) ? trimmed.substring(1) : trimmed;
		QueryParams.normalizeName(clean);
		if ("__seed".equals(clean) || clean.startsWith("__branch")) {
			throw new IllegalArgumentException("Reserved internal parameter name: '" + rawKey + "'");
		}
		return clean;
	}

	/**
	 * Returns an unmodifiable snapshot of bound parameters configured on this
	 * builder.
	 */
	public Map<String, Object> getParameters() {
		return Collections.unmodifiableMap(new LinkedHashMap<>(parameters));
	}

	/**
	 * Add a CSR forward edge walk step over the specified relation name.
	 */
	public ImpulseQueryBuilder<R> walkEdge(String relationName) {
		Objects.requireNonNull(relationName, "relationName must not be null");
		steps.add(new Step(StepKind.WALK_FWD, relationName, null, null, null, 0.0, null, 0, 0, 0, null, null, null));
		return this;
	}

	/**
	 * Walk forward along a specific edge relation, applying state projections.
	 */
	public ImpulseQueryBuilder<R> walkEdgeWithState(String relationName, String stateProjections) {
		Objects.requireNonNull(relationName, "relationName must not be null");
		steps.add(new Step(StepKind.WALK_STATE, relationName, null, null, null, 0.0,
				stateProjections != null ? stateProjections : "", 0, 0, 0, null, null, null));
		return this;
	}

	/**
	 * Apply in-domain state projections on the active frontier.
	 */
	public ImpulseQueryBuilder<R> projectState(String projectionExpr) {
		steps.add(new Step(StepKind.PROJECT_STATE, null, null, null, null, 0.0,
				projectionExpr != null ? projectionExpr : "", 0, 0, 0, null, null, null));
		return this;
	}

	/**
	 * Add a filtered CSR edge walk step with an embedded CEL expression.
	 */
	public ImpulseQueryBuilder<R> walkEdgeWithCel(String relationName, String celExpr) {
		Objects.requireNonNull(relationName, "relationName must not be null");
		Objects.requireNonNull(celExpr, "celExpr must not be null");
		steps.add(new Step(StepKind.WALK_FWD_CEL, relationName, null, null, null, 0.0, celExpr, 0, 0, 0, null, null,
				null));
		return this;
	}

	/**
	 * Filter active candidate node set with an embedded CEL expression.
	 */
	public ImpulseQueryBuilder<R> filterWithCel(String celExpr) {
		Objects.requireNonNull(celExpr, "celExpr must not be null");
		steps.add(new Step(StepKind.FILTER_CEL, null, null, null, null, 0.0, celExpr, 0, 0, 0, null, null, null));
		return this;
	}

	/**
	 * Filter active candidate node set with an embedded CEL expression.
	 */
	public ImpulseQueryBuilder<R> filter(String celExpr) {
		return filterWithCel(celExpr);
	}

	/**
	 * Add a filtered CSR edge walk step over the relation name matching a specific
	 * label.
	 */
	public ImpulseQueryBuilder<R> walkEdgeFiltered(String relationName, String filterLabel) {
		Objects.requireNonNull(relationName, "relationName must not be null");
		Objects.requireNonNull(filterLabel, "filterLabel must not be null");
		steps.add(new Step(StepKind.WALK_FWD_LABEL, relationName, null, null, null, 0.0, filterLabel, 0, 0, 0, null,
				null, null));
		return this;
	}

	/**
	 * Walk to target relation domain nodes.
	 */
	public ImpulseQueryBuilder<R> walkTarget(String relationName) {
		return walkEdge(relationName);
	}

	/**
	 * Add a reverse (CSC) edge walk step over the relation name.
	 */
	public ImpulseQueryBuilder<R> walkReverse(String relationName) {
		Objects.requireNonNull(relationName, "relationName must not be null");
		steps.add(new Step(StepKind.WALK_REV, relationName, null, null, null, 0.0, null, 0, 0, 0, null, null, null));
		return this;
	}

	/**
	 * Walk both outgoing (CSR) and incoming (CSC) edges over the relation name.
	 */
	public ImpulseQueryBuilder<R> walkBoth(String relationName) {
		Objects.requireNonNull(relationName, "relationName must not be null");
		steps.add(new Step(StepKind.WALK_BOTH, relationName, null, null, null, 0.0, null, 0, 0, 0, null, null, null));
		return this;
	}

	/**
	 * Walk outgoing edges across the union of multiple relation names.
	 */
	public ImpulseQueryBuilder<R> walkOutUnion(String... relationNames) {
		Objects.requireNonNull(relationNames, "relationNames must not be null");
		if (relationNames.length == 0) {
			return this;
		}
		if (relationNames.length == 1) {
			return walkEdge(relationNames[0]);
		}
		List<String> list = validateRelations(relationNames);
		steps.add(
				new Step(StepKind.WALK_OUT_UNION, list.get(0), list, null, null, 0.0, null, 0, 0, 0, null, null, null));
		return this;
	}

	/**
	 * Walk incoming edges across the union of multiple relation names.
	 */
	public ImpulseQueryBuilder<R> walkInUnion(String... relationNames) {
		Objects.requireNonNull(relationNames, "relationNames must not be null");
		if (relationNames.length == 0) {
			return this;
		}
		if (relationNames.length == 1) {
			return walkReverse(relationNames[0]);
		}
		List<String> list = validateRelations(relationNames);
		steps.add(
				new Step(StepKind.WALK_IN_UNION, list.get(0), list, null, null, 0.0, null, 0, 0, 0, null, null, null));
		return this;
	}

	/**
	 * Walk both outgoing and incoming edges across the union of multiple relation
	 * names.
	 */
	public ImpulseQueryBuilder<R> walkBothUnion(String... relationNames) {
		Objects.requireNonNull(relationNames, "relationNames must not be null");
		if (relationNames.length == 0) {
			return this;
		}
		if (relationNames.length == 1) {
			return walkBoth(relationNames[0]);
		}
		List<String> list = validateRelations(relationNames);
		steps.add(new Step(StepKind.WALK_BOTH_UNION, list.get(0), list, null, null, 0.0, null, 0, 0, 0, null, null,
				null));
		return this;
	}

	/**
	 * Append a vector rerank step over the active frontier.
	 */
	public ImpulseQueryBuilder<R> vectorRerank(float[] queryVector, int attrId, int metric) {
		Objects.requireNonNull(queryVector, "queryVector must not be null");
		steps.add(new Step(StepKind.VECTOR_RERANK, null, null, null, null, 0.0, null, 0, attrId, metric, queryVector,
				null, null));
		return this;
	}

	/**
	 * Add a reverse (CSC) edge walk step with an embedded CEL expression.
	 */
	public ImpulseQueryBuilder<R> walkReverseWithCel(String relationName, String celExpr) {
		Objects.requireNonNull(relationName, "relationName must not be null");
		Objects.requireNonNull(celExpr, "celExpr must not be null");
		steps.add(new Step(StepKind.WALK_REV_CEL, relationName, null, null, null, 0.0, celExpr, 0, 0, 0, null, null,
				null));
		return this;
	}

	/**
	 * Repeat a sub-query pipeline a fixed number of times.
	 */
	public ImpulseQueryBuilder<R> repeat(Function<ImpulseQueryBuilder<R>, ImpulseQueryBuilder<R>> stepFn, int count) {
		Objects.requireNonNull(stepFn, "stepFn must not be null");
		if (count < 0) {
			throw new IllegalArgumentException("repeat count must be >= 0, got " + count);
		}
		ImpulseQueryBuilder<R> subBuilder = new ImpulseQueryBuilder<>();
		subBuilder.bindParameters(this.parameters);
		stepFn.apply(subBuilder);
		steps.add(new Step(StepKind.REPEAT, null, null, null, null, 0.0, null, count, 0, 0, null, null,
				List.copyOf(subBuilder.steps)));
		return this;
	}

	public ImpulseQueryBuilder<R> repeat(int count, Function<ImpulseQueryBuilder<R>, ImpulseQueryBuilder<R>> stepFn) {
		return repeat(stepFn, count);
	}

	/**
	 * Repeat a sub-query pipeline until candidate set generation converges.
	 */
	public ImpulseQueryBuilder<R> repeatUntilStable(Function<ImpulseQueryBuilder<R>, ImpulseQueryBuilder<R>> stepFn) {
		Objects.requireNonNull(stepFn, "stepFn must not be null");
		ImpulseQueryBuilder<R> subBuilder = new ImpulseQueryBuilder<>();
		subBuilder.bindParameters(this.parameters);
		stepFn.apply(subBuilder);
		steps.add(new Step(StepKind.REPEAT_UNTIL_STABLE, null, null, null, null, 0.0, null, 0, 0, 0, null, null,
				List.copyOf(subBuilder.steps)));
		return this;
	}

	/**
	 * Add a filtered CSR edge walk step based on numeric edge attribute comparison.
	 */
	public ImpulseQueryBuilder<R> walkEdgeFilteredAttribute(String relationName, String attributeName, String op,
			double value) {
		Objects.requireNonNull(relationName, "relationName must not be null");
		Objects.requireNonNull(attributeName, "attributeName must not be null");
		Objects.requireNonNull(op, "op must not be null");
		if (!Double.isFinite(value)) {
			throw new IllegalArgumentException("Numeric threshold must be finite, got " + value);
		}
		steps.add(new Step(StepKind.WALK_FWD_ATTR, relationName, null, attributeName, normalizeCmpOp(op), value, null,
				0, 0, 0, null, null, null));
		return this;
	}

	/**
	 * Filter active candidate node set by comparing a node attribute against a
	 * numeric threshold.
	 */
	public ImpulseQueryBuilder<R> filterNodeAttribute(String attributeName, String op, double value) {
		Objects.requireNonNull(attributeName, "attributeName must not be null");
		Objects.requireNonNull(op, "op must not be null");
		if (!Double.isFinite(value)) {
			throw new IllegalArgumentException("Numeric threshold must be finite, got " + value);
		}
		steps.add(new Step(StepKind.FILTER_NODE_ATTR, null, null, attributeName, normalizeCmpOp(op), value, null, 0, 0,
				0, null, null, null));
		return this;
	}

	/**
	 * Project an arithmetic combination of node and edge attributes onto the active
	 * candidate frontier.
	 */
	public ImpulseQueryBuilder<R> projectExpression(String nodeAttribute, String operator, String edgeAttribute) {
		Objects.requireNonNull(nodeAttribute, "nodeAttribute must not be null");
		Objects.requireNonNull(operator, "operator must not be null");
		Objects.requireNonNull(edgeAttribute, "edgeAttribute must not be null");
		steps.add(new Step(StepKind.PROJECT_EXPR, null, null, nodeAttribute, operator, 0.0, edgeAttribute, 0, 0, 0,
				null, null, null));
		return this;
	}

	private List<Step> snapshotStepsWith(Step terminal) {
		List<Step> out = new ArrayList<>(steps.size() + 1);
		out.addAll(steps);
		out.add(terminal);
		return List.copyOf(out);
	}

	/**
	 * Terminal step: sum reduction over projected values.
	 */
	public ImpulseGraphQuery<Double> reduceSum() {
		return new DefaultImpulseGraphQuery<>(entityType, inputArgType,
				snapshotStepsWith(
						new Step(StepKind.REDUCE_SUM, null, null, null, null, 0.0, null, 0, 0, 0, null, null, null)),
				Double.class, parameters);
	}

	/**
	 * Terminal step: argmax reduction over projected values (returns Node ID).
	 */
	public ImpulseGraphQuery<Integer> reduceArgMax() {
		return new DefaultImpulseGraphQuery<>(entityType, inputArgType,
				snapshotStepsWith(
						new Step(StepKind.REDUCE_ARGMAX, null, null, null, null, 0.0, null, 0, 0, 0, null, null, null)),
				Integer.class, parameters);
	}

	/**
	 * Terminal step: argmin reduction over projected values (returns Node ID).
	 */
	public ImpulseGraphQuery<Integer> reduceArgMin() {
		return new DefaultImpulseGraphQuery<>(entityType, inputArgType,
				snapshotStepsWith(
						new Step(StepKind.REDUCE_ARGMIN, null, null, null, null, 0.0, null, 0, 0, 0, null, null, null)),
				Integer.class, parameters);
	}

	/**
	 * Terminal step: max reduction over projected values.
	 */
	public ImpulseGraphQuery<Double> reduceMax() {
		return new DefaultImpulseGraphQuery<>(entityType, inputArgType,
				snapshotStepsWith(
						new Step(StepKind.REDUCE_MAX, null, null, null, null, 0.0, null, 0, 0, 0, null, null, null)),
				Double.class, parameters);
	}

	/**
	 * Terminal step: min reduction over projected values.
	 */
	public ImpulseGraphQuery<Double> reduceMin() {
		return new DefaultImpulseGraphQuery<>(entityType, inputArgType,
				snapshotStepsWith(
						new Step(StepKind.REDUCE_MIN, null, null, null, null, 0.0, null, 0, 0, 0, null, null, null)),
				Double.class, parameters);
	}

	/**
	 * Terminal step: average reduction over projected values.
	 */
	public ImpulseGraphQuery<Double> reduceAvg() {
		throw new UnsupportedOperationException(
				"reduceAvg() is not supported on ImpulseQueryBuilder; use ImpScheme (reduce :avg ...) or ImpCypher AVG(...)");
	}

	/**
	 * Early termination reducer: returns the first matching candidate node.
	 */
	public ImpulseGraphQuery<Object> reduceFirst() {
		return new DefaultImpulseGraphQuery<>(entityType, inputArgType,
				snapshotStepsWith(
						new Step(StepKind.REDUCE_FIRST, null, null, null, null, 0.0, null, 0, 0, 0, null, null, null)),
				Object.class, parameters);
	}

	/**
	 * Access point for domain-specific extended opcodes.
	 */
	public ExtendedOps<R> extended() {
		return new ExtendedOps<>(this);
	}

	/**
	 * Extended domain opcodes wrapper.
	 */
	public static class ExtendedOps<R> {
		private final ImpulseQueryBuilder<R> builder;

		public ExtendedOps(ImpulseQueryBuilder<R> builder) {
			this.builder = builder;
		}

		public ImpulseQueryBuilder<R> islandDetect(int src1Reg, int src2Reg) {
			builder.steps.add(new Step(StepKind.ISLAND_DETECT, null, null, null, null, 0.0, null, 0, src1Reg, src2Reg,
					null, null, null));
			return builder;
		}

		public ImpulseQueryBuilder<R> rebacCheck(String permission) {
			Objects.requireNonNull(permission, "permission must not be null");
			builder.steps.add(
					new Step(StepKind.REBAC_CHECK, null, null, null, null, 0.0, permission, 0, 0, 0, null, null, null));
			return builder;
		}

		public ImpulseQueryBuilder<R> motifMatch3() {
			builder.steps.add(
					new Step(StepKind.MOTIF_MATCH_3, null, null, null, null, 0.0, null, 0, 0, 0, null, null, null));
			return builder;
		}
	}

	/**
	 * Terminal collect step: materialize final result in the requested return type
	 * format. Does not mutate this builder's step list.
	 */
	public ImpulseGraphQuery<?> collect(ReturnType returnType) {
		Objects.requireNonNull(returnType, "returnType must not be null");
		return switch (returnType) {
			case ROARING_BITSET, DENSE_BITSET -> collectTyped(returnType, ImpulseBitSet.class);
			case NODE_ARRAY -> collectTyped(returnType, long[].class);
			case COUNT, SINGLE_NODE -> collectTyped(returnType, Long.class);
			case EXISTS -> collectTyped(returnType, Boolean.class);
		};
	}

	private <T> ImpulseGraphQuery<T> collectTyped(ReturnType returnType, Class<T> resultCls) {
		return new DefaultImpulseGraphQuery<>(entityType, inputArgType,
				snapshotStepsWith(
						new Step(StepKind.COLLECT, null, null, null, null, 0.0, null, 0, 0, 0, null, returnType, null)),
				resultCls, parameters);
	}

	public ImpulseGraphQuery<ImpulseBitSet> collectBitSet() {
		return collectTyped(ReturnType.ROARING_BITSET, ImpulseBitSet.class);
	}

	public ImpulseGraphQuery<ImpulseBitSet> collectRoaringBitset() {
		return collectTyped(ReturnType.ROARING_BITSET, ImpulseBitSet.class);
	}

	public ImpulseGraphQuery<long[]> collectArray() {
		return collectTyped(ReturnType.NODE_ARRAY, long[].class);
	}

	public ImpulseGraphQuery<Long> collectCount() {
		return collectTyped(ReturnType.COUNT, Long.class);
	}

	public ImpulseGraphQuery<Boolean> collectExists() {
		return collectTyped(ReturnType.EXISTS, Boolean.class);
	}

	public String getEntityType() {
		return entityType;
	}

	public ArgType getInputArgType() {
		return inputArgType;
	}

	/**
	 * Returns an immutable list of S-expression representations for the steps
	 * currently configured on this builder.
	 */
	public List<String> getSteps() {
		List<String> out = new ArrayList<>(steps.size());
		for (Step s : steps) {
			out.add(s.toDisplaySexp());
		}
		return List.copyOf(out);
	}

	/**
	 * Renders the current builder steps as a readable ImpScheme S-expression
	 * pipeline.
	 */
	public String toImpScheme() {
		return renderProgram(steps);
	}

	/**
	 * Alias for {@link #toImpScheme()}.
	 */
	public String exportAst() {
		return toImpScheme();
	}

	private static List<String> validateRelations(String[] relationNames) {
		List<String> list = new ArrayList<>(relationNames.length);
		for (String r : relationNames) {
			list.add(Objects.requireNonNull(r, "relationName must not be null"));
		}
		return list;
	}

	private static String normalizeCmpOp(String op) {
		return switch (op.trim()) {
			case "==", "=" -> "=";
			case "!=", "<>" -> "!=";
			case "<", "<=", ">", ">=" -> op.trim();
			default -> throw new IllegalArgumentException("Unsupported comparison operator: " + op);
		};
	}

	private static String escapeScm(String s) {
		if (s == null || s.isEmpty()) {
			return "";
		}
		StringBuilder sb = new StringBuilder(s.length() + 4);
		for (int i = 0; i < s.length(); i++) {
			char c = s.charAt(i);
			switch (c) {
				case '\\' -> sb.append("\\\\");
				case '"' -> sb.append("\\\"");
				case '\n' -> sb.append("\\n");
				case '\r' -> sb.append("\\r");
				case '\t' -> sb.append("\\t");
				case '\0' -> sb.append("\\0");
				default -> sb.append(c);
			}
		}
		return sb.toString();
	}

	private static String joinQuoted(List<String> items) {
		StringBuilder sb = new StringBuilder();
		for (int i = 0; i < items.size(); i++) {
			if (i > 0) {
				sb.append(' ');
			}
			sb.append('"').append(escapeScm(items.get(i))).append('"');
		}
		return sb.toString();
	}

	private static String renderProgram(List<Step> stepList) {
		if (stepList == null || stepList.isEmpty()) {
			return "(program)";
		}
		StringBuilder sb = new StringBuilder("(program");
		for (Step s : stepList) {
			sb.append(' ').append(s.toDisplaySexp());
		}
		sb.append(')');
		return sb.toString();
	}

	private static final class DefaultImpulseGraphQuery<R> implements ImpulseGraphQuery<R> {
		private final String entityType;
		private final ArgType inputArgType;
		private final List<Step> steps;
		private final Class<R> resultType;
		private final Map<String, Object> parameters;

		DefaultImpulseGraphQuery(String entityType, ArgType inputArgType, List<Step> steps, Class<R> resultType,
				Map<String, Object> parameters) {
			this.entityType = entityType;
			this.inputArgType = inputArgType;
			this.steps = List.copyOf(steps);
			this.resultType = resultType;
			this.parameters = parameters != null ? Map.copyOf(parameters) : Map.of();
		}

		@Override
		public String toImpScheme() {
			return renderProgram(steps);
		}

		@Override
		public List<String> getSteps() {
			List<String> out = new ArrayList<>(steps.size());
			for (Step s : steps) {
				out.add(s.toDisplaySexp());
			}
			return List.copyOf(out);
		}

		@Override
		public Map<String, Object> getParameters() {
			return parameters;
		}

		@Override
		public String getOperationName() {
			return "QueryPipeline[" + entityType + "->" + steps.size() + "Steps]";
		}

		@Override
		public String disassemble(ImpulseGraphSnapshot snapshot) {
			Objects.requireNonNull(snapshot, "snapshot must not be null");
			ImpulseQueryCompiler compiler = ImpulseCompilerRegistry.getCompiler();
			QueryParams.Builder pb = QueryParams.builder();
			String scm = lowerToRunnableImpScheme(snapshot, defaultSeedInput(), pb, compiler);
			ImpulseQueryCompiler.CompiledPlanSpec plan = compiler.compile(QueryLanguage.IMPSCHEME, scm, snapshot,
					Map.of());
			return compiler.disassemble(plan.impbBytes());
		}

		private Object defaultSeedInput() {
			if (inputArgType == ArgType.ROARING_BITSET || inputArgType == ArgType.DENSE_BITSET
					|| inputArgType == ArgType.NODE_ARRAY) {
				return new long[]{0L};
			}
			return 0L;
		}

		@Override
		@SuppressWarnings("unchecked")
		public R execute(ImpulseGraphSnapshot snapshot, Object input) {
			Objects.requireNonNull(snapshot, "snapshot must not be null");
			ImpulseQueryCompiler compiler = ImpulseCompilerRegistry.getCompiler();
			QueryParams.Builder pb = QueryParams.builder();
			Object effectiveInput = input;
			if (effectiveInput == null && inputArgType == ArgType.SINGLE_NODE) {
				effectiveInput = 0L;
			}
			String scm = lowerToRunnableImpScheme(snapshot, effectiveInput, pb, compiler);
			Step terminal = steps.isEmpty() ? null : steps.get(steps.size() - 1);
			try (GraphContext ctx = GraphContext.of(snapshot)) {
				QueryResult qr = ctx.execute(QueryLanguage.IMPSCHEME, scm, pb.build());
				if (terminal != null && terminal.kind == StepKind.COLLECT) {
					return (R) switch (terminal.returnType) {
						case ROARING_BITSET, DENSE_BITSET -> qr.toBitSet();
						case NODE_ARRAY -> qr.toNodeVector();
						case COUNT -> Long.valueOf(qr.count());
						case EXISTS -> Boolean.valueOf(qr.count() != 0L);
						case SINGLE_NODE -> {
							long[] ids = qr.toNodeVector();
							yield ids.length > 0 ? Long.valueOf(ids[0]) : Long.valueOf(-1L);
						}
					};
				}
				if (terminal != null && terminal.kind == StepKind.REDUCE_FIRST) {
					long[] ids = qr.toNodeVector();
					return (R) (ids.length > 0 ? Long.valueOf(ids[0]) : null);
				}
				if (resultType == ImpulseBitSet.class) {
					return (R) qr.toBitSet();
				}
				if (resultType == long[].class) {
					return (R) qr.toNodeVector();
				}
				if (resultType == Long.class) {
					return (R) Long.valueOf(qr.count());
				}
				if (resultType == Integer.class) {
					return (R) (qr.isScalarNull() ? null : Integer.valueOf(Math.toIntExact(qr.count())));
				}
				if (resultType == Double.class) {
					return (R) Double.valueOf(qr.toScalar());
				}
				return (R) qr.toBitSet();
			}
		}

		private String resolveStartDomain(ImpulseGraphSnapshot snapshot) {
			Set<String> doms = snapshot.getDomainNames();
			if (doms == null || doms.isEmpty()) {
				return (entityType != null && !entityType.isBlank()) ? entityType : "node";
			}
			if (entityType != null && doms.contains(entityType)) {
				return entityType;
			}
			if (entityType != null) {
				for (String d : doms) {
					if (d.equalsIgnoreCase(entityType)) {
						return d;
					}
				}
			}
			if (doms.size() == 1) {
				return doms.iterator().next();
			}
			// Infer from first walk relation if entityType didn't match catalog
			for (Step s : steps) {
				if (s.rel != null) {
					String inferred = (s.kind == StepKind.WALK_REV || s.kind == StepKind.WALK_REV_CEL
							|| s.kind == StepKind.WALK_IN_UNION)
									? snapshot.getRelationTargetDomainName(s.rel)
									: snapshot.getRelationSourceDomainName(s.rel);
					if (inferred != null && !inferred.isBlank()) {
						return inferred;
					}
				}
			}
			return entityType != null ? entityType : doms.iterator().next();
		}

		private String lowerToRunnableImpScheme(ImpulseGraphSnapshot snapshot, Object input, QueryParams.Builder pb,
				ImpulseQueryCompiler compiler) {
			String curDom = resolveStartDomain(snapshot);
			StringBuilder paramDecls = new StringBuilder();
			StringBuilder lets = new StringBuilder();
			int[] varSeq = {0};

			// Bind user-supplied parameters (@name or $name -> $name)
			for (Map.Entry<String, Object> entry : parameters.entrySet()) {
				String cleanName = validateUserParamName(entry.getKey());
				Object val = entry.getValue();
				String scmTy = bindTypedParam(pb, cleanName, val);
				paramDecls.append(" (param $").append(cleanName).append(' ').append(scmTy).append(')');
			}

			String curVar = "f0";
			if (input == null) {
				lets.append(" (").append(curVar).append(" (domain-all \"").append(escapeScm(curDom)).append("\"))");
			} else if (input instanceof Number n) {
				paramDecls.append(" (param $__seed (id \"").append(escapeScm(curDom)).append("\"))");
				pb.bindNode("__seed", n.longValue());
				lets.append(" (").append(curVar).append(" (seed \"").append(escapeScm(curDom)).append("\" $__seed))");
			} else if (input instanceof ImpulseBitSet bs) {
				paramDecls.append(" (param $__seed (frontier \"").append(escapeScm(curDom)).append("\"))");
				pb.bindBitset("__seed", bs);
				curVar = "$__seed";
			} else if (input instanceof long[] arr) {
				paramDecls.append(" (param $__seed (frontier \"").append(escapeScm(curDom)).append("\"))");
				pb.bindNodes("__seed", arr);
				curVar = "$__seed";
			} else if (input instanceof int[] arr) {
				long[] larr = new long[arr.length];
				for (int i = 0; i < arr.length; i++) {
					larr[i] = Integer.toUnsignedLong(arr[i]);
				}
				paramDecls.append(" (param $__seed (frontier \"").append(escapeScm(curDom)).append("\"))");
				pb.bindNodes("__seed", larr);
				curVar = "$__seed";
			} else {
				throw new IllegalArgumentException("Unsupported query input type: " + input.getClass().getSimpleName());
			}

			String[] state = {curVar, curDom};
			Step terminal = null;
			for (int i = 0; i < steps.size(); i++) {
				Step s = steps.get(i);
				if (isTerminal(s.kind)) {
					terminal = s;
					break;
				}
				emitStep(s, snapshot, compiler, lets, varSeq, state);
			}

			String body;
			if (terminal == null) {
				body = "(collect :frontier-bitset \"result\" " + state[0] + ")";
			} else {
				body = switch (terminal.kind) {
					case COLLECT -> switch (terminal.returnType) {
						case ROARING_BITSET, DENSE_BITSET -> "(collect :frontier-bitset \"result\" " + state[0] + ")";
						case NODE_ARRAY, SINGLE_NODE -> "(collect :frontier-ids \"result\" " + state[0] + ")";
						case COUNT, EXISTS -> "(collect :scalar \"result\" (cardinality " + state[0] + "))";
					};
					case REDUCE_FIRST -> "(collect :frontier-ids \"result\" " + state[0] + ")";
					case REDUCE_SUM, REDUCE_MAX, REDUCE_MIN, REDUCE_ARGMAX, REDUCE_ARGMIN ->
						throw new UnsupportedOperationException(terminal.kind.name()
								+ " on ImpulseQueryBuilder has no target attribute; use Traversal.sum/min/max(attr) or ImpScheme (reduce ...)");
					default -> "(collect :frontier-bitset \"result\" " + state[0] + ")";
				};
			}

			StringBuilder full = new StringBuilder("(query").append(paramDecls);
			if (lets.length() > 0) {
				full.append(" (let (").append(lets.toString().trim()).append(") ").append(body).append(')');
			} else {
				full.append(' ').append(body);
			}
			full.append(')');
			return full.toString();
		}

		private static boolean isTerminal(StepKind kind) {
			return switch (kind) {
				case COLLECT, REDUCE_SUM, REDUCE_MAX, REDUCE_MIN, REDUCE_ARGMAX, REDUCE_ARGMIN, REDUCE_FIRST -> true;
				default -> false;
			};
		}

		private static void emitStep(Step s, ImpulseGraphSnapshot snapshot, ImpulseQueryCompiler compiler,
				StringBuilder lets, int[] varSeq, String[] state) {
			String curVar = state[0];
			String curDom = state[1];
			switch (s.kind) {
				case WALK_FWD -> {
					String nextVar = "f" + (++varSeq[0]);
					lets.append(" (").append(nextVar).append(" (walk :fwd \"").append(escapeScm(s.rel)).append("\" ")
							.append(curVar).append("))");
					state[0] = nextVar;
					state[1] = nextDomain(snapshot, s.rel, false, curDom);
				}
				case WALK_REV -> {
					String nextVar = "f" + (++varSeq[0]);
					lets.append(" (").append(nextVar).append(" (walk :rev \"").append(escapeScm(s.rel)).append("\" ")
							.append(curVar).append("))");
					state[0] = nextVar;
					state[1] = nextDomain(snapshot, s.rel, true, curDom);
				}
				case WALK_BOTH -> {
					String nextVar = "f" + (++varSeq[0]);
					lets.append(" (").append(nextVar).append(" (walk :both \"").append(escapeScm(s.rel)).append("\" ")
							.append(curVar).append("))");
					state[0] = nextVar;
				}
				case WALK_OUT_UNION -> {
					String expr = buildUnionWalk(":fwd", s.rels, curVar);
					String nextVar = "f" + (++varSeq[0]);
					lets.append(" (").append(nextVar).append(' ').append(expr).append(')');
					state[0] = nextVar;
					state[1] = nextDomain(snapshot, s.rels.get(0), false, curDom);
				}
				case WALK_IN_UNION -> {
					String expr = buildUnionWalk(":rev", s.rels, curVar);
					String nextVar = "f" + (++varSeq[0]);
					lets.append(" (").append(nextVar).append(' ').append(expr).append(')');
					state[0] = nextVar;
					state[1] = nextDomain(snapshot, s.rels.get(0), true, curDom);
				}
				case WALK_BOTH_UNION -> {
					String expr = buildUnionWalk(":both", s.rels, curVar);
					String nextVar = "f" + (++varSeq[0]);
					lets.append(" (").append(nextVar).append(' ').append(expr).append(')');
					state[0] = nextVar;
				}
				case FILTER_NODE_ATTR -> {
					String nextVar = "f" + (++varSeq[0]);
					lets.append(" (").append(nextVar).append(" (node-filter ").append(curVar).append(" \"")
							.append(escapeScm(s.attr)).append("\" ").append(s.op).append(' ').append(s.numVal)
							.append("))");
					state[0] = nextVar;
				}
				case FILTER_CEL -> {
					String pred = compiler.lowerCelExpr(s.expr, "node", "u");
					String nextVar = "f" + (++varSeq[0]);
					lets.append(" (").append(nextVar).append(" (node-filter ").append(curVar).append(" (lambda (u) ")
							.append(pred).append(")))");
					state[0] = nextVar;
				}
				case WALK_FWD_ATTR -> {
					String nextDom = nextDomain(snapshot, s.rel, false, curDom);
					String outVar = "f" + (++varSeq[0]);
					String streamVar = "f" + (++varSeq[0]);
					lets.append(" (").append(outVar).append(" (empty-frontier \"").append(escapeScm(nextDom))
							.append("\"))");
					lets.append(" (").append(streamVar).append(" (edge-stream :fwd \"").append(escapeScm(s.rel))
							.append("\" ").append(curVar).append(" (lambda (src tgt edge) (where (").append(s.op)
							.append(" (edge-attr edge \"").append(escapeScm(s.attr)).append("\") ").append(s.numVal)
							.append(")) (yield-frontier ").append(outVar).append(" tgt))))");
					state[0] = streamVar;
					state[1] = nextDom;
				}
				case WALK_FWD_CEL -> {
					String pred = compiler.lowerCelExpr(s.expr, "edge", "edge");
					String nextDom = nextDomain(snapshot, s.rel, false, curDom);
					String outVar = "f" + (++varSeq[0]);
					String streamVar = "f" + (++varSeq[0]);
					lets.append(" (").append(outVar).append(" (empty-frontier \"").append(escapeScm(nextDom))
							.append("\"))");
					lets.append(" (").append(streamVar).append(" (edge-stream :fwd \"").append(escapeScm(s.rel))
							.append("\" ").append(curVar).append(" (lambda (src tgt edge) (where ").append(pred)
							.append(") (yield-frontier ").append(outVar).append(" tgt))))");
					state[0] = streamVar;
					state[1] = nextDom;
				}
				case WALK_REV_CEL -> {
					String pred = compiler.lowerCelExpr(s.expr, "edge", "edge");
					String nextDom = nextDomain(snapshot, s.rel, true, curDom);
					String outVar = "f" + (++varSeq[0]);
					String streamVar = "f" + (++varSeq[0]);
					lets.append(" (").append(outVar).append(" (empty-frontier \"").append(escapeScm(nextDom))
							.append("\"))");
					lets.append(" (").append(streamVar).append(" (edge-stream :rev \"").append(escapeScm(s.rel))
							.append("\" ").append(curVar).append(" (lambda (src tgt edge) (where ").append(pred)
							.append(") (yield-frontier ").append(outVar).append(" tgt))))");
					state[0] = streamVar;
					state[1] = nextDom;
				}
				case REPEAT -> {
					for (int r = 0; r < s.count; r++) {
						for (Step sub : s.subSteps) {
							emitStep(sub, snapshot, compiler, lets, varSeq, state);
						}
					}
				}
				case REPEAT_UNTIL_STABLE -> {
					if (s.subSteps.size() == 1 && (s.subSteps.get(0).kind == StepKind.WALK_FWD
							|| s.subSteps.get(0).kind == StepKind.WALK_REV)) {
						Step w = s.subSteps.get(0);
						String dir = w.kind == StepKind.WALK_REV ? ":rev" : ":fwd";
						String nextVar = "f" + (++varSeq[0]);
						lets.append(" (").append(nextVar).append(" (walk ").append(dir).append(" \"")
								.append(escapeScm(w.rel)).append("\" ").append(curVar).append(" :transitive*))");
						state[0] = nextVar;
						state[1] = nextDomain(snapshot, w.rel, w.kind == StepKind.WALK_REV, curDom);
					} else {
						throw new UnsupportedOperationException(
								"repeatUntilStable on ImpulseQueryBuilder only supports a single forward or reverse walk step in v0.11; use ImpScheme or ImpLog for complex fixed points");
					}
				}
				default -> throw new UnsupportedOperationException(
						"Operation " + s.kind + " is not supported by ImpulseVM v0.11 ImpScmCompiler");
			}
		}

		private static String buildUnionWalk(String dir, List<String> rels, String curVar) {
			String acc = "(walk " + dir + " \"" + escapeScm(rels.get(0)) + "\" " + curVar + ")";
			for (int i = 1; i < rels.size(); i++) {
				String next = "(walk " + dir + " \"" + escapeScm(rels.get(i)) + "\" " + curVar + ")";
				acc = "(set-union " + acc + " " + next + ")";
			}
			return acc;
		}

		private static String nextDomain(ImpulseGraphSnapshot snapshot, String rel, boolean isRev, String fallback) {
			String d = isRev ? snapshot.getRelationSourceDomainName(rel) : snapshot.getRelationTargetDomainName(rel);
			return (d != null && !d.isBlank()) ? d : fallback;
		}

		private static String bindTypedParam(QueryParams.Builder pb, String name, Object val) {
			if (val instanceof Decimal64 d) {
				pb.bindDecimal64(name, d);
				return "(decimal " + d.precision() + " " + d.scale() + ")";
			}
			if (val instanceof Double || val instanceof Float) {
				pb.bindDouble(name, ((Number) val).doubleValue());
				return "f64";
			}
			if (val instanceof Integer || val instanceof Long || val instanceof Short || val instanceof Byte) {
				pb.bindLong(name, ((Number) val).longValue());
				return "i64";
			}
			if (val instanceof Boolean b) {
				pb.bindBool(name, b);
				return "bool";
			}
			if (val instanceof String s) {
				pb.bindString(name, s);
				return "str";
			}
			throw new IllegalArgumentException(
					"Unsupported parameter value type for '" + name + "': " + val.getClass().getSimpleName());
		}
	}
}
