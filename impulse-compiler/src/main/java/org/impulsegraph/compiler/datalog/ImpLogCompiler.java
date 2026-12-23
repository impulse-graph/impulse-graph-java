package org.impulsegraph.compiler.datalog;

import org.impulsegraph.api.ImpulseGraphSnapshot;
import org.impulsegraph.api.RelationSnapshot;
import org.impulsegraph.compiler.cel.CelAstNode;
import org.impulsegraph.compiler.datalog.StratificationValidator.DependencyEdge;
import org.impulsegraph.compiler.impscm.ExprLowerer;
import org.impulsegraph.compiler.impscm.ImpScmCompiler;
import org.impulsegraph.storage.csr.BinarySnapshotLoader;
import org.impulsegraph.storage.csr.GraphSnapshot;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * ImpLog (.implog) Datalog & ReBAC Compiler lowering single-seed, multi-hop,
 * stratified-negation, disjunctive, recursive transitive, and decimal-filtered
 * Datalog programs into ImpScheme v0.11 SSA IR and ImpulseVM bytecode.
 */
public final class ImpLogCompiler {

	public record ParsedAtom(String predicate, List<String> args, boolean negated, boolean reverseDirection) {
	}

	public record ParsedComparison(String lhs, String op, String rhs) {
	}

	public record ParsedRule(String headPredicate, List<String> headArgs, List<ParsedAtom> body,
			List<ParsedComparison> comparisons) {
		public ParsedRule {
			headArgs = headArgs != null ? List.copyOf(headArgs) : List.of();
			body = body != null ? List.copyOf(body) : List.of();
			comparisons = comparisons != null ? List.copyOf(comparisons) : List.of();
		}

		public ParsedRule(String headPredicate, List<String> headArgs, List<ParsedAtom> body) {
			this(headPredicate, headArgs, body, List.of());
		}
	}

	private record LoweredFrontier(String varName, String domainName) {
	}

	private record StartFrontierInfo(String varName, boolean singleton) {
	}

	private record ResolvedRelation(String name, boolean strippedRevSuffix) {
	}

	private static String q(String s) {
		return "\"" + ExprLowerer.escapeString(s) + "\"";
	}

	private static final class ScmEmitCtx {
		final ImpulseGraphSnapshot snapshot;
		final Map<String, String> paramDecls;
		final Map<String, String> nodeOrFrontierHints;
		final List<Long> seeds;
		final List<Long> denyNodes;
		final List<String> letBindings = new ArrayList<>();
		final Map<String, LoweredFrontier> idbFrontiers = new LinkedHashMap<>();
		String seedDomain = null;
		int tmpCounter = 0;

		ScmEmitCtx(ImpulseGraphSnapshot snapshot, Map<String, String> paramDecls,
				Map<String, String> nodeOrFrontierHints, List<Long> seeds, List<Long> denyNodes) {
			this.snapshot = snapshot;
			this.paramDecls = paramDecls;
			this.nodeOrFrontierHints = nodeOrFrontierHints;
			this.seeds = seeds;
			this.denyNodes = denyNodes;
		}

		String fresh(String prefix) {
			return "__" + prefix + (++tmpCounter);
		}

		String bind(String prefix, String expr) {
			String name = fresh(prefix);
			letBindings.add("[" + name + " " + expr + "]");
			return name;
		}
	}

	private ImpLogCompiler() {
	}

	private static List<String> splitLogicalStatements(String source) {
		List<String> out = new ArrayList<>();
		StringBuilder cur = new StringBuilder();
		int parenDepth = 0;
		for (String rawLine : source.split("\\r?\\n")) {
			String trimmed = stripInlineComment(rawLine).trim();
			if (trimmed.isEmpty() || trimmed.startsWith("//") || trimmed.startsWith("%") || trimmed.startsWith("#")) {
				continue;
			}
			if (cur.length() > 0) {
				cur.append(' ');
			}
			cur.append(trimmed);
			boolean inStr = false;
			for (int i = 0; i < trimmed.length(); i++) {
				char c = trimmed.charAt(i);
				if (c == '"' && (i == 0 || trimmed.charAt(i - 1) != '\\')) {
					inStr = !inStr;
				} else if (!inStr) {
					if (c == '(')
						parenDepth++;
					else if (c == ')')
						parenDepth = Math.max(0, parenDepth - 1);
				}
			}
			// Complete statement if parens are balanced and line ends with '.' OR does not
			// end with ',' / ':-' / ';'
			boolean continues = parenDepth > 0 || trimmed.endsWith(",") || trimmed.endsWith(":-")
					|| trimmed.endsWith(";");
			if (!continues) {
				out.add(cur.toString().trim());
				cur.setLength(0);
			}
		}
		if (cur.length() > 0) {
			out.add(cur.toString().trim());
		}
		return out;
	}

	private static void validateDeclAgainstSnapshot(String declLine, ImpulseGraphSnapshot snapshot) {
		if (snapshot == null) {
			return;
		}
		String rest = declLine.substring(5).trim();
		while (rest.endsWith(".")) {
			rest = rest.substring(0, rest.length() - 1).trim();
		}
		int lp = rest.indexOf('(');
		int rp = rest.lastIndexOf(')');
		if (lp <= 0 || rp < lp) {
			throw new IllegalArgumentException("PARSE_ERROR: malformed .decl directive '" + declLine + "'");
		}
		String relName = rest.substring(0, lp).trim();
		String argsStr = rest.substring(lp + 1, rp).trim();
		RelationSnapshot rel = snapshot.getRelationSnapshot(relName);
		if (rel == null) {
			// .decl may declare an IDB predicate; only validate domains if explicitly typed
			for (String part : argsStr.split(",")) {
				int colon = part.indexOf(':');
				if (colon >= 0) {
					String dom = part.substring(colon + 1).trim();
					if (!dom.isEmpty() && !snapshot.getDomainNames().contains(dom)) {
						throw new IllegalArgumentException(
								"DOMAIN_MISMATCH: unknown domain '" + dom + "' in .decl '" + declLine + "'");
					}
				}
			}
			return;
		}
		String[] parts = argsStr.split(",");
		if (parts.length >= 2) {
			int c0 = parts[0].indexOf(':');
			int c1 = parts[1].indexOf(':');
			if (c0 >= 0) {
				String d0 = parts[0].substring(c0 + 1).trim();
				String srcDom = resolveRelSrcDom(relName, snapshot);
				if (!d0.isEmpty() && !d0.equals(srcDom)) {
					throw new IllegalArgumentException("DOMAIN_MISMATCH: .decl '" + relName + "' source domain '" + d0
							+ "' does not match snapshot '" + srcDom + "'");
				}
			}
			if (c1 >= 0) {
				String d1 = parts[1].substring(c1 + 1).trim();
				String tgtDom = resolveRelTgtDom(relName, snapshot);
				if (!d1.isEmpty() && !d1.equals(tgtDom)) {
					throw new IllegalArgumentException("DOMAIN_MISMATCH: .decl '" + relName + "' target domain '" + d1
							+ "' does not match snapshot '" + tgtDom + "'");
				}
			}
		}
	}

	/**
	 * Parses all Datalog rules (including comparison predicates with
	 * {@code DECIMAL(P, S)} literals and {@code CAST(...)}) from the given ImpLog
	 * source.
	 */
	public static List<ParsedRule> parseRules(String source) {
		Objects.requireNonNull(source, "source must not be null");
		List<ParsedRule> rules = new ArrayList<>();
		for (String trimmed : splitLogicalStatements(source)) {
			if (trimmed.isEmpty() || trimmed.startsWith(".decl")) {
				continue;
			}
			if (trimmed.startsWith("?-")) {
				String qStr = trimmed.substring(2).trim();
				while (qStr.endsWith(".")) {
					qStr = qStr.substring(0, qStr.length() - 1).trim();
				}
				ParsedAtom qAtom = parseAtomStrict(qStr);
				ExprLowerer.validateIdentifier(qAtom.predicate(), "predicate");
				continue;
			}
			int arrowPos = trimmed.indexOf(":-");
			if (arrowPos < 0) {
				// Validate recognized directive (.seed/.group/.denied); reject malformed
				// non-':-' lines
				parseFactOrDirectiveStrict(trimmed, new ArrayList<>(), new ArrayList<>(), new ArrayList<>());
				continue;
			}
			String headStr = trimmed.substring(0, arrowPos).trim();
			String bodyStr = trimmed.substring(arrowPos + 2).trim();
			while (bodyStr.endsWith(".") || bodyStr.endsWith(" ") || bodyStr.endsWith("\t")) {
				bodyStr = bodyStr.substring(0, bodyStr.length() - 1).trim();
			}
			if (headStr.isEmpty()) {
				throw new IllegalArgumentException("PARSE_ERROR: empty rule head in '" + trimmed + "'");
			}
			ParsedAtom headAtom = parseAtomStrict(headStr);
			if (headAtom.negated()) {
				throw new IllegalArgumentException("PARSE_ERROR: negated rule head in '" + trimmed + "'");
			}
			ExprLowerer.validateIdentifier(headAtom.predicate(), "predicate");
			List<String> rawBodyTerms = splitTopLevelAtoms(bodyStr);
			List<ParsedAtom> bodyAtoms = new ArrayList<>();
			List<ParsedComparison> comparisons = new ArrayList<>();
			for (String rawTerm : rawBodyTerms) {
				if (rawTerm.isEmpty()) {
					throw new IllegalArgumentException("PARSE_ERROR: empty body term in '" + trimmed + "'");
				}
				ParsedComparison cmp = tryParseComparison(rawTerm);
				if (cmp != null) {
					if (cmp.lhs().isEmpty() || cmp.rhs().isEmpty()) {
						throw new IllegalArgumentException(
								"PARSE_ERROR: malformed comparison '" + rawTerm + "' in '" + trimmed + "'");
					}
					// Validate expression syntax eagerly (rejects malformed literals like 1e5d)
					ExprLowerer.parseExpr(cmp.lhs() + " " + cmp.op() + " " + cmp.rhs());
					comparisons.add(cmp);
				} else {
					ParsedAtom atom = parseAtomStrict(rawTerm);
					ExprLowerer.validateIdentifier(atom.predicate(), "predicate");
					bodyAtoms.add(atom);
				}
			}
			rules.add(new ParsedRule(headAtom.predicate(), headAtom.args(), bodyAtoms, comparisons));
		}
		return rules;
	}

