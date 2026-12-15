package org.impulsegraph.vm;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

/**
 * Caller-owned Result Buffer for deterministic two-buffer execution alongside
 * {@link ImpulseWorkspace} (scratch buffer), sized from
 * {@link ImpulseMemoryPlanner#plan(long[], ImpulseSnapshotView)}.
 *
 * <p>
 * Backed by its own grow-once {@link ImpulseArena} so capturing outputs is both
 * decoupled from {@link ImpulseWorkspace#reset()} and strictly 0 bytes/query in
 * steady-state execution.
 */
public final class ImpulseResultBuffer {

	private final long capacityBytes;
	private final ImpulseArena resultArena = new ImpulseArena(64);
	private final ImpulseVector[] slots;
	private Map<Integer, ImpulseVector> overflowSlots;
	private int populatedMask;

	public ImpulseResultBuffer(ImpulseMemoryPlanner.MemoryPlan plan) {
		this.capacityBytes = plan.resultBytes();
		this.slots = new ImpulseVector[Math.max(16, Math.min(32, plan.maxOutputSlots()))];
	}

	public long capacityBytes() {
		return capacityBytes;
	}

	public void reset() {
		populatedMask = 0;
		Arrays.fill(slots, null);
		if (overflowSlots != null && !overflowSlots.isEmpty()) {
			overflowSlots.clear();
		}
		resultArena.reset();
	}

	public void captureFrom(ImpulseWorkspace ws) {
		reset();
		int m = ws.outputSlotMask;
		this.populatedMask = m;
		while (m != 0) {
			int s = Integer.numberOfTrailingZeros(m);
			ImpulseVector copied = copyVectorIntoArena(ws.outputSlots[s]);
			if (s < slots.length) {
				slots[s] = copied;
			} else {
				if (overflowSlots == null) {
					overflowSlots = new HashMap<>();
				}
				overflowSlots.put(s, copied);
			}
			m &= (m - 1);
		}
		if (ws.overflowOutputs != null && !ws.overflowOutputs.isEmpty()) {
			if (overflowSlots == null) {
				overflowSlots = new HashMap<>();
			}
			for (Map.Entry<Integer, ImpulseVector> e : ws.overflowOutputs.entrySet()) {
				overflowSlots.put(e.getKey(), copyVectorIntoArena(e.getValue()));
			}
		}
	}

	public ImpulseVector getOutput(int slot) {
		if (slot < 0)
			return null;
		if (slot < slots.length && slot < 32) {
			return ((populatedMask & (1 << slot)) != 0) ? slots[slot] : null;
		}
		return overflowSlots != null ? overflowSlots.get(slot) : null;
	}

