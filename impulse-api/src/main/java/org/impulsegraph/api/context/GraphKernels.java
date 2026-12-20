package org.impulsegraph.api.context;

import java.util.Objects;
import java.util.function.Function;

/**
 * Typed fluent facade over all 16 {@code OP_GRAPH_KERNEL} ({@code 0x3B}) subops
 * ({@code 0..15}), executing natively through the Impulse VM via ImpK
 * compilation and {@link GraphContext}'s plan cache.
 */
public final class GraphKernels {

	private final Function<String, QueryResult> executor;

	GraphKernels(Function<String, QueryResult> executor) {
		this.executor = Objects.requireNonNull(executor, "executor must not be null");
	}

	private static String q(String s) {
		Objects.requireNonNull(s, "identifier must not be null");
		return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
	}

	private static String formatSeeds(long[] seeds) {
		Objects.requireNonNull(seeds, "seeds must not be null");
		if (seeds.length == 0) {
			throw new IllegalArgumentException("seeds must not be empty");
		}
		StringBuilder sb = new StringBuilder("[");
		for (int i = 0; i < seeds.length; i++) {
			if (i > 0) {
				sb.append(", ");
			}
			sb.append(seeds[i]);
		}
		sb.append(']');
		return sb.toString();
	}

	/** Subop 0: Afforest Weakly Connected Components ({@code VecU64}). */
	public QueryResult cc(String relation) {
		return executor.apply("r = cc(" + q(relation) + ")");
	}

	/** Subop 1: Exact k-core coreness numbers ({@code VecU64}). */
	public QueryResult kcore(String relation) {
		return executor.apply("r = kcore(" + q(relation) + ")");
	}

	/** Subop 2: k-core frontier bitset of vertices with coreness &ge; {@code k}. */
	public QueryResult kcoreFrontier(String relation, int k) {
		return executor.apply("r = kcore_frontier(" + q(relation) + ", " + k + ")");
	}

	/** Subop 3: Exact global triangle count ({@code ScalarU64}). */
	public QueryResult triangles(String relation) {
		return executor.apply("r = triangles(" + q(relation) + ")");
	}

	/** Subop 4: Per-vertex triangle counts ({@code VecU64}). */
	public QueryResult trianglesVec(String relation) {
		return executor.apply("r = triangles_vec(" + q(relation) + ")");
	}

	/** Subop 5: Direction-optimizing BFS hop distances ({@code VecI64}). */
	public QueryResult bfsLevels(String relation, long seedNode) {
		return bfsLevels(relation, seedNode, 0);
	}

	/** Subop 5: Direction-optimizing BFS hop distances with optional depth cap. */
	public QueryResult bfsLevels(String relation, long seedNode, int maxDepth) {
		return executor.apply(maxDepth > 0
				? "r = bfs_levels(" + q(relation) + ", " + seedNode + ", " + maxDepth + ")"
				: "r = bfs_levels(" + q(relation) + ", " + seedNode + ")");
	}

	/** Subop 5: Multi-source BFS hop distances ({@code VecI64}). */
	public QueryResult bfsLevels(String relation, long[] seedNodes, int maxDepth) {
		String seeds = formatSeeds(seedNodes);
		return executor.apply(maxDepth > 0
				? "r = bfs_levels(" + q(relation) + ", " + seeds + ", " + maxDepth + ")"
				: "r = bfs_levels(" + q(relation) + ", " + seeds + ")");
	}

	/** Subop 6: Direction-optimizing BFS predecessor tree ({@code VecI64}). */
	public QueryResult bfsParent(String relation, long seedNode) {
		return bfsParent(relation, seedNode, 0);
	}

	/**
	 * Subop 6: Direction-optimizing BFS predecessor tree with optional depth cap.
	 */
	public QueryResult bfsParent(String relation, long seedNode, int maxDepth) {
		return executor.apply(maxDepth > 0
				? "r = bfs_parent(" + q(relation) + ", " + seedNode + ", " + maxDepth + ")"
				: "r = bfs_parent(" + q(relation) + ", " + seedNode + ")");
	}

	/** Subop 6: Multi-source BFS predecessor tree ({@code VecI64}). */
	public QueryResult bfsParent(String relation, long[] seedNodes, int maxDepth) {
		String seeds = formatSeeds(seedNodes);
		return executor.apply(maxDepth > 0
				? "r = bfs_parent(" + q(relation) + ", " + seeds + ", " + maxDepth + ")"
				: "r = bfs_parent(" + q(relation) + ", " + seeds + ")");
	}

