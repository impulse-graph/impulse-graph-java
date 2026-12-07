package org.impulsegraph.compiler.datalog;

import org.impulsegraph.api.ImpulseGraphSnapshot;
import org.impulsegraph.api.RelationSnapshot;
import org.impulsegraph.compiler.ast.ImpScmNode;
import org.impulsegraph.compiler.ast.ScmCollect;
import org.impulsegraph.compiler.ast.ScmFixpoint;
import org.impulsegraph.compiler.ast.ScmLaneInitGroups;
import org.impulsegraph.compiler.ast.ScmLaneInitSeeds;
import org.impulsegraph.compiler.ast.ScmLanePruneMask;
import org.impulsegraph.compiler.ast.ScmLaneWalk;
import org.impulsegraph.compiler.ast.ScmProgram;
import org.impulsegraph.compiler.ast.ScmSetOp;
import org.impulsegraph.compiler.ast.ScmWalk;
import org.impulsegraph.compiler.datalog.StratificationValidator.DependencyEdge;
import org.impulsegraph.compiler.impscm.ExprLowerer;
import org.impulsegraph.compiler.impscm.ImpScmCompiler;
import org.impulsegraph.storage.csr.BinarySnapshotLoader;
import org.impulsegraph.storage.csr.GraphSnapshot;
import org.impulsegraph.vm.CompiledQuery;

