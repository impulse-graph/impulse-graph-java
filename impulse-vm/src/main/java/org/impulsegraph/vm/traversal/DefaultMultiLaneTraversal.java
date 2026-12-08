package org.impulsegraph.vm.traversal;

import org.impulsegraph.api.ImpulseGraphSnapshot;
import org.impulsegraph.api.RelationSnapshot;
import org.impulsegraph.api.bitset.ImpulseBitSet;
import org.impulsegraph.api.context.GraphContext;
import org.impulsegraph.api.context.QueryLanguage;
import org.impulsegraph.api.context.QueryParams;
import org.impulsegraph.api.context.QueryResult;
import org.impulsegraph.api.traversal.MultiLaneResult;
import org.impulsegraph.api.traversal.MultiLaneTraversal;
import org.impulsegraph.api.traversal.SteinerSubgraph;
import org.impulsegraph.api.traversal.Traversal;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Default implementation of {@link MultiLaneTraversal} lowering 64-lane
 * bit-sliced pipelines directly to canonical ImpScheme v0.11 ({@code .impscm})
 * and executing through {@link GraphContext}.
 */
public final class DefaultMultiLaneTraversal implements MultiLaneTraversal {

	private enum InitKind {
		SEEDS, GROUPS, OUTAGES
	}

	private enum StepKind {
		WALK_FWD, WALK_REV, WALK_BOTH, OUT_UNION, IN_UNION, FIXPOINT_OUT, REPEAT_UNTIL_STABLE, PRUNE_MASK, QUORUM_INPLACE
	}

	private record Step(StepKind kind, String rel, List<String> rels, int arg0, long reqMask, long forbidMask) {
		Step {
			rels = rels != null ? List.copyOf(rels) : List.of();
		}
	}

	private final ImpulseGraphSnapshot snapshot;
	private final String startDomain;
	private String domainName;
	private int domainId;
	private long domainNodeCount;
	private final int laneCount;
	private final List<String> laneKeys;

	private final InitKind initKind;
	private final long[] initSeeds;
	private final long[] initGroupNodes;
	private final long[] initGroupLanes;
	private final String outageRelation;
	private final List<List<Integer>> trippedEdgeIdsPerLane;

	private final List<Step> steps = new ArrayList<>();
	private int minQuorumFilter = 0;

	private DefaultMultiLaneTraversal(ImpulseGraphSnapshot snapshot, String domainName, int domainId,
			long domainNodeCount, int laneCount, List<String> laneKeys, InitKind initKind, long[] initSeeds,
			long[] initGroupNodes, long[] initGroupLanes, String outageRelation,
			List<List<Integer>> trippedEdgeIdsPerLane) {
		this.snapshot = Objects.requireNonNull(snapshot, "snapshot must not be null");
		this.startDomain = (domainName != null && !domainName.isBlank()) ? domainName : "node";
		this.domainName = this.startDomain;
		this.domainId = domainId;
		this.domainNodeCount = domainNodeCount;
		this.laneCount = Math.max(0, Math.min(64, laneCount));
		this.laneKeys = laneKeys != null ? List.copyOf(laneKeys) : List.of();
		this.initKind = initKind;
		this.initSeeds = initSeeds != null ? initSeeds.clone() : new long[0];
		this.initGroupNodes = initGroupNodes != null ? initGroupNodes.clone() : new long[0];
		this.initGroupLanes = initGroupLanes != null ? initGroupLanes.clone() : new long[0];
		this.outageRelation = outageRelation;
		this.trippedEdgeIdsPerLane = trippedEdgeIdsPerLane;
	}

