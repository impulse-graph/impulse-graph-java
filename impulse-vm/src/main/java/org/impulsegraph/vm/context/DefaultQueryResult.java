package org.impulsegraph.vm.context;

import org.impulsegraph.api.Decimal64;
import org.impulsegraph.api.OutputColumnMeta;
import org.impulsegraph.api.bitset.ImpulseBitSet;
import org.impulsegraph.api.bitset.OffHeapBitSet;
import org.impulsegraph.api.context.FrontierHandle;
import org.impulsegraph.api.context.QueryResult;
import org.impulsegraph.api.statement.RowReader;
import org.impulsegraph.vm.ImpulseFrontier;
import org.impulsegraph.vm.ImpulseVector;
import org.impulsegraph.vm.ImpulseWorkspace;
import org.impulsegraph.vm.VmLaneFrontier;
import org.impulsegraph.vm.statement.BitSetRowReader;

import java.lang.foreign.Arena;
import java.util.List;
import java.util.Objects;

/**
 * Self-contained, materialized {@link QueryResult} copied out of an
 * {@link ImpulseWorkspace} before the workspace is returned to the pool.
 */
final class DefaultQueryResult implements QueryResult {

	private final long epochGeneration;
	private final int domainId;
	private final List<OutputColumnMeta> schema;
	private final Object payload; // ImpulseBitSet | VmLaneFrontier | Double | Long | long[] | double[] | float[]
									// | String[]
	private final int maxDomainCard;

	private DefaultQueryResult(long epochGeneration, int domainId, List<OutputColumnMeta> schema, Object payload,
			int maxDomainCard) {
		this.epochGeneration = epochGeneration;
		this.domainId = domainId;
		this.schema = schema != null ? List.copyOf(schema) : List.of();
		this.payload = payload;
		this.maxDomainCard = Math.max(64, maxDomainCard);
	}

	static DefaultQueryResult materialize(ImpulseWorkspace ws, long epochGeneration, int defaultDomainId, int finalFReg,
			boolean scalarResult, List<OutputColumnMeta> schema, int maxDomainCard) {
		ImpulseVector out = ws.getOutput(0);
		if (out == null) {
			if (finalFReg >= 0 && finalFReg < ws.fRegs.length && ws.isFInitialized(finalFReg)) {
				ImpulseFrontier f = ws.fRegs[finalFReg];
				if (f.multiLane) {
					return new DefaultQueryResult(epochGeneration, f.domainId, schema, frontierToLaneFrontier(f),
							maxDomainCard);
				}
				return new DefaultQueryResult(epochGeneration, f.domainId, schema, frontierToBitSet(f), maxDomainCard);
			}
			for (int f = 0; f < ws.fRegs.length; f++) {
				if (ws.isFInitialized(f)) {
					ImpulseFrontier fr = ws.fRegs[f];
					if (fr.multiLane) {
						return new DefaultQueryResult(epochGeneration, fr.domainId, schema, frontierToLaneFrontier(fr),
								maxDomainCard);
					}
					return new DefaultQueryResult(epochGeneration, fr.domainId, schema, frontierToBitSet(fr),
							maxDomainCard);
				}
			}
			return new DefaultQueryResult(epochGeneration, defaultDomainId, schema,
					newHeapBackedBitSet(Math.max(64, maxDomainCard)), maxDomainCard);
		}

		int resolvedDomainId = (finalFReg >= 0 && finalFReg < ws.fRegs.length && ws.isFInitialized(finalFReg))
				? ws.fRegs[finalFReg].domainId
				: defaultDomainId;

		if (scalarResult && out.length == 1 && (out.elemTag == ImpulseVector.TAG_F64
				|| out.elemTag == ImpulseVector.TAG_I64 || out.elemTag == ImpulseVector.TAG_U64)) {
			if (out.isValidAt(0)) {
				if (out.elemTag == ImpulseVector.TAG_F64) {
					return new DefaultQueryResult(epochGeneration, resolvedDomainId, schema,
							Double.valueOf(out.f64Data[0]), maxDomainCard);
				}
				return new DefaultQueryResult(epochGeneration, resolvedDomainId, schema, Long.valueOf(out.i64Data[0]),
						maxDomainCard);
			}
			return new DefaultQueryResult(epochGeneration, resolvedDomainId, schema, Long.valueOf(0L), maxDomainCard);
		}

		return switch (out.elemTag) {
			case ImpulseVector.TAG_BOOL_3VL -> {
				int n = Math.max(1, out.length);
				OffHeapBitSet bs = newHeapBackedBitSet(n);
				int words = (out.length + 63) >>> 6;
				if (out.boolDataBits != null) {
					for (int w = 0; w < words; w++) {
						long word = out.boolDataBits[w]
								& (out.validBits != null && w < out.validBits.length ? out.validBits[w] : -1L);
						while (word != 0L) {
							int bit = Long.numberOfTrailingZeros(word);
							int node = (w << 6) + bit;
							if (node < out.length) {
								bs.set(node);
							}
							word &= (word - 1L);
						}
					}
				}
				yield new DefaultQueryResult(epochGeneration, resolvedDomainId, schema, bs, maxDomainCard);
			}
			case ImpulseVector.TAG_I64, ImpulseVector.TAG_U64 -> {
				long[] arr = new long[out.length];
				if (out.i64Data != null && out.length > 0) {
					System.arraycopy(out.i64Data, 0, arr, 0, out.length);
				}
				yield new DefaultQueryResult(epochGeneration, resolvedDomainId, schema, arr, maxDomainCard);
			}
			case ImpulseVector.TAG_F64 -> {
				double[] arr = new double[out.length];
				if (out.f64Data != null && out.length > 0) {
					System.arraycopy(out.f64Data, 0, arr, 0, out.length);
				}
				yield new DefaultQueryResult(epochGeneration, resolvedDomainId, schema, arr, maxDomainCard);
			}
			case ImpulseVector.TAG_STR -> {
				String[] arr = new String[out.length];
				if (out.strData != null && out.length > 0) {
					System.arraycopy(out.strData, 0, arr, 0, out.length);
				}
				yield new DefaultQueryResult(epochGeneration, resolvedDomainId, schema, arr, maxDomainCard);
			}
			default -> new DefaultQueryResult(epochGeneration, resolvedDomainId, schema,
					newHeapBackedBitSet(Math.max(64, maxDomainCard)), maxDomainCard);
		};
	}