	/**
	 * Lowers an ImpLog Datalog program (including multi-hop joins, stratified
	 * negation, multi-rule disjunction, recursive transitive closure, and decimal
	 * comparison predicates) into canonical ImpScheme v0.11 S-expression IR.
	 */
	public static String lowerToImpScheme(String source, ImpulseGraphSnapshot snapshot) {
		return lowerToImpScheme(source, snapshot, Map.of());
	}

	/**
	 * Lowers an ImpLog Datalog program with optional explicit parameter types into
	 * canonical ImpScheme v0.11 S-expression IR.
	 */
	public static String lowerToImpScheme(String source, ImpulseGraphSnapshot snapshot,
			Map<String, String> explicitParamTypes) {
		Objects.requireNonNull(source, "source must not be null");
		List<ParsedRule> rules = parseRules(source);
		if (rules.isEmpty()) {
			throw new IllegalArgumentException("PARSE_ERROR: no Datalog rules found");
		}

		// Extract directives (.decl, .seed, .denied, ?- query target)
		List<Long> seeds = new ArrayList<>();
		List<Long> groupPairs = new ArrayList<>();
		List<Long> denyNodes = new ArrayList<>();
		String explicitQueryTarget = null;
		String goalSeedParam = null;
		for (String trimmed : splitLogicalStatements(source)) {
			if (trimmed.isEmpty()) {
				continue;
			}
			if (trimmed.startsWith(".decl")) {
				validateDeclAgainstSnapshot(trimmed, snapshot);
				continue;
			}
			if (trimmed.startsWith("?-")) {
				String qStr = trimmed.substring(2).trim();
				while (qStr.endsWith(".")) {
					qStr = qStr.substring(0, qStr.length() - 1).trim();
				}
				ParsedAtom qAtom = parseAtomStrict(qStr);
				ExprLowerer.validateIdentifier(qAtom.predicate(), "predicate");
				explicitQueryTarget = qAtom.predicate();
				for (String arg : qAtom.args()) {
					if (arg.startsWith("$") || arg.startsWith("@")) {
						ExprLowerer.validateParamName(arg);
						goalSeedParam = arg;
						break;
					}
				}
				continue;
			}
			if (!trimmed.contains(":-")) {
				parseFactOrDirectiveStrict(trimmed, seeds, groupPairs, denyNodes);
			}
		}
		if (!groupPairs.isEmpty()) {
			throw new UnsupportedOperationException("Datalog .group directives are not supported in ImpScm v0.11");
		}

		// ALWAYS validate stratification on ALL parsed rules before compiling
		List<DependencyEdge> depEdges = new ArrayList<>();
		for (ParsedRule r : rules) {
			if (r.body().isEmpty()) {
				throw new IllegalArgumentException(
						"PARSE_ERROR: Datalog rule '" + r.headPredicate() + "' has empty body");
			}
			for (ParsedAtom atom : r.body()) {
				depEdges.add(new DependencyEdge(r.headPredicate(), atom.predicate(), atom.negated()));
			}
		}
		StratificationValidator.validate(depEdges);

		Map<String, List<ParsedRule>> rulesByHead = new LinkedHashMap<>();
		for (ParsedRule r : rules) {
			rulesByHead.computeIfAbsent(r.headPredicate(), k -> new ArrayList<>()).add(r);
		}

		String targetPred = (explicitQueryTarget != null)
				? explicitQueryTarget
				: rules.get(rules.size() - 1).headPredicate();
		if (!rulesByHead.containsKey(targetPred)) {
			throw new IllegalArgumentException("PARSE_ERROR: query target predicate '" + targetPred + "' is undefined");
		}

		// Ensure no earlier rules are silently dropped when no explicit ?- target is
		// given
		Set<String> reachable = MagicSetsTransformation.computeReachablePredicates(targetPred, depEdges);
		if (explicitQueryTarget == null) {
			List<String> dropped = new ArrayList<>();
			for (String head : rulesByHead.keySet()) {
				if (!reachable.contains(head)) {
					dropped.add(head);
				}
			}
			if (!dropped.isEmpty()) {
				throw new UnsupportedOperationException(
						"Unreferenced top-level Datalog rules cannot be silently dropped without a '?-' query target: "
								+ dropped);
			}
		}

		// Compute topological SCC order of reachable IDB predicates (supports mutual
		// recursion via fixpoint-multi)
		List<List<String>> sccOrder = topoSortReachableIdbSccs(rulesByHead, depEdges, reachable);

		Map<String, String> paramDecls = new LinkedHashMap<>();
		Map<String, String> nodeOrFrontierHints = new LinkedHashMap<>();
		if (goalSeedParam != null) {
			nodeOrFrontierHints.put(goalSeedParam, "NODE");
		}
		if (explicitParamTypes != null) {
			for (Map.Entry<String, String> e : explicitParamTypes.entrySet()) {
				if (e.getKey() == null || e.getKey().isBlank()) {
					throw new IllegalArgumentException("PARSE_ERROR: parameter name must not be empty");
				}
				String rawKey = e.getKey().trim();
				String pname = (rawKey.startsWith("$") || rawKey.startsWith("@")) ? rawKey : "$" + rawKey;
				ExprLowerer.validateParamName(pname);
				String rawTy = e.getValue() == null ? "" : e.getValue().trim();
				if ("NODE".equalsIgnoreCase(rawTy) || "FRONTIER".equalsIgnoreCase(rawTy)) {
					nodeOrFrontierHints.put(pname, rawTy.toUpperCase(Locale.ROOT));
				} else {
					paramDecls.put(pname, ExprLowerer.normalizeParamType(rawTy));
				}
			}
		}

		ScmEmitCtx ctx = new ScmEmitCtx(snapshot, paramDecls, nodeOrFrontierHints, seeds, denyNodes);
		for (List<String> scc : sccOrder) {
			if (scc.size() == 1) {
				String pred = scc.get(0);
				List<ParsedRule> predRules = rulesByHead.get(pred);
				boolean isSelfRec = StratificationValidator.isRecursive(pred, depEdges);
				LoweredFrontier lf = isSelfRec
						? lowerRecursivePredicate(pred, predRules, ctx)
						: lowerNonRecursivePredicate(pred, predRules, ctx, null);
				ctx.idbFrontiers.put(pred, lf);
			} else {
				lowerMutuallyRecursiveScc(scc, rulesByHead, ctx);
			}
		}

		LoweredFrontier targetRes = ctx.idbFrontiers.get(targetPred);
		String finalVar = targetRes.varName();
		if (!denyNodes.isEmpty()) {
			StringBuilder dsb = new StringBuilder("(seed ").append(q(targetRes.domainName()));
			for (long id : denyNodes) {
				dsb.append(' ').append(id);
			}
			dsb.append(')');
			String denyF = ctx.bind("deny", dsb.toString());
			finalVar = ctx.bind("diff", "(set-diff " + finalVar + " " + denyF + ")");
		}
		StringBuilder scm = new StringBuilder("(query\n");
		for (Map.Entry<String, String> p : paramDecls.entrySet()) {
			scm.append("  (param ").append(p.getKey()).append(' ').append(p.getValue()).append(")\n");
		}
		scm.append("  (let (");
		for (int i = 0; i < ctx.letBindings.size(); i++) {
			if (i > 0) {
				scm.append("\n        ");
			}
			scm.append(ctx.letBindings.get(i));
		}
		scm.append(")\n    (collect :frontier-ids ").append(q(targetPred)).append(' ').append(finalVar).append(")))");
		return scm.toString();
	}

	private static List<List<String>> topoSortReachableIdbSccs(Map<String, List<ParsedRule>> rulesByHead,
			List<DependencyEdge> depEdges, Set<String> reachable) {
		Set<String> idbNodes = new LinkedHashSet<>();
		for (String head : rulesByHead.keySet()) {
			if (reachable.contains(head)) {
				idbNodes.add(head);
			}
		}
		Map<String, Set<String>> deps = new LinkedHashMap<>();
		for (String p : idbNodes) {
			deps.put(p, new LinkedHashSet<>());
		}
		for (DependencyEdge e : depEdges) {
			if (idbNodes.contains(e.from()) && idbNodes.contains(e.to())) {
				deps.get(e.from()).add(e.to());
			}
		}
		// Tarjan SCC on dependency graph (from -> to means 'from' depends on 'to').
		// Tarjan emits SCCs in reverse topological order of edges, i.e., dependencies
		// first!
		Map<String, Integer> indexMap = new LinkedHashMap<>();
		Map<String, Integer> lowlink = new LinkedHashMap<>();
		Set<String> onStack = new LinkedHashSet<>();
		Deque<String> stack = new ArrayDeque<>();
		List<List<String>> sccs = new ArrayList<>();
		int[] nextIndex = {0};
		for (String v : idbNodes) {
			if (!indexMap.containsKey(v)) {
				tarjanScc(v, deps, indexMap, lowlink, onStack, stack, sccs, nextIndex);
			}
		}
		return sccs;
	}

	private static void tarjanScc(String v, Map<String, Set<String>> deps, Map<String, Integer> indexMap,
			Map<String, Integer> lowlink, Set<String> onStack, Deque<String> stack, List<List<String>> sccs,
			int[] nextIndex) {
		int idx = nextIndex[0]++;
		indexMap.put(v, idx);
		lowlink.put(v, idx);
		stack.push(v);
		onStack.add(v);
		for (String w : deps.getOrDefault(v, Set.of())) {
			if (!indexMap.containsKey(w)) {
				tarjanScc(w, deps, indexMap, lowlink, onStack, stack, sccs, nextIndex);
				lowlink.put(v, Math.min(lowlink.get(v), lowlink.get(w)));
			} else if (onStack.contains(w)) {
				lowlink.put(v, Math.min(lowlink.get(v), indexMap.get(w)));
			}
		}
		if (lowlink.get(v).equals(indexMap.get(v))) {
			List<String> comp = new ArrayList<>();
			while (true) {
				String w = stack.pop();
				onStack.remove(w);
				comp.add(w);
				if (w.equals(v)) {
					break;
				}
			}
			sccs.add(comp);
		}
	}