	private void updateDomainAfterWalk(String relation, boolean isReverse) {
		if (relation == null || relation.isEmpty()) {
			return;
		}
		String nextDom = isReverse
				? snapshot.getRelationSourceDomainName(relation)
				: snapshot.getRelationTargetDomainName(relation);
		if (nextDom != null && !nextDom.isEmpty()) {
			this.domainName = nextDom;
			if (snapshot instanceof org.impulsegraph.storage.csr.GraphSnapshot gs) {
				org.impulsegraph.storage.csr.BinarySnapshotLoader.LoadedDomain dom = gs.getDomain(nextDom);
				if (dom != null) {
					this.domainId = dom.domainId();
					this.domainNodeCount = dom.nodeCount();
					return;
				}
			}
			long cnt = snapshot.getNodeCount(nextDom);
			if (cnt >= 0) {
				this.domainNodeCount = cnt;
			}
		}
	}

	public static DefaultMultiLaneTraversal ofSeeds(ImpulseGraphSnapshot snapshot, String domainName, int domainId,
			long domainNodeCount, List<Long> seeds, List<String> laneKeys) {
		Objects.requireNonNull(seeds, "seeds must not be null");
		int k = Math.min(64, seeds.size());
		long[] arr = new long[k];
		for (int i = 0; i < k; i++) {
			arr[i] = seeds.get(i);
		}
		return new DefaultMultiLaneTraversal(snapshot, domainName, domainId, domainNodeCount, k, laneKeys,
				InitKind.SEEDS, arr, null, null, null, null);
	}

	public static DefaultMultiLaneTraversal ofGroups(ImpulseGraphSnapshot snapshot, String domainName, int domainId,
			long domainNodeCount, Map<String, List<Long>> conceptGroups) {
		Objects.requireNonNull(conceptGroups, "conceptGroups must not be null");
		List<String> keys = new ArrayList<>(conceptGroups.keySet());
		List<Long> nodesList = new ArrayList<>();
		List<Long> lanesList = new ArrayList<>();
		int g = 0;
		for (Map.Entry<String, List<Long>> entry : conceptGroups.entrySet()) {
			if (g >= 64) {
				break;
			}
			for (Long nodeId : entry.getValue()) {
				nodesList.add(nodeId);
				lanesList.add((long) g);
			}
			g++;
		}
		long[] gNodes = new long[nodesList.size()];
		long[] gLanes = new long[lanesList.size()];
		for (int i = 0; i < gNodes.length; i++) {
			gNodes[i] = nodesList.get(i);
			gLanes[i] = lanesList.get(i);
		}
		int numGroups = Math.min(64, conceptGroups.size());
		return new DefaultMultiLaneTraversal(snapshot, domainName, domainId, domainNodeCount, numGroups, keys,
				InitKind.GROUPS, null, gNodes, gLanes, null, null);
	}

	public static DefaultMultiLaneTraversal ofOutages(ImpulseGraphSnapshot snapshot, String domainName, int domainId,
			long domainNodeCount, String relation, List<List<Integer>> trippedEdgeIdsPerLane) {
		Objects.requireNonNull(relation, "relation must not be null");
		Objects.requireNonNull(trippedEdgeIdsPerLane, "trippedEdgeIdsPerLane must not be null");
		int k = Math.max(1, Math.min(64, trippedEdgeIdsPerLane.size()));
		long[] seeds = new long[k];
		List<String> keys = new ArrayList<>(k);
		List<List<Integer>> copied = new ArrayList<>(k);
		for (int b = 0; b < k; b++) {
			seeds[b] = 0L;
			keys.add("lane_" + b);
			List<Integer> laneTrips = b < trippedEdgeIdsPerLane.size() && trippedEdgeIdsPerLane.get(b) != null
					? List.copyOf(trippedEdgeIdsPerLane.get(b))
					: List.of();
			copied.add(laneTrips);
		}
		return new DefaultMultiLaneTraversal(snapshot, domainName, domainId, domainNodeCount, k, keys, InitKind.OUTAGES,
				seeds, null, null, relation, List.copyOf(copied));
	}

	public String activeDomain() {
		return domainName;
	}