	private static OffHeapBitSet newHeapBackedBitSet(int bitCount) {
		int cap = Math.max(1, bitCount);
		int words = (int) (((long) cap + 63L) >>> 6);
		return new OffHeapBitSet(org.impulsegraph.api.memory.OffHeapSlice.ofArray(new long[words]), cap, true);
	}

	private static OffHeapBitSet frontierToBitSet(ImpulseFrontier f) {
		int cap = Math.max(1, f.domainCard);
		OffHeapBitSet bs = newHeapBackedBitSet(cap);
		for (int u : f.toSortedArray()) {
			if (u >= 0 && u < cap) {
				bs.set(u);
			}
		}
		return bs;
	}

	private static VmLaneFrontier frontierToLaneFrontier(ImpulseFrontier lf) {
		int n = Math.max(0, lf.domainCard);
		long[] lanes = new long[n];
		for (int i = 0; i < lf.mlCount; i++) {
			int u = (int) lf.mlNodes[i];
			if (u >= 0 && u < n) {
				lanes[u] = lf.mlMasks[i];
			}
		}
		int ac = lf.activeLaneCount;
		long activeMask = ac >= 64 ? -1L : (ac <= 0 ? 0L : (1L << ac) - 1L);
		return new VmLaneFrontier(VmLaneFrontier.selectLaneWidth(ac), ac, activeMask, n, lanes, null);
	}

	@Override
	public long epochGeneration() {
		return epochGeneration;
	}

	@Override
	public List<OutputColumnMeta> schema() {
		return schema;
	}

	@Override
	public FrontierHandle toFrontier() {
		return new FrontierHandle(epochGeneration, domainId, toBitSet());
	}

	@Override
	public ImpulseBitSet toBitSet() {
		if (payload instanceof ImpulseBitSet bs) {
			return bs;
		}
		OffHeapBitSet out = new OffHeapBitSet(Arena.ofAuto(), maxDomainCard);
		if (payload instanceof VmLaneFrontier lf && lf.lanes() != null) {
			long mask = lf.activeMask();
			long[] lanes = lf.lanes();
			for (int u = 0, n = Math.min(lf.nodeCount(), lanes.length); u < n; u++) {
				if ((lanes[u] & mask) != 0L) {
					out.set(u);
				}
			}
		} else if (payload instanceof long[] la) {
			for (long v : la) {
				if (v >= 0L && v < maxDomainCard) {
					out.set((int) v);
				}
			}
		} else if (payload instanceof Long || payload instanceof Integer) {
			long v = ((Number) payload).longValue();
			if (v >= 0L && v < maxDomainCard) {
				out.set((int) v);
			}
		}
		return out;
	}