	/** Subop 7: Unweighted Delta-stepping SSSP distances ({@code VecF64}). */
	public QueryResult ssspDelta(String relation, long seedNode) {
		return ssspDelta(relation, seedNode, null);
	}

	/** Subop 7: Weighted Delta-stepping SSSP distances ({@code VecF64}). */
	public QueryResult ssspDelta(String relation, long seedNode, String weightAttr) {
		return executor.apply(weightAttr != null && !weightAttr.isEmpty()
				? "r = sssp_delta(" + q(relation) + ", " + seedNode + ", " + q(weightAttr) + ")"
				: "r = sssp_delta(" + q(relation) + ", " + seedNode + ")");
	}

	/** Subop 7: Multi-source Delta-stepping SSSP distances ({@code VecF64}). */
	public QueryResult ssspDelta(String relation, long[] seedNodes, String weightAttr) {
		String seeds = formatSeeds(seedNodes);
		return executor.apply(weightAttr != null && !weightAttr.isEmpty()
				? "r = sssp_delta(" + q(relation) + ", " + seeds + ", " + q(weightAttr) + ")"
				: "r = sssp_delta(" + q(relation) + ", " + seeds + ")");
	}

	/** Subop 8: Pull-based PageRank ({@code VecF64}). */
	public QueryResult pagerankPull(String relation, double damping, int iters) {
		return executor.apply("r = pagerank_pull(" + q(relation) + ", " + damping + ", " + iters + ")");
	}

	/**
	 * Subop 9: Forward-Backward + Coloring Strongly Connected Components
	 * ({@code VecU64}).
	 */
	public QueryResult scc(String relation) {
		return executor.apply("r = scc(" + q(relation) + ")");
	}

	/** Subop 10: Kahn's topological sort ({@code VecU64}). */
	public QueryResult topoSort(String relation) {
		return executor.apply("r = topo_sort(" + q(relation) + ")");
	}

	/** Subop 11: Label Propagation community detection ({@code VecU64}). */
	public QueryResult lpa(String relation, int iters) {
		return executor.apply("r = lpa(" + q(relation) + ", " + iters + ")");
	}

	/**
	 * Subop 12: Unweighted Boruvka Minimum Spanning Forest total weight
	 * ({@code ScalarF64}).
	 */
	public QueryResult msfBoruvka(String relation) {
		return msfBoruvka(relation, null);
	}

	/**
	 * Subop 12: Weighted Boruvka Minimum Spanning Forest total weight
	 * ({@code ScalarF64}).
	 */
	public QueryResult msfBoruvka(String relation, String weightAttr) {
		return executor.apply(weightAttr != null && !weightAttr.isEmpty()
				? "r = msf_boruvka(" + q(relation) + ", " + q(weightAttr) + ")"
				: "r = msf_boruvka(" + q(relation) + ")");
	}

	/** Subop 13: Andersen-Chung-Lang Personalized PageRank ({@code VecF64}). */
	public QueryResult pprAcl(String relation, long seedNode, double alpha, int epsExp) {
		return executor.apply("r = ppr_acl(" + q(relation) + ", " + seedNode + ", " + alpha + ", " + epsExp + ")");
	}

	/** Subop 13: Multi-source ACL Personalized PageRank ({@code VecF64}). */
	public QueryResult pprAcl(String relation, long[] seedNodes, double alpha, int epsExp) {
		return executor.apply(
				"r = ppr_acl(" + q(relation) + ", " + formatSeeds(seedNodes) + ", " + alpha + ", " + epsExp + ")");
	}

	/**
	 * Subop 14: Common Neighbors link prediction from {@code srcNode}
	 * ({@code VecU64}).
	 */
	public QueryResult linkPredCn(String relation, long srcNode) {
		return executor.apply("r = link_pred_cn(" + q(relation) + ", " + srcNode + ")");
	}

	/** Subop 15: Jaccard link prediction from {@code srcNode} ({@code VecF64}). */
	public QueryResult linkPredJaccard(String relation, long srcNode) {
		return executor.apply("r = link_pred_jaccard(" + q(relation) + ", " + srcNode + ")");
	}
}
