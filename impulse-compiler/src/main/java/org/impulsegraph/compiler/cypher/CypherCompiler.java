package org.impulsegraph.compiler.cypher;

import org.impulsegraph.api.ImpulseGraphSnapshot;
import org.impulsegraph.api.RelationSnapshot;
import org.impulsegraph.compiler.ast.*;
import org.impulsegraph.compiler.cel.CelAstNode;
import org.impulsegraph.compiler.cel.CelParser;
import org.impulsegraph.compiler.impscm.ExprLowerer;
import org.impulsegraph.compiler.impscm.ImpScmCompiler;
import org.impulsegraph.storage.csr.BinarySnapshotLoader;
import org.impulsegraph.storage.csr.GraphSnapshot;
import org.impulsegraph.vm.CompiledQuery;

import java.lang.foreign.Arena;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Lowers parsed Cypher AST queries into canonical ImpScheme v0.11 S-expression
 * IR ({@link #lowerToImpScheme} / {@link #compileToImpScm}) and validated v0.11
 * ImpulseVM bytecode via {@link ImpScmCompiler}. Supports single-lane and
 * 64-lane multi-seed ({@code IN [...]}), multi-hop chains, bounded and
 * unbounded variable-length paths ({@code [:REL*m..n]}, {@code [:REL*]}),
 * undirected and union hops ({@code -[:R1|R2]-}), quorum filtering, hybrid
 * vector ANN/rerank, {@code ORDER BY ... LIMIT k}, and exact
 * {@code DECIMAL(P, S)} arithmetic.
 */
public final class CypherCompiler {

	public static final int MAX_UNROLLED_PATH_HOPS = 64;

	private static final Pattern PARAM_IDENT_PATTERN = Pattern.compile("\\$[A-Za-z_][A-Za-z0-9_]*");

	public record CompilationResult(ScmProgram ast, String seedVariable, String seedParameterOrValue) {
	}

	private record AccTypeSpec(String scmType, String zeroLit) {
	}

	private CypherCompiler() {
	}

	/**
	 * Parse openCypher text and compile into legacy ImpScheme AST.
	 */
	public static CompilationResult compile(String cypherQuery) {
		Objects.requireNonNull(cypherQuery, "cypherQuery must not be null");
		CypherParser.CypherQuery parsed = CypherParser.parse(cypherQuery);
		return compile(parsed);
	}

	/**
	 * Parse openCypher text and compile directly to an executable CompiledQuery.
	 */
	public static CompiledQuery compileToExecutable(String cypherQuery, ImpulseGraphSnapshot snapshot, Arena arena) {
		CompilationResult res = compile(cypherQuery);
		return CompiledQuery.fromBytecode(res.ast(), snapshot);
	}

	/**
	 * Lowers an openCypher query into canonical ImpScheme v0.11 S-expression IR.
	 */
	public static String compileToImpScm(String cypherQuery, ImpulseGraphSnapshot snapshot) {
		return lowerToImpScheme(cypherQuery, snapshot, Map.of());
	}

	/**
	 * Lowers an openCypher query into canonical ImpScheme v0.11 S-expression IR
	 * with optional explicit parameter type declarations.
	 */
	public static String compileToImpScm(String cypherQuery, ImpulseGraphSnapshot snapshot,
			Map<String, String> paramTypes) {
		return lowerToImpScheme(cypherQuery, snapshot, paramTypes);
	}

	/**
	 * Lowers a parsed openCypher query into canonical ImpScheme v0.11 S-expression
	 * IR.
	 */
	public static String compileToImpScm(CypherParser.CypherQuery query, ImpulseGraphSnapshot snapshot,
			Map<String, String> explicitParamTypes) {
		return lowerToImpScheme(query, snapshot, explicitParamTypes);
	}

	/**
	 * Lowers an openCypher query into canonical ImpScheme v0.11 S-expression IR
	 * with full {@code DECIMAL(P, S)} support, strict coercion semantics, and
	 * schema-guided parameter type inference.
	 */
	public static String lowerToImpScheme(String cypherQuery, ImpulseGraphSnapshot snapshot) {
		return lowerToImpScheme(cypherQuery, snapshot, Map.of());
	}

	/**
	 * Lowers an openCypher query into canonical ImpScheme v0.11 S-expression IR
	 * using optional explicit parameter type declarations (e.g.
	 * {@code "$rate" -> "DECIMAL(10, 4)"} or {@code "(decimal 10 4)"}).
	 */
	public static String lowerToImpScheme(String cypherQuery, ImpulseGraphSnapshot snapshot,
			Map<String, String> paramTypes) {
		Objects.requireNonNull(cypherQuery, "cypherQuery must not be null");
		CypherParser.CypherQuery parsed = CypherParser.parse(cypherQuery);
		return lowerToImpScheme(parsed, snapshot, paramTypes != null ? paramTypes : Map.of());
	}

	/**
	 * Compiles an openCypher query directly to validated v0.11 bytecode via
	 * {@link ImpScmCompiler}.
	 */
	public static ImpScmCompiler.CompileResult compileToBytecode(String cypherQuery, ImpulseGraphSnapshot snapshot) {
		return compileToBytecode(cypherQuery, snapshot, Map.of());
	}

	/**
	 * Compiles an openCypher query with explicit parameter types directly to
	 * validated v0.11 bytecode via {@link ImpScmCompiler}.
	 */
	public static ImpScmCompiler.CompileResult compileToBytecode(String cypherQuery, ImpulseGraphSnapshot snapshot,
			Map<String, String> paramTypes) {
		String scm = lowerToImpScheme(cypherQuery, snapshot, paramTypes);
		return ImpScmCompiler.compile(scm, snapshot, true);
	}

	public static String lowerToImpScheme(CypherParser.CypherQuery query, ImpulseGraphSnapshot snapshot,
			Map<String, String> explicitParamTypes) {
		Objects.requireNonNull(query, "query must not be null");
		Map<String, String> safeExplicitParams = explicitParamTypes != null ? explicitParamTypes : Map.of();

		// 1. Resolve all nodes, edges, and domains along the path chain
		List<CypherParser.PathStep> steps = query.path().steps();
		int numSteps = steps.size();
		String[] nodeVars = new String[numSteps + 1];
		String[] nodeDoms = new String[numSteps + 1];
		String[] edgeVars = new String[numSteps];
		Map<String, Integer> nodeVarToIdx = new LinkedHashMap<>();
		Map<String, Integer> edgeVarToStepIdx = new LinkedHashMap<>();

		nodeVars[0] = query.path().startNode().variable() != null ? query.path().startNode().variable() : "__n0";
		nodeDoms[0] = resolveStartDomainName(query.path().startNode().label(), nodeVars[0], snapshot);
		nodeVarToIdx.put(nodeVars[0], 0);

		for (int i = 0; i < numSteps; i++) {
			CypherParser.PathStep step = steps.get(i);
			validateHopBounds(step.edge());
			edgeVars[i] = step.edge().variable();
			if (edgeVars[i] != null && !edgeVars[i].isEmpty()) {
				edgeVarToStepIdx.put(edgeVars[i], i);
			}
			nodeVars[i + 1] = step.targetNode().variable() != null ? step.targetNode().variable() : ("__n" + (i + 1));
			nodeDoms[i + 1] = resolveTargetDomainName(step.targetNode().label(), step.edge(), nodeDoms[i], snapshot);
			nodeVarToIdx.put(nodeVars[i + 1], i + 1);
		}

		// 2. Normalize explicit param types ($name -> canonical v11 type)
		Map<String, String> paramDecls = new LinkedHashMap<>();
		for (Map.Entry<String, String> e : safeExplicitParams.entrySet()) {
			String pname = e.getKey().startsWith("$") ? e.getKey() : "$" + e.getKey();
			String rawTy = e.getValue() == null ? "" : e.getValue().trim();
			if ("NODE".equalsIgnoreCase(rawTy)) {
				paramDecls.put(pname, "(id \"" + nodeDoms[0] + "\")");
			} else if ("FRONTIER".equalsIgnoreCase(rawTy)) {
				paramDecls.put(pname, "(frontier \"" + nodeDoms[0] + "\")");
			} else {
				paramDecls.put(pname, ExprLowerer.normalizeParamType(rawTy));
			}
		}

		// 3. Partition WHERE predicates via AST variable analysis (no substring
		// matching)
		List<List<CypherParser.WherePredicate>> nodePreds = new ArrayList<>(numSteps + 1);
		for (int i = 0; i <= numSteps; i++) {
			nodePreds.add(new ArrayList<>());
		}
		List<List<CypherParser.WherePredicate>> edgePreds = new ArrayList<>(numSteps);
		for (int i = 0; i < numSteps; i++) {
			edgePreds.add(new ArrayList<>());
		}

		String seedIdExpr = null;
		List<Long> multiSeeds = List.of();
		CypherParser.WherePredicate vectorAnnPred = null;
		CypherParser.WherePredicate quorumPred = null;

		for (CypherParser.WherePredicate pred : query.wherePredicates()) {
			if (!"EXPR".equals(pred.op()) && pred.lhsExpr() == null && nodeVars[0].equals(pred.targetVar())
					&& "id".equalsIgnoreCase(pred.field()) && ("=".equals(pred.op()) || "==".equals(pred.op()))) {
				seedIdExpr = pred.valueOrParam();
				if (seedIdExpr.startsWith("$") && !paramDecls.containsKey(seedIdExpr)) {
					paramDecls.put(seedIdExpr, "(id \"" + nodeDoms[0] + "\")");
				}
				continue;
			}
			if ("IN".equalsIgnoreCase(pred.op())) {
				if (pred.inValues().isEmpty() || !nodeVars[0].equals(pred.targetVar())
						|| !"id".equalsIgnoreCase(pred.field())) {
					throw new UnsupportedOperationException(
							"IN predicate is only supported on start node id (e.g. " + nodeVars[0] + ".id IN [...])");
				}
				multiSeeds = pred.inValues();
				continue;
			}
			if ("ANN".equalsIgnoreCase(pred.op()) && "vector_ann".equalsIgnoreCase(pred.field())) {
				if (pred.targetVar() != null && !pred.targetVar().isEmpty() && !nodeVars[0].equals(pred.targetVar())) {
					throw new UnsupportedOperationException(
							"vector_ann(...) is only supported on the start node variable '" + nodeVars[0] + "'");
				}
				vectorAnnPred = pred;
				continue;
			}
			if ("quorum".equalsIgnoreCase(pred.field()) && pred.topK() > 0) {
				quorumPred = pred;
				continue;
			}

			// Infer $param DECIMAL(P, S) types from any referenced node or edge attribute
			inferParamTypeFromPredicate(pred, nodeVarToIdx, nodeDoms, edgeVarToStepIdx, steps, snapshot, paramDecls);

			Set<String> refVars = extractPredicateVars(pred);
			Set<Integer> refEdgeSteps = new LinkedHashSet<>();
			Set<Integer> refNodeIdxs = new LinkedHashSet<>();
			Set<String> unknownVars = new LinkedHashSet<>();
			for (String v : refVars) {
				if (edgeVarToStepIdx.containsKey(v)) {
					refEdgeSteps.add(edgeVarToStepIdx.get(v));
				} else if (nodeVarToIdx.containsKey(v)) {
					refNodeIdxs.add(nodeVarToIdx.get(v));
				} else {
					unknownVars.add(v);
				}
			}
			if (!unknownVars.isEmpty()) {
				throw new IllegalArgumentException("Unknown variable(s) in WHERE clause: " + unknownVars);
			}
			if (refEdgeSteps.size() > 1) {
				throw new UnsupportedOperationException("WHERE predicate cannot span multiple edges: " + pred);
			}
			if (refEdgeSteps.size() == 1) {
				int stepIdx = refEdgeSteps.iterator().next();
				for (int ni : refNodeIdxs) {
					if (ni != stepIdx && ni != stepIdx + 1) {
						throw new UnsupportedOperationException(
								"Edge WHERE predicate references non-adjacent node variable '" + nodeVars[ni] + "'");
					}
				}
				edgePreds.get(stepIdx).add(pred);
			} else if (refNodeIdxs.size() == 1) {
				int nodeIdx = refNodeIdxs.iterator().next();
				nodePreds.get(nodeIdx).add(pred);
			} else if (refNodeIdxs.isEmpty()) {
				nodePreds.get(0).add(pred);
			} else if (refNodeIdxs.size() == 2) {
				int minIdx = refNodeIdxs.stream().mapToInt(Integer::intValue).min().orElse(0);
				int maxIdx = refNodeIdxs.stream().mapToInt(Integer::intValue).max().orElse(0);
				if (maxIdx == minIdx + 1 && isSingleHopDirectedSingleRel(steps.get(minIdx).edge())) {
					edgePreds.get(minIdx).add(pred);
				} else {
					throw new UnsupportedOperationException(
							"Cross-node WHERE predicate is not supported on this path pattern");
				}
			} else {
				throw new UnsupportedOperationException(
						"WHERE predicate referencing >2 node variables is not supported");
			}
		}

		boolean multiLaneMode = !multiSeeds.isEmpty() || (vectorAnnPred != null && quorumPred != null);
		if (quorumPred != null && !multiLaneMode) {
			throw new UnsupportedOperationException(
					"quorum predicate requires multi-seed IN [...] or vector_ann(...) in WHERE");
		}
		if (multiLaneMode && seedIdExpr != null) {
			throw new UnsupportedOperationException(
					"Cannot combine single-node seed id predicate with multi-lane IN/vector_ann");
		}

		// Collect WITH alias names
		Set<String> withAliases = new LinkedHashSet<>();
		for (CypherParser.WithItem wi : query.withItems()) {
			withAliases.add(wi.alias());
		}

		List<String> letBindings = new ArrayList<>();
		int[] hoistCounter = {0};
		int filterIdx = 0;

		// 4. Emit initial start-node frontier f0 and start-node filters
		String curFrontier = "f0";
		boolean startFiltered = false;
		int startPredIdx = 0;
		List<CypherParser.WherePredicate> startPreds = nodePreds.get(0);

		if (multiLaneMode) {
			if (!startPreds.isEmpty() && vectorAnnPred == null) {
				throw new UnsupportedOperationException(
						"Start-node attribute WHERE filter is not supported with multi-seed IN [...]");
			}
			if (!multiSeeds.isEmpty()) {
				StringBuilder sb = new StringBuilder("[f0 (lane-init-seeds \"").append(nodeDoms[0]).append('"');
				for (Long id : multiSeeds) {
					sb.append(' ').append(id);
				}
				sb.append(")]");
				letBindings.add(sb.toString());
			} else {
				String maskOpt = "";
				if (!startPreds.isEmpty()) {
					letBindings.add("[__ann_pre0 (domain-all \"" + nodeDoms[0] + "\")]");
					String preF = "__ann_pre0";
					for (CypherParser.WherePredicate sp : startPreds) {
						String nextPre = "__ann_pre" + (++filterIdx);
						String loweredCmp = lowerNodePredicate(sp);
						letBindings.add("[" + nextPre + " (node-filter " + preF + " (lambda (" + nodeVars[0] + ") "
								+ loweredCmp + "))]");
						preF = nextPre;
					}
					maskOpt = " :mask " + preF;
				}
				String embAttr = resolveVectorAttrName(vectorAnnPred.lhsExpr(), nodeDoms[0], snapshot);
				letBindings.add("[__ann_q " + formatConstVecF64(vectorAnnPred.vectorArg()) + "]");
				letBindings.add("[__ann_ids (vector-ann \"" + nodeDoms[0] + "\" \"" + embAttr + "\" __ann_q "
						+ vectorAnnPred.topK() + maskOpt + ")]");
				letBindings.add("[f0 (lane-init-seeds \"" + nodeDoms[0] + "\" __ann_ids)]");
			}
			startFiltered = true;
		} else {
			if (seedIdExpr != null) {
				String seedParamDecl = paramDecls.get(seedIdExpr);
				if (seedParamDecl != null && seedParamDecl.startsWith("(frontier ")) {
					letBindings.add("[f0 " + seedIdExpr + "]");
				} else {
					letBindings.add("[f0 (seed \"" + nodeDoms[0] + "\" " + seedIdExpr + ")]");
				}
				startFiltered = true;
			} else if (vectorAnnPred != null) {
				String maskOpt = "";
				if (!startPreds.isEmpty()) {
					letBindings.add("[__ann_pre0 (domain-all \"" + nodeDoms[0] + "\")]");
					String preF = "__ann_pre0";
					for (CypherParser.WherePredicate sp : startPreds) {
						String nextPre = "__ann_pre" + (++filterIdx);
						String loweredCmp = lowerNodePredicate(sp);
						letBindings.add("[" + nextPre + " (node-filter " + preF + " (lambda (" + nodeVars[0] + ") "
								+ loweredCmp + "))]");
						preF = nextPre;
					}
					maskOpt = " :mask " + preF;
					startPredIdx = startPreds.size();
				}
				String embAttr = resolveVectorAttrName(vectorAnnPred.lhsExpr(), nodeDoms[0], snapshot);
				letBindings.add("[__ann_q " + formatConstVecF64(vectorAnnPred.vectorArg()) + "]");
				letBindings.add("[__ann_ids (vector-ann \"" + nodeDoms[0] + "\" \"" + embAttr + "\" __ann_q "
						+ vectorAnnPred.topK() + maskOpt + ")]");
				letBindings.add("[f0 (v2f-ids __ann_ids \"" + nodeDoms[0] + "\")]");
				startFiltered = true;
			} else if (!startPreds.isEmpty()
					&& canUseIndexScan(startPreds.get(0), nodeVars[0], nodeDoms[0], snapshot)) {
				CypherParser.WherePredicate first = startPreds.get(0);
				String normOp = "==".equals(first.op()) ? "=" : first.op();
				String loweredRhs = ExprLowerer.lowerExpr(formatWhereRhs(first), id -> id,
						(v, m) -> "(attr " + v + " \"" + m + "\")");
				letBindings.add("[f0 (index-scan \"" + nodeDoms[0] + "\" \"" + first.field() + "\" " + normOp + " "
						+ loweredRhs + ")]");
				startPredIdx = 1;
				startFiltered = true;
			} else {
				letBindings.add("[f0 (domain-all \"" + nodeDoms[0] + "\")]");
			}

			for (int pi = startPredIdx; pi < startPreds.size(); pi++) {
				CypherParser.WherePredicate pred = startPreds.get(pi);
				String nextF = "f" + (++filterIdx);
				String loweredCmp = lowerNodePredicate(pred);
				letBindings.add("[" + nextF + " (node-filter " + curFrontier + " (lambda (" + nodeVars[0] + ") "
						+ loweredCmp + "))]");
				curFrontier = nextF;
				startFiltered = true;
			}
		}

		String[] frontierByNodeIdx = new String[numSteps + 1];
		frontierByNodeIdx[0] = curFrontier;

		// 5. Determine how many path steps are needed and emit walks + per-node filters
		List<CypherParser.ReturnItem> retItems = query.returnItems();
		if (retItems.isEmpty()) {
			retItems = List.of(new CypherParser.ReturnItem(query.projection().variable(), null,
					query.projection().isCount() ? "COUNT" : null, query.projection().variable(), null));
		}

		int maxNeededNodeIdx = computeMaxNeededNodeIdx(numSteps, multiLaneMode, nodePreds, query.withItems(),
				query.postWithPredicates(), retItems, query.orderBy(), nodeVarToIdx, edgeVarToStepIdx);

		for (int s = 0; s < maxNeededNodeIdx; s++) {
			CypherParser.PathStep step = steps.get(s);
			String srcF = frontierByNodeIdx[s];
			String walkedF;
			if (multiLaneMode) {
				if (!edgePreds.get(s).isEmpty()) {
					throw new UnsupportedOperationException(
							"Edge WHERE predicates are not supported in multi-lane mode");
				}
				walkedF = emitMultiLaneStepWalk(s, step, srcF, letBindings);
			} else {
				walkedF = emitSingleLaneStepWalk(s, step, nodeVars[s], nodeVars[s + 1], edgeVars[s], nodeDoms[s + 1],
						srcF, edgePreds.get(s), snapshot, letBindings, hoistCounter);
			}

			if (multiLaneMode && s == numSteps - 1) {
				int qk = quorumPred != null ? quorumPred.topK() : 1;
				String qMode = "";
				if (quorumPred != null) {
					qMode = switch (quorumPred.op()) {
						case ">=" -> "";
						case ">" -> {
							qk = qk + 1;
							yield "";
						}
						case "=", "==" -> " :exact";
						case "<=" -> " :at-most";
						case "<" -> {
							qk = qk - 1;
							yield " :at-most";
						}
						default ->
							throw new UnsupportedOperationException("Unsupported quorum operator: " + quorumPred.op());
					};
				}
				if (qk < 1) {
					throw new IllegalArgumentException("Quorum threshold must be >= 1, got: " + qk);
				}
				letBindings.add("[__quorum (lane-filter-quorum " + walkedF + " " + qk + qMode + ")]");
				walkedF = "__quorum";
			}

			List<CypherParser.WherePredicate> tgtPreds = nodePreds.get(s + 1);
			if (!tgtPreds.isEmpty()) {
				if (multiLaneMode && s < numSteps - 1) {
					throw new UnsupportedOperationException(
							"Intermediate node WHERE filters are not supported in multi-lane mode");
				}
				for (CypherParser.WherePredicate pred : tgtPreds) {
					String nextF = "f" + (++filterIdx);
					String loweredCmp = lowerNodePredicate(pred);
					letBindings.add("[" + nextF + " (node-filter " + walkedF + " (lambda (" + nodeVars[s + 1] + ") "
							+ loweredCmp + "))]");
					walkedF = nextF;
				}
			}
			frontierByNodeIdx[s + 1] = walkedF;
		}

		// 6. Helper to resolve node attribute access in top-level WITH / RETURN / ORDER
		// BY
		Map<String, String> loadedNodeAttrs = new LinkedHashMap<>(); // "var.attr" -> letBindingName
		Map<String, Integer> loadedAttrNodeIdx = new LinkedHashMap<>(); // bindName -> nodeIdx
		java.util.function.BiFunction<String, String, String> topLevelMemberResolver = (v, m) -> {
			if (edgeVarToStepIdx.containsKey(v)) {
				throw new UnsupportedOperationException(
						"Edge attribute '" + v + "." + m + "' cannot be loaded as a node attribute");
			}
			Integer nIdx = nodeVarToIdx.get(v);
			if (nIdx == null) {
				throw new IllegalArgumentException("Unknown node variable '" + v + "' in expression");
			}
			String key = v + "." + m;
			return loadedNodeAttrs.computeIfAbsent(key, k -> {
				String dom = nodeDoms[nIdx];
				String bindName = "__attr_" + v + "_" + m;
				letBindings.add("[" + bindName + " (load-node-attr \"" + dom + "\" \"" + m + "\")]");
				loadedAttrNodeIdx.put(bindName, nIdx);
				return bindName;
			});
		};

		// 7. Lower WITH items into let bindings, tracking vector vs scalar aliases &
		// owning node
		Set<String> vecWithAliases = new LinkedHashSet<>();
		Map<String, Integer> withAliasNodeIdx = new LinkedHashMap<>();
		for (CypherParser.WithItem wi : query.withItems()) {
			Set<String> wiVars = extractExprVars(wi.expr());
			for (String v : wiVars) {
				if (edgeVarToStepIdx.containsKey(v)) {
					throw new UnsupportedOperationException(
							"Edge variable '" + v + "' is not supported in WITH expressions");
				}
				if (!nodeVarToIdx.containsKey(v) && !withAliases.contains(v)) {
					throw new IllegalArgumentException("Unknown variable '" + v + "' in WITH clause");
				}
			}
			int beforeAttrs = loadedNodeAttrs.size();
			String lowered = ExprLowerer.lowerExpr(wi.expr(), id -> id, topLevelMemberResolver);
			Integer ownerIdx = resolveExpressionNodeIdx(wi.expr(), nodeVarToIdx, withAliasNodeIdx);
			boolean aliasIsVec = loadedNodeAttrs.size() > beforeAttrs || referencesAnyVar(wi.expr(), vecWithAliases)
					|| ownerIdx != null;
			if (aliasIsVec) {
				vecWithAliases.add(wi.alias());
				withAliasNodeIdx.put(wi.alias(), ownerIdx != null ? ownerIdx : 0);
			}
			letBindings.add("[" + wi.alias() + " " + lowered + "]");
		}

		// 8. Apply post-WITH WHERE predicates AFTER WITH let bindings
		for (CypherParser.WherePredicate pred : query.postWithPredicates()) {
			inferParamTypeFromPredicate(pred, nodeVarToIdx, nodeDoms, edgeVarToStepIdx, steps, snapshot, paramDecls);
			Set<String> refVars = extractPredicateVars(pred);
			int ownerIdx = 0;
			for (String v : refVars) {
				if (nodeVarToIdx.containsKey(v)) {
					ownerIdx = nodeVarToIdx.get(v);
				} else if (withAliasNodeIdx.containsKey(v)) {
					ownerIdx = withAliasNodeIdx.get(v);
				} else if (!withAliases.contains(v)) {
					throw new IllegalArgumentException("Unknown variable '" + v + "' in post-WITH WHERE clause");
				}
			}
			String nextF = "f" + (++filterIdx);
			String loweredCmp = lowerNodePredicate(pred);
			letBindings.add("[" + nextF + " (node-filter " + frontierByNodeIdx[ownerIdx] + " (lambda ("
					+ nodeVars[ownerIdx] + ") " + loweredCmp + "))]");
			frontierByNodeIdx[ownerIdx] = nextF;
			if (ownerIdx == 0) {
				startFiltered = true;
			}
		}

		// 9. Handle ORDER BY / LIMIT (never silently drop!)
		CypherParser.OrderByClause orderBy = query.orderBy();
		String vectorRerankBinding = null;
		int vectorRerankNodeIdx = -1;
		int topKNodeIdx = -1;
		String topKIdsBinding = null;
		String topKFrontierBinding = null;

		if (orderBy != null) {
			if (orderBy.limit() < 0) {
				throw new IllegalArgumentException("LIMIT must be positive, got: " + orderBy.limit());
			}
			if (!orderBy.queryVector().isEmpty()) {
				Integer ordIdx = nodeVarToIdx.get(orderBy.targetVar());
				if (ordIdx == null) {
					ordIdx = numSteps;
				}
				String ordDom = nodeDoms[ordIdx];
				String ordF = frontierByNodeIdx[ordIdx];
				String embAttr = resolveVectorAttrName(orderBy.attrName(), ordDom, snapshot);
				String metricKw = switch (orderBy.metric()) {
					case 0 -> ":dot";
					case 1 -> ":l2";
					case 2 -> ":cosine";
					default -> throw new UnsupportedOperationException(
							"Unsupported vector rerank metric code: " + orderBy.metric());
				};
				letBindings.add("[__rerank_ids (f2v-ids " + ordF + ")]");
				letBindings.add("[__rerank_q " + formatConstVecF64(orderBy.queryVector()) + "]");
				letBindings.add("[__rerank_scores (vector-rerank \"" + ordDom + "\" \"" + embAttr
						+ "\" __rerank_ids __rerank_q :metric " + metricKw + ")]");
				if (orderBy.limit() > 0) {
					String dirKw = orderBy.descending() ? ":desc" : ":asc";
					letBindings.add(
							"[__rerank_topk (top-k " + dirKw + " " + orderBy.limit() + " __rerank_scores :scores)]");
					vectorRerankBinding = "__rerank_topk";
				} else {
					vectorRerankBinding = "__rerank_scores";
				}
				vectorRerankNodeIdx = ordIdx;
			} else if (orderBy.attrName() != null && !orderBy.attrName().isEmpty()) {
				if (orderBy.limit() <= 0) {
					throw new UnsupportedOperationException(
							"ORDER BY without positive LIMIT is not supported in v0.11");
				}
				Integer ordIdx = nodeVarToIdx.get(orderBy.targetVar());
				if (ordIdx == null) {
					throw new UnsupportedOperationException(
							"ORDER BY target variable '" + orderBy.targetVar() + "' is not a path node variable");
				}
				String ordDom = nodeDoms[ordIdx];
				String ordF = frontierByNodeIdx[ordIdx];
				String dirKw = orderBy.descending() ? ":desc" : ":asc";
				String ordAttrBind = topLevelMemberResolver.apply(orderBy.targetVar(), orderBy.attrName());
				letBindings.add("[__topk_ids (top-k " + dirKw + " " + orderBy.limit() + " " + ordAttrBind + " :mask "
						+ ordF + ")]");
				topKNodeIdx = ordIdx;
				topKIdsBinding = "__topk_ids";
			} else {
				throw new UnsupportedOperationException("Bare LIMIT without ORDER BY is not supported in v0.11");
			}
		}

		// 10. Lower RETURN items
		List<String> collects = new ArrayList<>();
		int colIdx = 0;

		for (CypherParser.ReturnItem item : retItems) {
			String outName = item.alias() != null
					? item.alias()
					: (item.aggregateFn() != null
							? item.aggregateFn().toLowerCase() + "_" + colIdx
							: (!item.targetVar().isEmpty() ? item.targetVar() : "col_" + colIdx));
			colIdx++;

			// Vector rerank ORDER BY produces the reranked score vector directly
			if (vectorRerankBinding != null && item.aggregateFn() == null && item.field() == null
					&& nodeVarToIdx.containsKey(item.targetVar())
					&& nodeVarToIdx.get(item.targetVar()) == vectorRerankNodeIdx) {
				collects.add("(collect :vec \"" + outName + "\" " + vectorRerankBinding + ")");
				continue;
			}

			Set<String> itemRefVars = extractReturnItemVars(item);
			Integer refEdgeStep = findSingleReferencedEdgeStep(itemRefVars, edgeVarToStepIdx);

			if (refEdgeStep != null) {
				if (!"SUM".equalsIgnoreCase(item.aggregateFn())) {
					throw new UnsupportedOperationException("Edge attribute "
							+ (item.aggregateFn() != null ? item.aggregateFn() + "(...)" : "projection")
							+ " is not supported in v0.11; only SUM(e.attr) is supported");
				}
				CypherParser.PathStep edgeStep = steps.get(refEdgeStep);
				if (!isSingleHopDirectedSingleRel(edgeStep.edge())) {
					throw new UnsupportedOperationException(
							"Edge SUM(...) requires a single-hop directed single-relation step");
				}
				String eVar = edgeVars[refEdgeStep];
				String relName = edgeStep.edge().relationName();
				String dir = edgeStep.edge().isForward() ? ":fwd" : ":rev";
				String sVar = nodeVars[refEdgeStep];
				String tVar = nodeVars[refEdgeStep + 1];
				String tDom = nodeDoms[refEdgeStep + 1];
				AccTypeSpec accSpec = inferEdgeAccumulatorSpec(item.expr(), eVar, relName, snapshot);
				String accName = "__acc_" + colIdx;
				String rolledName = "__rolled_" + colIdx;
				letBindings.add("[" + accName + " (vec-fill \"" + tDom + "\" " + accSpec.scmType() + " "
						+ accSpec.zeroLit() + ")]");
				StringBuilder lam = new StringBuilder("(lambda (").append(sVar).append(' ').append(tVar).append(' ')
						.append(eVar).append(") ");
				List<CypherParser.WherePredicate> stepEdgePreds = edgePreds.get(refEdgeStep);
				if (!stepEdgePreds.isEmpty()) {
					String whereExpr = lowerEdgePredicates(stepEdgePreds, eVar, relName, snapshot, letBindings,
							hoistCounter);
					lam.append("(where ").append(whereExpr).append(") ");
				}
				String loweredEdgeVal = ExprLowerer.lowerExpr(item.expr(), id -> id,
						(v, m) -> v.equals(eVar)
								? "(edge-attr " + v + " \"" + m + "\")"
								: "(attr " + v + " \"" + m + "\")");
				lam.append("(scatter-add ").append(accName).append(' ').append(tVar).append(' ').append(loweredEdgeVal)
						.append("))");
				letBindings.add("[" + rolledName + " (edge-stream " + dir + " \"" + relName + "\" "
						+ frontierByNodeIdx[refEdgeStep] + " " + lam + ")]");
				collects.add("(collect :scalar \"" + outName + "\" (reduce :sum " + rolledName + "))");
				continue;
			}

			if ("COUNT".equalsIgnoreCase(item.aggregateFn())) {
				Integer nIdx = nodeVarToIdx.get(item.targetVar());
				if (nIdx == null) {
					throw new IllegalArgumentException("Unknown variable '" + item.targetVar() + "' in COUNT(...)");
				}
				String targetF = frontierByNodeIdx[nIdx];
				if (topKNodeIdx == nIdx) {
					if (topKFrontierBinding == null) {
						topKFrontierBinding = "__topk_f";
						letBindings.add("[" + topKFrontierBinding + " (v2f-ids " + topKIdsBinding + " \""
								+ nodeDoms[nIdx] + "\")]");
					}
					targetF = topKFrontierBinding;
				}
				collects.add("(collect :scalar \"" + outName + "\" (cardinality " + targetF + "))");
				continue;
			}

			if (item.aggregateFn() != null) {
				String reduceOp = switch (item.aggregateFn().toUpperCase()) {
					case "SUM" -> ":sum";
					case "MIN" -> ":min";
					case "MAX" -> ":max";
					case "AVG" -> ":avg";
					default -> throw new UnsupportedOperationException("Unsupported aggregate: " + item.aggregateFn());
				};
				Integer ownerIdx = resolveExpressionNodeIdx(item.expr(), nodeVarToIdx, withAliasNodeIdx);
				int nIdx = ownerIdx != null ? ownerIdx : 0;
				String maskPart;
				if (topKNodeIdx == nIdx) {
					if (topKFrontierBinding == null) {
						topKFrontierBinding = "__topk_f";
						letBindings.add("[" + topKFrontierBinding + " (v2f-ids " + topKIdsBinding + " \""
								+ nodeDoms[nIdx] + "\")]");
					}
					maskPart = " :mask " + topKFrontierBinding;
				} else if (nIdx > 0 || startFiltered) {
					maskPart = " :mask " + frontierByNodeIdx[nIdx];
				} else {
					maskPart = "";
				}
				String loweredExpr = ExprLowerer.lowerExpr(item.expr(), id -> id, topLevelMemberResolver);
				collects.add("(collect :scalar \"" + outName + "\" (reduce " + reduceOp + " " + loweredExpr + maskPart
						+ "))");
				continue;
			}

			// Plain node variable return (e.g. RETURN a, RETURN b, RETURN c)
			if (item.field() == null && !item.targetVar().isEmpty() && !withAliases.contains(item.targetVar())) {
				Integer nIdx = nodeVarToIdx.get(item.targetVar());
				if (nIdx == null) {
					throw new IllegalArgumentException("Unknown variable '" + item.targetVar() + "' in RETURN clause");
				}
				if (topKNodeIdx == nIdx) {
					collects.add("(collect :vec \"" + outName + "\" " + topKIdsBinding + ")");
				} else {
					collects.add("(collect :frontier-ids \"" + outName + "\" " + frontierByNodeIdx[nIdx] + ")");
				}
				continue;
			}

			// Vector or scalar expression return
			int beforeAttrs = loadedNodeAttrs.size();
			String loweredExpr = ExprLowerer.lowerExpr(item.expr(), id -> id, topLevelMemberResolver);
			Integer ownerIdx = resolveExpressionNodeIdx(item.expr(), nodeVarToIdx, withAliasNodeIdx);
			boolean isVec = loadedNodeAttrs.size() > beforeAttrs || referencesAnyVar(item.expr(), vecWithAliases)
					|| ownerIdx != null;
			if (isVec) {
				int nIdx = ownerIdx != null ? ownerIdx : 0;
				String maskPart;
				if (topKNodeIdx == nIdx) {
					if (topKFrontierBinding == null) {
						topKFrontierBinding = "__topk_f";
						letBindings.add("[" + topKFrontierBinding + " (v2f-ids " + topKIdsBinding + " \""
								+ nodeDoms[nIdx] + "\")]");
					}
					maskPart = " :mask " + topKFrontierBinding;
				} else if (nIdx > 0 || startFiltered) {
					maskPart = " :mask " + frontierByNodeIdx[nIdx];
				} else {
					maskPart = "";
				}
				collects.add("(collect :vec \"" + outName + "\" " + loweredExpr + maskPart + ")");
			} else {
				collects.add("(collect :scalar \"" + outName + "\" " + loweredExpr + ")");
			}
		}

		// 11. Assemble (query (param ...) (let ([...] ...) (collect ...)))
		StringBuilder scm = new StringBuilder("(query\n");
		for (Map.Entry<String, String> p : paramDecls.entrySet()) {
			scm.append("  (param ").append(p.getKey()).append(' ').append(p.getValue()).append(")\n");
		}
		scm.append("  (let (");
		for (int i = 0; i < letBindings.size(); i++) {
			if (i > 0) {
				scm.append("\n        ");
			}
			scm.append(letBindings.get(i));
		}
		scm.append(")\n");
		for (String col : collects) {
			scm.append("    ").append(col).append('\n');
		}
		scm.append("  ))");
		return scm.toString();
	}

	private static int computeMaxNeededNodeIdx(int numSteps, boolean multiLaneMode,
			List<List<CypherParser.WherePredicate>> nodePreds, List<CypherParser.WithItem> withItems,
			List<CypherParser.WherePredicate> postWithPredicates, List<CypherParser.ReturnItem> retItems,
			CypherParser.OrderByClause orderBy, Map<String, Integer> nodeVarToIdx,
			Map<String, Integer> edgeVarToStepIdx) {
		if (numSteps == 0) {
			return 0;
		}
		if (multiLaneMode) {
			return numSteps;
		}
		int maxIdx = 0;
		for (int k = 1; k <= numSteps; k++) {
			if (!nodePreds.get(k).isEmpty()) {
				maxIdx = Math.max(maxIdx, k);
			}
		}
		for (CypherParser.WithItem wi : withItems) {
			for (String v : extractExprVars(wi.expr())) {
				Integer idx = nodeVarToIdx.get(v);
				if (idx != null) {
					maxIdx = Math.max(maxIdx, idx);
				}
			}
		}
		for (CypherParser.WherePredicate p : postWithPredicates) {
			for (String v : extractPredicateVars(p)) {
				Integer idx = nodeVarToIdx.get(v);
				if (idx != null) {
					maxIdx = Math.max(maxIdx, idx);
				}
			}
		}
		for (CypherParser.ReturnItem item : retItems) {
			if (item.targetVar() != null && nodeVarToIdx.containsKey(item.targetVar())) {
				maxIdx = Math.max(maxIdx, nodeVarToIdx.get(item.targetVar()));
			}
			for (String v : extractReturnItemVars(item)) {
				Integer idx = nodeVarToIdx.get(v);
				if (idx != null) {
					maxIdx = Math.max(maxIdx, idx);
				}
				Integer eStep = edgeVarToStepIdx.get(v);
				if (eStep != null) {
					// Edge SUM on step eStep needs frontierByNodeIdx[eStep], not eStep + 1
					maxIdx = Math.max(maxIdx, eStep);
				}
			}
		}
		if (orderBy != null) {
			Integer idx = nodeVarToIdx.get(orderBy.targetVar());
			if (idx != null) {
				maxIdx = Math.max(maxIdx, idx);
			} else if (!orderBy.queryVector().isEmpty()) {
				maxIdx = numSteps;
			}
		}
		return maxIdx;
	}

	private static String emitMultiLaneStepWalk(int stepIdx, CypherParser.PathStep step, String srcF,
			List<String> letBindings) {
		CypherParser.EdgePattern edge = step.edge();
		List<String> rels = edge.relationNames().isEmpty() ? List.of(edge.relationName()) : edge.relationNames();
		String dir = edge.isUndirected() ? ":both" : (edge.isForward() ? ":fwd" : ":rev");
		String transSuffix = edge.isUnbounded() ? (edge.minHops() == 0 ? " :transitive*" : " :transitive+") : "";
		int hops = edge.isUnbounded() ? 1 : edge.maxHops();

		String cur = srcF;
		if (rels.size() == 1 && (edge.isUnbounded() || (edge.minHops() == 1 && edge.maxHops() == 1))) {
			String name = "__lw_" + stepIdx;
			letBindings.add("[" + name + " (lane-walk " + dir + " \"" + rels.get(0) + "\" " + cur + transSuffix + ")]");
			return name;
		}
		if (edge.isUnbounded()) {
			// Union of unbounded lane walks across multiple relations
			List<String> branches = new ArrayList<>();
			for (int r = 0; r < rels.size(); r++) {
				String bName = "__lw_" + stepIdx + "_r" + r;
				letBindings.add(
						"[" + bName + " (lane-walk " + dir + " \"" + rels.get(r) + "\" " + cur + transSuffix + ")]");
				branches.add(bName);
			}
			return emitSetUnionChain("__lw_" + stepIdx, branches, letBindings);
		}
		// Bounded multi-lane hops (unrolled)
		List<String> accum = new ArrayList<>();
		if (edge.minHops() == 0) {
			accum.add(srcF);
		}
		for (int h = 1; h <= hops; h++) {
			String hopOut;
			if (rels.size() == 1) {
				hopOut = "__lw_" + stepIdx + "_h" + h;
				letBindings.add("[" + hopOut + " (lane-walk " + dir + " \"" + rels.get(0) + "\" " + cur + ")]");
			} else {
				List<String> branches = new ArrayList<>();
				for (int r = 0; r < rels.size(); r++) {
					String bName = "__lw_" + stepIdx + "_h" + h + "_r" + r;
					letBindings.add("[" + bName + " (lane-walk " + dir + " \"" + rels.get(r) + "\" " + cur + ")]");
					branches.add(bName);
				}
				hopOut = emitSetUnionChain("__lw_" + stepIdx + "_h" + h, branches, letBindings);
			}
			if (h >= edge.minHops()) {
				accum.add(hopOut);
			}
			cur = hopOut;
		}
		return emitSetUnionChain("__lw_" + stepIdx, accum, letBindings);
	}

	private static String emitSingleLaneStepWalk(int stepIdx, CypherParser.PathStep step, String startVar,
			String tgtVar, String edgeVar, String tgtDom, String curFrontier,
			List<CypherParser.WherePredicate> edgePreds, ImpulseGraphSnapshot snapshot, List<String> letBindings,
			int[] hoistCounter) {
		CypherParser.EdgePattern edge = step.edge();
		List<String> rels = edge.relationNames().isEmpty() ? List.of(edge.relationName()) : edge.relationNames();
		String dir = edge.isUndirected() ? ":both" : (edge.isForward() ? ":fwd" : ":rev");
		String outName = "__walk_" + stepIdx;

		if (!edgePreds.isEmpty()) {
			if (!isSingleHopDirectedSingleRel(edge)) {
				throw new UnsupportedOperationException(
						"Edge WHERE predicates are only supported on single-hop directed single-relation steps");
			}
			String relName = rels.get(0);
			String eVar = edgeVar != null ? edgeVar : ("__e" + stepIdx);
			String tVar = tgtVar != null ? tgtVar : ("__tgt" + stepIdx);
			String outF = "__out_f_" + stepIdx;
			letBindings.add("[" + outF + " (seed \"" + tgtDom + "\")]");
			String whereExpr = lowerEdgePredicates(edgePreds, eVar, relName, snapshot, letBindings, hoistCounter);
			letBindings.add("[" + outName + " (edge-stream " + dir + " \"" + relName + "\" " + curFrontier
					+ " (lambda (" + startVar + " " + tVar + " " + eVar + ") (where " + whereExpr + ") (yield-frontier "
					+ outF + " " + tVar + ")))]");
			return outName;
		}

		if (rels.size() == 1) {
			String relName = rels.get(0);
			if (edge.isUnbounded()) {
				if (edge.isUndirected()) {
					throw new UnsupportedOperationException(
							"Undirected unbounded variable-length traversal is not supported in single-lane mode");
				}
				String transKw = edge.minHops() == 0 ? ":transitive*" : ":transitive+";
				letBindings.add(
						"[" + outName + " (walk " + dir + " \"" + relName + "\" " + curFrontier + " " + transKw + ")]");
				return outName;
			}
			if (edge.minHops() == 1 && edge.maxHops() == 1) {
				letBindings.add("[" + outName + " (walk " + dir + " \"" + relName + "\" " + curFrontier + ")]");
				return outName;
			}
			letBindings.add("[" + outName + " (walk-bounded " + dir + " \"" + relName + "\" " + curFrontier + " "
					+ edge.minHops() + " " + edge.maxHops() + ")]");
			return outName;
		}

		// Multi-relation union: -[:R1|R2]->
		if (edge.isUnbounded()) {
			throw new UnsupportedOperationException(
					"Unbounded multi-relation union traversal is not supported in single-lane mode");
		}
		if (edge.minHops() == 1 && edge.maxHops() == 1) {
			List<String> branches = new ArrayList<>();
			for (int r = 0; r < rels.size(); r++) {
				String bName = outName + "_r" + r;
				letBindings.add("[" + bName + " (walk " + dir + " \"" + rels.get(r) + "\" " + curFrontier + ")]");
				branches.add(bName);
			}
			return emitSetUnionChain(outName, branches, letBindings);
		}
		// Bounded multi-relation union: unroll hops 1..maxHops
		List<String> accum = new ArrayList<>();
		if (edge.minHops() == 0) {
			accum.add(curFrontier);
		}
		String cur = curFrontier;
		for (int h = 1; h <= edge.maxHops(); h++) {
			List<String> branches = new ArrayList<>();
			for (int r = 0; r < rels.size(); r++) {
				String bName = outName + "_h" + h + "_r" + r;
				letBindings.add("[" + bName + " (walk " + dir + " \"" + rels.get(r) + "\" " + cur + ")]");
				branches.add(bName);
			}
			String hopOut = emitSetUnionChain(outName + "_h" + h, branches, letBindings);
			if (h >= edge.minHops()) {
				accum.add(hopOut);
			}
			cur = hopOut;
		}
		return emitSetUnionChain(outName, accum, letBindings);
	}

	private static String emitSetUnionChain(String targetName, List<String> frontiers, List<String> letBindings) {
		if (frontiers.size() == 1) {
			return frontiers.get(0);
		}
		String acc = frontiers.get(0);
		for (int i = 1; i < frontiers.size(); i++) {
			String name = (i == frontiers.size() - 1) ? targetName : (targetName + "_u" + i);
			letBindings.add("[" + name + " (set-union " + acc + " " + frontiers.get(i) + ")]");
			acc = name;
		}
		return acc;
	}

	private static boolean isSingleHopDirectedSingleRel(CypherParser.EdgePattern edge) {
		List<String> rels = edge.relationNames().isEmpty() ? List.of(edge.relationName()) : edge.relationNames();
		return rels.size() == 1 && !edge.isUndirected() && !edge.isUnbounded() && edge.minHops() == 1
				&& edge.maxHops() == 1;
	}

	private static void validateHopBounds(CypherParser.EdgePattern edge) {
		if (edge.minHops() < 0) {
			throw new IllegalArgumentException("Variable-length path minHops cannot be negative: " + edge.minHops());
		}
		if (!edge.isUnbounded() && edge.maxHops() < edge.minHops()) {
			throw new IllegalArgumentException("Variable-length path maxHops (" + edge.maxHops()
					+ ") cannot be less than minHops (" + edge.minHops() + ")");
		}
		if (!edge.isUnbounded() && edge.maxHops() > MAX_UNROLLED_PATH_HOPS) {
			throw new IllegalArgumentException(
					"Variable-length path maxHops exceeds limit (" + MAX_UNROLLED_PATH_HOPS + "): " + edge.maxHops());
		}
	}

	private static String lowerNodePredicate(CypherParser.WherePredicate pred) {
		if ("EXPR".equals(pred.op())) {
			return ExprLowerer.lowerExpr(pred.lhsExpr(), id -> id, (v, m) -> "(attr " + v + " \"" + m + "\")");
		}
		String lhsRaw = pred.lhsExpr() != null
				? pred.lhsExpr()
				: (pred.field().isEmpty() ? pred.targetVar() : pred.targetVar() + "." + pred.field());
		String normOp = normalizeCypherComparisonOp(pred.op());
		String fullCmp = lhsRaw + " " + normOp + " " + formatWhereRhs(pred);
		return ExprLowerer.lowerExpr(fullCmp, id -> id, (v, m) -> "(attr " + v + " \"" + m + "\")");
	}

	private static String lowerEdgePredicates(List<CypherParser.WherePredicate> edgePreds, String edgeVar,
			String relName, ImpulseGraphSnapshot snapshot, List<String> letBindings, int[] hoistCounter) {
		List<String> parts = new ArrayList<>();
		for (CypherParser.WherePredicate pred : edgePreds) {
			if ("EXPR".equals(pred.op())) {
				parts.add(ExprLowerer.lowerExpr(pred.lhsExpr(), id -> id,
						(v, m) -> v.equals(edgeVar)
								? "(edge-attr " + v + " \"" + m + "\")"
								: "(attr " + v + " \"" + m + "\")"));
				continue;
			}
			String lhsRaw = pred.lhsExpr() != null ? pred.lhsExpr() : (pred.targetVar() + "." + pred.field());
			String lhsScm = ExprLowerer.lowerExpr(lhsRaw, id -> id, (v,
					m) -> v.equals(edgeVar) ? "(edge-attr " + v + " \"" + m + "\")" : "(attr " + v + " \"" + m + "\")");
			String rhsScm = ExprLowerer.lowerExpr(formatWhereRhs(pred), id -> id, (v,
					m) -> v.equals(edgeVar) ? "(edge-attr " + v + " \"" + m + "\")" : "(attr " + v + " \"" + m + "\")");
			if (!rhsScm.contains("(edge-attr ") && !rhsScm.contains("(attr ") && !rhsScm.startsWith("$")) {
				String hoistVar = "__ek" + (++hoistCounter[0]);
				int[] decPS = pred.lhsExpr() == null ? lookupEdgeDecimalPS(snapshot, relName, pred.field()) : null;
				if (decPS != null && rhsScm.matches("-?\\d+")) {
					letBindings.add("[" + hoistVar + " (cast " + rhsScm + " (decimal 18 " + decPS[1] + "))]");
				} else {
					letBindings.add("[" + hoistVar + " " + rhsScm + "]");
				}
				rhsScm = hoistVar;
			}
			String scmOp = switch (pred.op()) {
				case "==" -> "=";
				case "<>" -> "!=";
				default -> pred.op();
			};
			parts.add("(" + scmOp + " " + lhsScm + " " + rhsScm + ")");
		}
		if (parts.size() == 1) {
			return parts.get(0);
		}
		String acc = parts.get(0);
		for (int i = 1; i < parts.size(); i++) {
			acc = "(and " + acc + " " + parts.get(i) + ")";
		}
		return acc;
	}

	private static String normalizeCypherComparisonOp(String op) {
		if ("=".equals(op)) {
			return "==";
		}
		if ("<>".equals(op)) {
			return "!=";
		}
		return op;
	}

	private static Set<String> extractPredicateVars(CypherParser.WherePredicate pred) {
		Set<String> vars = new LinkedHashSet<>();
		if ("EXPR".equals(pred.op())) {
			if (pred.lhsExpr() != null && !pred.lhsExpr().isBlank()) {
				collectAstVars(ExprLowerer.parseExpr(pred.lhsExpr()), vars);
			}
			return vars;
		}
		String lhs = pred.lhsExpr() != null
				? pred.lhsExpr()
				: (pred.field() == null || pred.field().isEmpty()
						? pred.targetVar()
						: pred.targetVar() + "." + pred.field());
		if (lhs != null && !lhs.isBlank()) {
			collectAstVars(ExprLowerer.parseExpr(lhs), vars);
		}
		String rhs = formatWhereRhs(pred);
		if (rhs != null && !rhs.isBlank()) {
			collectAstVars(ExprLowerer.parseExpr(rhs), vars);
		}
		return vars;
	}

	private static Set<String> extractReturnItemVars(CypherParser.ReturnItem item) {
		Set<String> vars = new LinkedHashSet<>();
		if ("COUNT".equalsIgnoreCase(item.aggregateFn())) {
			if (item.targetVar() != null && !item.targetVar().isEmpty()) {
				vars.add(item.targetVar());
			}
			return vars;
		}
		if (item.expr() != null && !item.expr().isBlank()) {
			collectAstVars(ExprLowerer.parseExpr(item.expr()), vars);
		}
		return vars;
	}

	private static Set<String> extractExprVars(String expr) {
		Set<String> vars = new LinkedHashSet<>();
		if (expr != null && !expr.isBlank()) {
			collectAstVars(ExprLowerer.parseExpr(expr), vars);
		}
		return vars;
	}

	private static void collectAstVars(CelAstNode node, Set<String> out) {
		if (node == null) {
			return;
		}
		switch (node.kind()) {
			case IDENTIFIER -> out.add(node.text());
			case MEMBER_ACCESS -> {
				if (!node.children().isEmpty()) {
					collectAstVars(node.children().get(0), out);
				}
			}
			case FUNCTION_CALL, UNARY_OP, BINARY_OP, TERNARY_OP, LIST_LITERAL -> {
				for (CelAstNode child : node.children()) {
					collectAstVars(child, out);
				}
			}
			case LITERAL_INT, LITERAL_FLOAT, LITERAL_DECIMAL, LITERAL_BOOL, LITERAL_STRING, PARAMETER_REF -> {
				// No variable references
			}
		}
	}

	private static Integer findSingleReferencedEdgeStep(Set<String> vars, Map<String, Integer> edgeVarToStepIdx) {
		Integer found = null;
		for (String v : vars) {
			Integer step = edgeVarToStepIdx.get(v);
			if (step != null) {
				if (found != null && !found.equals(step)) {
					throw new UnsupportedOperationException("Expression cannot reference multiple edge variables");
				}
				found = step;
			}
		}
		return found;
	}

	private static Integer resolveExpressionNodeIdx(String expr, Map<String, Integer> nodeVarToIdx,
			Map<String, Integer> withAliasNodeIdx) {
		Set<String> vars = extractExprVars(expr);
		Integer found = null;
		for (String v : vars) {
			Integer idx = nodeVarToIdx.get(v);
			if (idx == null) {
				idx = withAliasNodeIdx.get(v);
			}
			if (idx != null) {
				if (found != null && !found.equals(idx)) {
					throw new UnsupportedOperationException(
							"Expression cannot reference attributes from multiple different path nodes");
				}
				found = idx;
			}
		}
		return found;
	}

	private static boolean referencesAnyVar(String expr, Set<String> varNames) {
		if (expr == null || varNames.isEmpty()) {
			return false;
		}
		Set<String> vars = extractExprVars(expr);
		for (String v : vars) {
			if (varNames.contains(v)) {
				return true;
			}
		}
		return false;
	}

	private static boolean canUseIndexScan(CypherParser.WherePredicate pred, String startVar, String startDom,
			ImpulseGraphSnapshot snapshot) {
		if (pred == null || "EXPR".equals(pred.op()) || pred.lhsExpr() != null || pred.field() == null
				|| pred.field().isEmpty()) {
			return false;
		}
		if (startVar == null || !startVar.equals(pred.targetVar())) {
			return false;
		}
		String op = pred.op();
		if (!"=".equals(op) && !"==".equals(op) && !"<".equals(op) && !"<=".equals(op) && !">".equals(op)
				&& !">=".equals(op)) {
			return false;
		}
		if (!isConstantScalarLiteral(pred.valueOrParam())) {
			return false;
		}
		if (!(snapshot instanceof GraphSnapshot gs)) {
			return false;
		}
		BinarySnapshotLoader.LoadedDomain ld = gs.getDomain(startDom);
		if (ld == null) {
			return false;
		}
		int attrIdx = ld.getAttributeIndex(pred.field());
		return attrIdx >= 0 && gs.hasRangeSecondaryIndex(ld.domainId(), attrIdx);
	}

	private static boolean isConstantScalarLiteral(String raw) {
		if (raw == null) {
			return false;
		}
		String s = raw.trim();
		if (s.isEmpty()) {
			return false;
		}
		if (s.startsWith("$")) {
			return true;
		}
		if ("true".equalsIgnoreCase(s) || "false".equalsIgnoreCase(s)) {
			return true;
		}
		if ((s.startsWith("'") && s.endsWith("'") && s.length() >= 2)
				|| (s.startsWith("\"") && s.endsWith("\"") && s.length() >= 2)) {
			return true;
		}
		if (s.startsWith("decimal(") && s.endsWith(")")) {
			return true;
		}
		int i = 0;
		if (s.charAt(0) == '+' || s.charAt(0) == '-') {
			i = 1;
			if (i >= s.length()) {
				return false;
			}
		}
		int end = s.length();
		if (s.charAt(end - 1) == 'd' || s.charAt(end - 1) == 'D') {
			end--;
			if (i >= end) {
				return false;
			}
		}
		boolean seenDigit = false;
		boolean seenDot = false;
		for (; i < end; i++) {
			char c = s.charAt(i);
			if (c >= '0' && c <= '9') {
				seenDigit = true;
			} else if (c == '.' && !seenDot) {
				seenDot = true;
			} else {
				return false;
			}
		}
		return seenDigit;
	}

	private static String formatWhereRhs(CypherParser.WherePredicate pred) {
		if (pred.isStringLiteral()) {
			return "\"" + escapeString(pred.valueOrParam()) + "\"";
		}
		return pred.valueOrParam();
	}

	private static String escapeString(String s) {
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
				default -> sb.append(c);
			}
		}
		return sb.toString();
	}

	private static String formatConstVecF64(List<Float> vals) {
		StringBuilder sb = new StringBuilder("(const-vec-f64");
		for (Float f : vals) {
			sb.append(' ').append(f);
		}
		sb.append(')');
		return sb.toString();
	}

	private static String resolveVectorAttrName(String explicitAttr, String domName, ImpulseGraphSnapshot snapshot) {
		if (explicitAttr != null && !explicitAttr.isBlank()) {
			return explicitAttr;
		}
		if (snapshot instanceof GraphSnapshot gs && domName != null) {
			BinarySnapshotLoader.LoadedDomain ld = gs.getDomain(domName);
			if (ld != null) {
				for (BinarySnapshotLoader.LoadedAttribute la : ld.attributes()) {
					int base = la.typeCode() & 0x7F;
					if (base == 0x0C || base == 0x0D || la.dimension() > 1) {
						return la.name();
					}
				}
			}
		}
		throw new IllegalArgumentException(
				"Embedding attribute name is required for vector operation on domain '" + domName + "'");
	}

	private static void inferParamTypeFromPredicate(CypherParser.WherePredicate pred, Map<String, Integer> nodeVarToIdx,
			String[] nodeDoms, Map<String, Integer> edgeVarToStepIdx, List<CypherParser.PathStep> steps,
			ImpulseGraphSnapshot snapshot, Map<String, String> paramDecls) {
		String rhs = pred.valueOrParam();
		if (rhs == null || pred.isStringLiteral() || !rhs.contains("$")) {
			return;
		}
		int[] ps = null;
		if (pred.targetVar() != null && pred.field() != null && !pred.field().isEmpty()) {
			Integer eStep = edgeVarToStepIdx.get(pred.targetVar());
			if (eStep != null) {
				ps = lookupEdgeDecimalPS(snapshot, steps.get(eStep).edge().relationName(), pred.field());
			} else {
				Integer nIdx = nodeVarToIdx.get(pred.targetVar());
				if (nIdx != null) {
					ps = lookupNodeDecimalPS(snapshot, nodeDoms[nIdx], pred.field());
				}
			}
		}
		if (ps == null) {
			return;
		}
		String decType = "(decimal " + ps[0] + " " + ps[1] + ")";
		Matcher m = PARAM_IDENT_PATTERN.matcher(rhs);
		while (m.find()) {
			paramDecls.putIfAbsent(m.group(), decType);
		}
	}

	private static AccTypeSpec inferEdgeAccumulatorSpec(String expr, String edgeVar, String relName,
			ImpulseGraphSnapshot snapshot) {
		if (snapshot != null && relName != null && expr != null) {
			Set<String> edgeAttrs = extractEdgeMemberAccesses(expr, edgeVar);
			RelationSnapshot rs = snapshot.getRelationSnapshot(relName);
			if (rs instanceof org.impulsegraph.storage.csr.RelationSnapshot csrRel) {
				for (BinarySnapshotLoader.LoadedAttribute la : csrRel.getLoadedAttributes()) {
					if (edgeAttrs.contains(la.name())) {
						return accSpecForTypeCode(la.typeCode(), la.scale());
					}
				}
				for (String attrName : edgeAttrs) {
					int idx = csrRel.findAttributeIndex(attrName);
					if (idx >= 0) {
						byte tc = csrRel.getAttributeTypeCode(idx);
						if (tc != 0) {
							return accSpecForTypeCode(tc, 2);
						}
					}
				}
			}
		}
		return new AccTypeSpec("f64", "0.0");
	}

	private static AccTypeSpec accSpecForTypeCode(byte typeCode, int scale) {
		int base = typeCode & 0x7F;
		if (base == 0x15) {
			return new AccTypeSpec("(decimal 18 " + scale + ")", "(dec \"0\" 18 " + scale + ")");
		}
		return switch (base) {
			case 0x05, 0x06, 0x07 -> new AccTypeSpec("f64", "0.0");
			case 0x08, 0x11, 0x12, 0x13, 0x14 -> new AccTypeSpec("u64", "0");
			case 0x01, 0x02, 0x03, 0x04 -> new AccTypeSpec("i64", "0");
			default -> throw new UnsupportedOperationException(
					"Unsupported edge attribute type code for SUM(...): 0x" + Integer.toHexString(base));
		};
	}

	private static Set<String> extractEdgeMemberAccesses(String expr, String edgeVar) {
		Set<String> attrs = new LinkedHashSet<>();
		if (expr != null && !expr.isBlank() && edgeVar != null) {
			collectMemberAccesses(ExprLowerer.parseExpr(expr), edgeVar, attrs);
		}
		return attrs;
	}

	private static void collectMemberAccesses(CelAstNode node, String targetVar, Set<String> out) {
		if (node == null) {
			return;
		}
		if (node.kind() == CelAstNode.Kind.MEMBER_ACCESS && !node.children().isEmpty()) {
			CelAstNode obj = node.children().get(0);
			if (obj.kind() == CelAstNode.Kind.IDENTIFIER && targetVar.equals(obj.text())) {
				out.add(node.text());
			}
		}
		for (CelAstNode child : node.children()) {
			collectMemberAccesses(child, targetVar, out);
		}
	}

	private static int[] lookupNodeDecimalPS(ImpulseGraphSnapshot snapshot, String domName, String attrName) {
		if (snapshot instanceof GraphSnapshot gs && domName != null && attrName != null) {
			BinarySnapshotLoader.LoadedDomain ld = gs.getDomain(domName);
			if (ld != null) {
				int idx = ld.getAttributeIndex(attrName);
				if (idx >= 0) {
					BinarySnapshotLoader.LoadedAttribute la = ld.getAttribute(idx);
					if (la.typeCode() == 0x15 || la.typeCode() == (byte) 0x95) {
						return new int[]{la.precision(), la.scale()};
					}
				}
			}
		}
		return null;
	}

	private static int[] lookupEdgeDecimalPS(ImpulseGraphSnapshot snapshot, String relName, String attrName) {
		if (snapshot != null && relName != null && attrName != null) {
			RelationSnapshot rs = snapshot.getRelationSnapshot(relName);
			if (rs instanceof org.impulsegraph.storage.csr.RelationSnapshot csrRel) {
				for (BinarySnapshotLoader.LoadedAttribute la : csrRel.getLoadedAttributes()) {
					if (la.name().equals(attrName) && (la.typeCode() == 0x15 || la.typeCode() == (byte) 0x95)) {
						return new int[]{la.precision(), la.scale()};
					}
				}
			}
		}
		return null;
	}

	private static String resolveStartDomainName(String label, String varName, ImpulseGraphSnapshot snapshot) {
		if (label != null && !label.isBlank()) {
			return label;
		}
		if (snapshot != null && snapshot.getDomainNames() != null && !snapshot.getDomainNames().isEmpty()) {
			if (snapshot.getDomainNames().size() > 1) {
				throw new IllegalArgumentException(
						"Multi-domain snapshot requires an explicit node label on start node (" + varName
								+ "); available domains: " + snapshot.getDomainNames());
			}
			return snapshot.getDomainNames().iterator().next();
		}
		return "Node";
	}

	private static String resolveTargetDomainName(String label, CypherParser.EdgePattern edge, String fallbackDom,
			ImpulseGraphSnapshot snapshot) {
		if (label != null && !label.isBlank()) {
			return label;
		}
		if (snapshot instanceof GraphSnapshot gs && edge != null && edge.relationName() != null) {
			RelationSnapshot rs = gs.getRelationSnapshot(edge.relationName());
			if (rs instanceof org.impulsegraph.storage.csr.RelationSnapshot csrRel) {
				int domId = edge.isForward() ? csrRel.getTgtDomainId() : csrRel.getSrcDomainId();
				String dn = gs.getDomainName(domId);
				if (dn != null && !dn.isBlank()) {
					return dn;
				}
			}
		}
		if (snapshot != null && snapshot.getDomainNames() != null && snapshot.getDomainNames().size() == 1) {
			return snapshot.getDomainNames().iterator().next();
		}
		return fallbackDom;
	}

	/**
	 * Lowers a structured CypherQuery to legacy ScmProgram (retained temporarily
	 * for existing unit tests until Step 5 cleanup).
	 */
	public static CompilationResult compile(CypherParser.CypherQuery query) {
		Objects.requireNonNull(query, "query must not be null");
		List<ImpScmNode> steps = new ArrayList<>();
		String seedVar = query.path().startNode().variable();
		String seedParamOrVal = null;
		List<Long> multiSeeds = List.of();
		CypherParser.WherePredicate vectorAnnPred = null;
		int quorumK = 0;

		for (CypherParser.WherePredicate pred : query.wherePredicates()) {
			if ("IN".equalsIgnoreCase(pred.op()) && !pred.inValues().isEmpty()
					&& (seedVar == null || pred.targetVar().equals(seedVar))) {
				multiSeeds = pred.inValues();
				seedParamOrVal = pred.valueOrParam();
			} else if ("ANN".equalsIgnoreCase(pred.op()) && "vector_ann".equalsIgnoreCase(pred.field())) {
				vectorAnnPred = pred;
			} else if ("quorum".equalsIgnoreCase(pred.field()) && pred.topK() > 0) {
				quorumK = pred.topK();
			} else if (seedVar != null && pred.targetVar().equals(seedVar)) {
				seedParamOrVal = pred.valueOrParam();
			}
		}

		boolean multiLaneMode = !multiSeeds.isEmpty() || (vectorAnnPred != null && quorumK > 0);

		if (!multiSeeds.isEmpty()) {
			steps.add(ScmLaneInitSeeds.fromInlineSeeds(multiSeeds));
		} else if (vectorAnnPred != null) {
			steps.add(ScmVectorAnnSearch.fromInlineVector(vectorAnnPred.vectorArg(), vectorAnnPred.topK(), 0,
					multiLaneMode));
		}

		for (CypherParser.PathStep step : query.path().steps()) {
			CypherParser.EdgePattern edge = step.edge();
			validateHopBounds(edge);

			if (multiLaneMode) {
				List<String> rels = edge.relationNames().isEmpty()
						? List.of(edge.relationName())
						: edge.relationNames();
				boolean fixedPoint = edge.isUnbounded();
				int hops = fixedPoint ? 1 : Math.max(1, edge.maxHops());
				for (int h = 0; h < hops; h++) {
					for (String r : rels) {
						if (edge.isUndirected()) {
							steps.add(new ScmLaneWalk(r, -1, ScmWalk.Direction.FORWARD_CSR, fixedPoint));
							steps.add(new ScmLaneWalk(r, -1, ScmWalk.Direction.REVERSE_CSC, fixedPoint));
						} else {
							ScmWalk.Direction dir = edge.isForward()
									? ScmWalk.Direction.FORWARD_CSR
									: ScmWalk.Direction.REVERSE_CSC;
							steps.add(new ScmLaneWalk(r, -1, dir, fixedPoint));
						}
					}
				}
			} else {
				ScmCelExpr predicate = null;
				if (edge.variable() != null) {
					for (CypherParser.WherePredicate pred : query.wherePredicates()) {
						if (pred.targetVar().equals(edge.variable())) {
							String normOp = normalizeCypherComparisonOp(pred.op());
							String celSource = "edge." + pred.field() + " " + normOp + " " + formatWhereRhs(pred);
							CelAstNode celAst = CelParser.parse(celSource);
							predicate = new ScmCelExpr(celSource, celAst);
						}
					}
				}

				ImpScmNode singleHop = buildSingleLaneHopNode(edge, predicate);
				if (edge.isUnbounded()) {
					String targetRel = edge.relationNames().isEmpty()
							? edge.relationName()
							: edge.relationNames().get(0);
					ScmWalk.Direction dir = edge.isForward()
							? ScmWalk.Direction.FORWARD_CSR
							: ScmWalk.Direction.REVERSE_CSC;
					steps.add(new ScmFixpoint(targetRel != null ? targetRel : "", -1, dir, 100, List.of(singleHop)));
				} else {
					int hops = Math.max(1, edge.maxHops());
					for (int h = 0; h < hops; h++) {
						steps.add(singleHop);
					}
				}
			}
		}

		if (multiLaneMode && quorumK > 0) {
			steps.add(ScmLaneFilterQuorum.of(quorumK));
		}

		if (query.orderBy() != null && !query.orderBy().queryVector().isEmpty()) {
			steps.add(ScmVectorRerankDot.fromInlineVector(query.orderBy().queryVector(), 0, query.orderBy().metric()));
		} else if (query.projection().isCount()) {
			boolean hasSetOp = steps.stream().anyMatch(s -> s instanceof ScmSetOp);
			steps.add(hasSetOp ? ScmCollect.count() : ScmCollect.scalar());
		} else {
			steps.add(ScmCollect.bitset());
		}

		ScmProgram program = ScmProgram.ofList(steps);
		return new CompilationResult(program, seedVar, seedParamOrVal);
	}

	private static ImpScmNode buildSingleLaneHopNode(CypherParser.EdgePattern edge, ScmCelExpr predicate) {
		List<String> rels = edge.relationNames().isEmpty() ? List.of(edge.relationName()) : edge.relationNames();
		List<ImpScmNode> branches = new ArrayList<>();
		for (String rel : rels) {
			if (edge.isUndirected()) {
				branches.add(predicate != null ? ScmWalk.forward(rel, predicate) : ScmWalk.forward(rel));
				branches.add(predicate != null ? ScmWalk.reverse(rel, predicate) : ScmWalk.reverse(rel));
			} else if (edge.isForward()) {
				branches.add(predicate != null ? ScmWalk.forward(rel, predicate) : ScmWalk.forward(rel));
			} else {
				branches.add(predicate != null ? ScmWalk.reverse(rel, predicate) : ScmWalk.reverse(rel));
			}
		}
		ImpScmNode acc = branches.get(0);
		for (int i = 1; i < branches.size(); i++) {
			acc = ScmSetOp.union(acc, branches.get(i));
		}
		return acc;
	}
}