	private static void lowerMutuallyRecursiveScc(List<String> scc, Map<String, List<ParsedRule>> rulesByHead,
			ScmEmitCtx ctx) {
		Set<String> sccSet = new LinkedHashSet<>(scc);
		// Infer each SCC predicate's output domain from its non-SCC base rules or EDB
		// relations
		Map<String, String> domByPred = new LinkedHashMap<>();
		Map<String, String> baseVarByPred = new LinkedHashMap<>();
		for (String pred : scc) {
			List<ParsedRule> baseRules = new ArrayList<>();
			for (ParsedRule r : rulesByHead.get(pred)) {
				boolean refsScc = r.body().stream().anyMatch(a -> sccSet.contains(a.predicate()));
				if (!refsScc) {
					baseRules.add(r);
				}
			}
			if (!baseRules.isEmpty()) {
				LoweredFrontier bf = lowerNonRecursivePredicate(pred + "_base", baseRules, ctx, null);
				domByPred.put(pred, bf.domainName());
				baseVarByPred.put(pred, bf.varName());
			}
		}
		// Infer remaining domains from EDB relations in recursive rules
		boolean progress = true;
		while (progress && domByPred.size() < scc.size()) {
			progress = false;
			for (String pred : scc) {
				if (domByPred.containsKey(pred)) {
					continue;
				}
				for (ParsedRule r : rulesByHead.get(pred)) {
					for (int i = r.body().size() - 1; i >= 0; i--) {
						ParsedAtom a = r.body().get(i);
						if (!a.negated() && !sccSet.contains(a.predicate())
								&& !ctx.idbFrontiers.containsKey(a.predicate())) {
							ResolvedRelation rr = resolveRelation(a.predicate(), ctx.snapshot);
							if (rr != null) {
								boolean rev = a.reverseDirection() || rr.strippedRevSuffix();
								String outDom = rev
										? resolveRelSrcDom(rr.name(), ctx.snapshot)
										: resolveRelTgtDom(rr.name(), ctx.snapshot);
								domByPred.put(pred, outDom);
								baseVarByPred.put(pred, ctx.bind("empty", "(empty-frontier " + q(outDom) + ")"));
								progress = true;
								break;
							}
						}
					}
					if (domByPred.containsKey(pred)) {
						break;
					}
				}
			}
		}
		if (domByPred.size() < scc.size()) {
			throw new UnsupportedOperationException(
					"UNSUPPORTED_DATALOG_FRAGMENT: unable to infer domain for mutually recursive SCC " + scc);
		}
		// Bind loop state variables inside a sub-context to construct each step
		// expression
		Map<String, String> loopVars = new LinkedHashMap<>();
		for (String pred : scc) {
			String lv = ctx.fresh("scc_" + pred);
			loopVars.put(pred, lv);
			ctx.idbFrontiers.put(pred, new LoweredFrontier(lv, domByPred.get(pred)));
		}
		List<String> stepExprs = new ArrayList<>();
		for (String pred : scc) {
			List<String> stepLets = new ArrayList<>();
			ScmEmitCtx subCtx = new ScmEmitCtx(ctx.snapshot, ctx.paramDecls, ctx.nodeOrFrontierHints, ctx.seeds,
					ctx.denyNodes);
			subCtx.idbFrontiers.putAll(ctx.idbFrontiers);
			subCtx.seedDomain = ctx.seedDomain;
			subCtx.tmpCounter = ctx.tmpCounter;
			LoweredFrontier stepF = lowerNonRecursivePredicate(pred + "_step", rulesByHead.get(pred), subCtx, null);
			ctx.tmpCounter = subCtx.tmpCounter;
			String unionVar = subCtx.bind("scc_u", "(set-union " + loopVars.get(pred) + " " + stepF.varName() + ")");
			stepLets.addAll(subCtx.letBindings);
			StringBuilder sb = new StringBuilder("(let (");
			for (int i = 0; i < stepLets.size(); i++) {
				if (i > 0)
					sb.append(' ');
				sb.append(stepLets.get(i));
			}
			sb.append(") ").append(unionVar).append(')');
			stepExprs.add(sb.toString());
		}
		// Emit fixpoint-multi for each SCC predicate (converged frontiers bound in
		// ctx.idbFrontiers)
		StringBuilder bindsSb = new StringBuilder("(");
		for (int i = 0; i < scc.size(); i++) {
			if (i > 0)
				bindsSb.append(' ');
			String p = scc.get(i);
			bindsSb.append('(').append(loopVars.get(p)).append(' ').append(baseVarByPred.get(p)).append(')');
		}
		bindsSb.append(')');
		StringBuilder stepSb = new StringBuilder("(step");
		for (String se : stepExprs) {
			stepSb.append(' ').append(se);
		}
		stepSb.append(')');
		for (String pred : scc) {
			String fpExpr = "(fixpoint-multi " + bindsSb + " :max-iters 100 " + stepSb + " " + loopVars.get(pred) + ")";
			String resVar = ctx.bind("fp_" + pred, fpExpr);
			ctx.idbFrontiers.put(pred, new LoweredFrontier(resVar, domByPred.get(pred)));
		}
	}

	private static LoweredFrontier lowerNonRecursivePredicate(String pred, List<ParsedRule> predRules, ScmEmitCtx ctx,
			LoweredFrontier overrideStart) {
		List<LoweredFrontier> branches = new ArrayList<>();
		for (ParsedRule rule : predRules) {
			branches.add(lowerSingleRule(rule, ctx, overrideStart));
		}
		LoweredFrontier acc = branches.get(0);
		for (int i = 1; i < branches.size(); i++) {
			LoweredFrontier next = branches.get(i);
			if (!acc.domainName().equals(next.domainName())) {
				throw new UnsupportedOperationException("Disjunctive rules for '" + pred
						+ "' produce mismatched domains: '" + acc.domainName() + "' vs '" + next.domainName() + "'");
			}
			String uVar = ctx.bind("u", "(set-union " + acc.varName() + " " + next.varName() + ")");
			acc = new LoweredFrontier(uVar, acc.domainName());
		}
		return acc;
	}