	private ImpulseVector copyVectorIntoArena(ImpulseVector v) {
		if (v == null)
			return null;
		int len = v.length;
		int words = Math.max(1, (len + 63) >>> 6);
		long[] vb = null;
		if (v.validBits != null) {
			int copyW = Math.min(words, v.validBits.length);
			vb = resultArena.allocLong(copyW);
			if (copyW > 0) {
				System.arraycopy(v.validBits, 0, vb, 0, copyW);
			}
		}
		return switch (v.elemTag) {
			case ImpulseVector.TAG_F64 -> {
				double[] d = resultArena.allocDouble(len);
				if (len > 0 && v.f64Data != null) {
					System.arraycopy(v.f64Data, 0, d, 0, len);
				} else if (len > 0 && v.hasF64Backing()) {
					for (int i = 0; i < len; i++) {
						d[i] = v.readF64(i);
					}
				}
				yield resultArena.allocF64(d, len, vb);
			}
			case ImpulseVector.TAG_I64 -> {
				long[] d = resultArena.allocLong(len);
				if (len > 0 && v.i64Data != null) {
					System.arraycopy(v.i64Data, 0, d, 0, len);
				}
				yield resultArena.allocI64(d, len, vb);
			}
			case ImpulseVector.TAG_U64 -> {
				long[] d = resultArena.allocLong(len);
				if (len > 0 && v.i64Data != null) {
					System.arraycopy(v.i64Data, 0, d, 0, len);
				}
				yield resultArena.allocU64(d, len, vb);
			}
			case ImpulseVector.TAG_BOOL_3VL -> {
				int copyW = (v.boolDataBits != null) ? Math.min(words, v.boolDataBits.length) : 0;
				long[] b = resultArena.allocLongZeroed(Math.max(words, copyW));
				if (copyW > 0) {
					System.arraycopy(v.boolDataBits, 0, b, 0, copyW);
				}
				yield resultArena.allocBool3vl(len, vb, b);
			}
			case ImpulseVector.TAG_STR -> {
				String[] s = resultArena.allocString(len);
				if (len > 0 && v.strData != null) {
					System.arraycopy(v.strData, 0, s, 0, len);
				}
				yield resultArena.allocStr(s, len);
			}
			case ImpulseVector.TAG_EMB -> {
				int dim = v.embDim;
				double[][] rows = resultArena.allocDouble2DZeroed(len);
				if (len > 0 && v.embData != null) {
					for (int i = 0; i < len; i++) {
						double[] srcRow = v.embData[i];
						if (srcRow != null) {
							double[] dstRow = resultArena.allocDouble(Math.max(dim, srcRow.length));
							System.arraycopy(srcRow, 0, dstRow, 0, srcRow.length);
							rows[i] = dstRow;
						}
					}
				}
				yield resultArena.allocEmb(dim, rows, len);
			}
			case ImpulseVector.TAG_LANE_STATE -> {
				ImpulseVector out = resultArena.allocVec();
				out.elemTag = ImpulseVector.TAG_LANE_STATE;
				out.length = len;
				out.lsDom = v.lsDom;
				out.lsK = v.lsK;
				int total = Math.multiplyExact(len, Math.max(0, v.lsK));
				if (v.lsValsFlat != null) {
					out.lsValsFlat = resultArena.allocDouble(total);
					if (total > 0) {
						System.arraycopy(v.lsValsFlat, 0, out.lsValsFlat, 0, total);
					}
				}
				if (v.lsValidFlat != null) {
					out.lsValidFlat = resultArena.allocByte(total);
					if (total > 0) {
						System.arraycopy(v.lsValidFlat, 0, out.lsValidFlat, 0, total);
					}
				}
				if (v.lsWitnessFlat != null) {
					out.lsWitnessFlat = resultArena.allocLong(total);
					if (total > 0) {
						System.arraycopy(v.lsWitnessFlat, 0, out.lsWitnessFlat, 0, total);
					}
				}
				if (v.lsWitnessValidFlat != null) {
					out.lsWitnessValidFlat = resultArena.allocByte(total);
					if (total > 0) {
						System.arraycopy(v.lsWitnessValidFlat, 0, out.lsWitnessValidFlat, 0, total);
					}
				}
				if (v.lsVals != null && out.lsValsFlat == null) {
					out.lsValsFlat = resultArena.allocDouble(total);
					out.lsValidFlat = resultArena.allocByteZeroed(total);
					for (int u = 0; u < len; u++) {
						for (int l = 0; l < v.lsK; l++) {
							int p = u * v.lsK + l;
							out.lsValsFlat[p] = v.lsVals[u][l];
							if (v.lsValid == null || v.lsValid[u][l]) {
								out.lsValidFlat[p] = 1;
							}
						}
					}
				}
				if (v.lsWitness != null && out.lsWitnessFlat == null) {
					out.lsWitnessFlat = resultArena.allocLong(total);
					out.lsWitnessValidFlat = resultArena.allocByteZeroed(total);
					for (int u = 0; u < len; u++) {
						for (int l = 0; l < v.lsK; l++) {
							int p = u * v.lsK + l;
							out.lsWitnessFlat[p] = v.lsWitness[u][l];
							if (v.lsWitnessValid == null || v.lsWitnessValid[u][l]) {
								out.lsWitnessValidFlat[p] = 1;
							}
						}
					}
				}
				yield out;
			}
			default -> throw new IllegalStateException("Unsupported vector elemTag in ResultBuffer: " + v.elemTag);
		};
	}
}
