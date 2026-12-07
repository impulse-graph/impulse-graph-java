package org.impulsegraph.vm.statement;

import org.impulsegraph.api.Decimal64;
import org.impulsegraph.api.ImpulseGraphSnapshot;
import org.impulsegraph.api.bitset.ImpulseBitSet;
import org.impulsegraph.api.context.GraphContext;
import org.impulsegraph.api.context.QueryLanguage;
import org.impulsegraph.api.context.QueryParams;
import org.impulsegraph.api.context.QueryResult;
import org.impulsegraph.api.statement.ImpulseStatement;
import org.impulsegraph.api.statement.RowReader;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * SQLite-style parameterized prepared statement implementation backed by
 * {@link GraphContext}.
 *
 * @deprecated Since 0.11.0. Use {@link GraphContext} ({@code impCypher},
 *             {@code impK}, {@code impLog}, {@code impScheme}) instead.
 */
@Deprecated(since = "0.11.0")
public class ImpulseStatementImpl implements ImpulseStatement {

	private record TypedBinding(QueryParams.Kind kind, Object value) {
	}

	private record ArrowHop(String dir, String relation) {
	}

	private final ImpulseGraphSnapshot snapshot;
	private final String queryString;
	private final Map<String, TypedBinding> namedBindings = new LinkedHashMap<>();
	private final Map<Integer, TypedBinding> positionalBindings = new LinkedHashMap<>();
	private GraphContext context;
	private boolean closed = false;

	public ImpulseStatementImpl(ImpulseGraphSnapshot snapshot, String queryString) {
		this.snapshot = Objects.requireNonNull(snapshot, "snapshot must not be null");
		this.queryString = Objects.requireNonNull(queryString, "queryString must not be null");
	}

	@Override
	public ImpulseStatement bindNode(String param, long nodeId) {
		Objects.requireNonNull(param, "param must not be null");
		namedBindings.put(param, new TypedBinding(QueryParams.Kind.NODE, nodeId));
		return this;
	}

	@Override
	public ImpulseStatement bindNode(int paramIdx, long nodeId) {
		positionalBindings.put(paramIdx, new TypedBinding(QueryParams.Kind.NODE, nodeId));
		return this;
	}

	@Override
	public ImpulseStatement bindNodes(String param, long[] nodeIds) {
		Objects.requireNonNull(param, "param must not be null");
		Objects.requireNonNull(nodeIds, "nodeIds must not be null");
		namedBindings.put(param, new TypedBinding(QueryParams.Kind.NODES, nodeIds.clone()));
		return this;
	}

	@Override
	public ImpulseStatement bindNodes(int paramIdx, long[] nodeIds) {
		Objects.requireNonNull(nodeIds, "nodeIds must not be null");
		positionalBindings.put(paramIdx, new TypedBinding(QueryParams.Kind.NODES, nodeIds.clone()));
		return this;
	}

	@Override
	public ImpulseStatement bindBitset(String param, ImpulseBitSet bitset) {
		Objects.requireNonNull(param, "param must not be null");
		Objects.requireNonNull(bitset, "bitset must not be null");
		namedBindings.put(param, new TypedBinding(QueryParams.Kind.BITSET, bitset));
		return this;
	}

	@Override
	public ImpulseStatement bindLong(String param, long value) {
		Objects.requireNonNull(param, "param must not be null");
		namedBindings.put(param, new TypedBinding(QueryParams.Kind.LONG, value));
		return this;
	}

	@Override
	public ImpulseStatement bindDouble(String param, double value) {
		Objects.requireNonNull(param, "param must not be null");
		namedBindings.put(param, new TypedBinding(QueryParams.Kind.DOUBLE, value));
		return this;
	}

	@Override
	public ImpulseStatement bindString(String param, String value) {
		Objects.requireNonNull(param, "param must not be null");
		Objects.requireNonNull(value, "value must not be null");
		namedBindings.put(param, new TypedBinding(QueryParams.Kind.STRING, value));
		return this;
	}

	@Override
	public ImpulseStatement bindDecimal64(String param, Decimal64 value) {
		Objects.requireNonNull(param, "param must not be null");
		Objects.requireNonNull(value, "value must not be null");
		namedBindings.put(param, new TypedBinding(QueryParams.Kind.DECIMAL64, value));
		return this;
	}

	@Override
	public ImpulseStatement bindStrings(String param, Collection<String> values) {
		Objects.requireNonNull(param, "param must not be null");
		Objects.requireNonNull(values, "values must not be null");
		namedBindings.put(param, new TypedBinding(QueryParams.Kind.STRING_VECTOR, new ArrayList<>(values)));
		return this;
	}

	@Override
	public ImpulseStatement clearBindings() {
		namedBindings.clear();
		positionalBindings.clear();
		return this;
	}

	@Override
	public RowReader execute() {
		String trimmed = queryString.trim();
		if (!trimmed.startsWith("(") && !(trimmed.length() >= 6 && trimmed.regionMatches(true, 0, "MATCH ", 0, 6))) {
			return new BitSetRowReader(executeBitSet(), "result");
		}
		return executeQueryResult().rows();
	}

