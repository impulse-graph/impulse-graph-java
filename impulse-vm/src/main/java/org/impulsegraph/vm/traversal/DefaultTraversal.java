package org.impulsegraph.vm.traversal;

import org.impulsegraph.api.Decimal64;
import org.impulsegraph.api.ImpulseGraphSnapshot;
import org.impulsegraph.api.bitset.ImpulseBitSet;
import org.impulsegraph.api.bitset.OffHeapBitSet;
import org.impulsegraph.api.context.GraphContext;
import org.impulsegraph.api.context.QueryLanguage;
import org.impulsegraph.api.context.QueryParams;
import org.impulsegraph.api.context.QueryResult;
import org.impulsegraph.api.sidecar.DomainSidecar;
import org.impulsegraph.api.spi.ImpulseCompilerRegistry;
import org.impulsegraph.api.spi.ImpulseQueryCompiler;
import org.impulsegraph.api.statement.RowReader;
import org.impulsegraph.api.traversal.DomainView;
import org.impulsegraph.api.traversal.Reducer;
import org.impulsegraph.api.traversal.ScoredKey;
import org.impulsegraph.api.traversal.ScoredNode;
import org.impulsegraph.api.traversal.Traversal;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalDouble;
import java.util.Set;
import java.util.function.Function;

/**
 * Kleisli Frontier Traversal Pipeline lowering directly to canonical ImpScheme
 * v0.11 ({@code .impscm}) and executing through {@link GraphContext}.
 */
public class DefaultTraversal<T> implements Traversal<T> {

	private enum StepKind {
		FILTER_CEL, WALK_FWD, WALK_REV, WALK_BOTH, WALK_OUT_UNION, WALK_IN_UNION, WALK_BOTH_UNION, OUT_WHERE, IN_WHERE, REPEAT_OUT, FIXPOINT_OUT, UNION_BRANCH, INTERSECT_BRANCH, DIFF_BRANCH, REPEAT, REPEAT_UNTIL_STABLE, PROJECT_STATE, WALK_STATE
	}

	private record Step(StepKind kind, String rel, List<String> rels, String expr, int count, ImpulseBitSet branchBs,
			List<Step> subSteps) {
		Step {
			rels = rels != null ? List.copyOf(rels) : List.of();
			subSteps = subSteps != null ? List.copyOf(subSteps) : List.of();
		}
	}

	private final ImpulseGraphSnapshot snapshot;
	private final String startDomain;
	private String currentDomain;
	private final Object seedInput;
	private final List<Step> steps = new ArrayList<>();
	private final Map<String, Object> parameters = new LinkedHashMap<>();
	private float[] lastRerankVector;
	private String lastRerankAttrName = "";
	private int lastRerankMetric;

	public DefaultTraversal(ImpulseGraphSnapshot snapshot, String startDomain, Object seedInput) {
		this.snapshot = Objects.requireNonNull(snapshot, "snapshot must not be null");
		this.startDomain = (startDomain != null && !startDomain.isBlank()) ? startDomain : "node";
		this.currentDomain = this.startDomain;
		this.seedInput = seedInput;
	}

	@Override
	public String activeDomain() {
		return currentDomain;
	}

	private void updateDomainAfterWalk(String relation, boolean isReverse) {
		if (relation == null || relation.isEmpty()) {
			return;
		}
		String nextDom = isReverse
				? snapshot.getRelationSourceDomainName(relation)
				: snapshot.getRelationTargetDomainName(relation);
		if (nextDom != null && !nextDom.isEmpty()) {
			this.currentDomain = nextDom;
		}
	}

	@Override
	public Traversal<T> filter(String celPredicate) {
		Objects.requireNonNull(celPredicate, "celPredicate must not be null");
		steps.add(new Step(StepKind.FILTER_CEL, null, null, celPredicate, 0, null, null));
		return this;
	}

	@Override
	public Traversal<T> project(String projectionExpr) {
		steps.add(new Step(StepKind.PROJECT_STATE, null, null, projectionExpr != null ? projectionExpr : "", 0, null,
				null));
		return this;
	}

	private boolean isRelationName(String candidate) {
		if (candidate == null || candidate.isEmpty()) {
			return false;
		}
		if (snapshot.getRelationSnapshot(candidate) != null) {
			return true;
		}
		return !candidate.contains(" ") && !candidate.contains(">") && !candidate.contains("<")
				&& !candidate.contains("=") && !candidate.contains("!") && !candidate.contains("&")
				&& !candidate.contains("|") && !candidate.contains("(") && !candidate.contains(".")
				&& !candidate.contains("[");
	}