	@Override
	public MultiLaneTraversal filter(String celPredicate) {
		throw new UnsupportedOperationException(
				"MultiLaneTraversal.filter(celPredicate) is not natively supported on 64-lane frontiers in ImpulseVM v0.11; "
						+ "use toQuorumTraversal(...) followed by Traversal.filter(...) or ImpScheme directly");
	}

	private void rejectPendingMinQuorumBeforeWalk() {
		if (minQuorumFilter > 1) {
			throw new UnsupportedOperationException(
					"MultiLaneTraversal cannot continue multi-lane walks after whereQuorum(minLanes > 1); "
							+ "call toQuorumTraversal(minLanes) to collapse to a 1-bit Traversal or apply whereQuorum as the final step");
		}
	}

	@Override
	public MultiLaneTraversal out(String relation) {
		Objects.requireNonNull(relation, "relation must not be null");
		rejectPendingMinQuorumBeforeWalk();
		steps.add(new Step(StepKind.WALK_FWD, relation, null, 0, 0L, 0L));
		updateDomainAfterWalk(relation, false);
		return this;
	}

	@Override
	public MultiLaneTraversal outUnion(String... relations) {
		Objects.requireNonNull(relations, "relations must not be null");
		if (relations.length == 0) {
			return this;
		}
		if (relations.length == 1) {
			return out(relations[0]);
		}
		rejectPendingMinQuorumBeforeWalk();
		List<String> list = new ArrayList<>(relations.length);
		for (String r : relations) {
			list.add(Objects.requireNonNull(r, "relation must not be null"));
		}
		steps.add(new Step(StepKind.OUT_UNION, list.get(0), list, 0, 0L, 0L));
		updateDomainAfterWalk(list.get(0), false);
		return this;
	}

	@Override
	public MultiLaneTraversal outWhere(String relation, String edgeCelPredicate) {
		throw new UnsupportedOperationException(
				"MultiLaneTraversal.outWhere(relation, edgeCelPredicate) is not natively supported on 64-lane frontiers in ImpulseVM v0.11");
	}

	@Override
	public MultiLaneTraversal in(String relation) {
		Objects.requireNonNull(relation, "relation must not be null");
		rejectPendingMinQuorumBeforeWalk();
		steps.add(new Step(StepKind.WALK_REV, relation, null, 0, 0L, 0L));
		updateDomainAfterWalk(relation, true);
		return this;
	}

	@Override
	public MultiLaneTraversal inUnion(String... relations) {
		Objects.requireNonNull(relations, "relations must not be null");
		if (relations.length == 0) {
			return this;
		}
		if (relations.length == 1) {
			return in(relations[0]);
		}
		rejectPendingMinQuorumBeforeWalk();
		List<String> list = new ArrayList<>(relations.length);
		for (String r : relations) {
			list.add(Objects.requireNonNull(r, "relation must not be null"));
		}
		steps.add(new Step(StepKind.IN_UNION, list.get(0), list, 0, 0L, 0L));
		updateDomainAfterWalk(list.get(0), true);
		return this;
	}

	@Override
	public MultiLaneTraversal inWhere(String relation, String edgeCelPredicate) {
		throw new UnsupportedOperationException(
				"MultiLaneTraversal.inWhere(relation, edgeCelPredicate) is not natively supported on 64-lane frontiers in ImpulseVM v0.11");
	}

	@Override
	public MultiLaneTraversal both(String relation) {
		Objects.requireNonNull(relation, "relation must not be null");
		steps.add(new Step(StepKind.WALK_BOTH, relation, null, 0, 0L, 0L));
		return this;
	}

	@Override
	public MultiLaneTraversal repeatOut(String relation, int hops) {
		Objects.requireNonNull(relation, "relation must not be null");
		for (int i = 0; i < hops; i++) {
			out(relation);
		}
		return this;
	}

