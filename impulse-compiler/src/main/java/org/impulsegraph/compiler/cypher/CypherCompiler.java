package org.impulsegraph.compiler.cypher;

import org.impulsegraph.api.Decimal64;
import org.impulsegraph.api.ImpulseGraphSnapshot;
import org.impulsegraph.api.RelationSnapshot;
import org.impulsegraph.compiler.cel.CelAstNode;
import org.impulsegraph.compiler.impscm.ExprLowerer;
import org.impulsegraph.compiler.impscm.ImpScmCompiler;
import org.impulsegraph.storage.csr.BinarySnapshotLoader;
import org.impulsegraph.storage.csr.GraphSnapshot;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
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

	private static final Pattern INTEGER_LIT_PATTERN = Pattern.compile("^-?(?:0[xX][0-9A-Fa-f_]+|\\d+)$");

	private record AccTypeSpec(String scmType, String zeroLit, boolean isDecimal, int decScale) {
		AccTypeSpec(String scmType, String zeroLit) {
			this(scmType, zeroLit, false, 0);
		}
	}

	private record ReturnVectorScoreCall(String targetVar, String attrName, int metric, List<Float> queryVec) {
	}

	private static String q(String s) {
		return "\"" + ExprLowerer.escapeString(s) + "\"";
	}

	private CypherCompiler() {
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

		String rawStartVar = query.path().startNode().variable();
		nodeVars[0] = rawStartVar != null ? ExprLowerer.validateIdentifier(rawStartVar, "node variable") : "__n0";
		nodeDoms[0] = resolveStartDomainName(query.path().startNode().label(), nodeVars[0], snapshot);
		nodeVarToIdx.put(nodeVars[0], 0);

		for (int i = 0; i < numSteps; i++) {
			CypherParser.PathStep step = steps.get(i);
			validateHopBounds(step.edge());
			String rawEdgeVar = step.edge().variable();
			if (rawEdgeVar != null && !rawEdgeVar.isEmpty()) {
				edgeVars[i] = ExprLowerer.validateIdentifier(rawEdgeVar, "edge variable");
				edgeVarToStepIdx.put(edgeVars[i], i);
			}
			String rawTgtVar = step.targetNode().variable();
			nodeVars[i + 1] = rawTgtVar != null
					? ExprLowerer.validateIdentifier(rawTgtVar, "node variable")
					: ("__n" + (i + 1));
			nodeDoms[i + 1] = resolveTargetDomainName(step.targetNode().label(), step.edge(), nodeDoms[i], snapshot);
			nodeVarToIdx.put(nodeVars[i + 1], i + 1);
		}

		// 2. Normalize explicit param types ($name -> canonical v11 type)
		Map<String, String> paramDecls = new LinkedHashMap<>();
		for (Map.Entry<String, String> e : safeExplicitParams.entrySet()) {
			String rawKey = e.getKey();
			if (rawKey == null || rawKey.isEmpty()) {
				throw new IllegalArgumentException("PARSE_ERROR: invalid parameter name '" + rawKey + "'");
			}
			String pname = rawKey.startsWith("$") ? rawKey : "$" + rawKey;
			ExprLowerer.validateParamName(pname);
			String rawTy = e.getValue() == null ? "" : e.getValue().trim();
			if ("NODE".equalsIgnoreCase(rawTy)) {
				paramDecls.put(pname, "(id " + q(nodeDoms[0]) + ")");
			} else if ("FRONTIER".equalsIgnoreCase(rawTy)) {
				paramDecls.put(pname, "(frontier " + q(nodeDoms[0]) + ")");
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
		boolean contradictorySeed = false;
		List<Long> multiSeeds = List.of();
		CypherParser.WherePredicate vectorAnnPred = null;
		CypherParser.WherePredicate quorumPred = null;

		for (CypherParser.WherePredicate pred : query.wherePredicates()) {
			if (!"EXPR".equals(pred.op()) && pred.lhsExpr() == null && !pred.isQuorum()
					&& nodeVars[0].equals(pred.targetVar()) && "id".equalsIgnoreCase(pred.field())
					&& ("=".equals(pred.op()) || "==".equals(pred.op()))) {
				if (pred.isStringLiteral()) {
					throw new IllegalArgumentException(
							"TYPE_MISMATCH: start node id cannot be compared to a string literal");
				}
				String rawSeed = pred.valueOrParam() != null ? pred.valueOrParam().trim() : "";
				if (rawSeed.startsWith("$")) {
					ExprLowerer.validateParamName(rawSeed);
					if (seedIdExpr != null && !seedIdExpr.equals(rawSeed)) {
						throw new UnsupportedOperationException(
								"Multiple start-node id equality predicates with parameters are not supported");
					}
					seedIdExpr = rawSeed;
					if (!paramDecls.containsKey(seedIdExpr)) {
						paramDecls.put(seedIdExpr, "(id " + q(nodeDoms[0]) + ")");
					}
				} else if (INTEGER_LIT_PATTERN.matcher(rawSeed).matches()) {
					long idVal = parseLongStrict(rawSeed, "start node id");
					if (idVal < 0L) {
						throw new IllegalArgumentException("Start node id must be non-negative, got: " + rawSeed);
					}
					String normId = Long.toString(idVal);
					if (seedIdExpr != null) {
						if (seedIdExpr.startsWith("$")) {
							throw new UnsupportedOperationException(
									"Multiple start-node id equality predicates with parameters are not supported");
						}
						if (!seedIdExpr.equals(normId)) {
							contradictorySeed = true;
						}
					} else {
						seedIdExpr = normId;
					}
				} else {
					throw new UnsupportedOperationException(
							"Start node id equality only supports a non-negative integer literal or $param, got: '"
									+ rawSeed + "'");
				}
				continue;
			}
			if ("IN".equalsIgnoreCase(pred.op())) {
				if (pred.inValues().isEmpty() || !nodeVars[0].equals(pred.targetVar())
						|| !"id".equalsIgnoreCase(pred.field())) {
					throw new UnsupportedOperationException(
							"IN predicate is only supported on start node id (e.g. " + nodeVars[0] + ".id IN [...])");
				}
				if (!multiSeeds.isEmpty()) {
					throw new UnsupportedOperationException(
							"Multiple IN [...] predicates on start node id are not supported");
				}
				for (Long id : pred.inValues()) {
					if (id == null || id < 0L) {
						throw new IllegalArgumentException(
								"Start node id in IN [...] must be non-negative, got: " + id);
					}
				}
				multiSeeds = pred.inValues();
				continue;
			}
			if ("ANN".equalsIgnoreCase(pred.op()) && "vector_ann".equalsIgnoreCase(pred.field())) {
				if (pred.targetVar() != null && !pred.targetVar().isEmpty() && !nodeVars[0].equals(pred.targetVar())) {
					throw new UnsupportedOperationException(
							"vector_ann(...) is only supported on the start node variable '" + nodeVars[0] + "'");
				}
				if (vectorAnnPred != null) {
					throw new UnsupportedOperationException(
							"Multiple vector_ann(...) predicates in WHERE are not supported");
				}
				if (pred.topK() <= 0) {
					throw new IllegalArgumentException("vector_ann k must be > 0, got: " + pred.topK());
				}
				vectorAnnPred = pred;
				continue;
			}
			if (pred.isQuorum()) {
				if (quorumPred != null) {
					throw new UnsupportedOperationException("Multiple quorum predicates in WHERE are not supported");
				}
				if (pred.topK() <= 0) {
					throw new IllegalArgumentException("Quorum threshold must be > 0, got: " + pred.topK());
				}
				if (pred.targetVar() != null && !pred.targetVar().isEmpty()
						&& !"quorum".equalsIgnoreCase(pred.targetVar())) {
					Integer qIdx = nodeVarToIdx.get(pred.targetVar());
					if (qIdx == null) {
						throw new IllegalArgumentException(
								"Unknown variable '" + pred.targetVar() + "' in quorum(...) predicate");
					}
					if (qIdx != numSteps) {
						throw new UnsupportedOperationException(
								"quorum(...) is only supported on the terminal path node '" + nodeVars[numSteps] + "'");
					}
				}
				quorumPred = pred;
				continue;
			}

			// Infer $param types from any referenced node or edge attribute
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

		if (!multiSeeds.isEmpty() && vectorAnnPred != null) {
			throw new UnsupportedOperationException("Cannot combine multi-seed IN [...] with vector_ann(...) in WHERE");
		}
		if (seedIdExpr != null && vectorAnnPred != null) {
			throw new UnsupportedOperationException(
					"Cannot combine single-node seed id predicate with vector_ann(...) in WHERE");
		}
		if (!multiSeeds.isEmpty() && seedIdExpr != null) {
			throw new UnsupportedOperationException(
					"Cannot combine single-node seed id predicate with multi-seed IN [...]");
		}

		boolean multiLaneMode = (!multiSeeds.isEmpty() && (numSteps > 0 || quorumPred != null))
				|| (vectorAnnPred != null && quorumPred != null);
		if (quorumPred != null && !multiLaneMode) {
			throw new UnsupportedOperationException(
					"quorum predicate requires multi-seed IN [...] or vector_ann(...) in WHERE");
		}

		List<String> letBindings = new ArrayList<>();
		int[] hoistCounter = {0};
		int[] attrBindCounter = {0};
		Map<String, String> hoistedMorselConsts = new LinkedHashMap<>();
		int filterIdx = 0;

		// 4. Emit initial start-node frontier f0 and start-node filters
		String curFrontier = "f0";
		boolean startFiltered = false;
		int startPredIdx = 0;
		List<CypherParser.WherePredicate> startPreds = nodePreds.get(0);

		if (multiLaneMode) {
			if (!startPreds.isEmpty() && vectorAnnPred == null && numSteps > 0) {
				throw new UnsupportedOperationException(
						"Start-node attribute WHERE filter is not supported with multi-seed IN [...]");
			}
			if (!multiSeeds.isEmpty()) {
				StringBuilder sb = new StringBuilder("[f0 (lane-init-seeds ").append(q(nodeDoms[0]));
				for (Long id : multiSeeds) {
					sb.append(' ').append(id);
				}
				sb.append(")]");
				letBindings.add(sb.toString());
			} else {
				String maskOpt = "";
				if (!startPreds.isEmpty()) {
					letBindings.add("[__ann_pre0 (domain-all " + q(nodeDoms[0]) + ")]");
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
				letBindings.add("[__ann_ids (vector-ann " + q(nodeDoms[0]) + " " + q(embAttr) + " __ann_q "
						+ vectorAnnPred.topK() + maskOpt + ")]");
				letBindings.add("[f0 (lane-init-seeds " + q(nodeDoms[0]) + " __ann_ids)]");
			}
			if (numSteps == 0) {
				curFrontier = emitQuorumCollapse(curFrontier, quorumPred, letBindings);
				for (int pi = startPredIdx; pi < startPreds.size(); pi++) {
					String nextF = "f" + (++filterIdx);
					String loweredCmp = lowerNodePredicate(startPreds.get(pi));
					letBindings.add("[" + nextF + " (node-filter " + curFrontier + " (lambda (" + nodeVars[0] + ") "
							+ loweredCmp + "))]");
					curFrontier = nextF;
				}
			}
			startFiltered = true;
		} else {
			if (contradictorySeed) {
				letBindings.add("[f0 (empty-frontier " + q(nodeDoms[0]) + ")]");
				startFiltered = true;
			} else if (seedIdExpr != null) {
				String seedParamDecl = paramDecls.get(seedIdExpr);
				if (seedParamDecl != null && seedParamDecl.startsWith("(frontier ")) {
					letBindings.add("[f0 " + seedIdExpr + "]");
				} else {
					letBindings.add("[f0 (seed " + q(nodeDoms[0]) + " " + seedIdExpr + ")]");
				}
				startFiltered = true;
			} else if (!multiSeeds.isEmpty()) {
				StringBuilder sb = new StringBuilder("[__seed_ids (const-vec-u64");
				for (Long id : multiSeeds) {
					sb.append(' ').append(id);
				}
				sb.append(")]");
				letBindings.add(sb.toString());
				letBindings.add("[f0 (v2f-ids __seed_ids " + q(nodeDoms[0]) + ")]");
				startFiltered = true;
			} else if (vectorAnnPred != null) {
				String maskOpt = "";
				if (!startPreds.isEmpty()) {
					letBindings.add("[__ann_pre0 (domain-all " + q(nodeDoms[0]) + ")]");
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
				letBindings.add("[__ann_ids (vector-ann " + q(nodeDoms[0]) + " " + q(embAttr) + " __ann_q "
						+ vectorAnnPred.topK() + maskOpt + ")]");
				letBindings.add("[f0 (v2f-ids __ann_ids " + q(nodeDoms[0]) + ")]");
				startFiltered = true;
			} else if (!startPreds.isEmpty()
					&& canUseIndexScan(startPreds.get(0), nodeVars[0], nodeDoms[0], snapshot)) {
				CypherParser.WherePredicate first = startPreds.get(0);
				String normOp = "==".equals(first.op()) ? "=" : first.op();
				String loweredRhs = ExprLowerer.lowerExpr(formatWhereRhs(first), id -> id,
						(v, m) -> "(attr " + ExprLowerer.validateIdentifier(v, "variable") + " " + q(m) + ")");
				letBindings.add("[f0 (index-scan " + q(nodeDoms[0]) + " " + q(first.field()) + " " + normOp + " "
						+ loweredRhs + ")]");
				startPredIdx = 1;
				startFiltered = true;
			} else {
				letBindings.add("[f0 (domain-all " + q(nodeDoms[0]) + ")]");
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

		// 5. Prepare RETURN items, top-level attribute resolver, and WITH/post-WITH
		// classification
		List<CypherParser.ReturnItem> retItems = query.returnItems();
		if (retItems.isEmpty()) {
			retItems = List.of(new CypherParser.ReturnItem(query.projection().variable(), null,
					query.projection().isCount() ? "COUNT" : null, query.projection().variable(), null));
		}

		int maxNeededNodeIdx = computeMaxNeededNodeIdx(numSteps, multiLaneMode, nodePreds, edgePreds, query.withItems(),
				query.postWithPredicates(), retItems, query.orderBy(), nodeVarToIdx, edgeVarToStepIdx);

		Map<String, String> loadedNodeAttrs = new LinkedHashMap<>(); // "var.attr" -> letBindingName
		java.util.function.BiFunction<String, String, String> topLevelMemberResolver = (v, m) -> {
			if (edgeVarToStepIdx.containsKey(v)) {
				throw new UnsupportedOperationException(
						"Edge attribute '" + v + "." + m + "' cannot be loaded as a node attribute");
			}
			Integer nIdx = nodeVarToIdx.get(v);
			if (nIdx == null) {
				throw new IllegalArgumentException("Unknown node variable '" + v + "' in expression");
			}
			String key = v + "\0" + m;
			return loadedNodeAttrs.computeIfAbsent(key, k -> {
				String dom = nodeDoms[nIdx];
				String bindName = "__attr_" + (++attrBindCounter[0]);
				letBindings.add("[" + bindName + " (load-node-attr " + q(dom) + " " + q(m) + ")]");
				return bindName;
			});
		};

		// Validate WITH items in declaration order (disallowing forward/self
		// references)
		// and classify post-WITH WHERE predicates by owning node index.
		Set<String> withAliases = new LinkedHashSet<>();
		Set<String> vecWithAliases = new LinkedHashSet<>();
		Map<String, Integer> withAliasNodeIdx = new LinkedHashMap<>();
		List<List<CypherParser.WherePredicate>> postWithPredsByNode = new ArrayList<>(numSteps + 1);
		for (int i = 0; i <= numSteps; i++) {
			postWithPredsByNode.add(new ArrayList<>());
		}
		boolean hasPreWalkPostWith = false;
		if (!query.postWithPredicates().isEmpty()) {
			// Dry-run WITH alias ownership in declaration order so we know each
			// post-WITH predicate's owner node BEFORE deciding whether WITH must run
			// before walks.
			Set<String> dryAliases = new LinkedHashSet<>();
			Map<String, Integer> dryAliasOwner = new LinkedHashMap<>();
			for (CypherParser.WithItem wi : query.withItems()) {
				String alias = ExprLowerer.validateIdentifier(wi.alias(), "WITH alias");
				Set<String> wiVars = extractExprVars(wi.expr());
				for (String v : wiVars) {
					if (edgeVarToStepIdx.containsKey(v)) {
						throw new UnsupportedOperationException(
								"Edge variable '" + v + "' is not supported in WITH expressions");
					}
					if (!nodeVarToIdx.containsKey(v) && !dryAliases.contains(v)) {
						throw new IllegalArgumentException(
								"Unknown or forward-referenced variable '" + v + "' in WITH clause");
					}
				}
				Integer owner = resolveExpressionNodeIdx(wi.expr(), nodeVarToIdx, dryAliasOwner);
				if (owner != null) {
					dryAliasOwner.put(alias, owner);
				}
				if (!(wi.expr().trim().equals(alias) && nodeVarToIdx.containsKey(alias))) {
					dryAliases.add(alias);
				}
			}
			for (CypherParser.WherePredicate pred : query.postWithPredicates()) {
				inferParamTypeFromPredicate(pred, nodeVarToIdx, nodeDoms, edgeVarToStepIdx, steps, snapshot,
						paramDecls);
				Set<String> refVars = extractPredicateVars(pred);
				Integer owner = null;
				for (String v : refVars) {
					if (edgeVarToStepIdx.containsKey(v)) {
						throw new UnsupportedOperationException(
								"Edge variable '" + v + "' is not supported in post-WITH WHERE clause");
					}
					Integer vIdx = nodeVarToIdx.get(v);
					if (vIdx == null) {
						vIdx = dryAliasOwner.get(v);
					}
					if (vIdx != null) {
						if (owner != null && !owner.equals(vIdx)) {
							throw new UnsupportedOperationException(
									"Post-WITH WHERE predicate cannot span multiple path nodes");
						}
						owner = vIdx;
					} else if (!dryAliases.contains(v)) {
						throw new IllegalArgumentException("Unknown variable '" + v + "' in post-WITH WHERE clause");
					}
				}
				int ownerIdx = owner != null ? owner : numSteps;
				if (multiLaneMode && ownerIdx < numSteps) {
					throw new UnsupportedOperationException("Post-WITH WHERE on earlier node '" + nodeVars[ownerIdx]
							+ "' is not supported in multi-lane mode");
				}
				postWithPredsByNode.get(ownerIdx).add(pred);
				if (ownerIdx < maxNeededNodeIdx) {
					hasPreWalkPostWith = true;
				}
			}
		}

		boolean withLowered = false;
		if (hasPreWalkPostWith) {
			lowerWithItems(query.withItems(), nodeVarToIdx, edgeVarToStepIdx, topLevelMemberResolver, loadedNodeAttrs,
					withAliases, vecWithAliases, withAliasNodeIdx, letBindings);
			withLowered = true;
		}

		boolean[] nodeHadPostWithFilter = new boolean[numSteps + 1];
		String[] frontierByNodeIdx = new String[numSteps + 1];
		frontierByNodeIdx[0] = curFrontier;

		if (!postWithPredsByNode.get(0).isEmpty() && hasPreWalkPostWith) {
			for (CypherParser.WherePredicate pred : postWithPredsByNode.get(0)) {
				String nextF = "f" + (++filterIdx);
				String loweredCmp = lowerNodePredicate(pred);
				letBindings.add("[" + nextF + " (node-filter " + frontierByNodeIdx[0] + " (lambda (" + nodeVars[0]
						+ ") " + loweredCmp + "))]");
				frontierByNodeIdx[0] = nextF;
				startFiltered = true;
				nodeHadPostWithFilter[0] = true;
			}
		}

		// 6. Emit path walks + per-node filters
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
						srcF, edgePreds.get(s), snapshot, letBindings, hoistCounter, hoistedMorselConsts);
			}

			if (multiLaneMode && s == numSteps - 1) {
				walkedF = emitQuorumCollapse(walkedF, quorumPred, letBindings);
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
			if (hasPreWalkPostWith && !postWithPredsByNode.get(s + 1).isEmpty()) {
				for (CypherParser.WherePredicate pred : postWithPredsByNode.get(s + 1)) {
					String nextF = "f" + (++filterIdx);
					String loweredCmp = lowerNodePredicate(pred);
					letBindings.add("[" + nextF + " (node-filter " + walkedF + " (lambda (" + nodeVars[s + 1] + ") "
							+ loweredCmp + "))]");
					walkedF = nextF;
					nodeHadPostWithFilter[s + 1] = true;
				}
			}
			frontierByNodeIdx[s + 1] = walkedF;
		}

		// 7. Lower WITH items (if not already lowered before walks) and remaining
		// post-WITH WHERE predicates
		if (!withLowered) {
			lowerWithItems(query.withItems(), nodeVarToIdx, edgeVarToStepIdx, topLevelMemberResolver, loadedNodeAttrs,
					withAliases, vecWithAliases, withAliasNodeIdx, letBindings);
			for (int ni = 0; ni <= numSteps; ni++) {
				for (CypherParser.WherePredicate pred : postWithPredsByNode.get(ni)) {
					String nextF = "f" + (++filterIdx);
					String loweredCmp = lowerNodePredicate(pred);
					letBindings.add("[" + nextF + " (node-filter " + frontierByNodeIdx[ni] + " (lambda (" + nodeVars[ni]
							+ ") " + loweredCmp + "))]");
					frontierByNodeIdx[ni] = nextF;
					nodeHadPostWithFilter[ni] = true;
					if (ni == 0) {
						startFiltered = true;
					}
				}
			}
		}

		// 9. Handle ORDER BY / LIMIT (never silently drop!)
		CypherParser.OrderByClause orderBy = query.orderBy();
		int vectorRerankNodeIdx = -1;
		String vectorRerankEmbAttr = null;
		int vectorRerankMetric = -1;
		List<Float> vectorRerankQueryVec = List.of();
		String vectorRerankRankedScoresBinding = null;
		int topKNodeIdx = -1;
		String topKIdsBinding = null;
		String topKFrontierBinding = null;

		if (orderBy != null) {
			if (orderBy.limit() < 0) {
				throw new IllegalArgumentException("LIMIT must be positive, got: " + orderBy.limit());
			}
			if (!orderBy.queryVector().isEmpty()) {
				Integer ordIdx = (orderBy.targetVar() != null && !orderBy.targetVar().isEmpty())
						? nodeVarToIdx.get(orderBy.targetVar())
						: numSteps;
				if (ordIdx == null) {
					throw new IllegalArgumentException(
							"Unknown variable '" + orderBy.targetVar() + "' in ORDER BY clause");
				}
				if (numSteps > 0 && ordIdx < numSteps) {
					throw new UnsupportedOperationException("ORDER BY on earlier path node '" + nodeVars[ordIdx]
							+ "' with downstream hops is not supported in v0.11");
				}
				String ordDom = nodeDoms[ordIdx];
				String ordF = frontierByNodeIdx[ordIdx];
				String embAttr = resolveVectorAttrName(orderBy.attrName(), ordDom, snapshot);
				String metricKw = vectorMetricKeyword(orderBy.metric());
				String dirKw = orderBy.descending() ? ":desc" : ":asc";
				letBindings.add("[__rerank_ids (f2v-ids " + ordF + ")]");
				letBindings.add("[__rerank_q " + formatConstVecF64(orderBy.queryVector()) + "]");
				letBindings.add("[__rerank_scores (vector-rerank " + q(ordDom) + " " + q(embAttr)
						+ " __rerank_ids __rerank_q :metric " + metricKw + ")]");
				String kArg;
				if (orderBy.limit() > 0) {
					kArg = String.valueOf(orderBy.limit());
				} else {
					letBindings.add("[__rerank_n (cardinality " + ordF + ")]");
					kArg = "__rerank_n";
				}
				letBindings.add("[__rerank_pos (top-k " + dirKw + " " + kArg + " __rerank_scores)]");
				letBindings.add("[__rerank_ranked_ids (gather-vec __rerank_ids __rerank_pos)]");
				topKNodeIdx = ordIdx;
				topKIdsBinding = "__rerank_ranked_ids";
				vectorRerankNodeIdx = ordIdx;
				vectorRerankEmbAttr = embAttr;
				vectorRerankMetric = orderBy.metric();
				vectorRerankQueryVec = orderBy.queryVector();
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
				if (numSteps > 0 && ordIdx < numSteps) {
					throw new UnsupportedOperationException("ORDER BY on earlier path node '" + nodeVars[ordIdx]
							+ "' with downstream hops is not supported in v0.11");
				}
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
							: (!item.targetVar().isEmpty()
									? (item.field() != null ? item.targetVar() + "." + item.field() : item.targetVar())
									: "col_" + colIdx));
			colIdx++;

			// Vector similarity expression return: e.g. RETURN b, vector_dot(b.emb, [1.0,
			// 0.0]) AS score
			ReturnVectorScoreCall vecCall = item.aggregateFn() == null
					? tryParseReturnVectorScoreCall(item.expr())
					: null;
			if (vecCall != null) {
				Integer nIdx = nodeVarToIdx.get(vecCall.targetVar());
				if (nIdx == null) {
					throw new IllegalArgumentException(
							"Unknown variable '" + vecCall.targetVar() + "' in vector score RETURN expression");
				}
				if (numSteps > 0 && nIdx < numSteps) {
					throw new UnsupportedOperationException("Returning earlier path node '" + nodeVars[nIdx]
							+ "' when downstream hops/filters exist is not supported in v0.11");
				}
				String dom = nodeDoms[nIdx];
				String embAttr = resolveVectorAttrName(vecCall.attrName(), dom, snapshot);
				if (vectorRerankNodeIdx == nIdx && vectorRerankMetric == vecCall.metric()
						&& embAttr.equals(vectorRerankEmbAttr) && vectorRerankQueryVec.equals(vecCall.queryVec())) {
					if (vectorRerankRankedScoresBinding == null) {
						vectorRerankRankedScoresBinding = "__rerank_ranked_scores";
						letBindings.add(
								"[" + vectorRerankRankedScoresBinding + " (gather-vec __rerank_scores __rerank_pos)]");
					}
					collects.add("(collect :vec " + q(outName) + " " + vectorRerankRankedScoresBinding + ")");
				} else {
					String idsVec;
					if (topKNodeIdx == nIdx) {
						idsVec = topKIdsBinding;
					} else {
						idsVec = "__vr_ids_" + colIdx;
						letBindings.add("[" + idsVec + " (f2v-ids " + frontierByNodeIdx[nIdx] + ")]");
					}
					String qName = "__vr_q_" + colIdx;
					String sName = "__vr_scores_" + colIdx;
					letBindings.add("[" + qName + " " + formatConstVecF64(vecCall.queryVec()) + "]");
					letBindings.add("[" + sName + " (vector-rerank " + q(dom) + " " + q(embAttr) + " " + idsVec + " "
							+ qName + " :metric " + vectorMetricKeyword(vecCall.metric()) + ")]");
					collects.add("(collect :vec " + q(outName) + " " + sName + ")");
				}
				continue;
			}

			Set<String> itemRefVars = extractReturnItemVars(item);
			Integer refEdgeStep = findSingleReferencedEdgeStep(itemRefVars, edgeVarToStepIdx);

			if (refEdgeStep != null) {
				if (multiLaneMode) {
					throw new UnsupportedOperationException("Edge SUM(...) is not supported in multi-lane mode");
				}
				if (refEdgeStep < numSteps - 1) {
					throw new UnsupportedOperationException(
							"Edge SUM(...) on earlier hop with downstream hops is not supported in v0.11");
				}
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
				AccTypeSpec accSpec = inferEdgeAccumulatorSpec(item.expr(), eVar, relName, nodeVarToIdx, nodeDoms,
						paramDecls, snapshot);
				boolean castU64ToF64 = "u64".equals(accSpec.scmType());
				AccTypeSpec effectiveAccSpec = castU64ToF64 ? new AccTypeSpec("f64", "0.0") : accSpec;
				String accName = "__acc_" + colIdx;
				String rolledName = "__rolled_" + colIdx;
				letBindings.add("[" + accName + " (vec-fill " + q(tDom) + " " + effectiveAccSpec.scmType() + " "
						+ effectiveAccSpec.zeroLit() + ")]");
				StringBuilder lam = new StringBuilder("(lambda (").append(sVar).append(' ').append(tVar).append(' ')
						.append(eVar).append(") ");
				List<CypherParser.WherePredicate> stepEdgePreds = edgePreds.get(refEdgeStep);
				if (!stepEdgePreds.isEmpty()) {
					String whereExpr = lowerEdgePredicates(stepEdgePreds, eVar, relName, snapshot, letBindings,
							hoistCounter, hoistedMorselConsts);
					lam.append("(where ").append(whereExpr).append(") ");
				}
				String loweredEdgeVal = lowerMorselExprWithHoisting(ExprLowerer.parseExpr(item.expr()), eVar, relName,
						snapshot, letBindings, hoistCounter, hoistedMorselConsts);
				if (castU64ToF64) {
					loweredEdgeVal = "(cast " + loweredEdgeVal + " f64)";
				}
				lam.append("(scatter-add ").append(accName).append(' ').append(tVar).append(' ').append(loweredEdgeVal)
						.append("))");
				letBindings.add("[" + rolledName + " (edge-stream " + dir + " " + q(relName) + " "
						+ frontierByNodeIdx[refEdgeStep] + " " + lam + ")]");
				int tgtNodeIdx = refEdgeStep + 1;
				boolean tgtFiltered = !nodePreds.get(tgtNodeIdx).isEmpty() || nodeHadPostWithFilter[tgtNodeIdx]
						|| topKNodeIdx == tgtNodeIdx;
				if (tgtFiltered) {
					String maskF;
					if (topKNodeIdx == tgtNodeIdx) {
						if (topKFrontierBinding == null) {
							topKFrontierBinding = "__topk_f";
							letBindings.add("[" + topKFrontierBinding + " (v2f-ids " + topKIdsBinding + " "
									+ q(nodeDoms[tgtNodeIdx]) + ")]");
						}
						maskF = topKFrontierBinding;
					} else {
						maskF = frontierByNodeIdx[tgtNodeIdx];
					}
					collects.add("(collect :scalar " + q(outName) + " (reduce :sum " + rolledName + " :mask " + maskF
							+ "))");
				} else {
					collects.add("(collect :scalar " + q(outName) + " (reduce :sum " + rolledName + "))");
				}
				continue;
			}

			if ("COUNT".equalsIgnoreCase(item.aggregateFn())) {
				Integer nIdx = nodeVarToIdx.get(item.targetVar());
				if (nIdx == null) {
					throw new IllegalArgumentException("Unknown variable '" + item.targetVar() + "' in COUNT(...)");
				}
				if (numSteps > 0 && nIdx < numSteps) {
					throw new UnsupportedOperationException("Returning COUNT(" + nodeVars[nIdx]
							+ ") for earlier path node when downstream hops/filters exist is not supported in v0.11");
				}
				String targetF = frontierByNodeIdx[nIdx];
				if (topKNodeIdx == nIdx) {
					if (topKFrontierBinding == null) {
						topKFrontierBinding = "__topk_f";
						letBindings.add("[" + topKFrontierBinding + " (v2f-ids " + topKIdsBinding + " "
								+ q(nodeDoms[nIdx]) + ")]");
					}
					targetF = topKFrontierBinding;
				}
				collects.add("(collect :scalar " + q(outName) + " (cardinality " + targetF + "))");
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
				int nIdx = ownerIdx != null ? ownerIdx : numSteps;
				if (numSteps > 0 && ownerIdx != null && nIdx < numSteps) {
					throw new UnsupportedOperationException("Aggregating earlier path node '" + nodeVars[nIdx]
							+ "' when downstream hops/filters exist is not supported in v0.11");
				}
				String maskPart;
				if (topKNodeIdx == nIdx) {
					if (topKFrontierBinding == null) {
						topKFrontierBinding = "__topk_f";
						letBindings.add("[" + topKFrontierBinding + " (v2f-ids " + topKIdsBinding + " "
								+ q(nodeDoms[nIdx]) + ")]");
					}
					maskPart = " :mask " + topKFrontierBinding;
				} else if (nIdx > 0 || startFiltered) {
					maskPart = " :mask " + frontierByNodeIdx[nIdx];
				} else {
					maskPart = "";
				}
				String loweredExpr = ExprLowerer.lowerExpr(item.expr(), id -> id, topLevelMemberResolver);
				collects.add("(collect :scalar " + q(outName) + " (reduce " + reduceOp + " " + loweredExpr + maskPart
						+ "))");
				continue;
			}

			// Plain node variable return (e.g. RETURN a, RETURN b, RETURN c)
			if (item.field() == null && !item.targetVar().isEmpty() && !withAliases.contains(item.targetVar())) {
				Integer nIdx = nodeVarToIdx.get(item.targetVar());
				if (nIdx == null) {
					throw new IllegalArgumentException("Unknown variable '" + item.targetVar() + "' in RETURN clause");
				}
				if (numSteps > 0 && nIdx < numSteps) {
					throw new UnsupportedOperationException("Returning earlier path node '" + nodeVars[nIdx]
							+ "' when downstream hops/filters exist is not supported in v0.11");
				}
				if (topKNodeIdx == nIdx) {
					collects.add("(collect :vec " + q(outName) + " " + topKIdsBinding + ")");
				} else {
					collects.add("(collect :frontier-ids " + q(outName) + " " + frontierByNodeIdx[nIdx] + ")");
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
				int nIdx = ownerIdx != null ? ownerIdx : numSteps;
				if (numSteps > 0 && ownerIdx != null && nIdx < numSteps) {
					throw new UnsupportedOperationException("Returning attributes of earlier path node '"
							+ nodeVars[nIdx] + "' when downstream hops/filters exist is not supported in v0.11");
				}
				if (topKNodeIdx == nIdx) {
					String gathered = "__topk_g_" + colIdx;
					letBindings.add("[" + gathered + " (gather-vec " + loweredExpr + " " + topKIdsBinding + ")]");
					collects.add("(collect :vec " + q(outName) + " " + gathered + ")");
				} else {
					String maskPart = (nIdx > 0 || startFiltered) ? (" :mask " + frontierByNodeIdx[nIdx]) : "";
					collects.add("(collect :vec " + q(outName) + " " + loweredExpr + maskPart + ")");
				}
			} else {
				collects.add("(collect :scalar " + q(outName) + " " + loweredExpr + ")");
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

	private static String emitQuorumCollapse(String laneFrontierVar, CypherParser.WherePredicate quorumPred,
			List<String> letBindings) {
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
				default -> throw new UnsupportedOperationException("Unsupported quorum operator: " + quorumPred.op());
			};
		}
		if (qk < 1) {
			throw new IllegalArgumentException("Quorum threshold must be >= 1, got: " + qk);
		}
		letBindings.add("[__quorum (lane-filter-quorum " + laneFrontierVar + " " + qk + qMode + ")]");
		return "__quorum";
	}

	private static void lowerWithItems(List<CypherParser.WithItem> withItems, Map<String, Integer> nodeVarToIdx,
			Map<String, Integer> edgeVarToStepIdx,
			java.util.function.BiFunction<String, String, String> topLevelMemberResolver,
			Map<String, String> loadedNodeAttrs, Set<String> withAliases, Set<String> vecWithAliases,
			Map<String, Integer> withAliasNodeIdx, List<String> letBindings) {
		for (CypherParser.WithItem wi : withItems) {
			String alias = ExprLowerer.validateIdentifier(wi.alias(), "WITH alias");
			Set<String> wiVars = extractExprVars(wi.expr());
			for (String v : wiVars) {
				if (edgeVarToStepIdx.containsKey(v)) {
					throw new UnsupportedOperationException(
							"Edge variable '" + v + "' is not supported in WITH expressions");
				}
				if (!nodeVarToIdx.containsKey(v) && !withAliases.contains(v)) {
					throw new IllegalArgumentException(
							"Unknown or forward-referenced variable '" + v + "' in WITH clause");
				}
			}
			// Pure node passthrough (e.g. `WITH a, b.balance + 1 AS x`): do not bind `[a
			// a]`
			if (wi.expr().trim().equals(alias) && nodeVarToIdx.containsKey(alias)) {
				continue;
			}
			int beforeAttrs = loadedNodeAttrs.size();
			String lowered = ExprLowerer.lowerExpr(wi.expr(), id -> id, topLevelMemberResolver);
			Integer ownerIdx = resolveExpressionNodeIdx(wi.expr(), nodeVarToIdx, withAliasNodeIdx);
			boolean aliasIsVec = loadedNodeAttrs.size() > beforeAttrs || referencesAnyVar(wi.expr(), vecWithAliases)
					|| ownerIdx != null;
			if (aliasIsVec) {
				vecWithAliases.add(alias);
				withAliasNodeIdx.put(alias, ownerIdx != null ? ownerIdx : 0);
			}
			withAliases.add(alias);
			letBindings.add("[" + alias + " " + lowered + "]");
		}
	}

	private static String vectorMetricKeyword(int metric) {
		return switch (metric) {
			case 0 -> ":dot";
			case 1 -> ":l2";
			case 2 -> ":cosine";
			case 4 -> ":neg-l2";
			default -> throw new UnsupportedOperationException("Unsupported vector rerank metric code: " + metric);
		};
	}

	private static long parseLongStrict(String raw, String context) {
		try {
			boolean neg = raw.startsWith("-");
			String body = neg ? raw.substring(1) : raw;
			if (body.startsWith("0x") || body.startsWith("0X")) {
				long u = Long.parseUnsignedLong(body.substring(2).replace("_", ""), 16);
				return neg ? -u : u;
			}
			return Long.parseLong(raw);
		} catch (NumberFormatException ex) {
			throw new IllegalArgumentException(
					"PARSE_ERROR: integer literal overflow in " + context + ": '" + raw + "'", ex);
		}
	}

	private static ReturnVectorScoreCall tryParseReturnVectorScoreCall(String expr) {
		if (expr == null || expr.isBlank()) {
			return null;
		}
		CelAstNode ast;
		try {
			ast = ExprLowerer.parseExpr(expr);
		} catch (RuntimeException ignored) {
			return null;
		}
		if (ast.kind() != CelAstNode.Kind.FUNCTION_CALL || ast.children().size() != 2) {
			return null;
		}
		String fn = ast.text().toLowerCase();
		int metric;
		if (fn.equals("vector_dot") || fn.equals("vector_rerank") || fn.equals("vector_rerank_dot")) {
			metric = 0;
		} else if (fn.equals("vector_l2")) {
			metric = 1;
		} else if (fn.equals("vector_neg_l2")) {
			metric = 4;
		} else if (fn.equals("vector_cosine") || fn.equals("vector_cos")) {
			metric = 2;
		} else {
			return null;
		}
		CelAstNode arg0 = ast.children().get(0);
		String targetVar;
		String attrName = "";
		if (arg0.kind() == CelAstNode.Kind.MEMBER_ACCESS && !arg0.children().isEmpty()
				&& arg0.children().get(0).kind() == CelAstNode.Kind.IDENTIFIER) {
			targetVar = arg0.children().get(0).text();
			attrName = arg0.text();
		} else if (arg0.kind() == CelAstNode.Kind.IDENTIFIER) {
			targetVar = arg0.text();
		} else {
			return null;
		}
		CelAstNode arg1 = ast.children().get(1);
		if (arg1.kind() != CelAstNode.Kind.LIST_LITERAL || arg1.children().isEmpty()) {
			return null;
		}
		List<Float> qVec = new ArrayList<>(arg1.children().size());
		for (CelAstNode el : arg1.children()) {
			if (el.kind() == CelAstNode.Kind.LITERAL_FLOAT) {
				qVec.add((float) el.floatVal());
			} else if (el.kind() == CelAstNode.Kind.LITERAL_INT) {
				qVec.add((float) el.intVal());
			} else if (el.kind() == CelAstNode.Kind.UNARY_OP && "-".equals(el.text()) && !el.children().isEmpty()) {
				CelAstNode c = el.children().get(0);
				if (c.kind() == CelAstNode.Kind.LITERAL_FLOAT) {
					qVec.add((float) -c.floatVal());
				} else if (c.kind() == CelAstNode.Kind.LITERAL_INT) {
					qVec.add((float) -c.intVal());
				} else {
					return null;
				}
			} else {
				return null;
			}
		}
		return new ReturnVectorScoreCall(targetVar, attrName, metric, qVec);
	}

	private static int computeMaxNeededNodeIdx(int numSteps, boolean multiLaneMode,
			List<List<CypherParser.WherePredicate>> nodePreds, List<List<CypherParser.WherePredicate>> edgePreds,
			List<CypherParser.WithItem> withItems, List<CypherParser.WherePredicate> postWithPredicates,
			List<CypherParser.ReturnItem> retItems, CypherParser.OrderByClause orderBy,
			Map<String, Integer> nodeVarToIdx, Map<String, Integer> edgeVarToStepIdx) {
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
		for (int s = 0; s < numSteps; s++) {
			if (!edgePreds.get(s).isEmpty()) {
				maxIdx = Math.max(maxIdx, s + 1);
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
			letBindings.add("[" + name + " (lane-walk " + dir + " " + q(rels.get(0)) + " " + cur + transSuffix + ")]");
			return name;
		}
		if (edge.isUnbounded()) {
			throw new UnsupportedOperationException(
					"Unbounded multi-relation union traversal is not supported in multi-lane mode");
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
				letBindings.add("[" + hopOut + " (lane-walk " + dir + " " + q(rels.get(0)) + " " + cur + ")]");
			} else {
				List<String> branches = new ArrayList<>();
				for (int r = 0; r < rels.size(); r++) {
					String bName = "__lw_" + stepIdx + "_h" + h + "_r" + r;
					letBindings.add("[" + bName + " (lane-walk " + dir + " " + q(rels.get(r)) + " " + cur + ")]");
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
			int[] hoistCounter, Map<String, String> hoistedMorselConsts) {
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
			letBindings.add("[" + outF + " (seed " + q(tgtDom) + ")]");
			String whereExpr = lowerEdgePredicates(edgePreds, eVar, relName, snapshot, letBindings, hoistCounter,
					hoistedMorselConsts);
			letBindings.add("[" + outName + " (edge-stream " + dir + " " + q(relName) + " " + curFrontier + " (lambda ("
					+ startVar + " " + tVar + " " + eVar + ") (where " + whereExpr + ") (yield-frontier " + outF + " "
					+ tVar + ")))]");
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
						"[" + outName + " (walk " + dir + " " + q(relName) + " " + curFrontier + " " + transKw + ")]");
				return outName;
			}
			if (edge.minHops() == 1 && edge.maxHops() == 1) {
				letBindings.add("[" + outName + " (walk " + dir + " " + q(relName) + " " + curFrontier + ")]");
				return outName;
			}
			letBindings.add("[" + outName + " (walk-bounded " + dir + " " + q(relName) + " " + curFrontier + " "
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
				letBindings.add("[" + bName + " (walk " + dir + " " + q(rels.get(r)) + " " + curFrontier + ")]");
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
				letBindings.add("[" + bName + " (walk " + dir + " " + q(rels.get(r)) + " " + cur + ")]");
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
		java.util.function.BiFunction<String, String, String> nodeAttrResolver = (v, m) -> "(attr "
				+ ExprLowerer.validateIdentifier(v, "variable") + " " + q(m) + ")";
		if ("EXPR".equals(pred.op())) {
			return ExprLowerer.lowerExpr(pred.lhsExpr(), id -> id, nodeAttrResolver);
		}
		if (pred.lhsExpr() == null && pred.field() != null && !pred.field().isEmpty()) {
			String lhsScm = "(attr " + ExprLowerer.validateIdentifier(pred.targetVar(), "variable") + " "
					+ q(pred.field()) + ")";
			String rhsScm = ExprLowerer.lowerExpr(formatWhereRhs(pred), id -> id, nodeAttrResolver);
			String scmOp = switch (pred.op()) {
				case "==" -> "=";
				case "<>" -> "!=";
				default -> pred.op();
			};
			return "(" + scmOp + " " + lhsScm + " " + rhsScm + ")";
		}
		String lhsRaw = pred.lhsExpr() != null ? pred.lhsExpr() : pred.targetVar();
		String normOp = normalizeCypherComparisonOp(pred.op());
		String fullCmp = lhsRaw + " " + normOp + " " + formatWhereRhs(pred);
		return ExprLowerer.lowerExpr(fullCmp, id -> id, nodeAttrResolver);
	}

	private static String lowerEdgePredicates(List<CypherParser.WherePredicate> edgePreds, String edgeVar,
			String relName, ImpulseGraphSnapshot snapshot, List<String> letBindings, int[] hoistCounter,
			Map<String, String> hoistedConsts) {
		List<String> parts = new ArrayList<>();
		for (CypherParser.WherePredicate pred : edgePreds) {
			if ("EXPR".equals(pred.op())) {
				parts.add(lowerMorselExprWithHoisting(ExprLowerer.parseExpr(pred.lhsExpr()), edgeVar, relName, snapshot,
						letBindings, hoistCounter, hoistedConsts));
				continue;
			}
			String lhsScm;
			int[] lhsDecPS = null;
			if (pred.lhsExpr() == null && pred.field() != null && !pred.field().isEmpty()) {
				String tv = ExprLowerer.validateIdentifier(pred.targetVar(), "variable");
				if (tv.equals(edgeVar)) {
					lhsScm = "(edge-attr " + tv + " " + q(pred.field()) + ")";
					lhsDecPS = lookupEdgeDecimalPS(snapshot, relName, pred.field());
				} else {
					lhsScm = "(attr " + tv + " " + q(pred.field()) + ")";
				}
			} else {
				String lhsRaw = pred.lhsExpr() != null ? pred.lhsExpr() : pred.targetVar();
				lhsScm = lowerMorselExprWithHoisting(ExprLowerer.parseExpr(lhsRaw), edgeVar, relName, snapshot,
						letBindings, hoistCounter, hoistedConsts);
			}
			CelAstNode rhsAst = ExprLowerer.parseExpr(formatWhereRhs(pred));
			String rhsScm;
			if (lhsDecPS != null && isPlainIntAst(rhsAst)) {
				String intLit = ExprLowerer.toImpScheme(rhsAst, id -> id, null);
				rhsScm = hoistMorselConst("(cast " + intLit + " (decimal 18 " + lhsDecPS[1] + "))", letBindings,
						hoistCounter, hoistedConsts);
			} else {
				rhsScm = lowerMorselExprWithHoisting(rhsAst, edgeVar, relName, snapshot, letBindings, hoistCounter,
						hoistedConsts);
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

	private static boolean isPureOutsideMorsel(CelAstNode node) {
		if (node == null) {
			return true;
		}
		return switch (node.kind()) {
			case LITERAL_INT, LITERAL_FLOAT, LITERAL_DECIMAL, LITERAL_BOOL, LITERAL_STRING, PARAMETER_REF -> true;
			case IDENTIFIER, MEMBER_ACCESS, LIST_LITERAL, TERNARY_OP -> false;
			case UNARY_OP, BINARY_OP, FUNCTION_CALL -> {
				for (CelAstNode child : node.children()) {
					if (!isPureOutsideMorsel(child)) {
						yield false;
					}
				}
				yield true;
			}
		};
	}

	private static boolean isPlainIntAst(CelAstNode node) {
		if (node == null) {
			return false;
		}
		if (node.kind() == CelAstNode.Kind.LITERAL_INT) {
			return true;
		}
		return node.kind() == CelAstNode.Kind.UNARY_OP && "-".equals(node.text()) && !node.children().isEmpty()
				&& node.children().get(0).kind() == CelAstNode.Kind.LITERAL_INT;
	}

	private static String hoistMorselConst(String constScm, List<String> letBindings, int[] hoistCounter,
			Map<String, String> hoistedConsts) {
		return hoistedConsts.computeIfAbsent(constScm, k -> {
			String hv = "__ek" + (++hoistCounter[0]);
			letBindings.add("[" + hv + " " + constScm + "]");
			return hv;
		});
	}

	private static String lowerMorselExprWithHoisting(CelAstNode node, String edgeVar, String relName,
			ImpulseGraphSnapshot snapshot, List<String> letBindings, int[] hoistCounter,
			Map<String, String> hoistedConsts) {
		if (node == null) {
			throw new IllegalArgumentException("PARSE_ERROR: null morsel expression node");
		}
		if (node.kind() == CelAstNode.Kind.PARAMETER_REF) {
			return ExprLowerer.validateParamName(node.text());
		}
		if (isPureOutsideMorsel(node)) {
			String constScm = ExprLowerer.toImpScheme(node, id -> id, null);
			return hoistMorselConst(constScm, letBindings, hoistCounter, hoistedConsts);
		}
		return switch (node.kind()) {
			case IDENTIFIER -> ExprLowerer.validateIdentifier(node.text(), "variable");
			case MEMBER_ACCESS -> {
				CelAstNode obj = node.children().get(0);
				String member = node.text();
				if (obj.kind() == CelAstNode.Kind.IDENTIFIER) {
					String v = ExprLowerer.validateIdentifier(obj.text(), "variable");
					yield v.equals(edgeVar)
							? "(edge-attr " + v + " " + q(member) + ")"
							: "(attr " + v + " " + q(member) + ")";
				}
				yield "(attr " + lowerMorselExprWithHoisting(obj, edgeVar, relName, snapshot, letBindings, hoistCounter,
						hoistedConsts) + " " + q(member) + ")";
			}
			case UNARY_OP -> {
				String op = node.text();
				String childScm = lowerMorselExprWithHoisting(node.children().get(0), edgeVar, relName, snapshot,
						letBindings, hoistCounter, hoistedConsts);
				yield switch (op) {
					case "-" -> "(neg " + childScm + ")";
					case "!" -> "(not " + childScm + ")";
					case "+" -> childScm;
					default -> "(" + op + " " + childScm + ")";
				};
			}
			case BINARY_OP -> {
				String op = node.text();
				CelAstNode lNode = node.children().get(0);
				CelAstNode rNode = node.children().get(1);
				boolean isCmp = "==".equals(op) || "!=".equals(op) || "<".equals(op) || "<=".equals(op)
						|| ">".equals(op) || ">=".equals(op);
				String lhsScm;
				String rhsScm;
				if (isCmp) {
					int[] lDec = lookupMorselMemberDecimalPS(lNode, edgeVar, relName, snapshot);
					int[] rDec = lookupMorselMemberDecimalPS(rNode, edgeVar, relName, snapshot);
					if (lDec != null && isPlainIntAst(rNode)) {
						lhsScm = lowerMorselExprWithHoisting(lNode, edgeVar, relName, snapshot, letBindings,
								hoistCounter, hoistedConsts);
						String intLit = ExprLowerer.toImpScheme(rNode, id -> id, null);
						rhsScm = hoistMorselConst("(cast " + intLit + " (decimal 18 " + lDec[1] + "))", letBindings,
								hoistCounter, hoistedConsts);
					} else if (rDec != null && isPlainIntAst(lNode)) {
						String intLit = ExprLowerer.toImpScheme(lNode, id -> id, null);
						lhsScm = hoistMorselConst("(cast " + intLit + " (decimal 18 " + rDec[1] + "))", letBindings,
								hoistCounter, hoistedConsts);
						rhsScm = lowerMorselExprWithHoisting(rNode, edgeVar, relName, snapshot, letBindings,
								hoistCounter, hoistedConsts);
					} else {
						lhsScm = lowerMorselExprWithHoisting(lNode, edgeVar, relName, snapshot, letBindings,
								hoistCounter, hoistedConsts);
						rhsScm = lowerMorselExprWithHoisting(rNode, edgeVar, relName, snapshot, letBindings,
								hoistCounter, hoistedConsts);
					}
				} else {
					lhsScm = lowerMorselExprWithHoisting(lNode, edgeVar, relName, snapshot, letBindings, hoistCounter,
							hoistedConsts);
					rhsScm = lowerMorselExprWithHoisting(rNode, edgeVar, relName, snapshot, letBindings, hoistCounter,
							hoistedConsts);
				}
				String scmOp = switch (op) {
					case "==" -> "=";
					case "&&" -> "and";
					case "||" -> "or";
					default -> op;
				};
				yield "(" + scmOp + " " + lhsScm + " " + rhsScm + ")";
			}
			case FUNCTION_CALL -> {
				String fnLower = node.text().toLowerCase();
				if (("cast_decimal".equals(fnLower) || "to_decimal".equals(fnLower) || "decimal".equals(fnLower)
						|| "dec".equals(fnLower)) && node.children().size() == 3) {
					String arg0 = lowerMorselExprWithHoisting(node.children().get(0), edgeVar, relName, snapshot,
							letBindings, hoistCounter, hoistedConsts);
					CelAstNode pNode = node.children().get(1);
					CelAstNode sNode = node.children().get(2);
					if (pNode.kind() != CelAstNode.Kind.LITERAL_INT || sNode.kind() != CelAstNode.Kind.LITERAL_INT) {
						throw new IllegalArgumentException("PARSE_ERROR: decimal cast requires integer P and S");
					}
					Decimal64.validatePrecisionScale((int) pNode.intVal(), (int) sNode.intVal());
					yield "(cast " + arg0 + " (decimal " + pNode.intVal() + " " + sNode.intVal() + "))";
				}
				if (("cast_f64".equals(fnLower) || "to_f64".equals(fnLower)) && node.children().size() == 1) {
					yield "(cast " + lowerMorselExprWithHoisting(node.children().get(0), edgeVar, relName, snapshot,
							letBindings, hoistCounter, hoistedConsts) + " f64)";
				}
				if (("cast_i64".equals(fnLower) || "to_i64".equals(fnLower)) && node.children().size() == 1) {
					yield "(cast " + lowerMorselExprWithHoisting(node.children().get(0), edgeVar, relName, snapshot,
							letBindings, hoistCounter, hoistedConsts) + " i64)";
				}
				String scmFn = switch (fnLower) {
					case "safe_div", "safe-div" -> "safe-div";
					case "log", "ln" -> "log";
					case "exp" -> "exp";
					case "sqrt" -> "sqrt";
					case "abs" -> "abs";
					default -> fnLower;
				};
				StringBuilder sb = new StringBuilder("(").append(scmFn);
				for (CelAstNode arg : node.children()) {
					sb.append(' ').append(lowerMorselExprWithHoisting(arg, edgeVar, relName, snapshot, letBindings,
							hoistCounter, hoistedConsts));
				}
				sb.append(')');
				yield sb.toString();
			}
			default -> throw new IllegalArgumentException("PARSE_ERROR: unsupported morsel expression " + node.kind());
		};
	}

	private static int[] lookupMorselMemberDecimalPS(CelAstNode node, String edgeVar, String relName,
			ImpulseGraphSnapshot snapshot) {
		if (node != null && node.kind() == CelAstNode.Kind.MEMBER_ACCESS && !node.children().isEmpty()) {
			CelAstNode obj = node.children().get(0);
			if (obj.kind() == CelAstNode.Kind.IDENTIFIER && obj.text().equals(edgeVar)) {
				return lookupEdgeDecimalPS(snapshot, relName, node.text());
			}
		}
		return null;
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
		if (pred.lhsExpr() != null && !pred.lhsExpr().isBlank()) {
			collectAstVars(ExprLowerer.parseExpr(pred.lhsExpr()), vars);
		} else if (pred.targetVar() != null && !pred.targetVar().isBlank()) {
			vars.add(pred.targetVar());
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
			return q(pred.valueOrParam());
		}
		return pred.valueOrParam();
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
		if (pred == null) {
			return;
		}
		if ("EXPR".equals(pred.op())) {
			if (pred.lhsExpr() != null && !pred.lhsExpr().isBlank()) {
				inferParamsFromAst(ExprLowerer.parseExpr(pred.lhsExpr()), nodeVarToIdx, nodeDoms, edgeVarToStepIdx,
						steps, snapshot, paramDecls);
			}
			return;
		}
		if (pred.lhsExpr() == null && pred.targetVar() != null && pred.field() != null && !pred.field().isEmpty()) {
			String lhsTy = lookupAttrScmType(pred.targetVar(), pred.field(), nodeVarToIdx, nodeDoms, edgeVarToStepIdx,
					steps, snapshot);
			if (lhsTy != null && !pred.isStringLiteral() && pred.valueOrParam() != null
					&& !pred.valueOrParam().isBlank()) {
				assignUnboundParams(ExprLowerer.parseExpr(pred.valueOrParam()), lhsTy, paramDecls);
			}
			return;
		}
		String lhsText = pred.lhsExpr() != null ? pred.lhsExpr() : pred.targetVar();
		String rhsText = formatWhereRhs(pred);
		if (lhsText == null || lhsText.isBlank() || rhsText == null || rhsText.isBlank()) {
			return;
		}
		CelAstNode lAst = ExprLowerer.parseExpr(lhsText);
		CelAstNode rAst = ExprLowerer.parseExpr(rhsText);
		inferParamsFromComparisonNodes(lAst, rAst, nodeVarToIdx, nodeDoms, edgeVarToStepIdx, steps, snapshot,
				paramDecls);
	}

	private static void inferParamsFromAst(CelAstNode node, Map<String, Integer> nodeVarToIdx, String[] nodeDoms,
			Map<String, Integer> edgeVarToStepIdx, List<CypherParser.PathStep> steps, ImpulseGraphSnapshot snapshot,
			Map<String, String> paramDecls) {
		if (node == null) {
			return;
		}
		if (node.kind() == CelAstNode.Kind.BINARY_OP && node.children().size() == 2) {
			String op = node.text();
			if ("==".equals(op) || "!=".equals(op) || "<".equals(op) || "<=".equals(op) || ">".equals(op)
					|| ">=".equals(op)) {
				inferParamsFromComparisonNodes(node.children().get(0), node.children().get(1), nodeVarToIdx, nodeDoms,
						edgeVarToStepIdx, steps, snapshot, paramDecls);
				return;
			}
		}
		for (CelAstNode child : node.children()) {
			inferParamsFromAst(child, nodeVarToIdx, nodeDoms, edgeVarToStepIdx, steps, snapshot, paramDecls);
		}
	}

	private static void inferParamsFromComparisonNodes(CelAstNode lAst, CelAstNode rAst,
			Map<String, Integer> nodeVarToIdx, String[] nodeDoms, Map<String, Integer> edgeVarToStepIdx,
			List<CypherParser.PathStep> steps, ImpulseGraphSnapshot snapshot, Map<String, String> paramDecls) {
		String lTy = inferExprScmType(lAst, nodeVarToIdx, nodeDoms, edgeVarToStepIdx, steps, snapshot);
		String rTy = inferExprScmType(rAst, nodeVarToIdx, nodeDoms, edgeVarToStepIdx, steps, snapshot);
		if (lTy != null) {
			assignUnboundParams(rAst, lTy, paramDecls);
		}
		if (rTy != null) {
			assignUnboundParams(lAst, rTy, paramDecls);
		}
	}

	private static void assignUnboundParams(CelAstNode node, String scmType, Map<String, String> paramDecls) {
		if (node == null || scmType == null) {
			return;
		}
		if (node.kind() == CelAstNode.Kind.PARAMETER_REF) {
			String pname = ExprLowerer.validateParamName(node.text());
			paramDecls.putIfAbsent(pname, scmType);
			return;
		}
		if (node.kind() == CelAstNode.Kind.FUNCTION_CALL) {
			String fn = node.text().toLowerCase();
			if ("cast_f64".equals(fn) || "to_f64".equals(fn) || "cast_i64".equals(fn) || "to_i64".equals(fn)
					|| "cast_decimal".equals(fn) || "to_decimal".equals(fn)) {
				return;
			}
		}
		for (CelAstNode child : node.children()) {
			assignUnboundParams(child, scmType, paramDecls);
		}
	}

	private static String inferExprScmType(CelAstNode node, Map<String, Integer> nodeVarToIdx, String[] nodeDoms,
			Map<String, Integer> edgeVarToStepIdx, List<CypherParser.PathStep> steps, ImpulseGraphSnapshot snapshot) {
		if (node == null) {
			return null;
		}
		return switch (node.kind()) {
			case MEMBER_ACCESS -> {
				if (!node.children().isEmpty() && node.children().get(0).kind() == CelAstNode.Kind.IDENTIFIER) {
					yield lookupAttrScmType(node.children().get(0).text(), node.text(), nodeVarToIdx, nodeDoms,
							edgeVarToStepIdx, steps, snapshot);
				}
				yield null;
			}
			case FUNCTION_CALL -> {
				String fn = node.text().toLowerCase();
				if ("cast_f64".equals(fn) || "to_f64".equals(fn) || "log".equals(fn) || "ln".equals(fn)
						|| "exp".equals(fn) || "sqrt".equals(fn)) {
					yield "f64";
				}
				if ("cast_i64".equals(fn) || "to_i64".equals(fn)) {
					yield "i64";
				}
				if (("cast_decimal".equals(fn) || "to_decimal".equals(fn) || "decimal".equals(fn) || "dec".equals(fn))
						&& node.children().size() == 3 && node.children().get(1).kind() == CelAstNode.Kind.LITERAL_INT
						&& node.children().get(2).kind() == CelAstNode.Kind.LITERAL_INT) {
					yield "(decimal " + node.children().get(1).intVal() + " " + node.children().get(2).intVal() + ")";
				}
				if ("abs".equals(fn) && !node.children().isEmpty()) {
					yield inferExprScmType(node.children().get(0), nodeVarToIdx, nodeDoms, edgeVarToStepIdx, steps,
							snapshot);
				}
				yield null;
			}
			case UNARY_OP -> !node.children().isEmpty()
					? inferExprScmType(node.children().get(0), nodeVarToIdx, nodeDoms, edgeVarToStepIdx, steps,
							snapshot)
					: null;
			case BINARY_OP -> {
				String lt = inferExprScmType(node.children().get(0), nodeVarToIdx, nodeDoms, edgeVarToStepIdx, steps,
						snapshot);
				String rt = inferExprScmType(node.children().get(1), nodeVarToIdx, nodeDoms, edgeVarToStepIdx, steps,
						snapshot);
				if (lt != null && lt.startsWith("(decimal ")) {
					yield lt;
				}
				if (rt != null && rt.startsWith("(decimal ")) {
					yield rt;
				}
				yield lt != null ? lt : rt;
			}
			default -> null;
		};
	}

	private static String lookupAttrScmType(String varName, String field, Map<String, Integer> nodeVarToIdx,
			String[] nodeDoms, Map<String, Integer> edgeVarToStepIdx, List<CypherParser.PathStep> steps,
			ImpulseGraphSnapshot snapshot) {
		if (snapshot == null || varName == null || field == null || field.isEmpty()) {
			return null;
		}
		Integer eStep = edgeVarToStepIdx.get(varName);
		if (eStep != null) {
			String relName = steps.get(eStep).edge().relationName();
			if (relName == null) {
				return null;
			}
			RelationSnapshot rs = snapshot.getRelationSnapshot(relName);
			if (rs instanceof org.impulsegraph.storage.csr.RelationSnapshot csrRel) {
				for (BinarySnapshotLoader.LoadedAttribute la : csrRel.getLoadedAttributes()) {
					if (la.name().equals(field)) {
						return scmTypeForAttribute(la.typeCode(), la.precision(), la.scale());
					}
				}
				int idx = csrRel.findAttributeIndex(field);
				if (idx >= 0) {
					byte tc = csrRel.getAttributeTypeCode(idx);
					int base = tc & 0x7F;
					if (base != 0x15 && tc != 0) {
						return scmTypeForAttribute(tc, 0, 0);
					}
				}
			}
			return null;
		}
		Integer nIdx = nodeVarToIdx.get(varName);
		if (nIdx != null && snapshot instanceof GraphSnapshot gs) {
			BinarySnapshotLoader.LoadedDomain ld = gs.getDomain(nodeDoms[nIdx]);
			if (ld != null) {
				int idx = ld.getAttributeIndex(field);
				if (idx >= 0) {
					BinarySnapshotLoader.LoadedAttribute la = ld.getAttribute(idx);
					return scmTypeForAttribute(la.typeCode(), la.precision(), la.scale());
				}
			}
		}
		return null;
	}

	private static String scmTypeForAttribute(byte typeCode, int precision, int scale) {
		int base = typeCode & 0x7F;
		if (base == 0x15) {
			return "(decimal " + precision + " " + scale + ")";
		}
		return switch (base) {
			case 0x01, 0x02, 0x03, 0x04 -> "i64";
			case 0x05, 0x06, 0x07 -> "f64";
			case 0x08, 0x11, 0x12, 0x13, 0x14 -> "u64";
			case 0x09 -> "bool";
			case 0x0A, 0x0B -> "str";
			default -> null;
		};
	}

	private static AccTypeSpec inferEdgeAccumulatorSpec(String expr, String edgeVar, String relName,
			Map<String, Integer> nodeVarToIdx, String[] nodeDoms, Map<String, String> paramDecls,
			ImpulseGraphSnapshot snapshot) {
		if (expr == null || expr.isBlank()) {
			return new AccTypeSpec("f64", "0.0");
		}
		AccTypeSpec inferred = inferEdgeExprAccSpec(ExprLowerer.parseExpr(expr), edgeVar, relName, nodeVarToIdx,
				nodeDoms, paramDecls, snapshot);
		return inferred != null ? inferred : new AccTypeSpec("f64", "0.0");
	}

	private static AccTypeSpec inferEdgeExprAccSpec(CelAstNode node, String edgeVar, String relName,
			Map<String, Integer> nodeVarToIdx, String[] nodeDoms, Map<String, String> paramDecls,
			ImpulseGraphSnapshot snapshot) {
		if (node == null) {
			return null;
		}
		return switch (node.kind()) {
			case LITERAL_INT -> new AccTypeSpec("i64", "0");
			case LITERAL_FLOAT -> new AccTypeSpec("f64", "0.0");
			case LITERAL_DECIMAL -> {
				int[] ps = Decimal64.inferPrecisionScale(node.strVal());
				yield new AccTypeSpec("(decimal 18 " + ps[1] + ")", "(dec \"0\" 18 " + ps[1] + ")", true, ps[1]);
			}
			case PARAMETER_REF -> {
				String decl = paramDecls != null ? paramDecls.get(node.text()) : null;
				if (decl == null) {
					yield null;
				}
				if (decl.startsWith("(decimal ")) {
					String[] parts = decl.substring(1, decl.length() - 1).trim().split("\\s+");
					if (parts.length == 3) {
						int s = Integer.parseInt(parts[2]);
						yield new AccTypeSpec("(decimal 18 " + s + ")", "(dec \"0\" 18 " + s + ")", true, s);
					}
				}
				yield switch (decl) {
					case "i64" -> new AccTypeSpec("i64", "0");
					case "u64" -> new AccTypeSpec("u64", "0");
					case "f64" -> new AccTypeSpec("f64", "0.0");
					default -> null;
				};
			}
			case MEMBER_ACCESS -> {
				if (node.children().isEmpty() || node.children().get(0).kind() != CelAstNode.Kind.IDENTIFIER) {
					yield null;
				}
				String v = node.children().get(0).text();
				String attrName = node.text();
				if (v.equals(edgeVar)) {
					yield lookupEdgeAccSpec(snapshot, relName, attrName);
				}
				Integer nIdx = nodeVarToIdx != null ? nodeVarToIdx.get(v) : null;
				if (nIdx != null && snapshot instanceof GraphSnapshot gs) {
					BinarySnapshotLoader.LoadedDomain ld = gs.getDomain(nodeDoms[nIdx]);
					if (ld != null) {
						int idx = ld.getAttributeIndex(attrName);
						if (idx >= 0) {
							BinarySnapshotLoader.LoadedAttribute la = ld.getAttribute(idx);
							yield accSpecForTypeCode(la.typeCode(), la.scale());
						}
					}
				}
				yield null;
			}
			case UNARY_OP -> !node.children().isEmpty()
					? inferEdgeExprAccSpec(node.children().get(0), edgeVar, relName, nodeVarToIdx, nodeDoms, paramDecls,
							snapshot)
					: null;
			case FUNCTION_CALL -> {
				String fn = node.text().toLowerCase();
				if ("cast_f64".equals(fn) || "to_f64".equals(fn) || "log".equals(fn) || "ln".equals(fn)
						|| "exp".equals(fn) || "sqrt".equals(fn)) {
					yield new AccTypeSpec("f64", "0.0");
				}
				if ("cast_i64".equals(fn) || "to_i64".equals(fn)) {
					yield new AccTypeSpec("i64", "0");
				}
				if (("cast_decimal".equals(fn) || "to_decimal".equals(fn) || "decimal".equals(fn) || "dec".equals(fn))
						&& node.children().size() == 3
						&& node.children().get(2).kind() == CelAstNode.Kind.LITERAL_INT) {
					int s = (int) node.children().get(2).intVal();
					yield new AccTypeSpec("(decimal 18 " + s + ")", "(dec \"0\" 18 " + s + ")", true, s);
				}
				if (("decimal".equals(fn) || "dec".equals(fn)) && node.children().size() == 1
						&& node.children().get(0).kind() == CelAstNode.Kind.LITERAL_STRING) {
					int[] ps = Decimal64.inferPrecisionScale(node.children().get(0).strVal());
					yield new AccTypeSpec("(decimal 18 " + ps[1] + ")", "(dec \"0\" 18 " + ps[1] + ")", true, ps[1]);
				}
				if ("abs".equals(fn) && !node.children().isEmpty()) {
					yield inferEdgeExprAccSpec(node.children().get(0), edgeVar, relName, nodeVarToIdx, nodeDoms,
							paramDecls, snapshot);
				}
				if (("safe_div".equals(fn) || "safe-div".equals(fn)) && node.children().size() == 2) {
					AccTypeSpec l = inferEdgeExprAccSpec(node.children().get(0), edgeVar, relName, nodeVarToIdx,
							nodeDoms, paramDecls, snapshot);
					AccTypeSpec r = inferEdgeExprAccSpec(node.children().get(1), edgeVar, relName, nodeVarToIdx,
							nodeDoms, paramDecls, snapshot);
					if ((l != null && l.isDecimal()) || (r != null && r.isDecimal())) {
						int ls = (l != null && l.isDecimal()) ? l.decScale() : 0;
						int s = Math.min(18, Math.max(6, ls));
						yield new AccTypeSpec("(decimal 18 " + s + ")", "(dec \"0\" 18 " + s + ")", true, s);
					}
					yield new AccTypeSpec("f64", "0.0");
				}
				yield null;
			}
			case BINARY_OP -> {
				AccTypeSpec l = inferEdgeExprAccSpec(node.children().get(0), edgeVar, relName, nodeVarToIdx, nodeDoms,
						paramDecls, snapshot);
				AccTypeSpec r = inferEdgeExprAccSpec(node.children().get(1), edgeVar, relName, nodeVarToIdx, nodeDoms,
						paramDecls, snapshot);
				if ((l != null && l.isDecimal()) || (r != null && r.isDecimal())) {
					int ls = (l != null && l.isDecimal()) ? l.decScale() : 0;
					int rs = (r != null && r.isDecimal()) ? r.decScale() : 0;
					int s = switch (node.text()) {
						case "*" -> Math.min(18, ls + rs);
						case "/" -> Math.min(18, Math.max(6, ls));
						default -> Math.max(ls, rs);
					};
					yield new AccTypeSpec("(decimal 18 " + s + ")", "(dec \"0\" 18 " + s + ")", true, s);
				}
				if ((l != null && "i64".equals(l.scmType()) && (r == null || "i64".equals(r.scmType())))
						|| (r != null && "i64".equals(r.scmType()) && l == null)) {
					yield new AccTypeSpec("i64", "0");
				}
				yield new AccTypeSpec("f64", "0.0");
			}
			default -> null;
		};
	}

	private static AccTypeSpec lookupEdgeAccSpec(ImpulseGraphSnapshot snapshot, String relName, String attrName) {
		if (snapshot == null || relName == null || attrName == null) {
			return null;
		}
		RelationSnapshot rs = snapshot.getRelationSnapshot(relName);
		if (rs instanceof org.impulsegraph.storage.csr.RelationSnapshot csrRel) {
			for (BinarySnapshotLoader.LoadedAttribute la : csrRel.getLoadedAttributes()) {
				if (la.name().equals(attrName)) {
					return accSpecForTypeCode(la.typeCode(), la.scale());
				}
			}
			int idx = csrRel.findAttributeIndex(attrName);
			if (idx >= 0) {
				byte tc = csrRel.getAttributeTypeCode(idx);
				if ((tc & 0x7F) == 0x15) {
					throw new IllegalArgumentException("Missing DECIMAL precision/scale metadata for edge attribute '"
							+ attrName + "' on '" + relName + "'");
				}
				if (tc != 0) {
					return accSpecForTypeCode(tc, 0);
				}
			}
		}
		return null;
	}

	private static AccTypeSpec accSpecForTypeCode(byte typeCode, int scale) {
		int base = typeCode & 0x7F;
		if (base == 0x15) {
			return new AccTypeSpec("(decimal 18 " + scale + ")", "(dec \"0\" 18 " + scale + ")", true, scale);
		}
		return switch (base) {
			case 0x05, 0x06, 0x07 -> new AccTypeSpec("f64", "0.0");
			case 0x08, 0x11, 0x12, 0x13, 0x14 -> new AccTypeSpec("u64", "0");
			case 0x01, 0x02, 0x03, 0x04 -> new AccTypeSpec("i64", "0");
			default -> throw new UnsupportedOperationException(
					"Unsupported edge attribute type code for SUM(...): 0x" + Integer.toHexString(base));
		};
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
}