	@Override
	public Traversal<T> out(String relation) {
		return out(relation, Reducer.OR);
	}

	@Override
	public Traversal<T> out(String relation, String secondRelationOrEdgePredicate) {
		if (isRelationName(secondRelationOrEdgePredicate)) {
			return out(new String[]{relation, secondRelationOrEdgePredicate});
		}
		return outWhere(relation, secondRelationOrEdgePredicate);
	}

	@Override
	public Traversal<T> out(String relation, Reducer reducer) {
		Objects.requireNonNull(relation, "relation must not be null");
		if (reducer != null && reducer != Reducer.OR) {
			throw new UnsupportedOperationException(
					"Fluent traversal only supports Reducer.OR; use ImpScheme or ImpK for " + reducer + " reductions");
		}
		steps.add(new Step(StepKind.WALK_FWD, relation, null, null, 0, null, null));
		updateDomainAfterWalk(relation, false);
		return this;
	}

	@Override
	public Traversal<T> out(String... relations) {
		Objects.requireNonNull(relations, "relations must not be null");
		if (relations.length == 0) {
			return this;
		}
		if (relations.length == 1) {
			return out(relations[0]);
		}
		List<String> list = validateRelations(relations);
		steps.add(new Step(StepKind.WALK_OUT_UNION, list.get(0), list, null, 0, null, null));
		updateDomainAfterWalk(list.get(0), false);
		return this;
	}

	@Override
	public Traversal<T> outWhere(String relation, String edgeCelPredicate) {
		Objects.requireNonNull(relation, "relation must not be null");
		Objects.requireNonNull(edgeCelPredicate, "edgeCelPredicate must not be null");
		steps.add(new Step(StepKind.OUT_WHERE, relation, null, edgeCelPredicate, 0, null, null));
		updateDomainAfterWalk(relation, false);
		return this;
	}

	@Override
	public Traversal<T> outWithState(String relation, String stateProjections) {
		Objects.requireNonNull(relation, "relation must not be null");
		steps.add(new Step(StepKind.WALK_STATE, relation, null, stateProjections != null ? stateProjections : "", 0,
				null, null));
		updateDomainAfterWalk(relation, false);
		return this;
	}

	@Override
	public Traversal<T> in(String relation) {
		return in(relation, Reducer.OR);
	}

	@Override
	public Traversal<T> in(String relation, String secondRelationOrEdgePredicate) {
		if (isRelationName(secondRelationOrEdgePredicate)) {
			return in(new String[]{relation, secondRelationOrEdgePredicate});
		}
		return inWhere(relation, secondRelationOrEdgePredicate);
	}

	@Override
	public Traversal<T> in(String relation, Reducer reducer) {
		Objects.requireNonNull(relation, "relation must not be null");
		if (reducer != null && reducer != Reducer.OR) {
			throw new UnsupportedOperationException(
					"Fluent traversal only supports Reducer.OR; use ImpScheme or ImpK for " + reducer + " reductions");
		}
		steps.add(new Step(StepKind.WALK_REV, relation, null, null, 0, null, null));
		updateDomainAfterWalk(relation, true);
		return this;
	}

	@Override
	public Traversal<T> in(String... relations) {
		Objects.requireNonNull(relations, "relations must not be null");
		if (relations.length == 0) {
			return this;
		}
		if (relations.length == 1) {
			return in(relations[0]);
		}
		List<String> list = validateRelations(relations);
		steps.add(new Step(StepKind.WALK_IN_UNION, list.get(0), list, null, 0, null, null));
		updateDomainAfterWalk(list.get(0), true);
		return this;
	}

	@Override
	public Traversal<T> inWhere(String relation, String edgeCelPredicate) {
		Objects.requireNonNull(relation, "relation must not be null");
		Objects.requireNonNull(edgeCelPredicate, "edgeCelPredicate must not be null");
		steps.add(new Step(StepKind.IN_WHERE, relation, null, edgeCelPredicate, 0, null, null));
		updateDomainAfterWalk(relation, true);
		return this;
	}

	@Override
	public Traversal<T> both(String relation) {
		Objects.requireNonNull(relation, "relation must not be null");
		steps.add(new Step(StepKind.WALK_BOTH, relation, null, null, 0, null, null));
		return this;
	}

