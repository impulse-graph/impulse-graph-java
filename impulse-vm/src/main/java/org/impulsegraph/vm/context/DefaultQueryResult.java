package org.impulsegraph.vm.context;

import org.impulsegraph.api.Decimal64;
import org.impulsegraph.api.OutputColumnMeta;
import org.impulsegraph.api.bitset.ImpulseBitSet;
import org.impulsegraph.api.bitset.OffHeapBitSet;
import org.impulsegraph.api.context.FrontierHandle;
import org.impulsegraph.api.context.QueryResult;
import org.impulsegraph.api.memory.OffHeapSlice;
import org.impulsegraph.api.statement.RowReader;
import org.impulsegraph.vm.ImpulseFrontier;
import org.impulsegraph.vm.ImpulseMath;
import org.impulsegraph.vm.ImpulseVector;
import org.impulsegraph.vm.ImpulseWorkspace;
import org.impulsegraph.vm.VmLaneFrontier;
import org.impulsegraph.vm.statement.BitSetRowReader;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * Self-contained, materialized {@link QueryResult} copied out of an
 * {@link ImpulseWorkspace} before the workspace is returned to the pool.
 */
final class DefaultQueryResult implements QueryResult {

	private static final Object SCALAR_NULL = new Object();

	private static final class MaterializedColumn {
		final String name;
		final int elemTag;
		final int length;
		final long[] validBits; // null means all lanes valid
		final boolean isScalar;
		final Object data; // long[] | double[] | float[] | String[] | long[] (boolBits) | ImpulseBitSet |
							// VmLaneFrontier | Long | Double | SCALAR_NULL
		final int embDim;
		final int laneK;

		MaterializedColumn(String name, int elemTag, int length, long[] validBits, boolean isScalar, Object data,
				int embDim, int laneK) {
			this.name = name;
			this.elemTag = elemTag;
			this.length = length;
			this.validBits = validBits;
			this.isScalar = isScalar;
			this.data = data;
			this.embDim = embDim;
			this.laneK = laneK;
		}

		boolean isValid(int idx) {
			if (idx < 0 || idx >= length) {
				return false;
			}
			if (data == SCALAR_NULL) {
				return false;
			}
			if (validBits == null) {
				return true;
			}
			int w = idx >>> 6;
			return w < validBits.length && ((validBits[w] >>> (idx & 63)) & 1L) != 0L;
		}

		boolean getBool(int idx) {
			if (!isValid(idx) || !(data instanceof long[] bits)) {
				return false;
			}
			int w = idx >>> 6;
			return w < bits.length && ((bits[w] >>> (idx & 63)) & 1L) != 0L;
		}

		long getLong(int idx) {
			if (!isValid(idx)) {
				return 0L;
			}
			if (data instanceof long[] la) {
				if (elemTag == ImpulseVector.TAG_BOOL_3VL) {
					return getBool(idx) ? 1L : 0L;
				}
				return la[idx];
			}
			if (data instanceof double[] da) {
				return (long) da[idx];
			}
			if (data instanceof float[] fa) {
				return (long) fa[idx];
			}
			if (data instanceof Number n) {
				return n.longValue();
			}
			if (data instanceof String[] sa) {
				String s = sa[idx];
				if (s == null) {
					return 0L;
				}
				try {
					return Long.parseLong(s);
				} catch (NumberFormatException ignored) {
					return 0L;
				}
			}
			return 0L;
		}

		double getDouble(int idx) {
			if (!isValid(idx)) {
				return Double.NaN;
			}
			if (data instanceof double[] da) {
				return da[idx];
			}
			if (data instanceof float[] fa) {
				return fa[idx];
			}
			if (data instanceof long[] la) {
				if (elemTag == ImpulseVector.TAG_BOOL_3VL) {
					return getBool(idx) ? 1.0 : 0.0;
				}
				return elemTag == ImpulseVector.TAG_U64 ? ImpulseMath.u64ToF64(la[idx]) : (double) la[idx];
			}
			if (data instanceof Long lv) {
				return elemTag == ImpulseVector.TAG_U64 ? ImpulseMath.u64ToF64(lv) : (double) lv;
			}
			if (data instanceof Number n) {
				return n.doubleValue();
			}
			if (data instanceof String[] sa) {
				String s = sa[idx];
				if (s == null) {
					return Double.NaN;
				}
				try {
					return Double.parseDouble(s);
				} catch (NumberFormatException ignored) {
					return Double.NaN;
				}
			}
			return Double.NaN;
		}