	@Override
	public MultiLaneTraversal fixpointOut(String relation, int maxHops) {
		Objects.requireNonNull(relation, "relation must not be null");
		steps.add(new Step(StepKind.FIXPOINT_OUT, relation, null, maxHops, 0L, 0L));
		return this;
	}

	@Override
	public MultiLaneTraversal repeatUntilStable(String relation) {
		Objects.requireNonNull(relation, "relation must not be null");
		steps.add(new Step(StepKind.REPEAT_UNTIL_STABLE, relation, null, 0, 0L, 0L));
		return this;
	}

	@Override
	public MultiLaneTraversal pruneMask(int mode, int arg0, int arg1) {
		steps.add(new Step(StepKind.PRUNE_MASK, null, null, mode, Integer.toUnsignedLong(arg0), 0L));
		return this;
	}

	@Override
	public MultiLaneTraversal whereQuorum(int minLanes) {
		this.minQuorumFilter = Math.max(1, minLanes);
		return this;
	}

	@Override
	public MultiLaneTraversal whereQuorum(int minLanes, long reqMask, long forbidMask) {
		if (minLanes > 0) {
			this.minQuorumFilter = Math.max(this.minQuorumFilter, minLanes);
		}
		steps.add(new Step(StepKind.QUORUM_INPLACE, null, null, Math.max(0, minLanes), reqMask, forbidMask));
		return this;
	}

	/**
	 * Executes greedy set cover over the collected multi-lane result.
	 */
	public List<Long> collectGreedySetCover(long targetMask, int maxNodes) {
		return collect().findGreedySetCover(targetMask, maxNodes);
	}

	@Override
	public MultiLaneResult collect() {
		QueryParams.Builder pb = QueryParams.builder();
		LoweredLanePipeline lowered = lowerPipeline(pb);
		String scm = wrapQuery(lowered.paramDecls, lowered.lets, lowered.curVar);

		long[] rawMasks;
		try (GraphContext ctx = GraphContext.of(snapshot)) {
			QueryResult qr = ctx.execute(QueryLanguage.IMPSCHEME, scm, pb.build());
			rawMasks = qr.toLaneFrontier();
		}

		org.impulsegraph.storage.csr.BinarySnapshotLoader.LoadedDomain loadedDom = (snapshot instanceof org.impulsegraph.storage.csr.GraphSnapshot gs)
				? gs.getDomain(domainName)
				: null;
		int resolvedN = (loadedDom != null)
				? (int) Math.max(0L, loadedDom.nodeCount())
				: (int) Math.max(Math.max(1L, domainNodeCount), rawMasks.length);
		long[] masks = new long[resolvedN];
		int copyLen = Math.min(resolvedN, rawMasks.length);
		for (int u = 0; u < copyLen; u++) {
			long m = rawMasks[u];
			if (minQuorumFilter > 0 && Long.bitCount(m) < minQuorumFilter) {
				m = 0L;
			}
			masks[u] = m;
		}
		return new DefaultMultiLaneResult(snapshot, domainName, domainId, resolvedN, laneCount, laneKeys, masks);
	}

	@Override
	public Traversal<ImpulseBitSet> toQuorumTraversal(int minLanes) {
		QueryParams.Builder pb = QueryParams.builder();
		LoweredLanePipeline lowered = lowerPipeline(pb);
		lowered.paramDecls.append(" (param $__q i64)");
		pb.bindLong("__q", Math.max(Math.max(1, minLanes), this.minQuorumFilter));
		String body = "(collect :frontier-bitset \"result\" (lane-filter-quorum " + lowered.curVar + " $__q))";
		String scm = wrapQuery(lowered.paramDecls, lowered.lets, body);
		try (GraphContext ctx = GraphContext.of(snapshot)) {
			QueryResult qr = ctx.execute(QueryLanguage.IMPSCHEME, scm, pb.build());
			return snapshot.domain(domainName).from(qr.toBitSet());
		}
	}