	@Override
	public long count() {
		if (payload instanceof ImpulseBitSet bs) {
			return bs.cardinality();
		}
		if (payload instanceof VmLaneFrontier lf && lf.lanes() != null) {
			long c = 0L;
			long mask = lf.activeMask();
			long[] lanes = lf.lanes();
			for (int u = 0, n = Math.min(lf.nodeCount(), lanes.length); u < n; u++) {
				if ((lanes[u] & mask) != 0L) {
					c++;
				}
			}
			return c;
		}
		if (payload instanceof long[] la) {
			return la.length;
		}
		if (payload instanceof double[] da) {
			return da.length;
		}
		if (payload instanceof float[] fa) {
			return fa.length;
		}
		if (payload instanceof String[] sa) {
			return sa.length;
		}
		if (payload instanceof Number n) {
			return n.longValue();
		}
		return 0L;
	}

	@Override
	public double toScalar() {
		if (payload instanceof Number n) {
			return n.doubleValue();
		}
		if (payload instanceof ImpulseBitSet bs) {
			return (double) bs.cardinality();
		}
		if (payload instanceof double[] da && da.length > 0) {
			return da[0];
		}
		if (payload instanceof float[] fa && fa.length > 0) {
			return fa[0];
		}
		if (payload instanceof long[] la && la.length > 0) {
			return (double) la[0];
		}
		return (double) count();
	}

	@Override
	public Decimal64 toDecimal64() {
		if (schema.isEmpty() || !schema.get(0).isDecimal()) {
			throw new IllegalStateException("Result column 0 is not DECIMAL(P, S); schema=" + schema);
		}
		OutputColumnMeta col = schema.get(0);
		long unscaled;
		if (payload instanceof Number n) {
			unscaled = n.longValue();
		} else if (payload instanceof long[] la && la.length > 0) {
			unscaled = la[0];
		} else {
			throw new IllegalStateException("Result payload is not a DECIMAL64 scalar: " + payload);
		}
		return new Decimal64(unscaled, col.precision(), col.scale());
	}

	@Override
	public long[] toNodeVector() {
		if (payload instanceof long[] la) {
			return la.clone();
		}
		if (payload instanceof ImpulseBitSet bs) {
			long[] out = new long[(int) bs.cardinality()];
			int idx = 0;
			for (int u = bs.nextSetBit(0); u >= 0; u = bs.nextSetBit(u + 1)) {
				out[idx++] = u;
			}
			return out;
		}
		if (payload instanceof VmLaneFrontier lf && lf.lanes() != null) {
			long mask = lf.activeMask();
			long[] lanes = lf.lanes();
			int n = Math.min(lf.nodeCount(), lanes.length);
			int c = 0;
			for (int u = 0; u < n; u++) {
				if ((lanes[u] & mask) != 0L) {
					c++;
				}
			}
			long[] out = new long[c];
			int idx = 0;
			for (int u = 0; u < n; u++) {
				if ((lanes[u] & mask) != 0L) {
					out[idx++] = u;
				}
			}
			return out;
		}
		if (payload instanceof Number n) {
			return new long[]{n.longValue()};
		}
		return new long[0];
	}

	@Override
	public float[] toFloatArray() {
		if (payload instanceof float[] fa) {
			return fa.clone();
		}
		if (payload instanceof double[] da) {
			float[] out = new float[da.length];
			for (int i = 0; i < da.length; i++) {
				out[i] = (float) da[i];
			}
			return out;
		}
		if (payload instanceof Number n) {
			return new float[]{n.floatValue()};
		}
		return new float[0];
	}

	@Override
	public double[] toDoubleArray() {
		if (payload instanceof double[] da) {
			return da.clone();
		}
		if (payload instanceof float[] fa) {
			double[] out = new double[fa.length];
			for (int i = 0; i < fa.length; i++) {
				out[i] = fa[i];
			}
			return out;
		}
		if (payload instanceof long[] la) {
			double[] out = new double[la.length];
			for (int i = 0; i < la.length; i++) {
				out[i] = la[i];
			}
			return out;
		}
		if (payload instanceof Number n) {
			return new double[]{n.doubleValue()};
		}
		return new double[0];
	}

	@Override
	public long[] toLongArray() {
		if (payload instanceof long[] la) {
			return la.clone();
		}
		if (payload instanceof Number n) {
			return new long[]{n.longValue()};
		}
		return toNodeVector();
	}

