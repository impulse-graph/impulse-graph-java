package org.impulsegraph.api.context;

import org.impulsegraph.api.Decimal64;
import org.impulsegraph.api.bitset.ImpulseBitSet;
import org.impulsegraph.api.bitset.OffHeapBitSet;
import org.impulsegraph.api.sidecar.DomainSidecar;

import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable per-execution parameter bag for {@link GraphContext} queries.
 *
 * <p>
 * Parameter names are normalized to start with {@code "$"} (passing either
 * {@code "seed"} or {@code "$seed"} binds the same slot). Supports node seeds,
 * frontiers ({@link FrontierHandle} / {@link ImpulseBitSet}), scalars, and
 * comprehensive typed vectors ({@code boolean[]}, {@code int[]},
 * {@code long[]}, {@code float[]}, {@code double[]}, {@code Decimal64[]},
 * {@code String[]}).
 */
public final class QueryParams {

	public enum Kind {
		NODE, NODES, FRONTIER, BITSET, BOOL, INT, LONG, FLOAT, DOUBLE, DECIMAL64, STRING, BOOL_VECTOR, INT_VECTOR, LONG_VECTOR, FLOAT_VECTOR, DOUBLE_VECTOR, DECIMAL64_VECTOR, STRING_VECTOR, SIDECAR
	}

	/**
	 * Typed bound parameter entry. Mutable arrays and {@link ImpulseBitSet} values
	 * are defensively copied on construction and retrieval.
	 */
	public record BoundValue(Kind kind, Object value, String canonicalType) {
		public BoundValue {
			Objects.requireNonNull(kind, "kind must not be null");
			Objects.requireNonNull(value, "value must not be null");
			Objects.requireNonNull(canonicalType, "canonicalType must not be null");
			value = defensiveCopy(value);
		}

		@Override
		public Object value() {
			return defensiveCopy(value);
		}

		@Override
		public boolean equals(Object o) {
			if (this == o) {
				return true;
			}
			if (!(o instanceof BoundValue other)) {
				return false;
			}
			return kind == other.kind && canonicalType.equals(other.canonicalType)
					&& valuesEqual(this.value, other.value);
		}

		@Override
		public int hashCode() {
			int result = Objects.hash(kind, canonicalType);
			result = 31 * result + valueHashCode(this.value);
			return result;
		}

		private static Object defensiveCopy(Object val) {
			if (val instanceof boolean[] a) {
				return a.clone();
			}
			if (val instanceof int[] a) {
				return a.clone();
			}
			if (val instanceof long[] a) {
				return a.clone();
			}
			if (val instanceof float[] a) {
				return a.clone();
			}
			if (val instanceof double[] a) {
				return a.clone();
			}
			if (val instanceof Decimal64[] a) {
				return a.clone();
			}
			if (val instanceof String[] a) {
				return a.clone();
			}
			if (val instanceof ImpulseBitSet bs) {
				return OffHeapBitSet.heapCopy(bs);
			}
			if (val instanceof byte[] a) {
				return a.clone();
			}
			if (val instanceof short[] a) {
				return a.clone();
			}
			if (val instanceof char[] a) {
				return a.clone();
			}
			if (val instanceof Object[] a) {
				return a.clone();
			}
			return val;
		}

		private static boolean valuesEqual(Object a, Object b) {
			if (a == b) {
				return true;
			}
			if (a == null || b == null) {
				return false;
			}
			if (a instanceof boolean[] x && b instanceof boolean[] y) {
				return Arrays.equals(x, y);
			}
			if (a instanceof int[] x && b instanceof int[] y) {
				return Arrays.equals(x, y);
			}
			if (a instanceof long[] x && b instanceof long[] y) {
				return Arrays.equals(x, y);
			}
			if (a instanceof float[] x && b instanceof float[] y) {
				return Arrays.equals(x, y);
			}
			if (a instanceof double[] x && b instanceof double[] y) {
				return Arrays.equals(x, y);
			}
			if (a instanceof byte[] x && b instanceof byte[] y) {
				return Arrays.equals(x, y);
			}
			if (a instanceof short[] x && b instanceof short[] y) {
				return Arrays.equals(x, y);
			}
			if (a instanceof char[] x && b instanceof char[] y) {
				return Arrays.equals(x, y);
			}
			if (a instanceof Object[] x && b instanceof Object[] y) {
				return a.getClass() == b.getClass() && Arrays.equals(x, y);
			}
			if (a instanceof ImpulseBitSet x && b instanceof ImpulseBitSet y) {
				return x.cardinality() == y.cardinality() && x.isSubsetOf(y);
			}
			return Objects.equals(a, b);
		}