	@Override
	public SteinerSubgraph toSteinerSubgraph(int minConceptQuorum) {
		throw new UnsupportedOperationException(
				"Steiner subgraph edge-pair extraction is not supported natively in ImpulseVM v0.11 (AGENTS.md §3.16)");
	}

	// =========================================================================
	// Canonical v0.11 ImpScheme Lowering
	// =========================================================================

	private record LoweredLanePipeline(StringBuilder paramDecls, StringBuilder lets, String curVar) {
	}

	private LoweredLanePipeline lowerPipeline(QueryParams.Builder pb) {
		String resolvedStartDom = resolveStartDomain();
		StringBuilder paramDecls = new StringBuilder();
		StringBuilder lets = new StringBuilder();
		int[] varSeq = {0};
		int[] maskSeq = {0};
		boolean[] outageMaskBound = {false};

		String curVar = "lf0";
		switch (initKind) {
			case SEEDS, OUTAGES -> {
				paramDecls.append(" (param $__seeds (vec i64))");
				pb.bindLongVector("__seeds", initSeeds);
				lets.append(" (").append(curVar).append(" (lane-init-seeds \"").append(escapeScm(resolvedStartDom))
						.append("\" $__seeds))");
			}
			case GROUPS -> {
				paramDecls.append(" (param $__gnodes (vec i64)) (param $__glanes (vec i64))");
				pb.bindLongVector("__gnodes", initGroupNodes);
				pb.bindLongVector("__glanes", initGroupLanes);
				lets.append(" (").append(curVar).append(" (lane-init-groups \"").append(escapeScm(resolvedStartDom))
						.append("\" $__gnodes $__glanes))");
			}
		}

		for (Step s : steps) {
			switch (s.kind) {
				case WALK_FWD -> {
					String nextVar = "lf" + (++varSeq[0]);
					String expr = buildForwardWalkExpr(s.rel, curVar, pb, paramDecls, outageMaskBound);
					lets.append(" (").append(nextVar).append(' ').append(expr).append(')');
					curVar = nextVar;
				}
				case WALK_REV -> {
					String nextVar = "lf" + (++varSeq[0]);
					lets.append(" (").append(nextVar).append(" (lane-walk :rev \"").append(escapeScm(s.rel))
							.append("\" ").append(curVar).append("))");
					curVar = nextVar;
				}
				case WALK_BOTH -> {
					String nextVar = "lf" + (++varSeq[0]);
					lets.append(" (").append(nextVar).append(" (lane-walk :both \"").append(escapeScm(s.rel))
							.append("\" ").append(curVar).append("))");
					curVar = nextVar;
				}
				case REPEAT_UNTIL_STABLE -> {
					String nextVar = "lf" + (++varSeq[0]);
					lets.append(" (").append(nextVar).append(" (lane-walk :fwd \"").append(escapeScm(s.rel))
							.append("\" ").append(curVar).append(" :transitive*))");
					curVar = nextVar;
				}
				case OUT_UNION -> {
					String expr = buildForwardWalkExpr(s.rels.get(0), curVar, pb, paramDecls, outageMaskBound);
					for (int i = 1; i < s.rels.size(); i++) {
						String next = buildForwardWalkExpr(s.rels.get(i), curVar, pb, paramDecls, outageMaskBound);
						expr = "(set-union " + expr + " " + next + ")";
					}
					String nextVar = "lf" + (++varSeq[0]);
					lets.append(" (").append(nextVar).append(' ').append(expr).append(')');
					curVar = nextVar;
				}
				case IN_UNION -> {
					String expr = "(lane-walk :rev \"" + escapeScm(s.rels.get(0)) + "\" " + curVar + ")";
					for (int i = 1; i < s.rels.size(); i++) {
						String next = "(lane-walk :rev \"" + escapeScm(s.rels.get(i)) + "\" " + curVar + ")";
						expr = "(set-union " + expr + " " + next + ")";
					}
					String nextVar = "lf" + (++varSeq[0]);
					lets.append(" (").append(nextVar).append(' ').append(expr).append(')');
					curVar = nextVar;
				}
				case FIXPOINT_OUT -> {
					if (s.arg0 <= 0) {
						String nextVar = "lf" + (++varSeq[0]);
						lets.append(" (").append(nextVar).append(" (lane-walk :fwd \"").append(escapeScm(s.rel))
								.append("\" ").append(curVar).append(" :transitive*))");
						curVar = nextVar;
					} else {
						int hops = Math.min(s.arg0, 64);
						for (int h = 0; h < hops; h++) {
							String stepExpr = buildForwardWalkExpr(s.rel, curVar, pb, paramDecls, outageMaskBound);
							String nextVar = "lf" + (++varSeq[0]);
							lets.append(" (").append(nextVar).append(" (set-union ").append(curVar).append(' ')
									.append(stepExpr).append("))");
							curVar = nextVar;
						}
					}
				}
				case PRUNE_MASK -> {
					String pName = "__mask" + (maskSeq[0]++);
					paramDecls.append(" (param $").append(pName).append(" i64)");
					pb.bindLong(pName, s.reqMask);
					String op = (s.arg0 == 1) ? "lane-keep-mask" : "lane-prune-mask";
					String nextVar = "lf" + (++varSeq[0]);
					lets.append(" (").append(nextVar).append(" (").append(op).append(' ').append(curVar).append(" $")
							.append(pName).append("))");
					curVar = nextVar;
				}
				case QUORUM_INPLACE -> {
					if (s.forbidMask != 0L) {
						String pName = "__mask" + (maskSeq[0]++);
						paramDecls.append(" (param $").append(pName).append(" i64)");
						pb.bindLong(pName, s.forbidMask);
						String nextVar = "lf" + (++varSeq[0]);
						lets.append(" (").append(nextVar).append(" (lane-prune-mask ").append(curVar).append(" $")
								.append(pName).append("))");
						curVar = nextVar;
					}
					if (s.reqMask != 0L) {
						String pName = "__mask" + (maskSeq[0]++);
						paramDecls.append(" (param $").append(pName).append(" i64)");
						pb.bindLong(pName, s.reqMask);
						String nextVar = "lf" + (++varSeq[0]);
						lets.append(" (").append(nextVar).append(" (lane-keep-mask ").append(curVar).append(" $")
								.append(pName).append("))");
						curVar = nextVar;
					}
				}
			}
		}

		return new LoweredLanePipeline(paramDecls, lets, curVar);
	}