	@Override
	public ImpulseBitSet executeBitSet() {
		return executeQueryResult().toBitSet();
	}

	@Override
	public double executeScalar() {
		QueryResult qr = executeQueryResult();
		return qr.isScalarNull() ? Double.NaN : qr.toScalar();
	}

	@Override
	public long count() {
		return executeQueryResult().count();
	}

	@Override
	public long[] executeLaneFrontier() {
		return executeQueryResult().toLaneFrontier();
	}

	@Override
	public long[] executeNodeVector() {
		return executeQueryResult().toNodeVector();
	}

	@Override
	public float[] executeFloatVector() {
		return executeQueryResult().toFloatArray();
	}

	@Override
	public List<String> executeKeys() {
		QueryResult qr = executeQueryResult();
		if (!qr.schema().isEmpty() && "STR".equals(qr.schema().get(0).logicalType())) {
			return Collections.unmodifiableList(Arrays.asList(qr.toStringArray()));
		}
		long[] nodes = qr.toNodeVector();
		List<String> keys = new ArrayList<>(nodes.length);
		for (long id : nodes) {
			String key = null;
			for (String d : snapshot.getDomainNames()) {
				key = snapshot.getMetadata("domain." + d + ".id." + id);
				if (key != null) {
					break;
				}
			}
			keys.add(key != null ? key : ("node_" + id));
		}
		return Collections.unmodifiableList(keys);
	}

	@Override
	public Map<Integer, Object> executeValueMap() {
		QueryResult qr = executeQueryResult();
		if (qr.schema().size() < 2) {
			return Map.of();
		}
		boolean strVal = "STR".equals(qr.schema().get(1).logicalType());
		Map<Integer, Object> out = new LinkedHashMap<>();
		try (RowReader rr = qr.rows()) {
			while (rr.next()) {
				if (!rr.isNull(0)) {
					int key = (int) rr.getLong(0);
					Object val = rr.isNull(1) ? null : (strVal ? rr.getString(1) : rr.getDouble(1));
					out.put(key, val);
				}
			}
		}
		return Collections.unmodifiableMap(out);
	}

	private QueryResult executeQueryResult() {
		checkNotClosed();
		GraphContext ctx = ensureContext();
		String trimmed = queryString.trim();

		if (trimmed.startsWith("(")) {
			return ctx.execute(QueryLanguage.IMPSCHEME, trimmed, buildNamedQueryParams());
		}
		if (trimmed.length() >= 6 && trimmed.regionMatches(true, 0, "MATCH ", 0, 6)) {
			return ctx.execute(QueryLanguage.IMP_CYPHER, trimmed, buildNamedQueryParams());
		}

		// Arrow DSL pipeline: e.g. "FROM User WHERE id = $id -> out('knows') -> likes"
		return executeArrowPipeline(ctx, trimmed);
	}

	private QueryResult executeArrowPipeline(GraphContext ctx, String source) {
		String[] parts = source.split("->");
		String parsedDom = parseFromDomain(parts[0]);
		List<ArrowHop> hops = new ArrayList<>(Math.max(0, parts.length - 1));
		for (int i = 1; i < parts.length; i++) {
			String seg = parts[i].trim();
			if (seg.isEmpty()) {
				continue;
			}
			if (seg.startsWith("out(")) {
				String rel = extractParenArg(seg);
				if (rel != null) {
					hops.add(new ArrowHop(":fwd", rel));
				}
			} else if (seg.startsWith("in(")) {
				String rel = extractParenArg(seg);
				if (rel != null) {
					hops.add(new ArrowHop(":rev", rel));
				}
			} else if (seg.startsWith("both(")) {
				String rel = extractParenArg(seg);
				if (rel != null) {
					hops.add(new ArrowHop(":both", rel));
				}
			} else {
				String rel = seg.replace("'", "").replace("\"", "").trim();
				if (!rel.isEmpty()) {
					hops.add(new ArrowHop(":fwd", rel));
				}
			}
		}

		String startDom = resolveArrowStartDomain(parsedDom, hops);
		TypedBinding seed = resolvePrimarySeedBinding();

		QueryParams.Builder pb = QueryParams.builder();
		StringBuilder paramDecls = new StringBuilder();
		StringBuilder lets = new StringBuilder();
		String curVar;

		switch (seed.kind) {
			case NODE -> {
				paramDecls.append(" (param $__seed (id \"").append(escapeScm(startDom)).append("\"))");
				pb.bindNode("__seed", ((Number) seed.value).longValue());
				lets.append(" (f0 (seed \"").append(escapeScm(startDom)).append("\" $__seed))");
				curVar = "f0";
			}
			case NODES -> {
				paramDecls.append(" (param $__seed (frontier \"").append(escapeScm(startDom)).append("\"))");
				pb.bindNodes("__seed", (long[]) seed.value);
				curVar = "$__seed";
			}
			case BITSET -> {
				paramDecls.append(" (param $__seed (frontier \"").append(escapeScm(startDom)).append("\"))");
				pb.bindBitset("__seed", (ImpulseBitSet) seed.value);
				curVar = "$__seed";
			}
			default -> {
				paramDecls.append(" (param $__seed (id \"").append(escapeScm(startDom)).append("\"))");
				pb.bindNode("__seed", 0L);
				lets.append(" (f0 (seed \"").append(escapeScm(startDom)).append("\" $__seed))");
				curVar = "f0";
			}
		}

		int stepIdx = 0;
		for (ArrowHop hop : hops) {
			String nextVar = "f" + (++stepIdx);
			lets.append(" (").append(nextVar).append(" (walk ").append(hop.dir).append(" \"")
					.append(escapeScm(hop.relation)).append("\" ").append(curVar).append("))");
			curVar = nextVar;
		}

		String body = "(collect :frontier-bitset \"result\" " + curVar + ")";
		StringBuilder scm = new StringBuilder("(query").append(paramDecls);
		if (lets.length() > 0) {
			scm.append(" (let (").append(lets.toString().trim()).append(") ").append(body).append(')');
		} else {
			scm.append(' ').append(body);
		}
		scm.append(')');

		return ctx.execute(QueryLanguage.IMPSCHEME, scm.toString(), pb.build());
	}