		String getString(int idx) {
			if (!isValid(idx)) {
				return null;
			}
			if (data instanceof String[] sa) {
				return sa[idx];
			}
			if (data instanceof long[] la) {
				if (elemTag == ImpulseVector.TAG_BOOL_3VL) {
					return Boolean.toString(getBool(idx));
				}
				return elemTag == ImpulseVector.TAG_U64 ? Long.toUnsignedString(la[idx]) : Long.toString(la[idx]);
			}
			if (data instanceof double[] da) {
				return Double.toString(da[idx]);
			}
			if (data instanceof float[] fa) {
				return Float.toString(fa[idx]);
			}
			if (data instanceof Long lv) {
				return elemTag == ImpulseVector.TAG_U64 ? Long.toUnsignedString(lv) : lv.toString();
			}
			if (data instanceof Number n) {
				return n.toString();
			}
			return null;
		}
	}

	private final long epochGeneration;
	private final int domainId;
	private final List<OutputColumnMeta> schema;
	private final MaterializedColumn[] columns;
	private final Object primaryPayload; // ImpulseBitSet | VmLaneFrontier | Double | Long | SCALAR_NULL | long[] |
											// double[] | float[] | String[]
	private final int primaryElemTag;
	private final int maxDomainCard;

	private DefaultQueryResult(long epochGeneration, int domainId, List<OutputColumnMeta> schema,
			MaterializedColumn[] columns, Object primaryPayload, int primaryElemTag, int maxDomainCard) {
		this.epochGeneration = epochGeneration;
		this.domainId = domainId;
		this.schema = schema != null ? List.copyOf(schema) : List.of();
		this.columns = columns;
		this.primaryPayload = primaryPayload;
		this.primaryElemTag = primaryElemTag;
		this.maxDomainCard = Math.max(64, maxDomainCard);
	}

	static DefaultQueryResult materialize(ImpulseWorkspace ws, long epochGeneration, int defaultDomainId, int finalFReg,
			boolean scalarResult, List<OutputColumnMeta> schema, int maxDomainCard) {
		List<OutputColumnMeta> safeSchema = schema != null ? List.copyOf(schema) : List.of();

		// Collect all populated output slots (0..15 + overflowOutputs) in ascending
		// slot order
		TreeMap<Integer, ImpulseVector> populated = new TreeMap<>();
		int mask = ws.outputSlotMask;
		while (mask != 0) {
			int slot = Integer.numberOfTrailingZeros(mask);
			ImpulseVector vec = ws.outputSlots[slot];
			if (vec != null) {
				populated.put(slot, vec);
			}
			mask &= (mask - 1);
		}
		if (ws.outputs.size() > populated.size()) {
			for (Map.Entry<Integer, ImpulseVector> e : ws.outputs.entrySet()) {
				if (e.getValue() != null) {
					populated.putIfAbsent(e.getKey(), e.getValue());
				}
			}
		}

		if (populated.isEmpty()) {
			String colName = (!safeSchema.isEmpty() && safeSchema.get(0).name() != null)
					? safeSchema.get(0).name()
					: "result";
			if (finalFReg >= 0 && finalFReg < ws.fRegs.length && ws.isFInitialized(finalFReg)) {
				ImpulseFrontier f = ws.fRegs[finalFReg];
				return fromFrontier(epochGeneration, f, safeSchema, colName, maxDomainCard);
			}
			for (int f = 0; f < ws.fRegs.length; f++) {
				if (ws.isFInitialized(f)) {
					return fromFrontier(epochGeneration, ws.fRegs[f], safeSchema, colName, maxDomainCard);
				}
			}
			OffHeapBitSet emptyBs = newHeapBackedBitSet(Math.max(64, maxDomainCard));
			MaterializedColumn col = new MaterializedColumn(colName, -1, 0, null, false, emptyBs, 0, 0);
			return new DefaultQueryResult(epochGeneration, defaultDomainId, safeSchema, new MaterializedColumn[]{col},
					emptyBs, -1, maxDomainCard);
		}

		int resolvedDomainId = (finalFReg >= 0 && finalFReg < ws.fRegs.length && ws.isFInitialized(finalFReg))
				? ws.fRegs[finalFReg].domainId
				: defaultDomainId;

		MaterializedColumn[] cols = new MaterializedColumn[populated.size()];
		int idx = 0;
		for (Map.Entry<Integer, ImpulseVector> e : populated.entrySet()) {
			int slot = e.getKey();
			ImpulseVector vec = e.getValue();
			String name;
			if (idx < safeSchema.size() && safeSchema.get(idx).name() != null) {
				name = safeSchema.get(idx).name();
			} else if (populated.size() == 1) {
				name = "result";
			} else {
				name = "col" + slot;
			}
			boolean colScalar = (idx == 0 && populated.size() == 1 && scalarResult);
			cols[idx] = materializeColumn(name, vec, colScalar, maxDomainCard);
			idx++;
		}

		MaterializedColumn col0 = cols[0];
		Object primaryPayload = col0.data;
		if (col0.elemTag == ImpulseVector.TAG_BOOL_3VL && col0.data instanceof long[] boolBits) {
			primaryPayload = boolBitsToBitSet(boolBits, col0.validBits, col0.length);
		}
		return new DefaultQueryResult(epochGeneration, resolvedDomainId, safeSchema, cols, primaryPayload, col0.elemTag,
				maxDomainCard);
	}