import java.lang.foreign.Arena;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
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

	private static final class ScmEmitCtx {
		final ImpulseGraphSnapshot snapshot;
		final Map<String, String> paramDecls;
		final List<Long> seeds;
		final List<Long> denyNodes;
		final List<String> letBindings = new ArrayList<>();
		final Map<String, LoweredFrontier> idbFrontiers = new LinkedHashMap<>();
		int tmpCounter = 0;

		ScmEmitCtx(ImpulseGraphSnapshot snapshot, Map<String, String> paramDecls, List<Long> seeds,
				List<Long> denyNodes) {
			this.snapshot = snapshot;
			this.paramDecls = paramDecls;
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

	public static ScmProgram compile(String source) {
		return compile(source, List.of(), List.of(), 0, List.of());
	}

	public static ScmProgram compileMultiSeed(String source, List<Long> seeds) {
		return compile(source, seeds, List.of(), 0, List.of());
	}

	public static ScmProgram compileGroups(String source, List<Long> nodeGroupPairs, int numGroups) {
		return compile(source, List.of(), nodeGroupPairs, numGroups, List.of());
	}

	public static ScmProgram compileAllowDenySplit(String source, List<Long> allowSeeds, List<Long> denySeeds) {
		Objects.requireNonNull(allowSeeds, "allowSeeds must not be null");
		Objects.requireNonNull(denySeeds, "denySeeds must not be null");
		int half = Math.max(allowSeeds.size(), denySeeds.size());
		if (half <= 0 || half > 32) {
			throw new IllegalArgumentException("Allow/deny split requires between 1 and 32 lanes per half");
		}
		List<Long> combined = new ArrayList<>(half * 2);
		for (int i = 0; i < half; i++) {
			combined.add(i < allowSeeds.size() ? allowSeeds.get(i) : -1L);
		}
		for (int i = 0; i < half; i++) {
			combined.add(i < denySeeds.size() ? denySeeds.get(i) : -1L);
		}
		ScmProgram base = compile(source, combined, List.of(), 0, List.of());
		List<ImpScmNode> steps = new ArrayList<>();
		for (ImpScmNode step : base.steps()) {
			if (step instanceof ScmCollect) {
				steps.add(ScmLanePruneMask.allowDenySplit(half));
			}
			steps.add(step);
		}
		return new ScmProgram(steps);
	}

	public static CompiledQuery compileToExecutable(String source, ImpulseGraphSnapshot snapshot, Arena arena) {
		ScmProgram prog = compile(source);
		return CompiledQuery.fromBytecode(prog, snapshot);
	}

	public static CompiledQuery compileMultiSeedToExecutable(String source, List<Long> seeds,
			ImpulseGraphSnapshot snapshot, Arena arena) {
		ScmProgram prog = compileMultiSeed(source, seeds);
		return CompiledQuery.fromBytecode(prog, snapshot);
	}

	/**
	 * Parses all Datalog rules (including comparison predicates with
	 * {@code DECIMAL(P, S)} literals and {@code CAST(...)}) from the given ImpLog
	 * source.
	 */
	public static List<ParsedRule> parseRules(String source) {
		Objects.requireNonNull(source, "source must not be null");
		List<ParsedRule> rules = new ArrayList<>();
		String[] lines = source.split("\\r?\\n");
		for (String rawLine : lines) {
			String trimmed = stripInlineComment(rawLine).trim();
			if (trimmed.isEmpty() || trimmed.startsWith("//") || trimmed.startsWith("%") || trimmed.startsWith("#")
					|| trimmed.startsWith(".decl") || trimmed.startsWith("?-")) {
				continue;
			}
			int arrowPos = trimmed.indexOf(":-");
			if (arrowPos < 0) {
				continue;
			}
			String headStr = trimmed.substring(0, arrowPos).trim();
			String bodyStr = trimmed.substring(arrowPos + 2).trim();
			while (bodyStr.endsWith(".") || bodyStr.endsWith(" ") || bodyStr.endsWith("\t")) {
				bodyStr = bodyStr.substring(0, bodyStr.length() - 1).trim();
			}
			ParsedAtom headAtom = parseAtom(headStr);
			if (headAtom.predicate().isEmpty()) {
				continue;
			}
			List<String> rawBodyTerms = splitTopLevelAtoms(bodyStr);
			List<ParsedAtom> bodyAtoms = new ArrayList<>();
			List<ParsedComparison> comparisons = new ArrayList<>();
			for (String rawTerm : rawBodyTerms) {
				ParsedComparison cmp = tryParseComparison(rawTerm);
				if (cmp != null) {
					// Validate expression syntax eagerly (rejects malformed literals like 1e5d)
					ExprLowerer.parseExpr(cmp.lhs() + " " + cmp.op() + " " + cmp.rhs());
					comparisons.add(cmp);
				} else {
					ParsedAtom atom = parseAtom(rawTerm);
					if (!atom.predicate().isEmpty()) {
						bodyAtoms.add(atom);
					}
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

		// Extract directives (.seed, .denied, ?- query target)
		List<Long> seeds = new ArrayList<>();
		List<Long> groupPairs = new ArrayList<>();
		List<Long> denyNodes = new ArrayList<>();
		String explicitQueryTarget = null;
		for (String rawLine : source.split("\\r?\\n")) {
			String trimmed = stripInlineComment(rawLine).trim();
			if (trimmed.isEmpty() || trimmed.startsWith("//") || trimmed.startsWith("%") || trimmed.startsWith("#")
					|| trimmed.startsWith(".decl")) {
				continue;
			}
			if (trimmed.startsWith("?-")) {
				String q = trimmed.substring(2).trim();
				while (q.endsWith(".")) {
					q = q.substring(0, q.length() - 1).trim();
				}
				ParsedAtom qAtom = parseAtom(q);
				if (!qAtom.predicate().isEmpty()) {
					explicitQueryTarget = qAtom.predicate();
				}
				continue;
			}
			if (!trimmed.contains(":-")) {
				parseFactOrDirective(trimmed, seeds, groupPairs, denyNodes);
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

		// Compute topological stratum order of reachable IDB predicates (reject mutual
		// recursion)
		List<String> topoOrder = topoSortReachableIdb(rulesByHead, depEdges, reachable);

		Map<String, String> paramDecls = new LinkedHashMap<>();
		if (explicitParamTypes != null) {
			for (Map.Entry<String, String> e : explicitParamTypes.entrySet()) {
				String pname = e.getKey().startsWith("$") ? e.getKey() : "$" + e.getKey();
				String rawTy = e.getValue() == null ? "" : e.getValue().trim();
				if ("NODE".equalsIgnoreCase(rawTy) || "FRONTIER".equalsIgnoreCase(rawTy)) {
					paramDecls.put(pname, rawTy.toUpperCase(java.util.Locale.ROOT));
				} else {
					paramDecls.put(pname, ExprLowerer.normalizeParamType(rawTy));
				}
			}
		}

		ScmEmitCtx ctx = new ScmEmitCtx(snapshot, paramDecls, seeds, denyNodes);
		for (String pred : topoOrder) {
			List<ParsedRule> predRules = rulesByHead.get(pred);
			boolean isSelfRec = StratificationValidator.isRecursive(pred, depEdges);
			LoweredFrontier lf = isSelfRec
					? lowerRecursivePredicate(pred, predRules, ctx)
					: lowerNonRecursivePredicate(pred, predRules, ctx);
			ctx.idbFrontiers.put(pred, lf);
		}

		LoweredFrontier targetRes = ctx.idbFrontiers.get(targetPred);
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
		scm.append(")\n    (collect :frontier-ids \"").append(targetPred).append("\" ").append(targetRes.varName())
				.append(")))");
		return scm.toString();
	}

	private static List<String> topoSortReachableIdb(Map<String, List<ParsedRule>> rulesByHead,
			List<DependencyEdge> depEdges, Set<String> reachable) {
		Set<String> idbNodes = new LinkedHashSet<>();
		for (String head : rulesByHead.keySet()) {
			if (reachable.contains(head)) {
				idbNodes.add(head);
			}
		}
		Map<String, Set<String>> deps = new LinkedHashMap<>();
		Map<String, Set<String>> revDeps = new LinkedHashMap<>();
		Map<String, Integer> inDegree = new LinkedHashMap<>();
		for (String p : idbNodes) {
			deps.put(p, new LinkedHashSet<>());
			revDeps.put(p, new LinkedHashSet<>());
			inDegree.put(p, 0);
		}
		for (DependencyEdge e : depEdges) {
			if (idbNodes.contains(e.from()) && idbNodes.contains(e.to()) && !e.from().equals(e.to())) {
				if (deps.get(e.from()).add(e.to())) {
					revDeps.get(e.to()).add(e.from());
					inDegree.put(e.from(), inDegree.get(e.from()) + 1);
				}
			}
		}
		Deque<String> queue = new ArrayDeque<>();
		for (Map.Entry<String, Integer> e : inDegree.entrySet()) {
			if (e.getValue() == 0) {
				queue.add(e.getKey());
			}
		}
		List<String> order = new ArrayList<>();
		while (!queue.isEmpty()) {
			String cur = queue.poll();
			order.add(cur);
			for (String nxt : revDeps.get(cur)) {
				int d = inDegree.get(nxt) - 1;
				inDegree.put(nxt, d);
				if (d == 0) {
					queue.add(nxt);
				}
			}
		}
		if (order.size() != idbNodes.size()) {
			throw new UnsupportedOperationException(
					"Mutually recursive Datalog predicates are not supported in ImpScm v0.11");
		}
		return order;
	}

	private static LoweredFrontier lowerNonRecursivePredicate(String pred, List<ParsedRule> predRules, ScmEmitCtx ctx) {
		List<LoweredFrontier> branches = new ArrayList<>();
		for (ParsedRule rule : predRules) {
			branches.add(lowerSingleRule(rule, ctx));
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
		// direction
		String recRel = null;
		String recDir = null;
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

			boolean stepRev;
			// Left-recursive: head(X, Z) :- pred(X, Y), rel(Y, Z) [or rel(Z, Y) for :rev]
			if (sA.equals(hSrc) && !sB.equals(hSrc) && !sB.equals(hTgt)) {
				String mid = sB;
				if (eA.equals(mid) && eB.equals(hTgt)) {
					stepRev = stepAtom.reverseDirection();
				} else if (eB.equals(mid) && eA.equals(hTgt)) {
					stepRev = !stepAtom.reverseDirection();
				} else {
					throw new UnsupportedOperationException(
							"Recursive rule for '" + pred + "' does not form a linear transitive chain");
				}
			} else if (sB.equals(hTgt) && !sA.equals(hSrc) && !sA.equals(hTgt)) {
				// Right-recursive: head(X, Z) :- rel(X, Y), pred(Y, Z) [or rel(Y, X) for :rev]
				String mid = sA;
				if (eA.equals(hSrc) && eB.equals(mid)) {
					stepRev = stepAtom.reverseDirection();
				} else if (eB.equals(hSrc) && eA.equals(mid)) {
					stepRev = !stepAtom.reverseDirection();
				} else {
					throw new UnsupportedOperationException(
							"Recursive rule for '" + pred + "' does not form a linear transitive chain");
				}
			} else {
				throw new UnsupportedOperationException(
						"Recursive rule for '" + pred + "' does not form a linear transitive chain");
			}

			String matchedRel = findMatchingRelation(stepAtom.predicate(), ctx.snapshot);
			if (matchedRel == null) {
				throw new IllegalArgumentException("Required relation '" + stepAtom.predicate()
						+ "' not found in snapshot for recursive rule '" + pred + "'");
			}
			String dir = stepRev ? ":rev" : ":fwd";
			if (recRel == null) {
				recRel = matchedRel;
				recDir = dir;
			} else if (!recRel.equals(matchedRel) || !recDir.equals(dir)) {
				throw new UnsupportedOperationException(
						"Recursive predicate '" + pred + "' with multiple distinct relations is not supported");
			}
		}

		// Fast path: single base rule `pred(X, Y) :- rel(X, Y)` matching exact same rel
		// & dir -> :transitive+
		if (baseRules.size() == 1) {
			ParsedRule base = baseRules.get(0);
			if (base.comparisons().isEmpty() && base.body().size() == 1 && !base.body().get(0).negated()
					&& base.headArgs().size() == 2 && base.body().get(0).args().size() == 2) {
				ParsedAtom bAtom = base.body().get(0);
				String bRel = findMatchingRelation(bAtom.predicate(), ctx.snapshot);
				if (recRel.equals(bRel)) {
					String h0 = base.headArgs().get(0);
					String h1 = base.headArgs().get(1);
					String b0 = bAtom.args().get(0);
					String b1 = bAtom.args().get(1);
					String bDir = null;
					if (b0.equals(h0) && b1.equals(h1)) {
						bDir = bAtom.reverseDirection() ? ":rev" : ":fwd";
					} else if (b1.equals(h0) && b0.equals(h1)) {
						bDir = bAtom.reverseDirection() ? ":fwd" : ":rev";
					}
					if (recDir.equals(bDir)) {
						String startDom = ":rev".equals(recDir)
								? resolveRelTgtDom(recRel, ctx.snapshot)
								: resolveRelSrcDom(recRel, ctx.snapshot);
						String outDom = ":rev".equals(recDir)
								? resolveRelSrcDom(recRel, ctx.snapshot)
								: resolveRelTgtDom(recRel, ctx.snapshot);
						String srcF = emitStartFrontier(ctx, startDom, null);
						String res = ctx.bind("tc",
								"(walk " + recDir + " \"" + recRel + "\" " + srcF + " :transitive+)");
						return new LoweredFrontier(res, outDom);
					}
				}
			}
		}

		// General base case + :transitive*
		LoweredFrontier baseF = lowerNonRecursivePredicate(pred + "_base", baseRules, ctx);
		String outDom = ":rev".equals(recDir)
				? resolveRelSrcDom(recRel, ctx.snapshot)
				: resolveRelTgtDom(recRel, ctx.snapshot);
		String res = ctx.bind("tc", "(walk " + recDir + " \"" + recRel + "\" " + baseF.varName() + " :transitive*)");
		return new LoweredFrontier(res, outDom);
	}

	private static LoweredFrontier lowerSingleRule(ParsedRule rule, ScmEmitCtx ctx) {
		int headArity = rule.headArgs().size();
		if (headArity < 1 || headArity > 2) {
			throw new UnsupportedOperationException(
					"Unsupported Datalog head arity " + headArity + " for '" + rule.headPredicate() + "'");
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
			if (findMatchingRelation(a.predicate(), ctx.snapshot) != null) {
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
			return lowerNodeOnlyRule(rule, domainAtoms, idbAtoms, negAtoms, ctx);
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
			String rel = findMatchingRelation(hop.predicate(), ctx.snapshot);
			boolean effectiveRev = reverseHop ^ hop.reverseDirection();
			String dir = effectiveRev ? ":rev" : ":fwd";
			String hopSrcDom = effectiveRev ? resolveRelTgtDom(rel, ctx.snapshot) : resolveRelSrcDom(rel, ctx.snapshot);
			String hopTgtDom = effectiveRev ? resolveRelSrcDom(rel, ctx.snapshot) : resolveRelTgtDom(rel, ctx.snapshot);
			String nextVar = reverseHop ? hop.args().get(0) : hop.args().get(1);

			if (curF == null) {
				curDom = hopSrcDom;
				Long constSeed = parseLongOpt(curVar).orElse(null);
				curF = emitStartFrontier(ctx, curDom, constSeed);
				startF = curF;
			} else if (!curDom.equals(hopSrcDom)) {
				throw new IllegalArgumentException("DOMAIN_MISMATCH: hop '" + rel + "' expects source domain '"
						+ hopSrcDom + "', got '" + curDom + "'");
			}

			// Apply any domain/IDB filters on curVar before traversing this hop
			curF = applyVarConstraints(curVar, curDom, curF, remDom, remIdb, remCmps, ctx);

			// Edge attribute comparisons on this hop (if 3-arg edge atom)
			String edgeAttrVar = hop.args().size() >= 3 ? hop.args().get(2) : null;
			List<ParsedComparison> hopCmps = extractComparisonsReferencing(remCmps, edgeAttrVar);
			if (hopCmps.isEmpty()) {
				curF = ctx.bind("w", "(walk " + dir + " \"" + rel + "\" " + curF + ")");
			} else {
				String edgeAttrName = resolveEdgeAttrName(rel, edgeAttrVar, ctx.snapshot);
				int[] edgeDecPS = lookupEdgeDecimalPS(ctx.snapshot, rel, edgeAttrName);
				if (edgeDecPS != null) {
					for (ParsedComparison cmp : hopCmps) {
						inferParamFromComparison(cmp, edgeAttrVar, edgeDecPS, ctx.paramDecls);
					}
				}
				List<String> hoistBindings = new ArrayList<>();
				String whereExpr = lowerEdgeComparisons(hopCmps, edgeAttrVar, edgeAttrName, edgeDecPS, hoistBindings);
				for (String hb : hoistBindings) {
					ctx.letBindings.add(hb);
				}
				String outF = ctx.bind("out", "(seed \"" + hopTgtDom + "\")");
				String streamSrc = curVar.matches("-?\\d+") ? "__s" : curVar;
				String streamTgt = nextVar.matches("-?\\d+") ? "__t" : nextVar;
				curF = ctx.bind("es",
						"(edge-stream " + dir + " \"" + rel + "\" " + curF + " (lambda (" + streamSrc + " " + streamTgt
								+ " __e) (where " + whereExpr + ") (yield-frontier " + outF + " " + streamTgt + ")))");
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
			curF = applyNegatedAtom(neg, startVar, curVar, startF, curF, curDom, ctx);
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
		List<ParsedAtom> remDom = new ArrayList<>(domainAtoms);
		List<ParsedAtom> remIdb = new ArrayList<>(idbAtoms);
		List<ParsedComparison> remCmps = new ArrayList<>(rule.comparisons());

		String curDom;
		String curF;
		if (!remDom.isEmpty()) {
			ParsedAtom primary = remDom.get(0);
			if (!primary.args().get(0).equals(targetVar)) {
				throw new UnsupportedOperationException("Domain atom variable '" + primary.args().get(0)
						+ "' does not match head variable '" + targetVar + "'");
			}
			curDom = findMatchingDomain(primary.predicate(), ctx.snapshot);
			curF = emitStartFrontier(ctx, curDom, null);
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
			curF = applyNegatedAtom(neg, targetVar, targetVar, curF, curF, curDom, ctx);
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
				String nodeAttrName = resolveNodeAttrName(dom, attrVar, ctx.snapshot);
				List<ParsedComparison> attrCmps = extractComparisonsReferencing(remCmps, attrVar);
				int[] decPS = lookupNodeDecimalPS(ctx.snapshot, dom, nodeAttrName);
				if (decPS != null) {
					for (ParsedComparison cmp : attrCmps) {
						inferParamFromComparison(cmp, attrVar, decPS, ctx.paramDecls);
					}
				}
				for (ParsedComparison cmp : attrCmps) {
					String lowered = ExprLowerer.lowerExpr(cmp.lhs() + " " + cmp.op() + " " + cmp.rhs(),
							id -> id.equals(attrVar) ? "(attr " + var + " \"" + nodeAttrName + "\")" : id,
							(v, m) -> "(attr " + v + " \"" + m + "\")");
					curF = ctx.bind("f", "(node-filter " + curF + " (lambda (" + var + ") " + lowered + "))");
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

	private static String applyNegatedAtom(ParsedAtom neg, String startVar, String curVar, String startF, String curF,
			String curDom, ScmEmitCtx ctx) {
		String pred = neg.predicate();
		if (neg.args().size() == 1 && neg.args().get(0).equals(curVar)) {
			if (ctx.idbFrontiers.containsKey(pred)) {
				LoweredFrontier lf = ctx.idbFrontiers.get(pred);
				return ctx.bind("diff", "(set-diff " + curF + " " + lf.varName() + ")");
			}
			if ((pred.equalsIgnoreCase("denied") || pred.equalsIgnoreCase("deny")) && !ctx.denyNodes.isEmpty()) {
				StringBuilder sb = new StringBuilder("(seed \"").append(curDom).append("\"");
				for (long id : ctx.denyNodes) {
					sb.append(' ').append(id);
				}
				sb.append(')');
				String denyF = ctx.bind("deny", sb.toString());
				return ctx.bind("diff", "(set-diff " + curF + " " + denyF + ")");
			}
			String negDom = findMatchingDomain(pred, ctx.snapshot);
			if (negDom != null && negDom.equals(curDom)) {
				String allF = ctx.bind("negdom", "(domain-all \"" + negDom + "\")");
				return ctx.bind("diff", "(set-diff " + curF + " " + allF + ")");
			}
			throw new UnsupportedOperationException(
					"Unsupported negated unary predicate '!" + pred + "(" + neg.args().get(0) + ")'");
		}
		if (neg.args().size() == 2) {
			String a0 = neg.args().get(0);
			String a1 = neg.args().get(1);
			String negRel = findMatchingRelation(pred, ctx.snapshot);
			if (negRel != null) {
				String dir = null;
				if (a0.equals(startVar) && a1.equals(curVar)) {
					dir = neg.reverseDirection() ? ":rev" : ":fwd";
				} else if (a1.equals(startVar) && a0.equals(curVar)) {
					dir = neg.reverseDirection() ? ":fwd" : ":rev";
				}
				if (dir != null) {
					String negF = ctx.bind("negw", "(walk " + dir + " \"" + negRel + "\" " + startF + ")");
					return ctx.bind("diff", "(set-diff " + curF + " " + negF + ")");
				}
			}
			if (ctx.idbFrontiers.containsKey(pred) && a0.equals(startVar) && a1.equals(curVar)) {
				LoweredFrontier lf = ctx.idbFrontiers.get(pred);
				return ctx.bind("diff", "(set-diff " + curF + " " + lf.varName() + ")");
			}
		}
		throw new UnsupportedOperationException(
				"Unsupported negated Datalog atom '!" + pred + "(" + String.join(", ", neg.args()) + ")'");
	}

	private static String emitStartFrontier(ScmEmitCtx ctx, String dom, Long constSeed) {
		if (constSeed != null) {
			return ctx.bind("src", "(seed \"" + dom + "\" " + constSeed + ")");
		}
		if (!ctx.seeds.isEmpty()) {
			StringBuilder sb = new StringBuilder("(seed \"").append(dom).append("\"");
			for (long id : ctx.seeds) {
				sb.append(' ').append(id);
			}
			sb.append(')');
			return ctx.bind("src", sb.toString());
		}
		if (ctx.paramDecls.containsKey("$seed")) {
			String seedDecl = ctx.paramDecls.get("$seed");
			if ("FRONTIER".equals(seedDecl) || seedDecl.startsWith("(frontier ")) {
				ctx.paramDecls.put("$seed", "(frontier \"" + dom + "\")");
				return ctx.bind("src", "$seed");
			}
			ctx.paramDecls.put("$seed", "(id \"" + dom + "\")");
			return ctx.bind("src", "(seed \"" + dom + "\" $seed)");
		}
		return ctx.bind("src", "(domain-all \"" + dom + "\")");
	}

	private static List<ParsedComparison> extractComparisonsReferencing(List<ParsedComparison> remCmps,
			String varName) {
		List<ParsedComparison> matched = new ArrayList<>();
		if (varName == null || varName.isEmpty()) {
			return matched;
		}
		for (int i = 0; i < remCmps.size();) {
			ParsedComparison cmp = remCmps.get(i);
			if (containsIdent(cmp.lhs(), varName) || containsIdent(cmp.rhs(), varName)) {
				matched.add(remCmps.remove(i));
			} else {
				i++;
			}
		}
		return matched;
	}

	private static boolean containsIdent(String expr, String ident) {
		int idx = expr.indexOf(ident);
		while (idx >= 0) {
			boolean leftOk = idx == 0 || !(Character.isLetterOrDigit(expr.charAt(idx - 1))
					|| expr.charAt(idx - 1) == '_' || expr.charAt(idx - 1) == '$');
			int end = idx + ident.length();
			boolean rightOk = end >= expr.length()
					|| !(Character.isLetterOrDigit(expr.charAt(end)) || expr.charAt(end) == '_');
			if (leftOk && rightOk) {
				return true;
			}
			idx = expr.indexOf(ident, idx + 1);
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
			int[] edgeDecPS, List<String> hoistBindings) {
		java.util.function.Function<String, String> identResolver = id -> id.equals(attrVar)
				? "(edge-attr __e \"" + edgeAttrName + "\")"
				: id;
		List<String> parts = new ArrayList<>();
		int hoistIdx = 0;
		for (ParsedComparison cmp : comparisons) {
			String lhsScm = ExprLowerer.lowerExpr(cmp.lhs(), identResolver, (v, m) -> "(attr " + v + " \"" + m + "\")");
			String rhsScm = ExprLowerer.lowerExpr(cmp.rhs(), identResolver, (v, m) -> "(attr " + v + " \"" + m + "\")");
			if (!rhsScm.contains("(edge-attr ") && !rhsScm.contains("(attr ") && !rhsScm.startsWith("$")) {
				String hoistVar = "__ek" + (++hoistIdx);
				if (edgeDecPS != null && cmp.lhs().trim().equals(attrVar) && rhsScm.matches("-?\\d+")) {
					hoistBindings.add("[" + hoistVar + " (cast " + rhsScm + " (decimal 18 " + edgeDecPS[1] + "))]");
				} else {
					hoistBindings.add("[" + hoistVar + " " + rhsScm + "]");
				}
				rhsScm = hoistVar;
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

	private static final java.util.regex.Pattern PARAM_IDENT_PATTERN = java.util.regex.Pattern
			.compile("\\$[A-Za-z_][A-Za-z0-9_]*");

	private static void inferParamFromComparison(ParsedComparison cmp, String attrVar, int[] decPS,
			Map<String, String> paramDecls) {
		String decType = "(decimal " + decPS[0] + " " + decPS[1] + ")";
		if (cmp.lhs().trim().equals(attrVar) && cmp.rhs().contains("$")) {
			java.util.regex.Matcher m = PARAM_IDENT_PATTERN.matcher(cmp.rhs());
			while (m.find()) {
				paramDecls.putIfAbsent(m.group(), decType);
			}
		} else if (cmp.rhs().trim().equals(attrVar) && cmp.lhs().contains("$")) {
			java.util.regex.Matcher m = PARAM_IDENT_PATTERN.matcher(cmp.lhs());
			while (m.find()) {
				paramDecls.putIfAbsent(m.group(), decType);
			}
		}
	}

	private static String findMatchingRelation(String predName, ImpulseGraphSnapshot snapshot) {
		if (snapshot == null || snapshot.getRelationNames() == null) {
			return null;
		}
		for (String rel : snapshot.getRelationNames()) {
			if (rel.equalsIgnoreCase(predName)) {
				return rel;
			}
		}
		return null;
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

	private static ScmProgram compile(String source, List<Long> explicitSeeds, List<Long> explicitGroupPairs,
			int explicitNumGroups, List<Long> explicitDenyNodes) {
		Objects.requireNonNull(source, "source must not be null");

		List<Long> seeds = new ArrayList<>(explicitSeeds);
		List<Long> groupPairs = new ArrayList<>(explicitGroupPairs);
		List<Long> denyNodes = new ArrayList<>(explicitDenyNodes);
		int maxGroup = explicitNumGroups - 1;

		List<ParsedRule> rules = new ArrayList<>();
		List<DependencyEdge> edges = new ArrayList<>();

		String[] lines = source.split("\\r?\\n");
		for (String rawLine : lines) {
			String trimmed = stripInlineComment(rawLine).trim();
			if (trimmed.isEmpty() || trimmed.startsWith("//") || trimmed.startsWith("%") || trimmed.startsWith("#")
					|| trimmed.startsWith(".decl") || trimmed.startsWith("?-")) {
				continue;
			}

			int arrowPos = trimmed.indexOf(":-");
			if (arrowPos < 0) {
				parseFactOrDirective(trimmed, seeds, groupPairs, denyNodes);
				continue;
			}

			String headStr = trimmed.substring(0, arrowPos).trim();
			String bodyStr = trimmed.substring(arrowPos + 2).trim();
			while (bodyStr.endsWith(".") || bodyStr.endsWith(" ") || bodyStr.endsWith("\t")) {
				bodyStr = bodyStr.substring(0, bodyStr.length() - 1).trim();
			}

			ParsedAtom headAtom = parseAtom(headStr);
			if (headAtom.predicate().isEmpty()) {
				continue;
			}

			List<String> rawBodyTerms = splitTopLevelAtoms(bodyStr);
			List<ParsedAtom> bodyAtoms = new ArrayList<>();
			List<ParsedComparison> comparisons = new ArrayList<>();
			for (String rawTerm : rawBodyTerms) {
				ParsedComparison cmp = tryParseComparison(rawTerm);
				if (cmp != null) {
					ExprLowerer.parseExpr(cmp.lhs() + " " + cmp.op() + " " + cmp.rhs());
					comparisons.add(cmp);
				} else {
					ParsedAtom atom = parseAtom(rawTerm);
					if (!atom.predicate().isEmpty()) {
						bodyAtoms.add(atom);
						edges.add(new DependencyEdge(headAtom.predicate(), atom.predicate(), atom.negated()));
					}
				}
			}
			rules.add(new ParsedRule(headAtom.predicate(), headAtom.args(), bodyAtoms, comparisons));
		}

		StratificationValidator.validate(edges);

		for (int i = 1; i < groupPairs.size(); i += 2) {
			maxGroup = Math.max(maxGroup, groupPairs.get(i).intValue());
		}
		int numGroups = Math.max(explicitNumGroups, maxGroup + 1);
		boolean multiLane = !seeds.isEmpty() || !groupPairs.isEmpty();

		Map<String, List<ParsedRule>> rulesByHead = new LinkedHashMap<>();
		for (ParsedRule r : rules) {
			rulesByHead.computeIfAbsent(r.headPredicate(), k -> new ArrayList<>()).add(r);
		}

		List<ImpScmNode> steps = new ArrayList<>();
		if (!groupPairs.isEmpty()) {
			steps.add(ScmLaneInitGroups.fromInlinePairs(groupPairs, Math.max(1, numGroups)));
		} else if (!seeds.isEmpty()) {
			steps.add(ScmLaneInitSeeds.fromInlineSeeds(seeds));
		}

		Set<String> recursivePreds = new LinkedHashSet<>();
		for (String headPred : rulesByHead.keySet()) {
			if (StratificationValidator.isRecursive(headPred, edges)) {
				recursivePreds.add(headPred);
			}
		}

		Set<String> emittedBaseRels = new LinkedHashSet<>();
		List<String> negatedPreds = new ArrayList<>();

		for (ParsedRule rule : rules) {
			boolean ruleIsRecursive = recursivePreds.contains(rule.headPredicate());
			for (ParsedAtom atom : rule.body()) {
				if (atom.negated()) {
					negatedPreds.add(atom.predicate());
					continue;
				}
				if (atom.predicate().equals(rule.headPredicate())) {
					continue;
				}
				if (rulesByHead.containsKey(atom.predicate()) && !recursivePreds.contains(atom.predicate())) {
					continue;
				}
				ScmWalk.Direction dir = atom.reverseDirection()
						? ScmWalk.Direction.REVERSE_CSC
						: ScmWalk.Direction.FORWARD_CSR;
				if (multiLane) {
					if (!ruleIsRecursive || emittedBaseRels.add(atom.predicate())) {
						steps.add(new ScmLaneWalk(atom.predicate(), -1, dir, ruleIsRecursive));
					}
				} else {
					if (ruleIsRecursive) {
						if (emittedBaseRels.add(atom.predicate())) {
							steps.add(new ScmFixpoint(atom.predicate(), -1, dir, 100,
									List.of(new ScmWalk(atom.predicate(), -1, dir))));
						}
					} else {
						steps.add(new ScmWalk(atom.predicate(), -1, dir));
					}
				}
			}
		}

		if (multiLane) {
			if (!denyNodes.isEmpty()) {
				steps.add(ScmLanePruneMask.fromInlineDeny(denyNodes));
			} else if (!negatedPreds.isEmpty()) {
				steps.add(ScmLanePruneMask.fromRegister(0, 0));
			}
		} else if (!negatedPreds.isEmpty() && !steps.isEmpty()) {
			ImpScmNode posNode = steps.size() == 1 ? steps.get(0) : new ScmProgram(new ArrayList<>(steps));
			steps.clear();
			for (String negPred : negatedPreds) {
				posNode = ScmSetOp.diff(posNode, ScmWalk.forward(negPred));
			}
			steps.add(posNode);
		}

		if (steps.isEmpty()) {
			steps.add(ScmWalk.forward("default"));
		}
		steps.add(ScmCollect.bitset());
		return new ScmProgram(steps);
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

	private static void parseFactOrDirective(String line, List<Long> seeds, List<Long> groupPairs,
			List<Long> denyNodes) {
		String s = line;
		while (s.endsWith(".")) {
			s = s.substring(0, s.length() - 1).trim();
		}
		if (s.startsWith(".")) {
			s = s.substring(1).trim();
		}
		ParsedAtom atom = parseAtom(s);
		String pred = atom.predicate().toLowerCase();
		if (pred.equals("seed") || pred.equals("seeds")) {
			for (String arg : atom.args()) {
				parseLongOpt(arg).ifPresent(seeds::add);
			}
		} else if (pred.equals("group") || pred.equals("groups")) {
			if (atom.args().size() >= 2) {
				var u = parseLongOpt(atom.args().get(0));
				var g = parseLongOpt(atom.args().get(1));
				if (u.isPresent() && g.isPresent()) {
					groupPairs.add(u.get());
					groupPairs.add(g.get());
				}
			}
		} else if (pred.equals("denied") || pred.equals("deny")) {
			for (String arg : atom.args()) {
				parseLongOpt(arg).ifPresent(denyNodes::add);
			}
		}
	}

	private static java.util.Optional<Long> parseLongOpt(String token) {
		try {
			return java.util.Optional.of(Long.parseLong(token.trim()));
		} catch (NumberFormatException e) {
			return java.util.Optional.empty();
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

	private static ParsedAtom parseAtom(String raw) {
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
		String pred;
		List<String> args = new ArrayList<>();
		if (lp >= 0 && rp > lp) {
			pred = t.substring(0, lp).replaceAll("\\s+", "");
			String inside = t.substring(lp + 1, rp).trim();
			if (!inside.isEmpty()) {
				for (String part : splitTopLevelAtoms(inside)) {
					args.add(part.trim());
				}
			}
		} else {
			pred = t.replaceAll("\\s+", "");
		}
		boolean rev = pred.endsWith("_rev") || pred.endsWith("^T");
		if (pred.endsWith("^T")) {
			pred = pred.substring(0, pred.length() - 2);
		}
		return new ParsedAtom(pred, args, neg, rev);
	}
}