	private String buildForwardWalkExpr(String rel, String curVar, QueryParams.Builder pb, StringBuilder paramDecls,
			boolean[] outageMaskBound) {
		if (initKind == InitKind.OUTAGES && rel.equals(outageRelation) && trippedEdgeIdsPerLane != null) {
			RelationSnapshot relSnap = snapshot.getRelationSnapshot(rel);
			if (relSnap != null) {
				if (!outageMaskBound[0]) {
					int edgeCount = Math.toIntExact(relSnap.getEdgeCount());
					long[] edgeMask = new long[edgeCount];
					Arrays.fill(edgeMask, -1L);
					for (int b = 0; b < trippedEdgeIdsPerLane.size() && b < 64; b++) {
						long clearBit = ~(1L << b);
						for (Integer eid : trippedEdgeIdsPerLane.get(b)) {
							if (eid != null && eid >= 0 && eid < edgeCount) {
								edgeMask[eid] &= clearBit;
							}
						}
					}
					paramDecls.append(" (param $__emask (vec i64))");
					pb.bindLongVector("__emask", edgeMask);
					outageMaskBound[0] = true;
				}
				return "(lane-walk-edge-masked \"" + escapeScm(rel) + "\" " + curVar + " $__emask)";
			}
		}
		return "(lane-walk :fwd \"" + escapeScm(rel) + "\" " + curVar + ")";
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
		return startDomain;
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