	private static DefaultQueryResult fromFrontier(long epochGeneration, ImpulseFrontier f,
			List<OutputColumnMeta> schema, String colName, int maxDomainCard) {
		if (f.multiLane) {
			VmLaneFrontier lf = frontierToLaneFrontier(f);
			long[] activeNodes = laneFrontierToNodes(lf);
			MaterializedColumn col = new MaterializedColumn(colName, ImpulseVector.TAG_U64, activeNodes.length, null,
					false, activeNodes, 0, 0);
			return new DefaultQueryResult(epochGeneration, f.domainId, schema, new MaterializedColumn[]{col}, lf, -1,
					maxDomainCard);
		}
		OffHeapBitSet bs = frontierToBitSet(f);
		MaterializedColumn col = new MaterializedColumn(colName, -1, (int) bs.cardinality(), null, false, bs, 0, 0);
		return new DefaultQueryResult(epochGeneration, f.domainId, schema, new MaterializedColumn[]{col}, bs, -1,
				maxDomainCard);
	}

	private static MaterializedColumn materializeColumn(String name, ImpulseVector out, boolean scalarResult,
			int maxDomainCard) {
		int len = Math.max(0, out.length);
		long[] validCopy = copyValidBitsIfPartial(out, len);

		if (scalarResult && len == 1 && (out.elemTag == ImpulseVector.TAG_F64 || out.elemTag == ImpulseVector.TAG_I64
				|| out.elemTag == ImpulseVector.TAG_U64)) {
			if (!out.isValidAt(0)) {
				return new MaterializedColumn(name, out.elemTag, 1, new long[]{0L}, true, SCALAR_NULL, 0, 0);
			}
			if (out.elemTag == ImpulseVector.TAG_F64) {
				double val = (out.hasF64Backing() && len > 0) ? out.readF64(0) : 0.0;
				return new MaterializedColumn(name, out.elemTag, 1, null, true, Double.valueOf(val), 0, 0);
			}
			long val = ((out.i64Data != null || out.i64RoSlice != null) && len > 0) ? out.readI64(0) : 0L;
			return new MaterializedColumn(name, out.elemTag, 1, null, true, Long.valueOf(val), 0, 0);
		}

		return switch (out.elemTag) {
			case ImpulseVector.TAG_BOOL_3VL -> {
				int words = (len + 63) >>> 6;
				long[] bits = new long[words];
				if (out.boolDataBits != null && words > 0) {
					System.arraycopy(out.boolDataBits, 0, bits, 0, Math.min(words, out.boolDataBits.length));
				}
				if (validCopy != null) {
					for (int w = 0; w < words; w++) {
						bits[w] &= validCopy[w];
					}
				}
				yield new MaterializedColumn(name, ImpulseVector.TAG_BOOL_3VL, len, validCopy, false, bits, 0, 0);
			}
			case ImpulseVector.TAG_I64, ImpulseVector.TAG_U64 -> {
				long[] arr = new long[len];
				if (out.i64Data != null && len > 0) {
					int copyLen = Math.min(len, out.i64Data.length);
					if (validCopy == null) {
						System.arraycopy(out.i64Data, 0, arr, 0, copyLen);
					} else {
						for (int i = 0; i < copyLen; i++) {
							if (((validCopy[i >>> 6] >>> (i & 63)) & 1L) != 0L) {
								arr[i] = out.i64Data[i];
							}
						}
					}
				} else if (out.i64RoSlice != null && len > 0) {
					for (int i = 0; i < len; i++) {
						if (out.isValidAt(i)) {
							arr[i] = out.readI64(i);
						}
					}
				}
				yield new MaterializedColumn(name, out.elemTag, len, validCopy, false, arr, 0, 0);
			}
			case ImpulseVector.TAG_F64 -> {
				double[] arr = new double[len];
				if (out.f64Data != null && len > 0) {
					int copyLen = Math.min(len, out.f64Data.length);
					if (validCopy == null) {
						System.arraycopy(out.f64Data, 0, arr, 0, copyLen);
					} else {
						for (int i = 0; i < copyLen; i++) {
							arr[i] = ((validCopy[i >>> 6] >>> (i & 63)) & 1L) != 0L ? out.f64Data[i] : Double.NaN;
						}
						for (int i = copyLen; i < len; i++) {
							arr[i] = Double.NaN;
						}
					}
				} else if (out.hasF64Backing() && len > 0) {
					for (int i = 0; i < len; i++) {
						arr[i] = out.isValidAt(i) ? out.readF64(i) : Double.NaN;
					}
				} else if (validCopy != null) {
					Arrays.fill(arr, Double.NaN);
				}
				yield new MaterializedColumn(name, ImpulseVector.TAG_F64, len, validCopy, false, arr, 0, 0);
			}
			case ImpulseVector.TAG_STR -> {
				String[] arr = new String[len];
				if (out.strData != null && len > 0) {
					int copyLen = Math.min(len, out.strData.length);
					if (validCopy == null) {
						System.arraycopy(out.strData, 0, arr, 0, copyLen);
					} else {
						for (int i = 0; i < copyLen; i++) {
							if (((validCopy[i >>> 6] >>> (i & 63)) & 1L) != 0L) {
								arr[i] = out.strData[i];
							}
						}
					}
				}
				yield new MaterializedColumn(name, ImpulseVector.TAG_STR, len, validCopy, false, arr, 0, 0);
			}
			case ImpulseVector.TAG_EMB -> {
				int dim = Math.max(0, out.embDim);
				int total = Math.multiplyExact(len, dim);
				double[] arr = new double[total];
				if (out.embData != null && total > 0) {
					for (int i = 0; i < Math.min(len, out.embData.length); i++) {
						if (out.embData[i] != null) {
							System.arraycopy(out.embData[i], 0, arr, i * dim, Math.min(dim, out.embData[i].length));
						}
					}
				}
				yield new MaterializedColumn(name, ImpulseVector.TAG_EMB, len, validCopy, false, arr, dim, 0);
			}
			case ImpulseVector.TAG_LANE_STATE -> {
				int k = Math.max(0, out.lsK);
				int total = Math.multiplyExact(len, k);
				double[] arr = new double[total];
				if (out.lsValsFlat != null && total > 0) {
					System.arraycopy(out.lsValsFlat, 0, arr, 0, Math.min(total, out.lsValsFlat.length));
				} else if (out.lsVals != null && total > 0) {
					for (int i = 0; i < Math.min(len, out.lsVals.length); i++) {
						if (out.lsVals[i] != null) {
							System.arraycopy(out.lsVals[i], 0, arr, i * k, Math.min(k, out.lsVals[i].length));
						}
					}
				}
				yield new MaterializedColumn(name, ImpulseVector.TAG_LANE_STATE, len, validCopy, false, arr, 0, k);
			}
			default -> new MaterializedColumn(name, out.elemTag, 0, null, false,
					newHeapBackedBitSet(Math.max(64, maxDomainCard)), 0, 0);
		};
	}