	private static LoweredFrontier lowerRecursivePredicate(String pred, List<ParsedRule> predRules, ScmEmitCtx ctx) {
		List<ParsedRule> baseRules = new ArrayList<>();
		List<ParsedRule> recRules = new ArrayList<>();
		for (ParsedRule r : predRules) {
			boolean refsSelf = false;
			for (ParsedAtom a : r.body()) {
				if (a.predicate().equals(pred)) {
					refsSelf = true;
					break;
				}
			}
			if (refsSelf) {
				recRules.add(r);
			} else {
				baseRules.add(r);
			}
		}
		if (baseRules.isEmpty() || recRules.isEmpty()) {
			throw new UnsupportedOperationException(
					"Recursive predicate '" + pred + "' requires both base and recursive rules");
		}

		// Validate recursive rules: linear transitive closure over a single relation &
		// direction, tracking left-recursive vs right-recursive composition order
		String recRel = null;
		String recDir = null;
		Boolean isRightRecursive = null;
		for (ParsedRule rr : recRules) {
			if (!rr.comparisons().isEmpty() || rr.headArgs().size() != 2 || rr.body().size() != 2) {
				throw new UnsupportedOperationException("Unsupported recursive Datalog rule shape for '" + pred + "'");
			}
			ParsedAtom a0 = rr.body().get(0);
			ParsedAtom a1 = rr.body().get(1);
			if (a0.negated() || a1.negated()) {
				throw new UnsupportedOperationException(
						"Negation inside recursive rule for '" + pred + "' is not supported");
			}
			ParsedAtom selfAtom;
			ParsedAtom stepAtom;
			if (a0.predicate().equals(pred) && !a1.predicate().equals(pred)) {
				selfAtom = a0;
				stepAtom = a1;
			} else if (a1.predicate().equals(pred) && !a0.predicate().equals(pred)) {
				selfAtom = a1;
				stepAtom = a0;
			} else {
				throw new UnsupportedOperationException(
						"Non-linear recursive Datalog rule for '" + pred + "' is not supported");
			}
			if (selfAtom.args().size() != 2 || stepAtom.args().size() != 2) {
				throw new UnsupportedOperationException("Recursive rule for '" + pred + "' requires binary predicates");
			}
			String hSrc = rr.headArgs().get(0);
			String hTgt = rr.headArgs().get(1);
			String sA = selfAtom.args().get(0);
			String sB = selfAtom.args().get(1);
			String eA = stepAtom.args().get(0);
			String eB = stepAtom.args().get(1);
			ExprLowerer.validateIdentifier(hSrc, "variable");
			ExprLowerer.validateIdentifier(hTgt, "variable");
			ExprLowerer.validateIdentifier(sA, "variable");
			ExprLowerer.validateIdentifier(sB, "variable");
			ExprLowerer.validateIdentifier(eA, "variable");
			ExprLowerer.validateIdentifier(eB, "variable");

			ResolvedRelation stepResolved = resolveRelation(stepAtom.predicate(), ctx.snapshot);
			if (stepResolved == null) {
				throw new IllegalArgumentException("Required relation '" + stepAtom.predicate()
						+ "' not found in snapshot for recursive rule '" + pred + "'");
			}
			boolean atomRev = isAtomReversed(stepAtom, stepResolved);

			boolean stepRev;
			boolean ruleRightRec;
			// Left-recursive: head(X, Z) :- pred(X, Y), rel(Y, Z) [or rel(Z, Y) for :rev]
			if (sA.equals(hSrc) && !sB.equals(hSrc) && !sB.equals(hTgt)) {
				ruleRightRec = false;
				String mid = sB;
				if (eA.equals(mid) && eB.equals(hTgt)) {
					stepRev = atomRev;
				} else if (eB.equals(mid) && eA.equals(hTgt)) {
					stepRev = !atomRev;
				} else {
					throw new UnsupportedOperationException(
							"Recursive rule for '" + pred + "' does not form a linear transitive chain");
				}
			} else if (sB.equals(hTgt) && !sA.equals(hSrc) && !sA.equals(hTgt)) {
				// Right-recursive: head(X, Z) :- rel(X, Y), pred(Y, Z) [or rel(Y, X) for :rev]
				ruleRightRec = true;
				String mid = sA;
				if (eA.equals(hSrc) && eB.equals(mid)) {
					stepRev = atomRev;
				} else if (eB.equals(hSrc) && eA.equals(mid)) {
					stepRev = !atomRev;
				} else {
					throw new UnsupportedOperationException(
							"Recursive rule for '" + pred + "' does not form a linear transitive chain");
				}
			} else {
				throw new UnsupportedOperationException(
						"Recursive rule for '" + pred + "' does not form a linear transitive chain");
			}

			String matchedRel = stepResolved.name();
			String dir = stepRev ? ":rev" : ":fwd";
			if (recRel == null) {
				recRel = matchedRel;
				recDir = dir;
				isRightRecursive = ruleRightRec;
			} else if (!recRel.equals(matchedRel) || !recDir.equals(dir)) {
				throw new UnsupportedOperationException(
						"Recursive predicate '" + pred + "' with multiple distinct relations is not supported");
			} else if (isRightRecursive != ruleRightRec) {
				throw new UnsupportedOperationException(
						"Mixed left- and right-recursive rules for '" + pred + "' are not supported");
			}
		}

		// Fast path: single base rule `pred(X, Y) :- rel(X, Y)` matching exact same rel
		// & dir -> :transitive+
		if (baseRules.size() == 1) {
			ParsedRule base = baseRules.get(0);
			if (base.comparisons().isEmpty() && base.body().size() == 1 && !base.body().get(0).negated()
					&& base.headArgs().size() == 2 && base.body().get(0).args().size() == 2) {
				String h0 = base.headArgs().get(0);
				String h1 = base.headArgs().get(1);
				if (parseLongOpt(h0).isEmpty() && parseLongOpt(h1).isEmpty()) {
					ParsedAtom bAtom = base.body().get(0);
					ResolvedRelation bResolved = resolveRelation(bAtom.predicate(), ctx.snapshot);
					if (bResolved != null && recRel.equals(bResolved.name())) {
						boolean bAtomRev = isAtomReversed(bAtom, bResolved);
						String b0 = bAtom.args().get(0);
						String b1 = bAtom.args().get(1);
						String bDir = null;
						if (b0.equals(h0) && b1.equals(h1)) {
							bDir = bAtomRev ? ":rev" : ":fwd";
						} else if (b1.equals(h0) && b0.equals(h1)) {
							bDir = bAtomRev ? ":fwd" : ":rev";
						}
						if (recDir.equals(bDir)) {
							String startDom = ":rev".equals(recDir)
									? resolveRelTgtDom(recRel, ctx.snapshot)
									: resolveRelSrcDom(recRel, ctx.snapshot);
							String outDom = ":rev".equals(recDir)
									? resolveRelSrcDom(recRel, ctx.snapshot)
									: resolveRelTgtDom(recRel, ctx.snapshot);
							String srcF = emitStartFrontier(ctx, startDom, null).varName();
							String res = ctx.bind("tc",
									"(walk " + recDir + " " + q(recRel) + " " + srcF + " :transitive+)");
							return new LoweredFrontier(res, outDom);
						}
					}
				}
			}
		}

		String recStartDom = ":rev".equals(recDir)
				? resolveRelTgtDom(recRel, ctx.snapshot)
				: resolveRelSrcDom(recRel, ctx.snapshot);
		String recOutDom = ":rev".equals(recDir)
				? resolveRelSrcDom(recRel, ctx.snapshot)
				: resolveRelTgtDom(recRel, ctx.snapshot);

		if (Boolean.TRUE.equals(isRightRecursive)) {
			// Right-recursive: rel* o base -> walk recRel :transitive* BEFORE feeding into
			// baseRules
			if (!recStartDom.equals(recOutDom)) {
				throw new UnsupportedOperationException(
						"Right-recursive rule '" + pred + "' requires endo-domain relation '" + recRel + "'");
			}
			String seedF = emitStartFrontier(ctx, recStartDom, null).varName();
			String preF = ctx.bind("tc_pre", "(walk " + recDir + " " + q(recRel) + " " + seedF + " :transitive*)");
			return lowerNonRecursivePredicate(pred + "_base", baseRules, ctx, new LoweredFrontier(preF, recOutDom));
		}

		// Left-recursive: base o rel* -> lower baseRules first, then walk recRel
		// :transitive*
		LoweredFrontier baseF = lowerNonRecursivePredicate(pred + "_base", baseRules, ctx, null);
		if (!baseF.domainName().equals(recStartDom)) {
			throw new IllegalArgumentException("DOMAIN_MISMATCH: recursive step '" + recRel
					+ "' expects source domain '" + recStartDom + "', got '" + baseF.domainName() + "'");
		}
		if (!recStartDom.equals(recOutDom)) {
			throw new UnsupportedOperationException(
					"Left-recursive rule '" + pred + "' requires endo-domain relation '" + recRel + "'");
		}
		String res = ctx.bind("tc", "(walk " + recDir + " " + q(recRel) + " " + baseF.varName() + " :transitive*)");
		return new LoweredFrontier(res, recOutDom);
	}