	@Override
	public Traversal<T> both(String... relations) {
		Objects.requireNonNull(relations, "relations must not be null");
		if (relations.length == 0) {
			return this;
		}
		if (relations.length == 1) {
			return both(relations[0]);
		}
		List<String> list = validateRelations(relations);
		steps.add(new Step(StepKind.WALK_BOTH_UNION, list.get(0), list, null, 0, null, null));
		return this;
	}

	@Override
	public Traversal<T> repeatOut(String relation, int hops) {
		Objects.requireNonNull(relation, "relation must not be null");
		if (hops <= 0) {
			return this;
		}
		steps.add(new Step(StepKind.REPEAT_OUT, relation, null, null, hops, null, null));
		updateDomainAfterWalk(relation, false);
		return this;
	}

	@Override
	public Traversal<T> fixpointOut(String relation, int maxHops) {
		Objects.requireNonNull(relation, "relation must not be null");
		steps.add(new Step(StepKind.FIXPOINT_OUT, relation, null, null, maxHops, null, null));
		return this;
	}

	private Traversal<T> applySetOpWithBranch(StepKind kind, Traversal<?> branch) {
		Objects.requireNonNull(branch, "branch must not be null");
		ImpulseBitSet rawBs = branch.toBitSet();
		ImpulseBitSet copy = (rawBs != null) ? OffHeapBitSet.heapCopy(rawBs) : OffHeapBitSet.heapBacked(1);
		steps.add(new Step(kind, null, null, null, 0, copy, null));
		return this;
	}

	@Override
	public Traversal<T> union(Traversal<ImpulseBitSet> branch) {
		return applySetOpWithBranch(StepKind.UNION_BRANCH, branch);
	}

	@Override
	public Traversal<T> intersect(Traversal<ImpulseBitSet> branch) {
		return applySetOpWithBranch(StepKind.INTERSECT_BRANCH, branch);
	}

	@Override
	public Traversal<T> difference(Traversal<ImpulseBitSet> branch) {
		return applySetOpWithBranch(StepKind.DIFF_BRANCH, branch);
	}

	private QueryResult executeScalarReduction(String reduceKw, String attrOrExpr) {
		Objects.requireNonNull(attrOrExpr, "attrOrExpr must not be null");
		ImpulseQueryCompiler compiler = ImpulseCompilerRegistry.getCompiler();
		QueryParams.Builder pb = QueryParams.builder();
		LoweredPipeline lowered = lowerPipeline(pb, compiler);
		String colExpr = compiler.lowerCelExpr(attrOrExpr, "node-col", lowered.curDom);
		String body = "(collect :scalar \"result\" (reduce " + reduceKw + " " + colExpr + " :mask " + lowered.curVar
				+ "))";
		String scm = wrapQuery(lowered.paramDecls, lowered.lets, body);
		try (GraphContext ctx = GraphContext.of(snapshot)) {
			return ctx.execute(QueryLanguage.IMPSCHEME, scm, pb.build());
		}
	}

	@Override
	public double sum(String attrOrExpr) {
		QueryResult qr = executeScalarReduction(":sum", attrOrExpr);
		if (qr.isScalarNull()) {
			return 0.0;
		}
		double val = qr.toScalar();
		return Double.isNaN(val) ? 0.0 : val;
	}

	@Override
	public OptionalDouble min(String attrOrExpr) {
		QueryResult qr = executeScalarReduction(":min", attrOrExpr);
		if (qr.isScalarNull()) {
			return OptionalDouble.empty();
		}
		double val = qr.toScalar();
		return Double.isNaN(val) ? OptionalDouble.empty() : OptionalDouble.of(val);
	}

	@Override
	public OptionalDouble max(String attrOrExpr) {
		QueryResult qr = executeScalarReduction(":max", attrOrExpr);
		if (qr.isScalarNull()) {
			return OptionalDouble.empty();
		}
		double val = qr.toScalar();
		return Double.isNaN(val) ? OptionalDouble.empty() : OptionalDouble.of(val);
	}

	@Override
	public Traversal<T> rerank(float[] queryVector, String attrName, int metric) {
		Objects.requireNonNull(queryVector, "queryVector must not be null");
		this.lastRerankVector = Arrays.copyOf(queryVector, queryVector.length);
		this.lastRerankAttrName = attrName != null ? attrName : "";
		this.lastRerankMetric = metric;
		return this;
	}