	private static long[] copyValidBitsIfPartial(ImpulseVector out, int len) {
		if (out.validBits == null || len <= 0) {
			return null;
		}
		int words = (len + 63) >>> 6;
		boolean hasAnyNull = false;
		int rem = len & 63;
		long lastMask = (rem == 0) ? -1L : ((1L << rem) - 1L);
		for (int w = 0; w < words; w++) {
			long expected = (w == words - 1) ? lastMask : -1L;
			long actual = (w < out.validBits.length ? out.validBits[w] : 0L) & expected;
			if (actual != expected) {
				hasAnyNull = true;
				break;
			}
		}
		if (!hasAnyNull) {
			return null;
		}
		long[] copy = new long[words];
		System.arraycopy(out.validBits, 0, copy, 0, Math.min(words, out.validBits.length));
		copy[words - 1] &= lastMask;
		return copy;
	}

	private static OffHeapBitSet boolBitsToBitSet(long[] boolBits, long[] validBits, int len) {
		int n = Math.max(1, len);
		OffHeapBitSet bs = newHeapBackedBitSet(n);
		int words = (len + 63) >>> 6;
		for (int w = 0; w < words && w < boolBits.length; w++) {
			long word = boolBits[w] & (validBits != null && w < validBits.length ? validBits[w] : -1L);
			while (word != 0L) {
				int bit = Long.numberOfTrailingZeros(word);
				int node = (w << 6) + bit;
				if (node < len) {
					bs.set(node);
				}
				word &= (word - 1L);
			}
		}
		return bs;
	}