	private static LoweredFrontier lowerSingleRule(ParsedRule rule, ScmEmitCtx ctx, LoweredFrontier overrideStart) {
		int headArity = rule.headArgs().size();
		if (headArity < 1 || headArity > 2) {
			throw new UnsupportedOperationException("UNSUPPORTED_DATALOG_FRAGMENT: Unsupported Datalog head arity "
					+ headArity + " for '" + rule.headPredicate() + "'");
		}
		for (String ha : rule.headArgs()) {
			if (parseLongOpt(ha).isEmpty()) {
				ExprLowerer.validateIdentifier(ha, "variable");
			}
		}
		List<ParsedAtom> posAtoms = new ArrayList<>();
		List<ParsedAtom> negAtoms = new ArrayList<>();
		for (ParsedAtom a : rule.body()) {
			if (a.negated()) {
				negAtoms.add(a);
			} else {
				posAtoms.add(a);
			}
		}
		if (posAtoms.isEmpty()) {
			throw new UnsupportedOperationException(
					"Datalog rule '" + rule.headPredicate() + "' has no positive body atoms");
		}

		// Classify positive atoms
		List<ParsedAtom> edgeAtoms = new ArrayList<>();
		List<ParsedAtom> domainAtoms = new ArrayList<>();
		List<ParsedAtom> idbAtoms = new ArrayList<>();
		for (ParsedAtom a : posAtoms) {
			if (resolveRelation(a.predicate(), ctx.snapshot) != null) {
				if (a.args().size() < 2 || a.args().size() > 3) {
					throw new UnsupportedOperationException(
							"Edge relation atom '" + a.predicate() + "' must have 2 or 3 arguments");
				}
				edgeAtoms.add(a);
			} else if (ctx.idbFrontiers.containsKey(a.predicate())) {
				idbAtoms.add(a);
			} else if (findMatchingDomain(a.predicate(), ctx.snapshot) != null) {
				if (a.args().size() < 1 || a.args().size() > 2) {
					throw new UnsupportedOperationException(
							"Domain atom '" + a.predicate() + "' must have 1 or 2 arguments");
				}
				domainAtoms.add(a);
			} else {
				throw new IllegalArgumentException(
						"Unknown Datalog predicate '" + a.predicate() + "' (not a relation, domain, or defined rule)");
			}
		}

		// Pure node-domain rule (no edge hops, e.g. `rich(X) :- account(X, Bal), Bal >=
		// 1000.00d.`)
		if (edgeAtoms.isEmpty()) {
			if (overrideStart != null) {
				throw new UnsupportedOperationException("Node-only base rule in right-recursive predicate '"
						+ rule.headPredicate() + "' is not supported");
			}
			return lowerNodeOnlyRule(rule, domainAtoms, idbAtoms, negAtoms, ctx);
		}
		if (overrideStart != null && headArity != 2) {
			throw new UnsupportedOperationException(
					"Base rule of right-recursive predicate '" + rule.headPredicate() + "' must have binary head");
		}

		// Edge / multi-hop chain rule
		String startVar;
		String targetVar;
		if (headArity == 2) {
			startVar = rule.headArgs().get(0);
			targetVar = rule.headArgs().get(1);
		} else {
			targetVar = rule.headArgs().get(0);
			startVar = inferUnaryHeadStartVar(edgeAtoms, domainAtoms, idbAtoms, targetVar, rule.headPredicate());
		}

		List<ParsedAtom> remEdges = new ArrayList<>(edgeAtoms);
		List<ParsedAtom> remDom = new ArrayList<>(domainAtoms);
		List<ParsedAtom> remIdb = new ArrayList<>(idbAtoms);
		List<ParsedComparison> remCmps = new ArrayList<>(rule.comparisons());

		String curVar = startVar;
		String curF = null;
		String curDom = null;
		String startF = null;
		String startDom = null;
		boolean startIsSingleton = false;

		// If the rule begins by chaining through a previously-lowered or SCC IDB
		// predicate (e.g., even(X, Z) :- odd(X, Y), NEXT(Y, Z)), seed curF/curVar
		// from that IDB frontier before stepping through remEdges.
		for (int i = 0; i < remIdb.size(); i++) {
			ParsedAtom ia = remIdb.get(i);
			LoweredFrontier lf = ctx.idbFrontiers.get(ia.predicate());
			if (lf != null && ia.args().size() == 2 && ia.args().get(0).equals(curVar)) {
				remIdb.remove(i);
				curF = lf.varName();
				curDom = lf.domainName();
				curVar = ia.args().get(1);
				break;
			}
		}

		while (!remEdges.isEmpty()) {
			// Find the unique edge atom connected to curVar
			int matchIdx = -1;
			boolean reverseHop = false;
			for (int i = 0; i < remEdges.size(); i++) {
				ParsedAtom ea = remEdges.get(i);
				String a0 = ea.args().get(0);
				String a1 = ea.args().get(1);
				if (a0.equals(curVar) && a1.equals(curVar)) {
					throw new UnsupportedOperationException("Self-join '" + ea.predicate() + "(" + curVar + ", "
							+ curVar + ")' is not supported in ImpScm v0.11");
				}
				if (a0.equals(curVar) || a1.equals(curVar)) {
					if (matchIdx >= 0) {
						throw new UnsupportedOperationException("Branching multi-atom join at variable '" + curVar
								+ "' in rule '" + rule.headPredicate() + "' is not supported in ImpScm v0.11");
					}
					matchIdx = i;
					reverseHop = a1.equals(curVar);
				}
			}
			if (matchIdx < 0) {
				throw new UnsupportedOperationException("Disconnected multi-atom join in rule '" + rule.headPredicate()
						+ "' (cannot chain from '" + curVar + "')");
			}

			ParsedAtom hop = remEdges.remove(matchIdx);
			ResolvedRelation resolvedRel = resolveRelation(hop.predicate(), ctx.snapshot);
			String rel = resolvedRel.name();
			boolean effectiveRev = reverseHop ^ isAtomReversed(hop, resolvedRel);
			String dir = effectiveRev ? ":rev" : ":fwd";
			String hopSrcDom = effectiveRev ? resolveRelTgtDom(rel, ctx.snapshot) : resolveRelSrcDom(rel, ctx.snapshot);
			String hopTgtDom = effectiveRev ? resolveRelSrcDom(rel, ctx.snapshot) : resolveRelTgtDom(rel, ctx.snapshot);
			String nextVar = reverseHop ? hop.args().get(0) : hop.args().get(1);

			if (parseLongOpt(curVar).isEmpty()) {
				ExprLowerer.validateIdentifier(curVar, "variable");
			}
			if (parseLongOpt(nextVar).isEmpty()) {
				ExprLowerer.validateIdentifier(nextVar, "variable");
			}

			boolean isFirstHop = (curF == null);
			if (isFirstHop) {
				if (overrideStart != null) {
					if (parseLongOpt(curVar).isPresent()) {
						throw new UnsupportedOperationException(
								"Constant start node '" + curVar + "' in base rule of right-recursive predicate");
					}
					if (!overrideStart.domainName().equals(hopSrcDom)) {
						throw new IllegalArgumentException(
								"DOMAIN_MISMATCH: base rule hop '" + rel + "' expects source domain '" + hopSrcDom
										+ "', got '" + overrideStart.domainName() + "'");
					}
					curDom = overrideStart.domainName();
					curF = overrideStart.varName();
					startIsSingleton = false;
				} else {
					curDom = hopSrcDom;
					Long constSeed = parseLongOpt(curVar).orElse(null);
					if (constSeed != null && constSeed < 0) {
						throw new IllegalArgumentException(
								"PARSE_ERROR: node ID constant must be non-negative: " + constSeed);
					}
					StartFrontierInfo startInfo = emitStartFrontier(ctx, curDom, constSeed);
					curF = startInfo.varName();
					startIsSingleton = startInfo.singleton();
				}
				startDom = curDom;
			} else if (!curDom.equals(hopSrcDom)) {
				throw new IllegalArgumentException("DOMAIN_MISMATCH: hop '" + rel + "' expects source domain '"
						+ hopSrcDom + "', got '" + curDom + "'");
			}

			// Apply any domain/IDB filters on curVar before traversing this hop
			curF = applyVarConstraints(curVar, curDom, curF, remDom, remIdb, remCmps, ctx);
			// Capture startF AFTER start-variable constraints so negated walks apply them
			// too
			if (isFirstHop) {
				startF = curF;
			}

			// Edge attribute comparisons on this hop (if 3-arg edge atom)
			String edgeAttrVar = hop.args().size() >= 3 ? hop.args().get(2) : null;
			if (edgeAttrVar != null) {
				ExprLowerer.validateIdentifier(edgeAttrVar, "attribute variable");
			}
			List<ParsedComparison> hopCmps = extractComparisonsReferencing(remCmps, edgeAttrVar);
			if (hopCmps.isEmpty()) {
				curF = ctx.bind("w", "(walk " + dir + " " + q(rel) + " " + curF + ")");
			} else {
				String edgeAttrName = resolveEdgeAttrName(rel, edgeAttrVar, ctx.snapshot);
				int[] edgeDecPS = lookupEdgeDecimalPS(ctx.snapshot, rel, edgeAttrName);
				if (edgeDecPS != null) {
					for (ParsedComparison cmp : hopCmps) {
						inferParamFromComparison(cmp, edgeAttrVar, edgeDecPS, ctx.paramDecls);
					}
				}
				String whereExpr = lowerEdgeComparisons(hopCmps, edgeAttrVar, edgeAttrName, edgeDecPS, ctx);
				String outF = ctx.bind("out", "(seed " + q(hopTgtDom) + ")");
				String streamSrc = parseLongOpt(curVar).isPresent() ? "__s" : curVar;
				String streamTgt = parseLongOpt(nextVar).isPresent() ? "__t" : nextVar;
				curF = ctx.bind("es",
						"(edge-stream " + dir + " " + q(rel) + " " + curF + " (lambda (" + streamSrc + " " + streamTgt
								+ " __e) (where " + whereExpr + ") (yield-frontier " + outF + " " + streamTgt + ")))");
			}

			// Intersect constant target IDs (e.g. TRANSFER(X, 42)) so they are never
			// silently dropped
			Optional<Long> constTgt = parseLongOpt(nextVar);
			if (constTgt.isPresent()) {
				long tgtId = constTgt.get();
				if (tgtId < 0) {
					throw new IllegalArgumentException("PARSE_ERROR: node ID constant must be non-negative: " + tgtId);
				}
				String constTgtF = ctx.bind("ctgt", "(seed " + q(hopTgtDom) + " " + tgtId + ")");
				curF = ctx.bind("isect", "(set-intersect " + curF + " " + constTgtF + ")");
			}

			curVar = nextVar;
			curDom = hopTgtDom;
		}

		// Verify chain reached targetVar
		if (!curVar.equals(targetVar)) {
			throw new UnsupportedOperationException("Datalog rule '" + rule.headPredicate() + "' head target variable '"
					+ targetVar + "' does not match chain endpoint '" + curVar + "'");
		}

		// Apply any remaining domain/IDB filters attached to targetVar
		curF = applyVarConstraints(curVar, curDom, curF, remDom, remIdb, remCmps, ctx);

		// Reject any unconsumed atoms or comparisons (NEVER silently drop!)
		if (!remDom.isEmpty() || !remIdb.isEmpty() || !remCmps.isEmpty()) {
			throw new UnsupportedOperationException("Unlowerable body terms in Datalog rule '" + rule.headPredicate()
					+ "' (unconsumed atoms/comparisons)");
		}

		// Apply stratified negation via set-diff
		for (ParsedAtom neg : negAtoms) {
			curF = applyNegatedAtom(neg, startVar, curVar, startF, startDom, startIsSingleton, curF, curDom, ctx);
		}

		return new LoweredFrontier(curF, curDom);
	}

	private static LoweredFrontier lowerNodeOnlyRule(ParsedRule rule, List<ParsedAtom> domainAtoms,
			List<ParsedAtom> idbAtoms, List<ParsedAtom> negAtoms, ScmEmitCtx ctx) {
		if (rule.headArgs().size() != 1) {
			throw new UnsupportedOperationException(
					"Node-only Datalog rule '" + rule.headPredicate() + "' must have unary head");
		}
		String targetVar = rule.headArgs().get(0);
		ExprLowerer.validateIdentifier(targetVar, "variable");
		List<ParsedAtom> remDom = new ArrayList<>(domainAtoms);
		List<ParsedAtom> remIdb = new ArrayList<>(idbAtoms);
		List<ParsedComparison> remCmps = new ArrayList<>(rule.comparisons());

		String curDom;
		String curF;
		boolean startIsSingleton = false;
		if (!remDom.isEmpty()) {
			ParsedAtom primary = remDom.get(0);
			if (!primary.args().get(0).equals(targetVar)) {
				throw new UnsupportedOperationException("Domain atom variable '" + primary.args().get(0)
						+ "' does not match head variable '" + targetVar + "'");
			}
			curDom = findMatchingDomain(primary.predicate(), ctx.snapshot);
			StartFrontierInfo startInfo = emitStartFrontier(ctx, curDom, null);
			curF = startInfo.varName();
			startIsSingleton = startInfo.singleton();
		} else if (!remIdb.isEmpty()) {
			ParsedAtom firstIdb = remIdb.remove(0);
			if (firstIdb.args().size() != 1 || !firstIdb.args().get(0).equals(targetVar)) {
				throw new UnsupportedOperationException(
						"Unsupported IDB atom '" + firstIdb.predicate() + "' in node-only rule");
			}
			LoweredFrontier lf = ctx.idbFrontiers.get(firstIdb.predicate());
			curDom = lf.domainName();
			curF = lf.varName();
		} else {
			throw new UnsupportedOperationException("Rule '" + rule.headPredicate() + "' has no anchor atom");
		}

		curF = applyVarConstraints(targetVar, curDom, curF, remDom, remIdb, remCmps, ctx);
		if (!remDom.isEmpty() || !remIdb.isEmpty() || !remCmps.isEmpty()) {
			throw new UnsupportedOperationException(
					"Unlowerable body terms in node-only Datalog rule '" + rule.headPredicate() + "'");
		}
		for (ParsedAtom neg : negAtoms) {
			curF = applyNegatedAtom(neg, targetVar, targetVar, curF, curDom, startIsSingleton, curF, curDom, ctx);
		}
		return new LoweredFrontier(curF, curDom);
	}

	private static String inferUnaryHeadStartVar(List<ParsedAtom> edgeAtoms, List<ParsedAtom> domainAtoms,
			List<ParsedAtom> idbAtoms, String targetVar, String headPred) {
		// Walk backward from targetVar through edgeAtoms to find the unique chain start
		Set<String> deg1 = new LinkedHashSet<>();
		Map<String, Integer> counts = new LinkedHashMap<>();
		for (ParsedAtom ea : edgeAtoms) {
			String a0 = ea.args().get(0);
			String a1 = ea.args().get(1);
			counts.merge(a0, 1, Integer::sum);
			counts.merge(a1, 1, Integer::sum);
		}
		for (Map.Entry<String, Integer> e : counts.entrySet()) {
			if (e.getValue() == 1 && !e.getKey().equals(targetVar)) {
				deg1.add(e.getKey());
			}
		}
		if (deg1.size() == 1) {
			return deg1.iterator().next();
		}
		throw new UnsupportedOperationException(
				"Cannot determine unique chain start variable for unary head rule '" + headPred + "'");
	}