	@Override
	public String[] toStringArray() {
		if (payload instanceof String[] sa) {
			return sa.clone();
		}
		if (payload instanceof long[] la) {
			String[] out = new String[la.length];
			for (int i = 0; i < la.length; i++) {
				out[i] = Long.toString(la[i]);
			}
			return out;
		}
		if (payload instanceof double[] da) {
			String[] out = new String[da.length];
			for (int i = 0; i < da.length; i++) {
				out[i] = Double.toString(da[i]);
			}
			return out;
		}
		if (payload instanceof float[] fa) {
			String[] out = new String[fa.length];
			for (int i = 0; i < fa.length; i++) {
				out[i] = Float.toString(fa[i]);
			}
			return out;
		}
		if (payload instanceof Number n) {
			return new String[]{n.toString()};
		}
		return new String[0];
	}

	@Override
	public long[] toLaneFrontier() {
		if (payload instanceof VmLaneFrontier lf && lf.lanes() != null) {
			int n = Math.min(lf.nodeCount(), lf.lanes().length);
			long mask = lf.activeMask();
			long[] out = new long[n];
			for (int u = 0; u < n; u++) {
				out[u] = lf.lanes()[u] & mask;
			}
			return out;
		}
		if (payload instanceof long[] la) {
			return la.clone();
		}
		return new long[0];
	}

	@Override
	public RowReader rows() {
		String colName = (!schema.isEmpty() && schema.get(0).name() != null) ? schema.get(0).name() : "result";
		if (payload instanceof ImpulseBitSet bs) {
			return new BitSetRowReader(bs, colName);
		}
		if (payload instanceof long[] la) {
			return new ArrayRowReader(colName, la.length, i -> la[i], i -> (double) la[i], i -> Long.toString(la[i]));
		}
		if (payload instanceof double[] da) {
			return new ArrayRowReader(colName, da.length, i -> (long) da[i], i -> da[i], i -> Double.toString(da[i]));
		}
		if (payload instanceof float[] fa) {
			return new ArrayRowReader(colName, fa.length, i -> (long) fa[i], i -> (double) fa[i],
					i -> Float.toString(fa[i]));
		}
		if (payload instanceof String[] sa) {
			return new ArrayRowReader(colName, sa.length, i -> 0L, i -> 0.0, i -> sa[i]);
		}
		if (payload instanceof Number n) {
			return new ArrayRowReader(colName, 1, i -> n.longValue(), i -> n.doubleValue(), i -> n.toString());
		}
		return new BitSetRowReader(Objects.requireNonNull(toBitSet()), colName);
	}

	private static final class ArrayRowReader implements RowReader {
		private final String colName;
		private final int size;
		private final java.util.function.IntToLongFunction longFn;
		private final java.util.function.IntToDoubleFunction doubleFn;
		private final java.util.function.IntFunction<String> strFn;
		private int cursor = -1;

		ArrayRowReader(String colName, int size, java.util.function.IntToLongFunction longFn,
				java.util.function.IntToDoubleFunction doubleFn, java.util.function.IntFunction<String> strFn) {
			this.colName = colName;
			this.size = size;
			this.longFn = longFn;
			this.doubleFn = doubleFn;
			this.strFn = strFn;
		}

		@Override
		public boolean next() {
			return ++cursor < size;
		}

		@Override
		public long getNodeId(int colIdx) {
			return longFn.applyAsLong(cursor);
		}

		@Override
		public long getNodeId(String colName) {
			return longFn.applyAsLong(cursor);
		}

		@Override
		public long getLong(int colIdx) {
			return longFn.applyAsLong(cursor);
		}

		@Override
		public long getLong(String colName) {
			return longFn.applyAsLong(cursor);
		}

		@Override
		public double getDouble(int colIdx) {
			return doubleFn.applyAsDouble(cursor);
		}

		@Override
		public double getDouble(String colName) {
			return doubleFn.applyAsDouble(cursor);
		}

		@Override
		public String getString(int colIdx) {
			return strFn.apply(cursor);
		}

		@Override
		public String getString(String colName) {
			return strFn.apply(cursor);
		}

		@Override
		public int getColumnCount() {
			return 1;
		}

		@Override
		public String getColumnName(int colIdx) {
			return colName;
		}

		@Override
		public long rowCount() {
			return size;
		}

		@Override
		public void close() {
			cursor = size;
		}
	}
}