	@Override
	public List<ScoredNode> topK(int k) {
		if (k <= 0) {
			return List.of();
		}
		if (lastRerankVector != null && lastRerankVector.length > 0) {
			String resolvedRerankAttr = (lastRerankAttrName != null && !lastRerankAttrName.isEmpty())
					? lastRerankAttrName
					: DefaultMultiLaneResult.findNodeEmbeddingAttr(snapshot, currentDomain);
			if (resolvedRerankAttr == null || resolvedRerankAttr.isEmpty()) {
				throw new UnsupportedOperationException(
						"rerank/topK requires an explicit node embedding attribute on domain '" + currentDomain + "'");
			}
			String metricKw = switch (lastRerankMetric) {
				case 0 -> ":dot";
				case 1 -> ":cosine";
				case 2 -> ":neg-l2";
				case 3 -> ":l2";
				default -> throw new IllegalArgumentException("Unsupported rerank metric: " + lastRerankMetric);
			};

			ImpulseQueryCompiler compiler = ImpulseCompilerRegistry.getCompiler();
			QueryParams.Builder pb = QueryParams.builder();
			LoweredPipeline lowered = lowerPipeline(pb, compiler);

			lowered.paramDecls.append(" (param $__qvec (vec f64)) (param $__k i64)");
			pb.bindFloatVector("__qvec", lastRerankVector);
			pb.bindLong("__k", k);

			lowered.lets.append(" (__ids (f2v-ids ").append(lowered.curVar).append("))");
			lowered.lets.append(" (__sc (vector-rerank \"").append(escapeScm(lowered.curDom)).append("\" \"")
					.append(escapeScm(resolvedRerankAttr)).append("\" __ids $__qvec :metric ").append(metricKw)
					.append("))");
			lowered.lets.append(" (__pos (top-k :desc $__k __sc))");
			lowered.lets.append(" (__top_ids (gather-vec __ids __pos))");
			lowered.lets.append(" (__top_sc (gather-vec __sc __pos))");

			String body = "(collect :vec \"ids\" __top_ids) (collect :vec \"scores\" __top_sc)";
			String scm = wrapQuery(lowered.paramDecls, lowered.lets, body);
			try (GraphContext ctx = GraphContext.of(snapshot)) {
				QueryResult qr = ctx.execute(QueryLanguage.IMPSCHEME, scm, pb.build());
				List<ScoredNode> scored = new ArrayList<>();
				try (RowReader rr = qr.rows()) {
					while (rr.next()) {
						if (!rr.isNull(0) && !rr.isNull(1)) {
							float sc = (float) rr.getDouble(1);
							if (!Float.isNaN(sc)) {
								scored.add(new ScoredNode(rr.getLong(0), sc, 1));
							}
						}
					}
				}
				return Collections.unmodifiableList(scored);
			}
		}

		List<Long> candidates = toList();
		if (candidates.isEmpty()) {
			return List.of();
		}
		int limit = Math.min(k, candidates.size());
		List<ScoredNode> scored = new ArrayList<>(limit);
		for (int i = 0; i < limit; i++) {
			scored.add(new ScoredNode(candidates.get(i), 1.0f, 1));
		}
		return Collections.unmodifiableList(scored);
	}

	@Override
	public List<ScoredKey> topKKeys(int k) {
		DomainView dv = snapshot.domain(currentDomain);
		List<ScoredNode> nodes = topK(k);
		List<ScoredKey> keys = new ArrayList<>(nodes.size());
		for (ScoredNode sn : nodes) {
			keys.add(new ScoredKey(dv.toKey(sn.nodeId()), sn.score(), sn.quorum()));
		}
		return Collections.unmodifiableList(keys);
	}