	private static String applyVarConstraints(String var, String dom, String curF, List<ParsedAtom> remDom,
			List<ParsedAtom> remIdb, List<ParsedComparison> remCmps, ScmEmitCtx ctx) {
		// Apply domain atoms attached to var
		for (int i = 0; i < remDom.size();) {
			ParsedAtom da = remDom.get(i);
			if (!da.args().get(0).equals(var)) {
				i++;
				continue;
			}
			remDom.remove(i);
			String dName = findMatchingDomain(da.predicate(), ctx.snapshot);
			if (!dom.equals(dName)) {
				throw new IllegalArgumentException("DOMAIN_MISMATCH: atom '" + da.predicate() + "(" + var
						+ ")' expects '" + dName + "', got '" + dom + "'");
			}
			String attrVar = da.args().size() >= 2 ? da.args().get(1) : null;
			if (attrVar != null) {
				ExprLowerer.validateIdentifier(attrVar, "attribute variable");
				String nodeAttrName = resolveNodeAttrName(dom, attrVar, ctx.snapshot);
				List<ParsedComparison> attrCmps = extractComparisonsReferencing(remCmps, attrVar);
				int[] decPS = lookupNodeDecimalPS(ctx.snapshot, dom, nodeAttrName);
				if (decPS != null) {
					for (ParsedComparison cmp : attrCmps) {
						inferParamFromComparison(cmp, attrVar, decPS, ctx.paramDecls);
					}
				}
				if (!attrCmps.isEmpty()) {
					ExprLowerer.validateIdentifier(var, "variable");
					for (ParsedComparison cmp : attrCmps) {
						String lowered = ExprLowerer.lowerExpr(cmp.lhs() + " " + cmp.op() + " " + cmp.rhs(), id -> {
							if (id.equals(attrVar)) {
								return "(attr " + var + " " + q(nodeAttrName) + ")";
							}
							ExprLowerer.validateIdentifier(id, "variable");
							return id;
						}, (v, m) -> {
							ExprLowerer.validateIdentifier(v, "variable");
							return "(attr " + v + " " + q(m) + ")";
						});
						curF = ctx.bind("f", "(node-filter " + curF + " (lambda (" + var + ") " + lowered + "))");
					}
				}
			}
		}

		// Apply unary IDB atoms attached to var
		for (int i = 0; i < remIdb.size();) {
			ParsedAtom ia = remIdb.get(i);
			if (ia.args().size() == 1 && ia.args().get(0).equals(var)) {
				remIdb.remove(i);
				LoweredFrontier lf = ctx.idbFrontiers.get(ia.predicate());
				if (!dom.equals(lf.domainName())) {
					throw new IllegalArgumentException("DOMAIN_MISMATCH: IDB '" + ia.predicate() + "' has domain '"
							+ lf.domainName() + "', expected '" + dom + "'");
				}
				curF = ctx.bind("isect", "(set-intersect " + curF + " " + lf.varName() + ")");
			} else {
				i++;
			}
		}
		return curF;
	}

	private static String applyNegatedAtom(ParsedAtom neg, String startVar, String curVar, String startF,
			String startDom, boolean startIsSingleton, String curF, String curDom, ScmEmitCtx ctx) {
		String pred = neg.predicate();
		if (neg.args().size() == 1 && neg.args().get(0).equals(curVar)) {
			if (ctx.idbFrontiers.containsKey(pred)) {
				LoweredFrontier lf = ctx.idbFrontiers.get(pred);
				if (!curDom.equals(lf.domainName())) {
					throw new IllegalArgumentException("DOMAIN_MISMATCH: negated IDB '" + pred + "' has domain '"
							+ lf.domainName() + "', expected '" + curDom + "'");
				}
				return ctx.bind("diff", "(set-diff " + curF + " " + lf.varName() + ")");
			}
			if ((pred.equalsIgnoreCase("denied") || pred.equalsIgnoreCase("deny")) && !ctx.denyNodes.isEmpty()) {
				StringBuilder sb = new StringBuilder("(seed ").append(q(curDom));
				for (long id : ctx.denyNodes) {
					sb.append(' ').append(id);
				}
				sb.append(')');
				String denyF = ctx.bind("deny", sb.toString());
				return ctx.bind("diff", "(set-diff " + curF + " " + denyF + ")");
			}
			String negDom = findMatchingDomain(pred, ctx.snapshot);
			if (negDom != null && negDom.equals(curDom)) {
				String allF = ctx.bind("negdom", "(domain-all " + q(negDom) + ")");
				return ctx.bind("diff", "(set-diff " + curF + " " + allF + ")");
			}
			throw new UnsupportedOperationException(
					"Unsupported negated unary predicate '!" + pred + "(" + neg.args().get(0) + ")'");
		}
		if (neg.args().size() == 2) {
			String a0 = neg.args().get(0);
			String a1 = neg.args().get(1);
			ResolvedRelation negRel = resolveRelation(pred, ctx.snapshot);
			if (negRel != null) {
				boolean negAtomRev = isAtomReversed(neg, negRel);
				String dir = null;
				if (a0.equals(startVar) && a1.equals(curVar)) {
					dir = negAtomRev ? ":rev" : ":fwd";
				} else if (a1.equals(startVar) && a0.equals(curVar)) {
					dir = negAtomRev ? ":fwd" : ":rev";
				}
				if (dir != null) {
					if (!startIsSingleton) {
						throw new UnsupportedOperationException(
								"Binary negation over non-singleton frontier is not supported");
					}
					String negSrcDom = ":rev".equals(dir)
							? resolveRelTgtDom(negRel.name(), ctx.snapshot)
							: resolveRelSrcDom(negRel.name(), ctx.snapshot);
					String negTgtDom = ":rev".equals(dir)
							? resolveRelSrcDom(negRel.name(), ctx.snapshot)
							: resolveRelTgtDom(negRel.name(), ctx.snapshot);
					if (!startDom.equals(negSrcDom) || !curDom.equals(negTgtDom)) {
						throw new IllegalArgumentException(
								"DOMAIN_MISMATCH: negated relation '" + negRel.name() + "' maps '" + negSrcDom
										+ "' -> '" + negTgtDom + "', expected '" + startDom + "' -> '" + curDom + "'");
					}
					String negF = ctx.bind("negw", "(walk " + dir + " " + q(negRel.name()) + " " + startF + ")");
					return ctx.bind("diff", "(set-diff " + curF + " " + negF + ")");
				}
			}
			if (ctx.idbFrontiers.containsKey(pred) && a0.equals(startVar) && a1.equals(curVar)) {
				if (!startIsSingleton) {
					throw new UnsupportedOperationException(
							"Binary negation over non-singleton frontier is not supported");
				}
				LoweredFrontier lf = ctx.idbFrontiers.get(pred);
				if (!curDom.equals(lf.domainName())) {
					throw new IllegalArgumentException("DOMAIN_MISMATCH: negated IDB '" + pred + "' has domain '"
							+ lf.domainName() + "', expected '" + curDom + "'");
				}
				return ctx.bind("diff", "(set-diff " + curF + " " + lf.varName() + ")");
			}
		}
		throw new UnsupportedOperationException(
				"Unsupported negated Datalog atom '!" + pred + "(" + String.join(", ", neg.args()) + ")'");
	}

	private static StartFrontierInfo emitStartFrontier(ScmEmitCtx ctx, String dom, Long constSeed) {
		if (constSeed != null) {
			return new StartFrontierInfo(ctx.bind("src", "(seed " + q(dom) + " " + constSeed + ")"), true);
		}
		if (!ctx.seeds.isEmpty()) {
			StringBuilder sb = new StringBuilder("(seed ").append(q(dom));
			for (long id : ctx.seeds) {
				sb.append(' ').append(id);
			}
			sb.append(')');
			return new StartFrontierInfo(ctx.bind("src", sb.toString()), ctx.seeds.size() == 1);
		}
		if (ctx.nodeOrFrontierHints.containsKey("$seed")) {
			if (ctx.seedDomain != null && !ctx.seedDomain.equals(dom)) {
				throw new IllegalArgumentException("DOMAIN_MISMATCH: $seed cannot bind to conflicting domains '"
						+ ctx.seedDomain + "' and '" + dom + "'");
			}
			ctx.seedDomain = dom;
			String seedHint = ctx.nodeOrFrontierHints.get("$seed");
			if ("FRONTIER".equals(seedHint)) {
				ctx.paramDecls.put("$seed", "(frontier " + q(dom) + ")");
				return new StartFrontierInfo(ctx.bind("src", "$seed"), false);
			}
			ctx.paramDecls.put("$seed", "(id " + q(dom) + ")");
			return new StartFrontierInfo(ctx.bind("src", "(seed " + q(dom) + " $seed)"), true);
		}
		return new StartFrontierInfo(ctx.bind("src", "(domain-all " + q(dom) + ")"), false);
	}

	private static List<ParsedComparison> extractComparisonsReferencing(List<ParsedComparison> remCmps,
			String varName) {
		List<ParsedComparison> matched = new ArrayList<>();
		if (varName == null || varName.isEmpty()) {
			return matched;
		}
		for (int i = 0; i < remCmps.size();) {
			ParsedComparison cmp = remCmps.get(i);
			if (exprContainsIdent(cmp.lhs(), varName) || exprContainsIdent(cmp.rhs(), varName)) {
				matched.add(remCmps.remove(i));
			} else {
				i++;
			}
		}
		return matched;
	}

	private static boolean exprContainsIdent(String expr, String ident) {
		CelAstNode ast = ExprLowerer.parseExpr(expr);
		return astContainsIdent(ast, ident);
	}

	private static boolean astContainsIdent(CelAstNode node, String ident) {
		if (node == null) {
			return false;
		}
		if (node.kind() == CelAstNode.Kind.IDENTIFIER && ident.equals(node.text())) {
			return true;
		}
		for (CelAstNode child : node.children()) {
			if (astContainsIdent(child, ident)) {
				return true;
			}
		}
		return false;
	}

	/**
	 * Compiles an ImpLog Datalog program directly to validated v0.11 bytecode via
	 * {@link ImpScmCompiler}.
	 */
	public static ImpScmCompiler.CompileResult compileToBytecode(String source, ImpulseGraphSnapshot snapshot) {
		return compileToBytecode(source, snapshot, Map.of());
	}