		private static int valueHashCode(Object v) {
			if (v instanceof boolean[] x) {
				return Arrays.hashCode(x);
			}
			if (v instanceof int[] x) {
				return Arrays.hashCode(x);
			}
			if (v instanceof long[] x) {
				return Arrays.hashCode(x);
			}
			if (v instanceof float[] x) {
				return Arrays.hashCode(x);
			}
			if (v instanceof double[] x) {
				return Arrays.hashCode(x);
			}
			if (v instanceof byte[] x) {
				return Arrays.hashCode(x);
			}
			if (v instanceof short[] x) {
				return Arrays.hashCode(x);
			}
			if (v instanceof char[] x) {
				return Arrays.hashCode(x);
			}
			if (v instanceof Object[] x) {
				return Arrays.hashCode(x);
			}
			if (v instanceof ImpulseBitSet x) {
				int h = 1;
				for (int bit = x.nextSetBit(0); bit >= 0; bit = (bit == Integer.MAX_VALUE)
						? -1
						: x.nextSetBit(bit + 1)) {
					h = 31 * h + bit;
				}
				return h;
			}
			return Objects.hashCode(v);
		}
	}

	private static final QueryParams EMPTY = new QueryParams(Map.of(), Map.of());

	private final Map<String, BoundValue> entries;
	private final Map<String, String> typeSignature;

	private QueryParams(Map<String, BoundValue> entries, Map<String, String> typeSignature) {
		this.entries = Collections.unmodifiableMap(entries);
		this.typeSignature = Collections.unmodifiableMap(typeSignature);
	}

	public static QueryParams empty() {
		return EMPTY;
	}

	public static Builder builder() {
		return new Builder();
	}

	public boolean isEmpty() {
		return entries.isEmpty();
	}

	public int size() {
		return entries.size();
	}

	public Map<String, BoundValue> entries() {
		return entries;
	}

	public BoundValue get(String name) {
		return entries.get(normalizeName(name));
	}

	/**
	 * Returns canonical parameter type declarations (e.g.
	 * {@code "$min" -> "DECIMAL(10, 2)"}) used both for schema-guided compilation
	 * and proc-cache {@code PlanKey} isolation.
	 */
	public Map<String, String> paramTypeSignature() {
		return typeSignature;
	}

	public static String normalizeName(String name) {
		Objects.requireNonNull(name, "param name must not be null");
		String trimmed = name.trim();
		if (trimmed.isEmpty() || "$".equals(trimmed)) {
			throw new IllegalArgumentException("param name must not be blank or bare '$'");
		}
		String ident = trimmed.startsWith("$") ? trimmed.substring(1) : trimmed;
		if (!isValidParamIdent(ident)) {
			throw new IllegalArgumentException(
					"Invalid parameter name '" + name + "': must match ^[A-Za-z_][A-Za-z0-9_]*$");
		}
		return "$" + ident;
	}