	private static OffHeapBitSet newHeapBackedBitSet(int bitCount) {
		int cap = Math.max(1, bitCount);
		int words = (int) (((long) cap + 63L) >>> 6);
		return new OffHeapBitSet(OffHeapSlice.ofArray(new long[words]), cap, true);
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

	private static long[] laneFrontierToNodes(VmLaneFrontier lf) {
		if (lf.lanes() == null) {
			return new long[0];
		}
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

	@Override
	public long epochGeneration() {
		return epochGeneration;
	}

	@Override
	public List<OutputColumnMeta> schema() {
		return schema;
	}

	@Override
	public boolean isScalarNull() {
		return primaryPayload == SCALAR_NULL || (columns.length > 0 && columns[0].isScalar && !columns[0].isValid(0));
	}

	@Override
	public FrontierHandle toFrontier() {
		return new FrontierHandle(epochGeneration, domainId, toBitSet());
	}

	@Override
	public ImpulseBitSet toBitSet() {
		if (primaryPayload instanceof ImpulseBitSet bs) {
			return bs;
		}
		OffHeapBitSet out = newHeapBackedBitSet(maxDomainCard);
		if (primaryPayload instanceof VmLaneFrontier lf && lf.lanes() != null) {
			long mask = lf.activeMask();
			long[] lanes = lf.lanes();
			for (int u = 0, n = Math.min(lf.nodeCount(), lanes.length); u < n; u++) {
				if ((lanes[u] & mask) != 0L) {
					out.set(u);
				}
			}
		} else if (primaryPayload instanceof long[] la) {
			MaterializedColumn col0 = columns[0];
			for (int i = 0; i < la.length; i++) {
				if (col0.isValid(i)) {
					long v = la[i];
					if (v >= 0L && v < maxDomainCard) {
						out.set((int) v);
					}
				}
			}
		} else if (primaryPayload instanceof Long || primaryPayload instanceof Integer) {
			long v = ((Number) primaryPayload).longValue();
			if (v >= 0L && v < maxDomainCard) {
				out.set((int) v);
			}
		}
		return out;
	}

	@Override
	public long count() {
		if (primaryPayload == SCALAR_NULL) {
			return 0L;
		}
		if (primaryPayload instanceof ImpulseBitSet bs) {
			return bs.cardinality();
		}
		if (primaryPayload instanceof VmLaneFrontier lf && lf.lanes() != null) {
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
		if (primaryPayload instanceof long[] la) {
			return la.length;
		}
		if (primaryPayload instanceof double[] da) {
			return da.length;
		}
		if (primaryPayload instanceof float[] fa) {
			return fa.length;
		}
		if (primaryPayload instanceof String[] sa) {
			return sa.length;
		}
		if (primaryPayload instanceof Number n) {
			return n.longValue();
		}
		return 0L;
	}

	@Override
	public double toScalar() {
		if (primaryPayload == SCALAR_NULL) {
			return Double.NaN;
		}
		if (primaryPayload instanceof Long lv) {
			return primaryElemTag == ImpulseVector.TAG_U64 ? ImpulseMath.u64ToF64(lv) : (double) lv;
		}
		if (primaryPayload instanceof Number n) {
			return n.doubleValue();
		}
		if (primaryPayload instanceof ImpulseBitSet bs) {
			return (double) bs.cardinality();
		}
		if (columns.length > 0 && columns[0].length > 0) {
			if (!columns[0].isValid(0)) {
				return Double.NaN;
			}
			return columns[0].getDouble(0);
		}
		return (double) count();
	}

	@Override
	public Decimal64 toDecimal64() {
		if (schema.isEmpty() || !schema.get(0).isDecimal()) {
			throw new IllegalStateException("Result column 0 is not DECIMAL(P, S); schema=" + schema);
		}
		if (primaryPayload == SCALAR_NULL) {
			return null;
		}
		OutputColumnMeta col = schema.get(0);
		long unscaled;
		if (primaryPayload instanceof Number n) {
			unscaled = n.longValue();
		} else if (primaryPayload instanceof long[] la && la.length > 0) {
			if (!columns[0].isValid(0)) {
				return null;
			}
			unscaled = la[0];
		} else {
			throw new IllegalStateException("Result payload is not a DECIMAL64 scalar: " + primaryPayload);
		}
		return new Decimal64(unscaled, col.precision(), col.scale());
	}

	@Override
	public long[] toNodeVector() {
		if (primaryPayload == SCALAR_NULL) {
			return new long[0];
		}
		if (primaryPayload instanceof long[] la) {
			return la.clone();
		}
		if (primaryPayload instanceof ImpulseBitSet bs) {
			long[] out = new long[(int) bs.cardinality()];
			int idx = 0;
			for (int u = bs.nextSetBit(0); u >= 0; u = bs.nextSetBit(u + 1)) {
				out[idx++] = u;
			}
			return out;
		}
		if (primaryPayload instanceof VmLaneFrontier lf) {
			return laneFrontierToNodes(lf);
		}
		if (primaryPayload instanceof Number n) {
			return new long[]{n.longValue()};
		}
		return new long[0];
	}

	@Override
	public float[] toFloatArray() {
		if (primaryPayload == SCALAR_NULL) {
			return new float[]{Float.NaN};
		}
		if (primaryPayload instanceof float[] fa) {
			return fa.clone();
		}
		if (primaryPayload instanceof double[] da) {
			float[] out = new float[da.length];
			for (int i = 0; i < da.length; i++) {
				out[i] = (float) da[i];
			}
			return out;
		}
		if (primaryPayload instanceof long[] la) {
			MaterializedColumn col0 = columns[0];
			float[] out = new float[la.length];
			for (int i = 0; i < la.length; i++) {
				out[i] = col0.isValid(i) ? (float) col0.getDouble(i) : Float.NaN;
			}
			return out;
		}
		if (primaryPayload instanceof Long lv) {
			double d = primaryElemTag == ImpulseVector.TAG_U64 ? ImpulseMath.u64ToF64(lv) : (double) lv;
			return new float[]{(float) d};
		}
		if (primaryPayload instanceof Number n) {
			return new float[]{n.floatValue()};
		}
		return new float[0];
	}

	@Override
	public double[] toDoubleArray() {
		if (primaryPayload == SCALAR_NULL) {
			return new double[]{Double.NaN};
		}
		if (primaryPayload instanceof double[] da) {
			return da.clone();
		}
		if (primaryPayload instanceof float[] fa) {
			double[] out = new double[fa.length];
			for (int i = 0; i < fa.length; i++) {
				out[i] = fa[i];
			}
			return out;
		}
		if (primaryPayload instanceof long[] la) {
			MaterializedColumn col0 = columns[0];
			double[] out = new double[la.length];
			for (int i = 0; i < la.length; i++) {
				out[i] = col0.isValid(i) ? col0.getDouble(i) : Double.NaN;
			}
			return out;
		}
		if (primaryPayload instanceof Long lv) {
			double d = primaryElemTag == ImpulseVector.TAG_U64 ? ImpulseMath.u64ToF64(lv) : (double) lv;
			return new double[]{d};
		}
		if (primaryPayload instanceof Number n) {
			return new double[]{n.doubleValue()};
		}
		return new double[0];
	}

	@Override
	public long[] toLongArray() {
		if (primaryPayload == SCALAR_NULL) {
			return new long[]{0L};
		}
		if (primaryPayload instanceof long[] la) {
			return la.clone();
		}
		if (primaryPayload instanceof Number n) {
			return new long[]{n.longValue()};
		}
		return toNodeVector();
	}

	@Override
	public String[] toStringArray() {
		if (primaryPayload == SCALAR_NULL) {
			return new String[]{null};
		}
		if (primaryPayload instanceof String[] sa) {
			return sa.clone();
		}
		if (columns.length > 0 && columns[0].elemTag >= 0 && !(primaryPayload instanceof ImpulseBitSet)) {
			MaterializedColumn col0 = columns[0];
			String[] out = new String[col0.length];
			for (int i = 0; i < col0.length; i++) {
				out[i] = col0.getString(i);
			}
			return out;
		}
		if (primaryPayload instanceof Number n) {
			return new String[]{n.toString()};
		}
		return new String[0];
	}

	@Override
	public long[] toLaneFrontier() {
		if (primaryPayload instanceof VmLaneFrontier lf && lf.lanes() != null) {
			int n = Math.min(lf.nodeCount(), lf.lanes().length);
			long mask = lf.activeMask();
			long[] out = new long[n];
			for (int u = 0; u < n; u++) {
				out[u] = lf.lanes()[u] & mask;
			}
			return out;
		}
		if (primaryPayload instanceof long[] la) {
			return la.clone();
		}
		return new long[0];
	}

	@Override
	public RowReader rows() {
		if (columns.length == 1 && primaryPayload instanceof ImpulseBitSet bs
				&& primaryElemTag != ImpulseVector.TAG_BOOL_3VL) {
			return new BitSetRowReader(bs, columns[0].name);
		}
		return new MultiColumnRowReader(columns);
	}

	private static final class MultiColumnRowReader implements RowReader {
		private final MaterializedColumn[] cols;
		private final Map<String, Integer> nameToIdx;
		private final int size;
		private int cursor = -1;

		MultiColumnRowReader(MaterializedColumn[] cols) {
			this.cols = cols;
			this.nameToIdx = new HashMap<>(cols.length * 2);
			int rowCount = 0;
			for (int i = 0; i < cols.length; i++) {
				if (cols[i].name != null) {
					nameToIdx.putIfAbsent(cols[i].name, i);
				}
				if (i == 0) {
					rowCount = cols[i].length;
				} else if (cols[i].length > rowCount) {
					rowCount = cols[i].length;
				}
			}
			this.size = rowCount;
		}

		private MaterializedColumn col(int colIdx) {
			if (colIdx < 0 || colIdx >= cols.length) {
				throw new IndexOutOfBoundsException(
						"Column index " + colIdx + " out of bounds for " + cols.length + " columns");
			}
			return cols[colIdx];
		}

		private MaterializedColumn col(String colName) {
			Integer idx = nameToIdx.get(colName);
			if (idx != null) {
				return cols[idx];
			}
			if (cols.length == 1) {
				return cols[0];
			}
			throw new IllegalArgumentException(
					"Unknown column '" + colName + "' (available: " + nameToIdx.keySet() + ")");
		}

		private void checkCursor() {
			if (cursor < 0 || cursor >= size) {
				throw new IllegalStateException("RowReader cursor out of range: " + cursor + " (size=" + size + ")");
			}
		}

		@Override
		public boolean next() {
			return ++cursor < size;
		}

		@Override
		public boolean isNull(int colIdx) {
			checkCursor();
			return !col(colIdx).isValid(cursor);
		}

		@Override
		public boolean isNull(String colName) {
			checkCursor();
			return !col(colName).isValid(cursor);
		}

		@Override
		public long getNodeId(int colIdx) {
			checkCursor();
			return col(colIdx).getLong(cursor);
		}

		@Override
		public long getNodeId(String colName) {
			checkCursor();
			return col(colName).getLong(cursor);
		}

		@Override
		public long getLong(int colIdx) {
			checkCursor();
			return col(colIdx).getLong(cursor);
		}

		@Override
		public long getLong(String colName) {
			checkCursor();
			return col(colName).getLong(cursor);
		}

		@Override
		public double getDouble(int colIdx) {
			checkCursor();
			return col(colIdx).getDouble(cursor);
		}

		@Override
		public double getDouble(String colName) {
			checkCursor();
			return col(colName).getDouble(cursor);
		}

		@Override
		public String getString(int colIdx) {
			checkCursor();
			return col(colIdx).getString(cursor);
		}

		@Override
		public String getString(String colName) {
			checkCursor();
			return col(colName).getString(cursor);
		}

		@Override
		public int getColumnCount() {
			return cols.length;
		}

		@Override
		public String getColumnName(int colIdx) {
			return col(colIdx).name;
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