	/**
	 * Compiles an ImpLog Datalog program with explicit parameter types directly to
	 * validated v0.11 bytecode via {@link ImpScmCompiler}.
	 */
	public static ImpScmCompiler.CompileResult compileToBytecode(String source, ImpulseGraphSnapshot snapshot,
			Map<String, String> paramTypes) {
		String scm = lowerToImpScheme(source, snapshot, paramTypes);
		return ImpScmCompiler.compile(scm, snapshot, true);
	}

	private static String lowerEdgeComparisons(List<ParsedComparison> comparisons, String attrVar, String edgeAttrName,
			int[] edgeDecPS, ScmEmitCtx ctx) {
		java.util.function.Function<String, String> identResolver = id -> {
			if (id.equals(attrVar)) {
				return "(edge-attr __e " + q(edgeAttrName) + ")";
			}
			ExprLowerer.validateIdentifier(id, "variable");
			return id;
		};
		java.util.function.BiFunction<String, String, String> memberResolver = (v, m) -> {
			ExprLowerer.validateIdentifier(v, "variable");
			return "(attr " + v + " " + q(m) + ")";
		};
		List<String> parts = new ArrayList<>();
		for (ParsedComparison cmp : comparisons) {
			CelAstNode lhsAst = ExprLowerer.parseExpr(cmp.lhs());
			CelAstNode rhsAst = ExprLowerer.parseExpr(cmp.rhs());
			boolean lhsIsBareAttr = lhsAst.kind() == CelAstNode.Kind.IDENTIFIER && attrVar.equals(lhsAst.text());
			boolean rhsIsBareAttr = rhsAst.kind() == CelAstNode.Kind.IDENTIFIER && attrVar.equals(rhsAst.text());

			String lhsScm;
			if (edgeDecPS != null && rhsIsBareAttr && isPureIntegerLiteral(lhsAst)) {
				String intScm = ExprLowerer.toImpScheme(lhsAst, identResolver, memberResolver);
				lhsScm = ctx.bind("ek", "(cast " + intScm + " (decimal 18 " + edgeDecPS[1] + "))");
			} else {
				CelAstNode hoistedLhs = hoistMorselConstants(lhsAst, attrVar, ctx);
				lhsScm = ExprLowerer.toImpScheme(hoistedLhs, identResolver, memberResolver);
			}

			String rhsScm;
			if (edgeDecPS != null && lhsIsBareAttr && isPureIntegerLiteral(rhsAst)) {
				String intScm = ExprLowerer.toImpScheme(rhsAst, identResolver, memberResolver);
				rhsScm = ctx.bind("ek", "(cast " + intScm + " (decimal 18 " + edgeDecPS[1] + "))");
			} else {
				CelAstNode hoistedRhs = hoistMorselConstants(rhsAst, attrVar, ctx);
				rhsScm = ExprLowerer.toImpScheme(hoistedRhs, identResolver, memberResolver);
			}

			String scmOp = switch (cmp.op()) {
				case "==" -> "=";
				case "<>" -> "!=";
				default -> cmp.op();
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

	private static boolean isPureIntegerLiteral(CelAstNode node) {
		if (node == null) {
			return false;
		}
		if (node.kind() == CelAstNode.Kind.LITERAL_INT) {
			return true;
		}
		return node.kind() == CelAstNode.Kind.UNARY_OP && "-".equals(node.text()) && node.children().size() == 1
				&& node.children().get(0).kind() == CelAstNode.Kind.LITERAL_INT;
	}

	private static boolean astContainsEdgeOrNodeAttr(CelAstNode node, String attrVar) {
		if (node == null) {
			return false;
		}
		if (node.kind() == CelAstNode.Kind.IDENTIFIER && attrVar.equals(node.text())) {
			return true;
		}
		if (node.kind() == CelAstNode.Kind.MEMBER_ACCESS) {
			return true;
		}
		for (CelAstNode child : node.children()) {
			if (astContainsEdgeOrNodeAttr(child, attrVar)) {
				return true;
			}
		}
		return false;
	}

	private static CelAstNode hoistMorselConstants(CelAstNode node, String attrVar, ScmEmitCtx ctx) {
		if (!astContainsEdgeOrNodeAttr(node, attrVar)) {
			if (node.kind() == CelAstNode.Kind.PARAMETER_REF) {
				ExprLowerer.validateParamName(node.text());
				return node;
			}
			String lowered = ExprLowerer.toImpScheme(node, id -> {
				ExprLowerer.validateIdentifier(id, "variable");
				return id;
			}, (v, m) -> {
				ExprLowerer.validateIdentifier(v, "variable");
				return "(attr " + v + " " + q(m) + ")";
			});
			return CelAstNode.makeIdent(ctx.bind("ek", lowered));
		}
		return switch (node.kind()) {
			case UNARY_OP ->
				CelAstNode.makeUnary(node.text(), hoistMorselConstants(node.children().get(0), attrVar, ctx));
			case BINARY_OP ->
				CelAstNode.makeBinary(node.text(), hoistMorselConstants(node.children().get(0), attrVar, ctx),
						hoistMorselConstants(node.children().get(1), attrVar, ctx));
			case TERNARY_OP -> CelAstNode.makeTernary(hoistMorselConstants(node.children().get(0), attrVar, ctx),
					hoistMorselConstants(node.children().get(1), attrVar, ctx),
					hoistMorselConstants(node.children().get(2), attrVar, ctx));
			case FUNCTION_CALL -> {
				List<CelAstNode> children = node.children();
				List<CelAstNode> hoistedArgs = new ArrayList<>(children.size());
				boolean isCastDecimal = "cast_decimal".equalsIgnoreCase(node.text()) && children.size() == 3;
				for (int i = 0; i < children.size(); i++) {
					if (isCastDecimal && i > 0) {
						hoistedArgs.add(children.get(i));
					} else {
						hoistedArgs.add(hoistMorselConstants(children.get(i), attrVar, ctx));
					}
				}
				yield CelAstNode.makeCall(node.text(), hoistedArgs);
			}
			default -> node;
		};
	}

	private static void inferParamFromComparison(ParsedComparison cmp, String attrVar, int[] decPS,
			Map<String, String> paramDecls) {
		String decType = "(decimal " + decPS[0] + " " + decPS[1] + ")";
		CelAstNode lhsAst = ExprLowerer.parseExpr(cmp.lhs());
		CelAstNode rhsAst = ExprLowerer.parseExpr(cmp.rhs());
		if (lhsAst.kind() == CelAstNode.Kind.IDENTIFIER && attrVar.equals(lhsAst.text())) {
			Set<String> params = new LinkedHashSet<>();
			collectParamRefs(rhsAst, params);
			for (String p : params) {
				paramDecls.putIfAbsent(p, decType);
			}
		} else if (rhsAst.kind() == CelAstNode.Kind.IDENTIFIER && attrVar.equals(rhsAst.text())) {
			Set<String> params = new LinkedHashSet<>();
			collectParamRefs(lhsAst, params);
			for (String p : params) {
				paramDecls.putIfAbsent(p, decType);
			}
		}
	}

	private static void collectParamRefs(CelAstNode node, Set<String> out) {
		if (node == null) {
			return;
		}
		if (node.kind() == CelAstNode.Kind.PARAMETER_REF) {
			out.add(ExprLowerer.validateParamName(node.text()));
			return;
		}
		for (CelAstNode child : node.children()) {
			collectParamRefs(child, out);
		}
	}

	private static ResolvedRelation resolveRelation(String predName, ImpulseGraphSnapshot snapshot) {
		if (snapshot == null || snapshot.getRelationNames() == null || predName == null) {
			return null;
		}
		for (String rel : snapshot.getRelationNames()) {
			if (rel.equalsIgnoreCase(predName)) {
				return new ResolvedRelation(rel, false);
			}
		}
		if (predName.length() > 4 && predName.regionMatches(true, predName.length() - 4, "_rev", 0, 4)) {
			String base = predName.substring(0, predName.length() - 4);
			for (String rel : snapshot.getRelationNames()) {
				if (rel.equalsIgnoreCase(base)) {
					return new ResolvedRelation(rel, true);
				}
			}
		}
		return null;
	}

	private static boolean isAtomReversed(ParsedAtom atom, ResolvedRelation resolved) {
		if (resolved.strippedRevSuffix()) {
			return true;
		}
		if (atom.predicate().length() > 4
				&& atom.predicate().regionMatches(true, atom.predicate().length() - 4, "_rev", 0, 4)) {
			// Literal relation named "*_rev" exists verbatim in snapshot -> forward on that
			// relation
			return false;
		}
		return atom.reverseDirection();
	}

	/**
	 * Exact case-insensitive domain lookup. Never guesses or falls back to domain
	 * 0.
	 */
	private static String findMatchingDomain(String predName, ImpulseGraphSnapshot snapshot) {
		if (snapshot != null && snapshot.getDomainNames() != null) {
			for (String dom : snapshot.getDomainNames()) {
				if (dom.equalsIgnoreCase(predName)) {
					return dom;
				}
			}
		}
		return null;
	}

	private static String resolveRelSrcDom(String relName, ImpulseGraphSnapshot snapshot) {
		if (snapshot instanceof GraphSnapshot gs) {
			RelationSnapshot rs = gs.getRelationSnapshot(relName);
			if (rs != null) {
				String dn = domainNameById(gs, rs.getSrcDomainId());
				if (dn != null) {
					return dn;
				}
			}
		}
		if (snapshot != null && snapshot.getDomainNames() != null && snapshot.getDomainNames().size() == 1) {
			return snapshot.getDomainNames().iterator().next();
		}
		throw new IllegalArgumentException("Cannot resolve source domain for relation '" + relName + "'");
	}

	private static String resolveRelTgtDom(String relName, ImpulseGraphSnapshot snapshot) {
		if (snapshot instanceof GraphSnapshot gs) {
			RelationSnapshot rs = gs.getRelationSnapshot(relName);
			if (rs != null) {
				String dn = domainNameById(gs, rs.getTgtDomainId());
				if (dn != null) {
					return dn;
				}
			}
		}
		if (snapshot != null && snapshot.getDomainNames() != null && snapshot.getDomainNames().size() == 1) {
			return snapshot.getDomainNames().iterator().next();
		}
		throw new IllegalArgumentException("Cannot resolve target domain for relation '" + relName + "'");
	}

	private static String domainNameById(GraphSnapshot gs, int domId) {
		for (String dn : gs.getDomainNames()) {
			BinarySnapshotLoader.LoadedDomain ld = gs.getDomain(dn);
			if (ld != null && ld.domainId() == domId) {
				return dn;
			}
		}
		return null;
	}

	/**
	 * Resolves an edge attribute name strictly by exact case-insensitive match, or
	 * unambiguously when the relation has exactly one attribute. Never guesses by
	 * variable prefix, DECIMAL type, or index 0 on multi-attribute schemas.
	 */
	private static String resolveEdgeAttrName(String relName, String varHint, ImpulseGraphSnapshot snapshot) {
		if (snapshot != null) {
			RelationSnapshot rs = snapshot.getRelationSnapshot(relName);
			if (rs instanceof org.impulsegraph.storage.csr.RelationSnapshot csrRel) {
				List<BinarySnapshotLoader.LoadedAttribute> attrs = csrRel.getLoadedAttributes();
				for (BinarySnapshotLoader.LoadedAttribute la : attrs) {
					if (la.name().equalsIgnoreCase(varHint)) {
						return la.name();
					}
				}
				if (attrs.size() == 1) {
					return attrs.get(0).name();
				}
				List<String> names = new ArrayList<>();
				for (BinarySnapshotLoader.LoadedAttribute la : attrs) {
					names.add(la.name());
				}
				throw new IllegalArgumentException("Ambiguous or unknown edge attribute '" + varHint + "' on relation '"
						+ relName + "' (available: " + names + ")");
			}
		}
		throw new IllegalArgumentException(
				"Cannot resolve edge attribute '" + varHint + "' on relation '" + relName + "'");
	}

	/**
	 * Resolves a node attribute name strictly by exact case-insensitive match, or
	 * unambiguously when the domain has exactly one attribute. Never guesses by
	 * variable prefix, DECIMAL type, or index 0 on multi-attribute schemas.
	 */
	private static String resolveNodeAttrName(String domName, String varHint, ImpulseGraphSnapshot snapshot) {
		if (snapshot instanceof GraphSnapshot gs) {
			BinarySnapshotLoader.LoadedDomain ld = gs.getDomain(domName);
			if (ld != null) {
				List<BinarySnapshotLoader.LoadedAttribute> attrs = ld.attributes();
				for (BinarySnapshotLoader.LoadedAttribute la : attrs) {
					if (la.name().equalsIgnoreCase(varHint)) {
						return la.name();
					}
				}
				if (attrs.size() == 1) {
					return attrs.get(0).name();
				}
				List<String> names = new ArrayList<>();
				for (BinarySnapshotLoader.LoadedAttribute la : attrs) {
					names.add(la.name());
				}
				throw new IllegalArgumentException("Ambiguous or unknown node attribute '" + varHint + "' on domain '"
						+ domName + "' (available: " + names + ")");
			}
		}
		throw new IllegalArgumentException(
				"Cannot resolve node attribute '" + varHint + "' on domain '" + domName + "'");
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

	static ParsedComparison tryParseComparison(String rawTerm) {
		String t = rawTerm.trim();
		int depth = 0;
		boolean inStr = false;
		char quote = 0;
		int n = t.length();
		for (int i = 0; i < n; i++) {
			char c = t.charAt(i);
			if (inStr) {
				if (c == '\\' && i + 1 < n) {
					i++;
				} else if (c == quote) {
					inStr = false;
				}
				continue;
			}
			if (c == '"' || c == '\'') {
				inStr = true;
				quote = c;
				continue;
			}
			if (c == '(') {
				depth++;
				continue;
			}
			if (c == ')') {
				depth = Math.max(0, depth - 1);
				continue;
			}
			if (depth == 0) {
				if (i + 1 < n) {
					String two = t.substring(i, i + 2);
					if (two.equals(">=") || two.equals("<=") || two.equals("!=") || two.equals("<>")
							|| two.equals("==")) {
						return new ParsedComparison(t.substring(0, i).trim(), two, t.substring(i + 2).trim());
					}
				}
				if (c == '>' || c == '<' || c == '=') {
					return new ParsedComparison(t.substring(0, i).trim(), String.valueOf(c), t.substring(i + 1).trim());
				}
			}
		}
		return null;
	}

	private static String stripInlineComment(String line) {
		boolean inStr = false;
		char quote = 0;
		int n = line.length();
		for (int i = 0; i < n; i++) {
			char c = line.charAt(i);
			if (inStr) {
				if (c == '\\' && i + 1 < n) {
					i++;
				} else if (c == quote) {
					inStr = false;
				}
				continue;
			}
			if (c == '"' || c == '\'') {
				inStr = true;
				quote = c;
			} else if (c == '%' || (c == '/' && i + 1 < n && line.charAt(i + 1) == '/')) {
				return line.substring(0, i);
			}
		}
		return line;
	}

	private static void parseFactOrDirectiveStrict(String line, List<Long> seeds, List<Long> groupPairs,
			List<Long> denyNodes) {
		String s = line.trim();
		while (s.endsWith(".")) {
			s = s.substring(0, s.length() - 1).trim();
		}
		if (s.startsWith(".")) {
			s = s.substring(1).trim();
		}
		int lp = s.indexOf('(');
		int rp = s.lastIndexOf(')');
		if (lp <= 0 || rp != s.length() - 1) {
			throw new IllegalArgumentException(
					"PARSE_ERROR: malformed Datalog line (expected 'head :- body' or directive): '" + line + "'");
		}
		ParsedAtom atom = parseAtomStrict(s);
		String pred = atom.predicate().toLowerCase(Locale.ROOT);
		if (pred.equals("seed") || pred.equals("seeds")) {
			if (atom.args().isEmpty()) {
				throw new IllegalArgumentException("PARSE_ERROR: empty ." + pred + " directive: '" + line + "'");
			}
			for (String arg : atom.args()) {
				long id = parseNonNegativeLong(arg, line);
				seeds.add(id);
			}
		} else if (pred.equals("group") || pred.equals("groups")) {
			if (atom.args().size() != 2) {
				throw new IllegalArgumentException(
						"PARSE_ERROR: ." + pred + " directive requires 2 integer arguments: '" + line + "'");
			}
			long u = parseNonNegativeLong(atom.args().get(0), line);
			long g = parseNonNegativeLong(atom.args().get(1), line);
			groupPairs.add(u);
			groupPairs.add(g);
		} else if (pred.equals("denied") || pred.equals("deny")) {
			if (atom.args().isEmpty()) {
				throw new IllegalArgumentException("PARSE_ERROR: empty ." + pred + " directive: '" + line + "'");
			}
			for (String arg : atom.args()) {
				long id = parseNonNegativeLong(arg, line);
				denyNodes.add(id);
			}
		} else {
			throw new IllegalArgumentException(
					"PARSE_ERROR: unrecognized Datalog fact/directive (missing ':-'): '" + line + "'");
		}
	}

	private static long parseNonNegativeLong(String token, String line) {
		Optional<Long> val = parseLongOpt(token);
		if (val.isEmpty() || val.get() < 0L) {
			throw new IllegalArgumentException(
					"PARSE_ERROR: expected non-negative integer argument '" + token + "' in '" + line + "'");
		}
		return val.get();
	}

	private static Optional<Long> parseLongOpt(String token) {
		try {
			return Optional.of(Long.parseLong(token.trim()));
		} catch (NumberFormatException e) {
			return Optional.empty();
		}
	}

	private static List<String> splitTopLevelAtoms(String body) {
		List<String> out = new ArrayList<>();
		int depth = 0;
		boolean inStr = false;
		char quote = 0;
		int start = 0;
		for (int i = 0; i < body.length(); i++) {
			char c = body.charAt(i);
			if (inStr) {
				if (c == '\\' && i + 1 < body.length()) {
					i++;
				} else if (c == quote) {
					inStr = false;
				}
				continue;
			}
			if (c == '"' || c == '\'') {
				inStr = true;
				quote = c;
			} else if (c == '(') {
				depth++;
			} else if (c == ')') {
				depth = Math.max(0, depth - 1);
			} else if (c == ',' && depth == 0) {
				out.add(body.substring(start, i).trim());
				start = i + 1;
			}
		}
		if (start < body.length()) {
			out.add(body.substring(start).trim());
		}
		return out;
	}

	private static ParsedAtom parseAtomStrict(String raw) {
		String t = raw.trim();
		boolean neg = false;
		if (t.startsWith("!")) {
			neg = true;
			t = t.substring(1).trim();
		} else if (t.regionMatches(true, 0, "not ", 0, 4)) {
			neg = true;
			t = t.substring(4).trim();
		}
		int lp = t.indexOf('(');
		int rp = t.lastIndexOf(')');
		if (lp >= 0 && (rp < lp || rp != t.length() - 1)) {
			throw new IllegalArgumentException("PARSE_ERROR: malformed Datalog atom '" + raw + "'");
		}
		if (lp < 0 && rp >= 0) {
			throw new IllegalArgumentException("PARSE_ERROR: unmatched ')' in Datalog atom '" + raw + "'");
		}
		String pred;
		List<String> args = new ArrayList<>();
		if (lp >= 0) {
			pred = t.substring(0, lp).trim();
			String inside = t.substring(lp + 1, rp).trim();
			if (!inside.isEmpty()) {
				for (String part : splitTopLevelAtoms(inside)) {
					String arg = part.trim();
					if (arg.isEmpty()) {
						throw new IllegalArgumentException("PARSE_ERROR: empty argument in Datalog atom '" + raw + "'");
					}
					args.add(arg);
				}
			}
		} else {
			pred = t.trim();
		}
		if (pred.isEmpty()) {
			throw new IllegalArgumentException("PARSE_ERROR: empty predicate in Datalog atom '" + raw + "'");
		}
		boolean rev = pred.toLowerCase(Locale.ROOT).endsWith("_rev") || pred.endsWith("^T");
		if (pred.endsWith("^T")) {
			pred = pred.substring(0, pred.length() - 2);
		}
		return new ParsedAtom(pred, args, neg, rev);
	}
}