	private static boolean isValidParamIdent(String ident) {
		if (ident == null || ident.isEmpty()) {
			return false;
		}
		char c0 = ident.charAt(0);
		if (!((c0 >= 'A' && c0 <= 'Z') || (c0 >= 'a' && c0 <= 'z') || c0 == '_')) {
			return false;
		}
		for (int i = 1; i < ident.length(); i++) {
			char c = ident.charAt(i);
			if (!((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_')) {
				return false;
			}
		}
		return true;
	}

	public static final class Builder {
		private final Map<String, BoundValue> entries = new LinkedHashMap<>();
		private final Map<String, String> typeSignature = new LinkedHashMap<>();

		private Builder() {
		}

		private Builder put(String name, Kind kind, Object value, String canonicalType) {
			String key = normalizeName(name);
			entries.put(key, new BoundValue(kind, value, canonicalType));
			if (!canonicalType.isEmpty()) {
				typeSignature.put(key, canonicalType);
			} else {
				typeSignature.remove(key);
			}
			return this;
		}

		// --- Frontier / Node seeds ---

		public Builder bindNode(String name, long nodeId) {
			return put(name, Kind.NODE, nodeId, "NODE");
		}

		public Builder bindNodes(String name, long[] nodeIds) {
			Objects.requireNonNull(nodeIds, "nodeIds must not be null");
			return put(name, Kind.NODES, nodeIds, "FRONTIER");
		}

		public Builder bindNodes(String name, int[] nodeIds) {
			Objects.requireNonNull(nodeIds, "nodeIds must not be null");
			long[] copy = new long[nodeIds.length];
			for (int i = 0; i < nodeIds.length; i++) {
				copy[i] = Integer.toUnsignedLong(nodeIds[i]);
			}
			return put(name, Kind.NODES, copy, "FRONTIER");
		}

		public Builder bindNodes(String name, Collection<? extends Number> nodeIds) {
			Objects.requireNonNull(nodeIds, "nodeIds must not be null");
			long[] copy = new long[nodeIds.size()];
			int i = 0;
			for (Number n : nodeIds) {
				copy[i++] = Objects.requireNonNull(n, "nodeId element must not be null").longValue();
			}
			return put(name, Kind.NODES, copy, "FRONTIER");
		}

		public Builder bindFrontier(String name, FrontierHandle frontier) {
			Objects.requireNonNull(frontier, "frontier must not be null");
			return put(name, Kind.FRONTIER, frontier, "FRONTIER");
		}

		public Builder bindBitset(String name, ImpulseBitSet bitset) {
			Objects.requireNonNull(bitset, "bitset must not be null");
			return put(name, Kind.BITSET, bitset, "FRONTIER");
		}

		// --- Scalars ---

		public Builder bindBool(String name, boolean value) {
			return put(name, Kind.BOOL, value, "BOOL");
		}

		public Builder bindInt(String name, int value) {
			return put(name, Kind.INT, value, "I64");
		}

		public Builder bindLong(String name, long value) {
			return put(name, Kind.LONG, value, "I64");
		}

		public Builder bindFloat(String name, float value) {
			return put(name, Kind.FLOAT, value, "F64");
		}

		public Builder bindDouble(String name, double value) {
			return put(name, Kind.DOUBLE, value, "F64");
		}

		public Builder bindDecimal64(String name, Decimal64 value) {
			Objects.requireNonNull(value, "Decimal64 value must not be null");
			String decType = "DECIMAL(" + value.precision() + ", " + value.scale() + ")";
			return put(name, Kind.DECIMAL64, value, decType);
		}

		public Builder bindString(String name, String value) {
			Objects.requireNonNull(value, "String value must not be null");
			return put(name, Kind.STRING, value, "STR");
		}

		// --- Comprehensive Typed Vectors ---

		public Builder bindBoolVector(String name, boolean[] values) {
			Objects.requireNonNull(values, "boolean[] values must not be null");
			return put(name, Kind.BOOL_VECTOR, values, "VEC<BOOL>");
		}

		public Builder bindIntVector(String name, int[] values) {
			Objects.requireNonNull(values, "int[] values must not be null");
			return put(name, Kind.INT_VECTOR, values, "VEC<I64>");
		}

		public Builder bindLongVector(String name, long[] values) {
			Objects.requireNonNull(values, "long[] values must not be null");
			return put(name, Kind.LONG_VECTOR, values, "VEC<I64>");
		}

		public Builder bindFloatVector(String name, float[] values) {
			Objects.requireNonNull(values, "float[] values must not be null");
			return put(name, Kind.FLOAT_VECTOR, values, "VEC<F64>");
		}

		public Builder bindDoubleVector(String name, double[] values) {
			Objects.requireNonNull(values, "double[] values must not be null");
			return put(name, Kind.DOUBLE_VECTOR, values, "VEC<F64>");
		}

		public Builder bindDecimal64Vector(String name, Decimal64[] values) {
			Objects.requireNonNull(values, "Decimal64[] values must not be null");
			Decimal64[] copy = values.clone();
			int precision = -1;
			int scale = -1;
			for (Decimal64 d : copy) {
				if (d != null) {
					if (precision < 0) {
						precision = d.precision();
						scale = d.scale();
					} else if (d.precision() != precision || d.scale() != scale) {
						throw new IllegalArgumentException(
								"Decimal64 vector must have uniform (precision, scale); found DECIMAL(" + precision
										+ "," + scale + ") and DECIMAL(" + d.precision() + "," + d.scale() + ")");
					}
				}
			}
			String type = (precision > 0) ? ("VEC<DECIMAL(" + precision + ", " + scale + ")>") : "VEC<DECIMAL(18, 0)>";
			return put(name, Kind.DECIMAL64_VECTOR, copy, type);
		}

		public Builder bindDecimal64Vector(String name, Collection<Decimal64> values) {
			Objects.requireNonNull(values, "Decimal64 collection must not be null");
			return bindDecimal64Vector(name, values.toArray(new Decimal64[0]));
		}

		public Builder bindStringVector(String name, String[] values) {
			Objects.requireNonNull(values, "String[] values must not be null");
			return put(name, Kind.STRING_VECTOR, values, "VEC<STR>");
		}

		public Builder bindStringVector(String name, Collection<String> values) {
			Objects.requireNonNull(values, "String collection must not be null");
			return bindStringVector(name, values.toArray(new String[0]));
		}

		/**
		 * Binds an immutable {@link DomainSidecar} (zero-copy mmap or off-heap slice).
		 */
		public Builder bindSidecar(String name, DomainSidecar sidecar) {
			Objects.requireNonNull(sidecar, "DomainSidecar must not be null");
			String canonical = switch (sidecar.dtype()) {
				case F32, F64 -> "VEC<F64>";
				case I64, I8, I16, I32 -> "VEC<I64>";
				case U64, U8, U16, U32 -> "VEC<U64>";
				case FRONTIER_BITSET, FRONTIER_U32, FRONTIER_U64 -> "FRONTIER";
			};
			return put(name, Kind.SIDECAR, sidecar, canonical);
		}

		public QueryParams build() {
			if (entries.isEmpty()) {
				return EMPTY;
			}
			return new QueryParams(new LinkedHashMap<>(entries), new LinkedHashMap<>(typeSignature));
		}
	}
}