	@Override
	public Traversal<T> withParam(String key, Object value) {
		Objects.requireNonNull(key, "parameter key must not be null");
		Objects.requireNonNull(value, "parameter value must not be null");
		validateUserParamName(key);
		this.parameters.put(key, value);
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

	@Override
	public Traversal<T> repeatUntilStable(Function<Traversal<ImpulseBitSet>, Traversal<ImpulseBitSet>> step) {
		Objects.requireNonNull(step, "step must not be null");
		DefaultTraversal<ImpulseBitSet> subTrav = new DefaultTraversal<>(snapshot, currentDomain, null);
		subTrav.parameters.putAll(this.parameters);
		step.apply(subTrav);
		steps.add(new Step(StepKind.REPEAT_UNTIL_STABLE, null, null, null, 0, null, List.copyOf(subTrav.steps)));
		return this;
	}

	@Override
	public Traversal<T> repeat(int iterations, Function<Traversal<ImpulseBitSet>, Traversal<ImpulseBitSet>> step) {
		Objects.requireNonNull(step, "step must not be null");
		if (iterations < 0) {
			throw new IllegalArgumentException("repeat iterations must be >= 0, got " + iterations);
		}
		DefaultTraversal<ImpulseBitSet> subTrav = new DefaultTraversal<>(snapshot, currentDomain, null);
		subTrav.parameters.putAll(this.parameters);
		step.apply(subTrav);
		steps.add(new Step(StepKind.REPEAT, null, null, null, iterations, null, List.copyOf(subTrav.steps)));
		if (iterations > 0) {
			this.currentDomain = subTrav.currentDomain;
		}
		return this;
	}

	@Override
	@SuppressWarnings("unchecked")
	public T collect() {
		return (T) toBitSet();
	}

	@Override
	public long count() {
		ImpulseQueryCompiler compiler = ImpulseCompilerRegistry.getCompiler();
		QueryParams.Builder pb = QueryParams.builder();
		LoweredPipeline lowered = lowerPipeline(pb, compiler);
		String scm = wrapQuery(lowered.paramDecls, lowered.lets,
				"(collect :scalar \"result\" (cardinality " + lowered.curVar + "))");
		try (GraphContext ctx = GraphContext.of(snapshot)) {
			QueryResult qr = ctx.execute(QueryLanguage.IMPSCHEME, scm, pb.build());
			return qr.count();
		}
	}

	@Override
	public List<Long> toList() {
		ImpulseBitSet bs = toBitSet();
		if (bs == null) {
			return List.of();
		}
		List<Long> list = new ArrayList<>();
		for (int i = bs.nextSetBit(0); i >= 0; i = bs.nextSetBit(i + 1)) {
			list.add((long) i);
		}
		return Collections.unmodifiableList(list);
	}

	@Override
	public Set<Long> toSet() {
		ImpulseBitSet bs = toBitSet();
		if (bs == null) {
			return Set.of();
		}
		Set<Long> set = new LinkedHashSet<>();
		for (int i = bs.nextSetBit(0); i >= 0; i = bs.nextSetBit(i + 1)) {
			set.add((long) i);
		}
		return Collections.unmodifiableSet(set);
	}

	@Override
	public List<String> toKeyList() {
		List<Long> ids = toList();
		DomainView dv = snapshot.domain(currentDomain);
		List<String> keys = new ArrayList<>(ids.size());
		for (long id : ids) {
			keys.add(dv.toKey(id));
		}
		return Collections.unmodifiableList(keys);
	}

	@Override
	public Set<String> toKeySet() {
		Set<Long> ids = toSet();
		DomainView dv = snapshot.domain(currentDomain);
		Set<String> keys = new LinkedHashSet<>(ids.size());
		for (long id : ids) {
			keys.add(dv.toKey(id));
		}
		return Collections.unmodifiableSet(keys);
	}

	@Override
	public ImpulseBitSet toBitSet() {
		ImpulseQueryCompiler compiler = ImpulseCompilerRegistry.getCompiler();
		QueryParams.Builder pb = QueryParams.builder();
		LoweredPipeline lowered = lowerPipeline(pb, compiler);
		String scm = wrapQuery(lowered.paramDecls, lowered.lets,
				"(collect :frontier-bitset \"result\" " + lowered.curVar + ")");
		try (GraphContext ctx = GraphContext.of(snapshot)) {
			QueryResult qr = ctx.execute(QueryLanguage.IMPSCHEME, scm, pb.build());
			return qr.toBitSet();
		}
	}

	@Override
	public String toImpAsm() {
		ImpulseQueryCompiler compiler = ImpulseCompilerRegistry.getCompiler();
		QueryParams.Builder pb = QueryParams.builder();
		LoweredPipeline lowered = lowerPipeline(pb, compiler);
		String scm = wrapQuery(lowered.paramDecls, lowered.lets,
				"(collect :frontier-bitset \"result\" " + lowered.curVar + ")");
		ImpulseQueryCompiler.CompiledPlanSpec plan = compiler.compile(QueryLanguage.IMPSCHEME, scm, snapshot, Map.of());
		return compiler.disassemble(plan.impbBytes());
	}

	// =========================================================================
	// Canonical v0.11 ImpScheme Lowering
	// =========================================================================

	private record LoweredPipeline(StringBuilder paramDecls, StringBuilder lets, String curVar, String curDom) {
	}

	private LoweredPipeline lowerPipeline(QueryParams.Builder pb, ImpulseQueryCompiler compiler) {
		String curDom = resolveStartDomain();
		StringBuilder paramDecls = new StringBuilder();
		StringBuilder lets = new StringBuilder();
		int[] varSeq = {0};
		int[] branchSeq = {0};

		for (Map.Entry<String, Object> entry : parameters.entrySet()) {
			String cleanName = validateUserParamName(entry.getKey());
			String scmTy = bindTypedParam(pb, cleanName, entry.getValue(), curDom);
			paramDecls.append(" (param $").append(cleanName).append(' ').append(scmTy).append(')');
		}

		String curVar = "f0";
		if (seedInput == null) {
			lets.append(" (").append(curVar).append(" (domain-all \"").append(escapeScm(curDom)).append("\"))");
		} else if (seedInput instanceof Number n) {
			paramDecls.append(" (param $__seed (id \"").append(escapeScm(curDom)).append("\"))");
			pb.bindNode("__seed", n.longValue());
			lets.append(" (").append(curVar).append(" (seed \"").append(escapeScm(curDom)).append("\" $__seed))");
		} else if (seedInput instanceof ImpulseBitSet bs) {
			paramDecls.append(" (param $__seed (frontier \"").append(escapeScm(curDom)).append("\"))");
			pb.bindBitset("__seed", bs);
			curVar = "$__seed";
		} else if (seedInput instanceof long[] arr) {
			paramDecls.append(" (param $__seed (frontier \"").append(escapeScm(curDom)).append("\"))");
			pb.bindNodes("__seed", arr);
			curVar = "$__seed";
		} else if (seedInput instanceof int[] arr) {
			long[] larr = new long[arr.length];
			for (int i = 0; i < arr.length; i++) {
				larr[i] = Integer.toUnsignedLong(arr[i]);
			}
			paramDecls.append(" (param $__seed (frontier \"").append(escapeScm(curDom)).append("\"))");
			pb.bindNodes("__seed", larr);
			curVar = "$__seed";
		} else {
			throw new IllegalArgumentException(
					"Unsupported traversal seed input type: " + seedInput.getClass().getSimpleName());
		}

		String[] state = {curVar, curDom};
		for (Step s : steps) {
			emitStep(s, compiler, pb, paramDecls, lets, varSeq, branchSeq, state);
		}
		return new LoweredPipeline(paramDecls, lets, state[0], state[1]);
	}

	private void emitStep(Step s, ImpulseQueryCompiler compiler, QueryParams.Builder pb, StringBuilder paramDecls,
			StringBuilder lets, int[] varSeq, int[] branchSeq, String[] state) {
		String curVar = state[0];
		String curDom = state[1];
		switch (s.kind) {
			case FILTER_CEL -> {
				String pred = compiler.lowerCelExpr(s.expr, "node", "u");
				String nextVar = "f" + (++varSeq[0]);
				lets.append(" (").append(nextVar).append(" (node-filter ").append(curVar).append(" (lambda (u) ")
						.append(pred).append(")))");
				state[0] = nextVar;
			}
			case WALK_FWD -> {
				String nextVar = "f" + (++varSeq[0]);
				lets.append(" (").append(nextVar).append(" (walk :fwd \"").append(escapeScm(s.rel)).append("\" ")
						.append(curVar).append("))");
				state[0] = nextVar;
				state[1] = nextDomain(s.rel, false, curDom);
			}
			case WALK_REV -> {
				String nextVar = "f" + (++varSeq[0]);
				lets.append(" (").append(nextVar).append(" (walk :rev \"").append(escapeScm(s.rel)).append("\" ")
						.append(curVar).append("))");
				state[0] = nextVar;
				state[1] = nextDomain(s.rel, true, curDom);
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
				state[1] = nextDomain(s.rels.get(0), false, curDom);
			}
			case WALK_IN_UNION -> {
				String expr = buildUnionWalk(":rev", s.rels, curVar);
				String nextVar = "f" + (++varSeq[0]);
				lets.append(" (").append(nextVar).append(' ').append(expr).append(')');
				state[0] = nextVar;
				state[1] = nextDomain(s.rels.get(0), true, curDom);
			}
			case WALK_BOTH_UNION -> {
				String expr = buildUnionWalk(":both", s.rels, curVar);
				String nextVar = "f" + (++varSeq[0]);
				lets.append(" (").append(nextVar).append(' ').append(expr).append(')');
				state[0] = nextVar;
			}
			case OUT_WHERE -> {
				String pred = compiler.lowerCelExpr(s.expr, "edge", "edge");
				String nextDom = nextDomain(s.rel, false, curDom);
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
			case IN_WHERE -> {
				String pred = compiler.lowerCelExpr(s.expr, "edge", "edge");
				String nextDom = nextDomain(s.rel, true, curDom);
				String outVar = "f" + (++varSeq[0]);
				String streamVar = "f" + (++varSeq[0]);
				lets.append(" (").append(outVar).append(" (empty-frontier \"").append(escapeScm(nextDom))
						.append("\"))");
				// Note: ImpScmCompiler MorselScope maps lambda param 2 (tgt) to V8 / rel.srcDom
				// when direction is :rev.
				lets.append(" (").append(streamVar).append(" (edge-stream :rev \"").append(escapeScm(s.rel))
						.append("\" ").append(curVar).append(" (lambda (src tgt edge) (where ").append(pred)
						.append(") (yield-frontier ").append(outVar).append(" tgt))))");
				state[0] = streamVar;
				state[1] = nextDom;
			}
			case REPEAT_OUT -> {
				for (int h = 0; h < s.count; h++) {
					String nextVar = "f" + (++varSeq[0]);
					lets.append(" (").append(nextVar).append(" (walk :fwd \"").append(escapeScm(s.rel)).append("\" ")
							.append(state[0]).append("))");
					state[0] = nextVar;
					state[1] = nextDomain(s.rel, false, state[1]);
				}
			}
			case FIXPOINT_OUT -> {
				String nextVar = "f" + (++varSeq[0]);
				if (s.count <= 0) {
					lets.append(" (").append(nextVar).append(" (walk :fwd \"").append(escapeScm(s.rel)).append("\" ")
							.append(curVar).append(" :transitive*))");
				} else {
					int bound = Math.min(s.count, 64);
					lets.append(" (").append(nextVar).append(" (walk-bounded :fwd \"").append(escapeScm(s.rel))
							.append("\" ").append(curVar).append(" 0 ").append(bound).append("))");
				}
				state[0] = nextVar;
			}
			case UNION_BRANCH, INTERSECT_BRANCH, DIFF_BRANCH -> {
				String pName = "__branch" + (branchSeq[0]++);
				paramDecls.append(" (param $").append(pName).append(" (frontier \"").append(escapeScm(curDom))
						.append("\"))");
				pb.bindBitset(pName, s.branchBs);
				String op = switch (s.kind) {
					case UNION_BRANCH -> "set-union";
					case INTERSECT_BRANCH -> "set-intersect";
					case DIFF_BRANCH -> "set-diff";
					default -> throw new IllegalStateException();
				};
				String nextVar = "f" + (++varSeq[0]);
				lets.append(" (").append(nextVar).append(" (").append(op).append(' ').append(curVar).append(" $")
						.append(pName).append("))");
				state[0] = nextVar;
			}
			case REPEAT -> {
				for (int r = 0; r < s.count; r++) {
					for (Step sub : s.subSteps) {
						emitStep(sub, compiler, pb, paramDecls, lets, varSeq, branchSeq, state);
					}
				}
			}
			case REPEAT_UNTIL_STABLE -> {
				if (s.subSteps.size() == 1 && (s.subSteps.get(0).kind == StepKind.WALK_FWD
						|| s.subSteps.get(0).kind == StepKind.WALK_REV)) {
					Step w = s.subSteps.get(0);
					String dir = (w.kind == StepKind.WALK_REV) ? ":rev" : ":fwd";
					String nextVar = "f" + (++varSeq[0]);
					lets.append(" (").append(nextVar).append(" (walk ").append(dir).append(" \"")
							.append(escapeScm(w.rel)).append("\" ").append(curVar).append(" :transitive*))");
					state[0] = nextVar;
					state[1] = nextDomain(w.rel, w.kind == StepKind.WALK_REV, curDom);
				} else {
					throw new UnsupportedOperationException(
							"repeatUntilStable only supports a single forward or reverse walk step in ImpulseVM v0.11; use ImpScheme or ImpLog for complex fixed points");
				}
			}
			case PROJECT_STATE, WALK_STATE -> throw new UnsupportedOperationException(
					"State projection (" + s.kind + ") is not natively supported on Traversal in ImpulseVM v0.11; "
							+ "use ImpScheme edge-stream scatter-add/min/max or ImpK directly");
		}
	}

	private String resolveStartDomain() {
		Set<String> doms = snapshot.getDomainNames();
		if (doms == null || doms.isEmpty()) {
			return startDomain;
		}
		if (doms.contains(startDomain)) {
			return startDomain;
		}
		for (String d : doms) {
			if (d.equalsIgnoreCase(startDomain)) {
				return d;
			}
		}
		if (doms.size() == 1) {
			return doms.iterator().next();
		}
		for (Step s : steps) {
			if (s.rel != null) {
				boolean isRev = (s.kind == StepKind.WALK_REV || s.kind == StepKind.WALK_IN_UNION
						|| s.kind == StepKind.IN_WHERE);
				String inferred = isRev
						? snapshot.getRelationTargetDomainName(s.rel)
						: snapshot.getRelationSourceDomainName(s.rel);
				if (inferred != null && !inferred.isBlank()) {
					return inferred;
				}
			}
		}
		return startDomain;
	}

	private String nextDomain(String rel, boolean isRev, String fallback) {
		String d = isRev ? snapshot.getRelationSourceDomainName(rel) : snapshot.getRelationTargetDomainName(rel);
		return (d != null && !d.isBlank()) ? d : fallback;
	}

	private static String wrapQuery(StringBuilder paramDecls, StringBuilder lets, String body) {
		StringBuilder full = new StringBuilder("(query").append(paramDecls);
		if (lets.length() > 0) {
			full.append(" (let (").append(lets.toString().trim()).append(") ").append(body).append(')');
		} else {
			full.append(' ').append(body);
		}
		full.append(')');
		return full.toString();
	}

	private static String buildUnionWalk(String dir, List<String> rels, String curVar) {
		String acc = "(walk " + dir + " \"" + escapeScm(rels.get(0)) + "\" " + curVar + ")";
		for (int i = 1; i < rels.size(); i++) {
			String next = "(walk " + dir + " \"" + escapeScm(rels.get(i)) + "\" " + curVar + ")";
			acc = "(set-union " + acc + " " + next + ")";
		}
		return acc;
	}

	private static List<String> validateRelations(String[] relations) {
		List<String> list = new ArrayList<>(relations.length);
		for (String r : relations) {
			list.add(Objects.requireNonNull(r, "relation must not be null"));
		}
		return list;
	}

	private static String bindTypedParam(QueryParams.Builder pb, String name, Object val, String curDom) {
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
		if (val instanceof long[] arr) {
			pb.bindLongVector(name, arr);
			return "(vec i64)";
		}
		if (val instanceof int[] arr) {
			pb.bindIntVector(name, arr);
			return "(vec i64)";
		}
		if (val instanceof float[] arr) {
			pb.bindFloatVector(name, arr);
			return "(vec f64)";
		}
		if (val instanceof double[] arr) {
			pb.bindDoubleVector(name, arr);
			return "(vec f64)";
		}
		if (val instanceof boolean[] arr) {
			pb.bindBoolVector(name, arr);
			return "(vec bool)";
		}
		if (val instanceof String[] arr) {
			pb.bindStringVector(name, arr);
			return "(vec str)";
		}
		if (val instanceof DomainSidecar sc) {
			pb.bindSidecar(name, sc);
			String dom = (sc.domainName() != null && !sc.domainName().isEmpty()) ? sc.domainName() : curDom;
			return switch (sc.dtype()) {
				case F32 -> "(vec f32 \"" + escapeScm(dom) + "\")";
				case F64 -> "(vec f64 \"" + escapeScm(dom) + "\")";
				case I64, I8, I16, I32 -> "(vec i64 \"" + escapeScm(dom) + "\")";
				case U64, U8, U16, U32 -> "(vec u64 \"" + escapeScm(dom) + "\")";
				case FRONTIER_BITSET, FRONTIER_U32, FRONTIER_U64 -> "(frontier \"" + escapeScm(dom) + "\")";
			};
		}
		if (val instanceof ImpulseBitSet bs) {
			pb.bindBitset(name, bs);
			return "(frontier \"" + escapeScm(curDom) + "\")";
		}
		if (val instanceof Collection<?> col) {
			if (col.isEmpty() || col.iterator().next() instanceof String) {
				String[] arr = new String[col.size()];
				int i = 0;
				for (Object o : col) {
					arr[i++] = o != null ? o.toString() : null;
				}
				pb.bindStringVector(name, arr);
				return "(vec str)";
			}
			if (col.iterator().next() instanceof Number) {
				long[] arr = new long[col.size()];
				int i = 0;
				for (Object o : col) {
					arr[i++] = ((Number) o).longValue();
				}
				pb.bindLongVector(name, arr);
				return "(vec i64)";
			}
		}
		throw new IllegalArgumentException(
				"Unsupported parameter value type for '" + name + "': " + val.getClass().getSimpleName());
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
}
