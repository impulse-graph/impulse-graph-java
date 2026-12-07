package org.impulsegraph.compiler.datalog;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Validates that a Datalog (ImpLog) program has no cycles containing a negated
 * dependency edge (stratifiable negation).
 */
public final class StratificationValidator {

	public record DependencyEdge(String from, String to, boolean negated) {
		public DependencyEdge {
			Objects.requireNonNull(from, "from must not be null");
			Objects.requireNonNull(to, "to must not be null");
		}
	}

	private StratificationValidator() {
	}

	public static void validate(List<DependencyEdge> edges) {
		Objects.requireNonNull(edges, "edges must not be null");
		Set<String> predicates = new LinkedHashSet<>();
		Map<String, List<DependencyEdge>> adj = new HashMap<>();

		for (DependencyEdge edge : edges) {
			predicates.add(edge.from());
			predicates.add(edge.to());
			adj.computeIfAbsent(edge.from(), k -> new ArrayList<>()).add(edge);
		}

		// O(V + E) iterative Tarjan SCC algorithm
		Map<String, Integer> index = new HashMap<>();
		Map<String, Integer> lowlink = new HashMap<>();
		Set<String> onStack = new HashSet<>();
		Deque<String> tarjanStack = new ArrayDeque<>();
		Map<String, Integer> sccId = new HashMap<>();
		int nextIndex = 0;
		int nextSccId = 0;

		record Frame(String node, List<DependencyEdge> outgoing, int edgeIdx) {
		}
		Deque<Frame> callStack = new ArrayDeque<>();

		for (String start : predicates) {
			if (index.containsKey(start)) {
				continue;
			}
			index.put(start, nextIndex);
			lowlink.put(start, nextIndex);
			nextIndex++;
			tarjanStack.push(start);
			onStack.add(start);
			callStack.push(new Frame(start, adj.getOrDefault(start, List.of()), 0));

			while (!callStack.isEmpty()) {
				Frame f = callStack.pop();
				String v = f.node();
				List<DependencyEdge> outgoing = f.outgoing();
				int i = f.edgeIdx();

				if (i < outgoing.size()) {
					callStack.push(new Frame(v, outgoing, i + 1));
					String w = outgoing.get(i).to();
					if (!index.containsKey(w)) {
						index.put(w, nextIndex);
						lowlink.put(w, nextIndex);
						nextIndex++;
						tarjanStack.push(w);
						onStack.add(w);
						callStack.push(new Frame(w, adj.getOrDefault(w, List.of()), 0));
					} else if (onStack.contains(w)) {
						lowlink.put(v, Math.min(lowlink.get(v), index.get(w)));
					}
				} else {
					if (lowlink.get(v).equals(index.get(v))) {
						int currentScc = nextSccId++;
						while (true) {
							String w = tarjanStack.pop();
							onStack.remove(w);
							sccId.put(w, currentScc);
							if (w.equals(v)) {
								break;
							}
						}
					}
					if (!callStack.isEmpty()) {
						String parent = callStack.peek().node();
						lowlink.put(parent, Math.min(lowlink.get(parent), lowlink.get(v)));
					}
				}
			}
		}

		for (DependencyEdge edge : edges) {
			if (edge.negated() && Objects.equals(sccId.get(edge.from()), sccId.get(edge.to()))) {
				throw new IllegalArgumentException(
						"Datalog Stratification Error: Non-stratifiable negation cycle detected involving predicate: "
								+ edge.from());
			}
		}
	}

	public static boolean isRecursive(String predicate, List<DependencyEdge> edges) {
		Map<String, List<String>> adj = new HashMap<>();
		for (DependencyEdge e : edges) {
			if (!e.negated()) {
				adj.computeIfAbsent(e.from(), k -> new ArrayList<>()).add(e.to());
			}
		}
		Set<String> visited = new HashSet<>();
		List<String> queue = new ArrayList<>(adj.getOrDefault(predicate, List.of()));
		while (!queue.isEmpty()) {
			String cur = queue.remove(queue.size() - 1);
			if (cur.equals(predicate)) {
				return true;
			}
			if (visited.add(cur)) {
				queue.addAll(adj.getOrDefault(cur, List.of()));
			}
		}
		return false;
	}
}