	private QueryParams buildNamedQueryParams() {
		if (namedBindings.isEmpty()) {
			return QueryParams.empty();
		}
		QueryParams.Builder pb = QueryParams.builder();
		for (Map.Entry<String, TypedBinding> entry : namedBindings.entrySet()) {
			String name = entry.getKey();
			TypedBinding tb = entry.getValue();
			switch (tb.kind) {
				case NODE -> pb.bindNode(name, ((Number) tb.value).longValue());
				case NODES -> pb.bindNodes(name, (long[]) tb.value);
				case BITSET -> pb.bindBitset(name, (ImpulseBitSet) tb.value);
				case LONG -> pb.bindLong(name, ((Number) tb.value).longValue());
				case DOUBLE -> pb.bindDouble(name, ((Number) tb.value).doubleValue());
				case STRING -> pb.bindString(name, (String) tb.value);
				case DECIMAL64 -> pb.bindDecimal64(name, (Decimal64) tb.value);
				case STRING_VECTOR -> {
					@SuppressWarnings("unchecked")
					Collection<String> vals = (Collection<String>) tb.value;
					pb.bindStringVector(name, vals);
				}
				default -> throw new IllegalArgumentException("Unsupported binding kind: " + tb.kind);
			}
		}
		return pb.build();
	}

	private TypedBinding resolvePrimarySeedBinding() {
		for (TypedBinding tb : namedBindings.values()) {
			if (tb.kind == QueryParams.Kind.NODE || tb.kind == QueryParams.Kind.NODES
					|| tb.kind == QueryParams.Kind.BITSET) {
				return tb;
			}
		}
		TypedBinding pos1 = positionalBindings.get(1);
		if (pos1 != null) {
			return pos1;
		}
		return new TypedBinding(QueryParams.Kind.NODE, 0L);
	}

	private String resolveArrowStartDomain(String parsedDom, List<ArrowHop> hops) {
		Set<String> doms = snapshot.getDomainNames();
		if (doms != null && !doms.isEmpty()) {
			if (parsedDom != null && doms.contains(parsedDom)) {
				return parsedDom;
			}
			if (parsedDom != null) {
				for (String d : doms) {
					if (d.equalsIgnoreCase(parsedDom)) {
						return d;
					}
				}
			}
			if (doms.size() == 1) {
				return doms.iterator().next();
			}
		}
		if (!hops.isEmpty()) {
			ArrowHop first = hops.get(0);
			String inferred = ":rev".equals(first.dir)
					? snapshot.getRelationTargetDomainName(first.relation)
					: snapshot.getRelationSourceDomainName(first.relation);
			if (inferred != null && !inferred.isBlank()) {
				return inferred;
			}
		}
		return (parsedDom != null && !parsedDom.isBlank()) ? parsedDom : "node";
	}

	private static String parseFromDomain(String header) {
		if (header == null) {
			return null;
		}
		String trimmed = header.trim();
		if (trimmed.length() >= 5 && trimmed.regionMatches(true, 0, "FROM ", 0, 5)) {
			String rest = trimmed.substring(5).trim();
			int end = 0;
			while (end < rest.length() && !Character.isWhitespace(rest.charAt(end))) {
				end++;
			}
			if (end > 0) {
				return rest.substring(0, end).replace("'", "").replace("\"", "");
			}
		}
		return null;
	}

	private static String extractParenArg(String seg) {
		int start = seg.indexOf('(');
		int end = seg.indexOf(')', start);
		if (start >= 0 && end > start) {
			return seg.substring(start + 1, end).replace("'", "").replace("\"", "").trim();
		}
		return null;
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

	private GraphContext ensureContext() {
		if (context == null) {
			context = GraphContext.of(snapshot);
		}
		return context;
	}

	private void checkNotClosed() {
		if (closed) {
			throw new IllegalStateException("Statement is already closed");
		}
	}

	@Override
	public void close() {
		closed = true;
		namedBindings.clear();
		positionalBindings.clear();
		if (context != null) {
			context.close();
			context = null;
		}
	}
}
