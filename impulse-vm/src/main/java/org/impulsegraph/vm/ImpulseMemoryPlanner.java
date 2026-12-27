package org.impulsegraph.vm;

import static org.impulsegraph.vm.ImpulseIsaTables.*;

/**
 * Deterministic Two-Buffer Memory Planner for ImpulseVM v0.11.0 (Java).
 *
 * <p>
 * Mirrors C++ {@code impulse_vm_plan_memory} ({@code vm_memory_planner.cpp}):
 * given a bound {@code (program, snapshotView)}, deterministically computes the
 * required caller-owned {@code scratchBytes} and {@code resultBytes} before
 * execution using:
 * <ul>
 * <li>Per-register scratch-allocation vs. zero-copy tracking ({@code F[0..15]},
 * {@code V[0..15]})</li>
 * <li>Per-register static domain cardinality tracking (falling back to
 * {@code maxDom} when unknown)</li>
 * <li>Control-flow (back-edge / {@code OP_CALL} / morsel) and compaction
 * headroom accounting</li>
 * <li>Subop-aware {@code OP_COLLECT} result sizing</li>
 * </ul>
 */
public final class ImpulseMemoryPlanner {

	private static final long ALIGN_128 = 128L;
	private static final long MORSEL_MAX = 2048L;
	private static final int TRACKED_SPILLS = 272;
	private static final long ZERO_COPY_F_HEADER = 128L;
	private static final long ZERO_COPY_V_HEADER = 192L;

	public record MemoryPlan(long scratchBytes, long resultBytes, int maxDomainCard, int maxOutputSlots) {
	}

	private ImpulseMemoryPlanner() {
	}

	private static long safeAdd(long a, long b) {
		try {
			return Math.addExact(a, b);
		} catch (ArithmeticException e) {
			throw new IllegalStateException("IMPULSE_VM_ERR_BUFFER_OVERFLOW: memory plan size overflow", e);
		}
	}

	private static long safeMul(long a, long b) {
		try {
			return Math.multiplyExact(a, b);
		} catch (ArithmeticException e) {
			throw new IllegalStateException("IMPULSE_VM_ERR_BUFFER_OVERFLOW: memory plan size overflow", e);
		}
	}

	private static long align128(long bytes) {
		long padded = safeAdd(bytes, ALIGN_128 - 1L);
		return padded & ~(ALIGN_128 - 1L);
	}

	private static long denseBytesFor(long card) {
		long words = (card > 0L) ? ((safeAdd(card, 63L)) >>> 6) : 1L;
		return safeMul(words, 8L);
	}

	private static long fSlotBoundFor(long card, boolean multiLane) {
		if (multiLane) {
			return safeAdd(safeMul(card, 16L), 4096L);
		}
		return safeAdd(Math.max(denseBytesFor(card), safeMul(card, 4L)), 4096L);
	}

	private static long vSlotBoundFor(long card, int laneK, int embDim) {
		if (laneK > 0) {
			return safeAdd(safeMul(safeMul(card, laneK), 18L), 256L);
		}
		if (embDim > 0) {
			long ptrs = safeMul(card, 8L);
			long rows = safeMul(safeMul(card, embDim), 8L);
			return safeAdd(safeAdd(safeAdd(ptrs, rows), denseBytesFor(card)), 128L);
		}
		return safeAdd(safeAdd(safeMul(card, 8L), denseBytesFor(card)), 128L);
	}

	private static int lookupEmbDim(ImpulseSnapshotView view, int domId, int attrIdx, int maxEmbDim) {
		if (view != null) {
			ImpulseVector attr = view.getNodeAttr(domId, attrIdx);
			if (attr != null && attr.embDim > 0) {
				return attr.embDim;
			}
		}
		return maxEmbDim;
	}

	private static long lookupDomCard(ImpulseSnapshotView view, int domId, long maxDom, boolean[] outFound) {
		if (view != null && view.domainCards != null && domId >= 0 && domId < view.domainCards.length) {
			if (outFound != null) {
				outFound[0] = true;
			}
			return view.domainCards[domId];
		}
		if (outFound != null) {
			outFound[0] = false;
		}
		return maxDom;
	}

	private static ImpulseSnapshotView.RelView lookupRel(ImpulseSnapshotView view, int relId) {
		if (view != null && view.relations != null && relId >= 0 && relId < view.relations.length) {
			return view.relations[relId];
		}
		return null;
	}

	public static MemoryPlan plan(long[] program, ImpulseSnapshotView view) {
		int maxDom = 64;
		if (view != null && view.domainCards != null) {
			for (long c : view.domainCards) {
				if (c > maxDom && c <= Integer.MAX_VALUE) {
					maxDom = (int) c;
				}
			}
		}

		int maxEmbDim = 0;
		if (view != null && view.nodeAttrs != null) {
			for (ImpulseVector v : view.nodeAttrs.values()) {
				if (v != null && v.embDim > maxEmbDim) {
					maxEmbDim = v.embDim;
				}
			}
		}

		final int n = (program != null) ? program.length : 0;
		final long codeBytes = align128(safeMul(n, 8L));

		boolean[] fUsed = new boolean[16];
		boolean[] fScratch = new boolean[16];
		boolean[] fMultiLane = new boolean[16];
		boolean[] fDomKnown = new boolean[16];
		long[] fDomCard = new long[16];

		boolean[] vUsed = new boolean[16];
		boolean[] vScratch = new boolean[16];
		int[] vLaneK = new int[16];
		int[] vEmbDim = new int[16];
		boolean[] vDomKnown = new boolean[16];
		long[] vDomCard = new long[16];

		boolean[] spillF = new boolean[TRACKED_SPILLS];
		boolean[] spillFScratch = new boolean[TRACKED_SPILLS];
		boolean[] spillMultiLane = new boolean[TRACKED_SPILLS];
		boolean[] spillV = new boolean[TRACKED_SPILLS];
		boolean[] spillVScratch = new boolean[TRACKED_SPILLS];
		int[] spillLaneK = new int[TRACKED_SPILLS];
		int[] spillEmbDim = new int[TRACKED_SPILLS];
		boolean[] spillDomKnown = new boolean[TRACKED_SPILLS];
		long[] spillDomCard = new long[TRACKED_SPILLS];
		int maxSpillSlots = 0;

		boolean hasBackEdge = false;
		boolean hasCall = false;
		boolean hasFull16Call = false;
		boolean hasMorsel = false;

		boolean[] found = new boolean[1];

		// Pass 1: Monotone dataflow fixpoint over bytecode (skipping FLAG_EXTENDED
		// payloads)
		for (int iter = 0; iter < 16 && n > 0; iter++) {
			boolean changed = false;
			int morselEndPc = 0;
			long morselOutCard = maxDom;
			boolean morselOutKnown = false;

			for (int pc = 0; pc < n;) {
				long w = program[pc];
				int op = (int) (w & 0xFFL);
				int subop = (int) ((w >>> 8) & 0xFL);
				int flags = (int) ((w >>> 12) & 0xFL);
				int s1 = (int) ((w >>> 16) & 0xFL);
				int dst = (int) ((w >>> 20) & 0xFL);
				int s3 = (int) ((w >>> 24) & 0xFL);
				int s2 = (int) ((w >>> 28) & 0xFL);
				int imm32 = (int) (w >>> 32);
				int immLo = imm32 & 0xFFFF;
				int immHi = (imm32 >>> 16) & 0xFFFF;
				boolean ext = (flags & FLAG_EXTENDED) != 0;
				boolean inMorsel = (pc < morselEndPc);

				switch (op) {
					case OP_LOAD_CONST_POOL -> {
						if (subop == 0) {
							changed |= markCard(vUsed, vDomKnown, vDomCard, dst, maxDom, false, maxDom);
						} else if (subop == 1) {
							long dc = lookupDomCard(view, immHi, maxDom, found);
							changed |= markCard(fUsed, fDomKnown, fDomCard, dst, dc, found[0], maxDom);
							if (!fScratch[dst]) {
								fScratch[dst] = true;
								changed = true;
							}
						}
					}
					case OP_LOAD_PARAM -> {
						if (subop == 1) {
							long dc = lookupDomCard(view, immHi, maxDom, found);
							changed |= markCard(fUsed, fDomKnown, fDomCard, dst, dc, found[0], maxDom);
							if (!fScratch[dst]) {
								fScratch[dst] = true;
								changed = true;
							}
						} else if (subop == 2) {
							changed |= markCard(vUsed, vDomKnown, vDomCard, dst, maxDom, false, maxDom);
						}
					}
					case OP_MOV -> {
						if (subop == 1) {
							long c = fDomKnown[s1] ? fDomCard[s1] : maxDom;
							changed |= markCard(fUsed, fDomKnown, fDomCard, dst, c, fDomKnown[s1], maxDom);
							if (fScratch[s1] && !fScratch[dst]) {
								fScratch[dst] = true;
								changed = true;
							}
							if (fMultiLane[s1] && !fMultiLane[dst]) {
								fMultiLane[dst] = true;
								changed = true;
							}
						} else if (subop == 2) {
							long c = vDomKnown[s1] ? vDomCard[s1] : maxDom;
							changed |= markCard(vUsed, vDomKnown, vDomCard, dst, c, vDomKnown[s1], maxDom);
							if (vScratch[s1] && !vScratch[dst]) {
								vScratch[dst] = true;
								changed = true;
							}
							if (vLaneK[s1] > vLaneK[dst]) {
								vLaneK[dst] = vLaneK[s1];
								changed = true;
							}
							if (vEmbDim[s1] > vEmbDim[dst]) {
								vEmbDim[dst] = vEmbDim[s1];
								changed = true;
							}
						} else if (subop == 4) {
							if (!fUsed[dst]) {
								fUsed[dst] = true;
								changed = true;
							}
						} else if (subop == 5) {
							if (!vUsed[dst]) {
								vUsed[dst] = true;
								changed = true;
							}
						}
					}
					case OP_SWAP -> {
						if (subop == 1) {
							long c0 = fDomKnown[dst] ? fDomCard[dst] : maxDom;
							long c1 = fDomKnown[s1] ? fDomCard[s1] : maxDom;
							boolean k0 = fDomKnown[dst];
							boolean k1 = fDomKnown[s1];
							boolean sc = fScratch[dst] || fScratch[s1];
							boolean ml = fMultiLane[dst] || fMultiLane[s1];
							changed |= markCard(fUsed, fDomKnown, fDomCard, dst, c1, k1, maxDom);
							changed |= markCard(fUsed, fDomKnown, fDomCard, s1, c0, k0, maxDom);
							if (sc && (!fScratch[dst] || !fScratch[s1])) {
								fScratch[dst] = true;
								fScratch[s1] = true;
								changed = true;
							}
							if (ml && (!fMultiLane[dst] || !fMultiLane[s1])) {
								fMultiLane[dst] = true;
								fMultiLane[s1] = true;
								changed = true;
							}
						} else if (subop == 2) {
							long c0 = vDomKnown[dst] ? vDomCard[dst] : maxDom;
							long c1 = vDomKnown[s1] ? vDomCard[s1] : maxDom;
							boolean k0 = vDomKnown[dst];
							boolean k1 = vDomKnown[s1];
							boolean sc = vScratch[dst] || vScratch[s1];
							int lk = Math.max(vLaneK[dst], vLaneK[s1]);
							changed |= markCard(vUsed, vDomKnown, vDomCard, dst, c1, k1, maxDom);
							changed |= markCard(vUsed, vDomKnown, vDomCard, s1, c0, k0, maxDom);
							if (sc && (!vScratch[dst] || !vScratch[s1])) {
								vScratch[dst] = true;
								vScratch[s1] = true;
								changed = true;
							}
							if (lk > vLaneK[dst] || lk > vLaneK[s1]) {
								vLaneK[dst] = lk;
								vLaneK[s1] = lk;
								changed = true;
							}
							int ed = Math.max(vEmbDim[dst], vEmbDim[s1]);
							if (ed > vEmbDim[dst] || ed > vEmbDim[s1]) {
								vEmbDim[dst] = ed;
								vEmbDim[s1] = ed;
								changed = true;
							}
						}
					}
					case OP_SPILL -> {
						int slot = immLo;
						if (slot + 1 > maxSpillSlots) {
							maxSpillSlots = slot + 1;
						}
						if (slot < TRACKED_SPILLS) {
							if (subop == 1) {
								if (!spillF[slot]) {
									spillF[slot] = true;
									changed = true;
								}
								if (fScratch[s1] && !spillFScratch[slot]) {
									spillFScratch[slot] = true;
									changed = true;
								}
								if (fMultiLane[s1] && !spillMultiLane[slot]) {
									spillMultiLane[slot] = true;
									changed = true;
								}
								long c = fDomKnown[s1] ? fDomCard[s1] : maxDom;
								if (!spillDomKnown[slot] || c > spillDomCard[slot]) {
									spillDomKnown[slot] = true;
									spillDomCard[slot] = c;
									changed = true;
								}
							} else if (subop == 2) {
								if (!spillV[slot]) {
									spillV[slot] = true;
									changed = true;
								}
								if (vScratch[s1] && !spillVScratch[slot]) {
									spillVScratch[slot] = true;
									changed = true;
								}
								if (vLaneK[s1] > spillLaneK[slot]) {
									spillLaneK[slot] = vLaneK[s1];
									changed = true;
								}
								if (vEmbDim[s1] > spillEmbDim[slot]) {
									spillEmbDim[slot] = vEmbDim[s1];
									changed = true;
								}
								long c = vDomKnown[s1] ? vDomCard[s1] : maxDom;
								if (!spillDomKnown[slot] || c > spillDomCard[slot]) {
									spillDomKnown[slot] = true;
									spillDomCard[slot] = c;
									changed = true;
								}
							}
						}
					}
					case OP_RELOAD -> {
						int slot = immLo;
						if (slot < TRACKED_SPILLS) {
							long sc = spillDomKnown[slot] ? spillDomCard[slot] : maxDom;
							if (subop == 1) {
								changed |= markCard(fUsed, fDomKnown, fDomCard, dst, sc, spillDomKnown[slot], maxDom);
								if ((spillFScratch[slot] || !spillF[slot]) && !fScratch[dst]) {
									fScratch[dst] = true;
									changed = true;
								}
								if (spillMultiLane[slot] && !fMultiLane[dst]) {
									fMultiLane[dst] = true;
									changed = true;
								}
							} else if (subop == 2) {
								changed |= markCard(vUsed, vDomKnown, vDomCard, dst, sc, spillDomKnown[slot], maxDom);
								if ((spillVScratch[slot] || !spillV[slot]) && !vScratch[dst]) {
									vScratch[dst] = true;
									changed = true;
								}
								if (spillLaneK[slot] > vLaneK[dst]) {
									vLaneK[dst] = spillLaneK[slot];
									changed = true;
								}
								if (spillEmbDim[slot] > vEmbDim[dst]) {
									vEmbDim[dst] = spillEmbDim[slot];
									changed = true;
								}
							}
						} else {
							if (subop == 1) {
								changed |= markCard(fUsed, fDomKnown, fDomCard, dst, maxDom, false, maxDom);
								fScratch[dst] = true;
							} else if (subop == 2) {
								changed |= markCard(vUsed, vDomKnown, vDomCard, dst, maxDom, false, maxDom);
								vScratch[dst] = true;
							}
						}
					}
					case OP_JMP, OP_JCC, OP_LOOP_DECR -> {
						if (imm32 <= 0) {
							hasBackEdge = true;
						}
					}
					case OP_CALL -> {
						hasCall = true;
						if (subop == 1) {
							hasFull16Call = true;
						}
					}
					case OP_FSEED -> {
						if (subop <= 2) {
							long dc = lookupDomCard(view, immHi, maxDom, found);
							changed |= markCard(fUsed, fDomKnown, fDomCard, dst, dc, found[0], maxDom);
							if (subop != 0 && !fScratch[dst]) {
								fScratch[dst] = true;
								changed = true;
							}
						} else {
							if (!fUsed[dst] || !fScratch[dst]) {
								fUsed[dst] = true;
								fScratch[dst] = true;
								changed = true;
							}
						}
					}
					case OP_INIT_DOMAIN_SPAN -> {
						long dc = lookupDomCard(view, immLo, maxDom, found);
						changed |= markCard(fUsed, fDomKnown, fDomCard, dst, dc, found[0], maxDom);
					}
					case OP_SET_OP -> {
						boolean k = fDomKnown[s1] && fDomKnown[s2];
						long c = Math.max(fDomKnown[s1] ? fDomCard[s1] : maxDom, fDomKnown[s2] ? fDomCard[s2] : maxDom);
						changed |= markCard(fUsed, fDomKnown, fDomCard, dst, c, k, maxDom);
						if (!fScratch[dst]) {
							fScratch[dst] = true;
							changed = true;
						}
						if ((fMultiLane[s1] || fMultiLane[s2]) && !fMultiLane[dst]) {
							fMultiLane[dst] = true;
							changed = true;
						}
					}
					case OP_SET_COMPLEMENT -> {
						long c = fDomKnown[s1] ? fDomCard[s1] : maxDom;
						changed |= markCard(fUsed, fDomKnown, fDomCard, dst, c, fDomKnown[s1], maxDom);
						if (!fScratch[dst]) {
							fScratch[dst] = true;
							changed = true;
						}
					}
					case OP_SET_CONVERT -> {
						if (subop == 0 || subop == 3) {
							long c = fDomKnown[s1] ? fDomCard[s1] : maxDom;
							changed |= markCard(vUsed, vDomKnown, vDomCard, dst, c, fDomKnown[s1], maxDom);
							if (!vScratch[dst]) {
								vScratch[dst] = true;
								changed = true;
							}
						} else {
							long dc = lookupDomCard(view, immLo, maxDom, found);
							changed |= markCard(fUsed, fDomKnown, fDomCard, dst, dc, found[0], maxDom);
							if (!fScratch[dst]) {
								fScratch[dst] = true;
								changed = true;
							}
						}
					}
					case OP_WALK -> {
						ImpulseSnapshotView.RelView rel = lookupRel(view, immLo);
						boolean known = false;
						long outC = maxDom;
						if (rel != null) {
							boolean isRev = (subop == 1 || subop == 5 || subop == 6 || subop == 9);
							if (subop == 2) {
								boolean[] f1 = new boolean[1];
								boolean[] f2 = new boolean[1];
								long c1 = lookupDomCard(view, rel.srcDom, maxDom, f1);
								long c2 = lookupDomCard(view, rel.tgtDom, maxDom, f2);
								outC = Math.max(c1, c2);
								known = f1[0] && f2[0];
							} else {
								outC = lookupDomCard(view, isRev ? rel.srcDom : rel.tgtDom, maxDom, found);
								known = found[0];
							}
						}
						changed |= markCard(fUsed, fDomKnown, fDomCard, dst, outC, known, maxDom);
						if (!fScratch[dst]) {
							fScratch[dst] = true;
							changed = true;
						}
					}
					case OP_WALK_FILTERED -> {
						ImpulseSnapshotView.RelView rel = lookupRel(view, immLo);
						boolean known = false;
						long outC = maxDom;
						if (rel != null) {
							boolean isRev = (subop >= 8);
							outC = lookupDomCard(view, isRev ? rel.srcDom : rel.tgtDom, maxDom, found);
							known = found[0];
						}
						changed |= markCard(fUsed, fDomKnown, fDomCard, dst, outC, known, maxDom);
						if (!fScratch[dst]) {
							fScratch[dst] = true;
							changed = true;
						}
					}
					case OP_DEGREE -> {
						if (subop == 2 || subop == 3) {
							ImpulseSnapshotView.RelView rel = lookupRel(view, immLo);
							boolean known = false;
							long outC = maxDom;
							if (rel != null) {
								outC = lookupDomCard(view, (subop == 3) ? rel.tgtDom : rel.srcDom, maxDom, found);
								known = found[0];
							}
							changed |= markCard(vUsed, vDomKnown, vDomCard, dst, outC, known, maxDom);
							if (!vScratch[dst]) {
								vScratch[dst] = true;
								changed = true;
							}
						}
					}
					case OP_SPMV -> {
						ImpulseSnapshotView.RelView rel = lookupRel(view, immLo);
						boolean known = false;
						long outC = maxDom;
						if (rel != null) {
							boolean isRev = (subop == 1 || subop == 3 || subop == 10 || subop == 12);
							outC = lookupDomCard(view, isRev ? rel.srcDom : rel.tgtDom, maxDom, found);
							known = found[0];
						}
						changed |= markCard(vUsed, vDomKnown, vDomCard, dst, outC, known, maxDom);
						if (!vScratch[dst]) {
							vScratch[dst] = true;
							changed = true;
						}
					}
					case OP_WALK_MORSEL -> {
						hasMorsel = true;
						morselEndPc = pc + immHi;
						ImpulseSnapshotView.RelView rel = lookupRel(view, immLo);
						if (rel != null) {
							boolean isRev = (subop == 1 || subop == 3);
							morselOutCard = lookupDomCard(view, isRev ? rel.srcDom : rel.tgtDom, maxDom, found);
							morselOutKnown = found[0];
						} else {
							morselOutCard = maxDom;
							morselOutKnown = false;
						}
						for (int mr = 8; mr <= 11; mr++) {
							changed |= markCard(vUsed, vDomKnown, vDomCard, mr, MORSEL_MAX, true, maxDom);
							if (!vScratch[mr]) {
								vScratch[mr] = true;
								changed = true;
							}
						}
					}
					case OP_FILTER_MORSEL -> {
						hasMorsel = true;
						morselEndPc = pc + immHi;
						morselOutCard = fDomKnown[s1] ? fDomCard[s1] : maxDom;
						morselOutKnown = fDomKnown[s1];
						changed |= markCard(vUsed, vDomKnown, vDomCard, 8, MORSEL_MAX, true, maxDom);
						if (!vScratch[8]) {
							vScratch[8] = true;
							changed = true;
						}
					}
					case OP_MORSEL_COMMIT -> {
						boolean known = morselOutKnown;
						long dc = morselOutCard;
						if (immLo != 0xFFFF) {
							dc = lookupDomCard(view, immLo, maxDom, found);
							known = found[0];
						}
						if (subop == 0 || subop == 1) {
							changed |= markCard(fUsed, fDomKnown, fDomCard, dst, dc, known, maxDom);
							if (!fScratch[dst]) {
								fScratch[dst] = true;
								changed = true;
							}
							if (subop == 1 && !fMultiLane[dst]) {
								fMultiLane[dst] = true;
								changed = true;
							}
						} else if ((subop >= 2 && subop <= 7) || subop == 9) {
							changed |= markCard(vUsed, vDomKnown, vDomCard, dst, dc, known, maxDom);
							if (!vScratch[dst]) {
								vScratch[dst] = true;
								changed = true;
							}
						}
					}
					case OP_MORSEL_END -> morselEndPc = 0;
					case OP_SAMPLE_NEIGHBORS -> {
						ImpulseSnapshotView.RelView rel = lookupRel(view, immLo);
						boolean known = false;
						long c = maxDom;
						if (rel != null) {
							c = lookupDomCard(view, rel.tgtDom, maxDom, found);
							known = found[0];
						}
						if (subop == 0) {
							changed |= markCard(fUsed, fDomKnown, fDomCard, dst, c, known, maxDom);
							if (!fScratch[dst]) {
								fScratch[dst] = true;
								changed = true;
							}
						} else {
							long k = (subop == 1 && immHi > 0) ? immHi : 1L;
							long srcC = (rel != null) ? lookupDomCard(view, rel.srcDom, maxDom, found) : maxDom;
							long outLen = Math.max(c, srcC * k);
							changed |= markCard(vUsed, vDomKnown, vDomCard, dst, outLen, known, maxDom);
							if (!vScratch[dst]) {
								vScratch[dst] = true;
								changed = true;
							}
						}
					}
					case OP_GRAPH_KERNEL -> {
						ImpulseSnapshotView.RelView rel = lookupRel(view, immLo);
						long c = (rel != null) ? lookupDomCard(view, rel.srcDom, maxDom, found) : maxDom;
						boolean known = rel != null && found[0];
						if (subop == 0 || subop == 1 || subop == 4 || (subop >= 5 && subop <= 11)
								|| (subop >= 13 && subop <= 15)) {
							changed |= markCard(vUsed, vDomKnown, vDomCard, dst, c, known, maxDom);
							if (!vScratch[dst]) {
								vScratch[dst] = true;
								changed = true;
							}
						} else if (subop == 2) {
							changed |= markCard(fUsed, fDomKnown, fDomCard, dst, c, known, maxDom);
							if (!fScratch[dst]) {
								fScratch[dst] = true;
								changed = true;
							}
						}
					}
					case OP_LOAD_COLUMN -> {
						// Zero-copy off-heap view
						boolean known = false;
						long c = maxDom;
						if (subop == 0) {
							c = lookupDomCard(view, immLo, maxDom, found);
							known = found[0];
						} else if (subop == 1) {
							ImpulseSnapshotView.RelView rel = lookupRel(view, immLo);
							if (rel != null) {
								c = rel.edgeCount;
								known = true;
							}
						}
						changed |= markCard(vUsed, vDomKnown, vDomCard, dst, c, known, maxDom);
					}
					case OP_GATHER_NODE_ATTR -> {
						if (subop == 0) {
							long c = (inMorsel && dst >= 8) ? MORSEL_MAX : (vDomKnown[s1] ? vDomCard[s1] : maxDom);
							boolean k = (inMorsel && dst >= 8) || vDomKnown[s1];
							changed |= markCard(vUsed, vDomKnown, vDomCard, dst, c, k, maxDom);
							if (!vScratch[dst]) {
								vScratch[dst] = true;
								changed = true;
							}
						} else if (subop == 1) {
							long dc = lookupDomCard(view, immLo, maxDom, found);
							changed |= markCard(vUsed, vDomKnown, vDomCard, dst, dc, found[0], maxDom);
							if (!vScratch[dst]) {
								vScratch[dst] = true;
								changed = true;
							}
						}
					}
					case OP_GATHER_EDGE_ATTR -> {
						if (subop == 0) {
							long c = (inMorsel && dst >= 8) ? MORSEL_MAX : (vDomKnown[s1] ? vDomCard[s1] : maxDom);
							boolean k = (inMorsel && dst >= 8) || vDomKnown[s1];
							changed |= markCard(vUsed, vDomKnown, vDomCard, dst, c, k, maxDom);
							if (!vScratch[dst]) {
								vScratch[dst] = true;
								changed = true;
							}
						}
					}
					case OP_GATHER_VEC -> {
						long c = (inMorsel && dst >= 8) ? MORSEL_MAX : (vDomKnown[s2] ? vDomCard[s2] : maxDom);
						boolean k = (inMorsel && dst >= 8) || vDomKnown[s2];
						changed |= markCard(vUsed, vDomKnown, vDomCard, dst, c, k, maxDom);
						if (!vScratch[dst]) {
							vScratch[dst] = true;
							changed = true;
						}
					}
					case OP_NODE_FILTER -> {
						boolean k = fDomKnown[s1];
						long c = k ? fDomCard[s1] : lookupDomCard(view, immLo, maxDom, found);
						if (!k) {
							k = found[0];
						}
						changed |= markCard(fUsed, fDomKnown, fDomCard, dst, c, k, maxDom);
						if (!fScratch[dst]) {
							fScratch[dst] = true;
							changed = true;
						}
					}
					case OP_VEC_CMP, OP_VEC_3VL_OP, OP_VEC_STR_PRED, OP_VEC_MATH_ARITH, OP_VEC_MATH_EXP_LOG,
							OP_VEC_MATH_TRIG_HYP, OP_VEC_MATH_ACT, OP_VEC_INT_BITWISE, OP_VEC_TERNARY, OP_VEC_BLEND,
							OP_COALESCE, OP_VEC_DECIMAL_ALU, OP_VEC_LUT2D -> {
						if (inMorsel && dst >= 8) {
							changed |= markCard(vUsed, vDomKnown, vDomCard, dst, MORSEL_MAX, true, maxDom);
						} else {
							boolean k = vDomKnown[s1];
							long c = k ? vDomCard[s1] : maxDom;
							if (op == OP_VEC_TERNARY || op == OP_VEC_BLEND) {
								if ((flags & FLAG_SCALAR_RHS) == 0) {
									k = k && vDomKnown[s2];
									c = Math.max(c, vDomKnown[s2] ? vDomCard[s2] : maxDom);
								}
								boolean s3IsVec = (op == OP_VEC_TERNARY)
										? ((subop & 1) == 0 && subop <= 6)
										: ((subop & 1) == 0);
								if (s3IsVec) {
									k = k && vDomKnown[s3];
									c = Math.max(c, vDomKnown[s3] ? vDomCard[s3] : maxDom);
								}
							}
							changed |= markCard(vUsed, vDomKnown, vDomCard, dst, c, k, maxDom);
						}
						if (!vScratch[dst]) {
							vScratch[dst] = true;
							changed = true;
						}
					}
					case OP_VEC_INIT -> {
						boolean domMode = (subop & 8) != 0;
						boolean known = true;
						long len;
						if (domMode) {
							len = lookupDomCard(view, immLo, maxDom, found);
							known = found[0];
						} else {
							len = immLo;
						}
						changed |= markCard(vUsed, vDomKnown, vDomCard, dst, len, known, maxDom);
						if (!vScratch[dst]) {
							vScratch[dst] = true;
							changed = true;
						}
					}
					case OP_VEC_POINT -> {
						if (subop == 1) {
							if (!vUsed[dst] || !vScratch[dst]) {
								vUsed[dst] = true;
								vScratch[dst] = true;
								changed = true;
							}
						} else if (subop >= 2) {
							long c = (inMorsel && dst >= 8) ? MORSEL_MAX : (vDomKnown[s1] ? vDomCard[s1] : maxDom);
							boolean k = (inMorsel && dst >= 8) || vDomKnown[s1];
							changed |= markCard(vUsed, vDomKnown, vDomCard, dst, c, k, maxDom);
							if (!vScratch[dst]) {
								vScratch[dst] = true;
								changed = true;
							}
						}
					}
					case OP_TOP_K -> {
						long srcC = vDomKnown[s1] ? vDomCard[s1] : maxDom;
						long c = (immLo > 0) ? Math.min(immLo, srcC) : srcC;
						changed |= markCard(vUsed, vDomKnown, vDomCard, dst, c, true, maxDom);
						if (!vScratch[dst]) {
							vScratch[dst] = true;
							changed = true;
						}
					}
					case OP_INDEX_SCAN -> {
						long dc = lookupDomCard(view, immLo, maxDom, found);
						changed |= markCard(fUsed, fDomKnown, fDomCard, dst, dc, found[0], maxDom);
						if (!fScratch[dst]) {
							fScratch[dst] = true;
							changed = true;
						}
					}
					case OP_MAP_KEYS_TO_DENSE -> {
						if (subop == 0 || subop == 3) {
							long dc = lookupDomCard(view, immLo, maxDom, found);
							changed |= markCard(fUsed, fDomKnown, fDomCard, dst, dc, found[0], maxDom);
							if (!fScratch[dst]) {
								fScratch[dst] = true;
								changed = true;
							}
						} else if (subop == 1 || subop == 4) {
							long c = vDomKnown[s1] ? vDomCard[s1] : maxDom;
							changed |= markCard(vUsed, vDomKnown, vDomCard, dst, c, vDomKnown[s1], maxDom);
							if (!vScratch[dst]) {
								vScratch[dst] = true;
								changed = true;
							}
						}
					}
					case OP_VECTOR_ANN_SEARCH -> {
						long dc = lookupDomCard(view, immLo, maxDom, found);
						changed |= markCard(vUsed, vDomKnown, vDomCard, dst, dc, found[0], maxDom);
						if (!vScratch[dst]) {
							vScratch[dst] = true;
							changed = true;
						}
					}
					case OP_MAP_DENSE_TO_KEYS -> {
						long dc = lookupDomCard(view, immLo, maxDom, found);
						changed |= markCard(vUsed, vDomKnown, vDomCard, dst, dc, found[0], maxDom);
						if (!vScratch[dst]) {
							vScratch[dst] = true;
							changed = true;
						}
					}
					case OP_LANE_INIT_SEEDS, OP_LANE_INIT_GROUPS -> {
						long dc = lookupDomCard(view, immHi, maxDom, found);
						if (!found[0]) {
							dc = lookupDomCard(view, immLo, maxDom, found);
						}
						changed |= markCard(fUsed, fDomKnown, fDomCard, dst, dc, found[0], maxDom);
						if (!fScratch[dst] || !fMultiLane[dst]) {
							fScratch[dst] = true;
							fMultiLane[dst] = true;
							changed = true;
						}
					}
					case OP_LANE_WALK -> {
						ImpulseSnapshotView.RelView rel = lookupRel(view, immLo);
						boolean known = false;
						long outC = maxDom;
						if (rel != null) {
							boolean isRev = (subop == 1 || subop == 5 || subop == 6 || subop == 9);
							outC = lookupDomCard(view, isRev ? rel.srcDom : rel.tgtDom, maxDom, found);
							known = found[0];
						}
						changed |= markCard(fUsed, fDomKnown, fDomCard, dst, outC, known, maxDom);
						if (!fScratch[dst] || !fMultiLane[dst]) {
							fScratch[dst] = true;
							fMultiLane[dst] = true;
							changed = true;
						}
					}
					case OP_LANE_BITWISE -> {
						boolean k = fDomKnown[s1] && fDomKnown[s2];
						long c = Math.max(fDomKnown[s1] ? fDomCard[s1] : maxDom, fDomKnown[s2] ? fDomCard[s2] : maxDom);
						changed |= markCard(fUsed, fDomKnown, fDomCard, dst, c, k, maxDom);
						if (!fScratch[dst] || !fMultiLane[dst]) {
							fScratch[dst] = true;
							fMultiLane[dst] = true;
							changed = true;
						}
					}
					case OP_LANE_FILTER_QUORUM, OP_LANE_REDUCE_AND -> {
						long c = fDomKnown[s1] ? fDomCard[s1] : maxDom;
						changed |= markCard(fUsed, fDomKnown, fDomCard, dst, c, fDomKnown[s1], maxDom);
						if (!fScratch[dst]) {
							fScratch[dst] = true;
							changed = true;
						}
						if (op == OP_LANE_FILTER_QUORUM && !fMultiLane[dst]) {
							fMultiLane[dst] = true;
							changed = true;
						}
					}
					case OP_LANE_REDUCE_ATTR -> {
						long c = fDomKnown[s1] ? fDomCard[s1] : maxDom;
						changed |= markCard(vUsed, vDomKnown, vDomCard, dst, c, fDomKnown[s1], maxDom);
						if (!vScratch[dst]) {
							vScratch[dst] = true;
							changed = true;
						}
					}
					case OP_VECTOR_RERANK -> {
						long c = (inMorsel && dst >= 8) ? MORSEL_MAX : (vDomKnown[s1] ? vDomCard[s1] : maxDom);
						boolean k = (inMorsel && dst >= 8) || vDomKnown[s1];
						changed |= markCard(vUsed, vDomKnown, vDomCard, dst, c, k, maxDom);
						if (!vScratch[dst]) {
							vScratch[dst] = true;
							changed = true;
						}
					}
					case OP_LANE_STATE_INIT -> {
						long dc = lookupDomCard(view, immLo, maxDom, found);
						int lk = (immHi > 0) ? immHi : 64;
						changed |= markCard(vUsed, vDomKnown, vDomCard, dst, dc, found[0], maxDom);
						if (!vScratch[dst]) {
							vScratch[dst] = true;
							changed = true;
						}
						if (lk > vLaneK[dst]) {
							vLaneK[dst] = lk;
							changed = true;
						}
					}
					case OP_LANE_STATE_WALK -> {
						ImpulseSnapshotView.RelView rel = lookupRel(view, immLo);
						boolean known = false;
						long outC = maxDom;
						if (rel != null) {
							boolean isRev = (subop == 1 || subop == 3 || subop == 5 || subop == 7 || subop == 9);
							outC = lookupDomCard(view, isRev ? rel.srcDom : rel.tgtDom, maxDom, found);
							known = found[0];
						}
						int lk = (vLaneK[s1] > 0) ? vLaneK[s1] : 64;
						changed |= markCard(vUsed, vDomKnown, vDomCard, dst, outC, known, maxDom);
						if (!vScratch[dst]) {
							vScratch[dst] = true;
							changed = true;
						}
						if (lk > vLaneK[dst]) {
							vLaneK[dst] = lk;
							changed = true;
						}
					}
					case OP_LANE_STATE_OP -> {
						long c = vDomKnown[s1] ? vDomCard[s1] : maxDom;
						if (subop == 3 || subop == 4) {
							changed |= markCard(fUsed, fDomKnown, fDomCard, dst, c, vDomKnown[s1], maxDom);
							if (!fScratch[dst]) {
								fScratch[dst] = true;
								changed = true;
							}
							if (subop == 3 && !fMultiLane[dst]) {
								fMultiLane[dst] = true;
								changed = true;
							}
						} else {
							int lk = (vLaneK[s1] > 0) ? vLaneK[s1] : 64;
							changed |= markCard(vUsed, vDomKnown, vDomCard, dst, c, vDomKnown[s1], maxDom);
							if (!vScratch[dst]) {
								vScratch[dst] = true;
								changed = true;
							}
							if (lk > vLaneK[dst]) {
								vLaneK[dst] = lk;
								changed = true;
							}
						}
					}
					case OP_LANE_STATE_REDUCE -> {
						long c = vDomKnown[s1] ? vDomCard[s1] : maxDom;
						changed |= markCard(vUsed, vDomKnown, vDomCard, dst, c, vDomKnown[s1], maxDom);
						if (!vScratch[dst]) {
							vScratch[dst] = true;
							changed = true;
						}
					}
					case OP_VECTOR_POOL -> {
						long c = (subop == 3)
								? (vDomKnown[s1] ? vDomCard[s1] : maxDom)
								: lookupDomCard(view, immLo, maxDom, found);
						boolean known = (subop == 3) ? vDomKnown[s1] : found[0];
						int edim = (subop == 3) ? vEmbDim[s1] : lookupEmbDim(view, immLo, immHi, maxEmbDim);
						changed |= markCard(vUsed, vDomKnown, vDomCard, dst, c, known, maxDom);
						if (!vScratch[dst]) {
							vScratch[dst] = true;
							changed = true;
						}
						if (edim > vEmbDim[dst]) {
							vEmbDim[dst] = edim;
							changed = true;
						}
					}
					default -> {
					}
				}
				pc += ext ? 2 : 1;
			}
			if (!changed) {
				break;
			}
		}

		// Pass 2: Compute transient peaks, straight-line sum, and subop-aware
		// resultBytes
		int maxOutputSlot = 0;
		long resultBytes = 0L;
		long singleInstPeak = 0L;
		long straightNonRewoundSum = 0L;
		long maxRewoundTransient = 0L;
		long outputLiveBytes = 0L;

		if (n > 0) {
			int morselEndPc = 0;
			long morselOutCard = maxDom;

			for (int pc = 0; pc < n;) {
				long w = program[pc];
				int op = (int) (w & 0xFFL);
				int subop = (int) ((w >>> 8) & 0xFL);
				int flags = (int) ((w >>> 12) & 0xFL);
				int s1 = (int) ((w >>> 16) & 0xFL);
				int dst = (int) ((w >>> 20) & 0xFL);
				int s3 = (int) ((w >>> 24) & 0xFL);
				int imm32 = (int) (w >>> 32);
				int immLo = imm32 & 0xFFFF;
				int immHi = (imm32 >>> 16) & 0xFFFF;
				boolean ext = (flags & FLAG_EXTENDED) != 0;
				boolean inMorsel = (pc < morselEndPc);

				long instPersist = 0L;
				long instRewound = 0L;
				long instNonRewoundTmp = 0L;

				switch (op) {
					case OP_LOAD_COLUMN -> instPersist = ZERO_COPY_V_HEADER;
					case OP_LOAD_CONST_POOL -> {
						if (subop == 1) {
							instPersist = fSlotBoundFor(fDomKnown[dst] ? fDomCard[dst] : maxDom, false);
						}
					}
					case OP_LOAD_PARAM -> {
						if (subop == 1) {
							long dc = lookupDomCard(view, immHi, maxDom, null);
							instPersist = fSlotBoundFor(dc, false);
						} else if (subop == 2) {
							instPersist = ZERO_COPY_V_HEADER;
						}
					}
					case OP_FSEED -> {
						if (subop != 0) {
							long fb = fSlotBoundFor(fDomKnown[dst] ? fDomCard[dst] : maxDom, false);
							instPersist = fb;
							instNonRewoundTmp = fb;
						}
					}
					case OP_SET_OP, OP_SET_COMPLEMENT -> {
						long c = fDomKnown[dst] ? fDomCard[dst] : maxDom;
						instPersist = fSlotBoundFor(c, fMultiLane[dst]);
						instNonRewoundTmp = safeMul(c, 8L);
					}
					case OP_SET_CONVERT -> {
						if (subop == 0 || subop == 3) {
							long c = vDomKnown[dst] ? vDomCard[dst] : maxDom;
							instPersist = vSlotBoundFor(c, 0, 0);
							instNonRewoundTmp = safeMul(c, 4L);
						} else {
							long c = fDomKnown[dst] ? fDomCard[dst] : maxDom;
							instPersist = fSlotBoundFor(c, false);
						}
					}
					case OP_WALK, OP_WALK_FILTERED -> {
						ImpulseSnapshotView.RelView rel = lookupRel(view, immLo);
						boolean isRev = (op == OP_WALK)
								? (subop == 1 || subop == 5 || subop == 6 || subop == 9)
								: (subop >= 8);
						long inC = (rel != null)
								? lookupDomCard(view, isRev ? rel.tgtDom : rel.srcDom, maxDom, null)
								: maxDom;
						long outC = fDomKnown[dst] ? fDomCard[dst] : maxDom;
						instPersist = fSlotBoundFor(outC, false);
						instNonRewoundTmp = safeAdd(safeAdd(safeMul(inC, 4L), safeMul(outC, 8L)),
								safeAdd(denseBytesFor(outC), 256L));
					}
					case OP_DEGREE -> {
						if (subop == 2 || subop == 3) {
							long c = vDomKnown[dst] ? vDomCard[dst] : maxDom;
							instPersist = vSlotBoundFor(c, 0, 0);
						}
					}
					case OP_SPMV -> {
						ImpulseSnapshotView.RelView rel = lookupRel(view, immLo);
						boolean isRev = (subop == 1 || subop == 3 || subop == 10 || subop == 12);
						long inC = (rel != null)
								? lookupDomCard(view, isRev ? rel.tgtDom : rel.srcDom, maxDom, null)
								: maxDom;
						long outC = vDomKnown[dst] ? vDomCard[dst] : maxDom;
						instPersist = vSlotBoundFor(outC, 0, 0);
						if (subop >= 9 && subop <= 12) {
							instRewound = Math.max(32768L,
									safeAdd(safeMul(outC, 20L), safeAdd(denseBytesFor(outC), 256L)));
						} else if (subop >= 13 && subop <= 15) {
							instRewound = Math.max(32768L,
									safeAdd(safeMul(inC, 4L), safeAdd(denseBytesFor(outC), 256L)));
						} else {
							instRewound = Math.max(32768L, safeAdd(safeMul(inC, 13L), 256L));
						}
					}
					case OP_WALK_MORSEL -> {
						morselEndPc = pc + immHi;
						ImpulseSnapshotView.RelView rel = lookupRel(view, immLo);
						boolean isCoo = (subop == 2 || subop == 3);
						boolean isRev = (subop == 1 || subop == 3);
						long inC = (rel != null)
								? lookupDomCard(view, isRev ? rel.tgtDom : rel.srcDom, maxDom, null)
								: maxDom;
						morselOutCard = (rel != null)
								? lookupDomCard(view, isRev ? rel.srcDom : rel.tgtDom, maxDom, null)
								: maxDom;
						long tmp = safeAdd(32768L, safeMul(inC, 8L));
						if ((isCoo || isRev) && rel != null) {
							tmp = safeAdd(tmp, safeMul(rel.edgeCount, 32L));
						}
						instNonRewoundTmp = tmp;
					}
					case OP_FILTER_MORSEL -> {
						morselEndPc = pc + immHi;
						morselOutCard = fDomKnown[s1] ? fDomCard[s1] : maxDom;
						instNonRewoundTmp = 32768L;
					}
					case OP_MORSEL_COMMIT -> {
						long dc = (immLo != 0xFFFF) ? lookupDomCard(view, immLo, maxDom, null) : morselOutCard;
						instNonRewoundTmp = safeAdd(32768L, safeAdd(safeMul(dc, 9L), denseBytesFor(dc)));
						if (subop == 0 || subop == 1) {
							instPersist = fSlotBoundFor(dc, subop == 1);
						} else if ((subop >= 2 && subop <= 7) || subop == 9) {
							instPersist = vSlotBoundFor(dc, 0, 0);
						}
					}
					case OP_MORSEL_END -> morselEndPc = 0;
					case OP_SAMPLE_NEIGHBORS -> {
						if (subop == 0) {
							long c = fDomKnown[dst] ? fDomCard[dst] : maxDom;
							instPersist = fSlotBoundFor(c, false);
						} else {
							long c = vDomKnown[dst] ? vDomCard[dst] : maxDom;
							instPersist = vSlotBoundFor(c, 0, 0);
						}
					}
					case OP_GRAPH_KERNEL -> {
						ImpulseSnapshotView.RelView rel = lookupRel(view, immLo);
						long c = (rel != null) ? lookupDomCard(view, rel.srcDom, maxDom, null) : maxDom;
						if (subop >= 5 && subop <= 15) {
							if (subop != 12) {
								instPersist = vSlotBoundFor(c, 0, 0);
							}
							instNonRewoundTmp = safeMul(safeAdd(c, 64L), 32L);
							break;
						}
						if (subop == 0 || subop == 1 || subop == 4 || (subop >= 5 && subop <= 11)
								|| (subop >= 13 && subop <= 15)) {
							instPersist = vSlotBoundFor(c, 0, 0);
						} else if (subop == 2) {
							instPersist = fSlotBoundFor(c, false);
						}
						long symOff = safeMul(safeAdd(c, 1L), 4L);
						long symAdj = (rel != null) ? safeMul(rel.edgeCount, 8L) : 0L;
						instNonRewoundTmp = safeAdd(symOff, symAdj);
						if (subop == 1 || subop == 2) {
							instNonRewoundTmp = safeAdd(instNonRewoundTmp, safeMul(c, 16L));
						} else if (subop == 3 || subop == 4) {
							instNonRewoundTmp = safeAdd(instNonRewoundTmp,
									safeAdd(safeMul(c, 8L), (safeAdd(c, 7L) >>> 3)));
						}
					}
					case OP_GATHER_NODE_ATTR, OP_GATHER_EDGE_ATTR, OP_GATHER_VEC -> {
						if (op == OP_GATHER_NODE_ATTR && subop == 2) {
							break;
						}
						if (op == OP_GATHER_EDGE_ATTR && subop != 0) {
							break;
						}
						long c = (inMorsel && dst >= 8) ? MORSEL_MAX : (vDomKnown[dst] ? vDomCard[dst] : maxDom);
						instPersist = vSlotBoundFor(c, 0, 0);
						instNonRewoundTmp = safeAdd(safeMul(c, 5L), 256L);
					}
					case OP_NODE_FILTER -> {
						long c = fDomKnown[dst] ? fDomCard[dst] : maxDom;
						instPersist = fSlotBoundFor(c, false);
						instNonRewoundTmp = safeMul(c, 4L);
					}
					case OP_VEC_CMP, OP_VEC_3VL_OP, OP_VEC_STR_PRED, OP_VEC_MATH_ARITH, OP_VEC_MATH_EXP_LOG,
							OP_VEC_MATH_TRIG_HYP, OP_VEC_MATH_ACT, OP_VEC_INT_BITWISE, OP_VEC_TERNARY, OP_VEC_BLEND,
							OP_COALESCE, OP_VEC_DECIMAL_ALU, OP_VEC_LUT2D, OP_VEC_INIT, OP_TOP_K, OP_MAP_DENSE_TO_KEYS,
							OP_LANE_REDUCE_ATTR, OP_VECTOR_ANN_SEARCH, OP_VECTOR_RERANK, OP_LANE_STATE_REDUCE -> {
						long c = (inMorsel && dst >= 8) ? MORSEL_MAX : (vDomKnown[dst] ? vDomCard[dst] : maxDom);
						instPersist = vSlotBoundFor(c, 0, 0);
					}
					case OP_VECTOR_POOL -> {
						long c = vDomKnown[dst] ? vDomCard[dst] : maxDom;
						instPersist = vSlotBoundFor(c, 0, vEmbDim[dst]);
					}
					case OP_VEC_POINT -> {
						if (subop >= 1) {
							long c = (inMorsel && dst >= 8) ? MORSEL_MAX : (vDomKnown[dst] ? vDomCard[dst] : maxDom);
							instPersist = vSlotBoundFor(c, 0, 0);
						}
					}
					case OP_MAP_KEYS_TO_DENSE -> {
						if (subop == 0 || subop == 3) {
							long c = fDomKnown[dst] ? fDomCard[dst] : maxDom;
							instPersist = fSlotBoundFor(c, false);
						} else if (subop == 1 || subop == 4) {
							long c = vDomKnown[dst] ? vDomCard[dst] : maxDom;
							instPersist = vSlotBoundFor(c, 0, 0);
						}
					}
					case OP_INDEX_SCAN, OP_LANE_INIT_SEEDS, OP_LANE_INIT_GROUPS, OP_LANE_WALK, OP_LANE_BITWISE,
							OP_LANE_FILTER_QUORUM, OP_LANE_REDUCE_AND -> {
						long c = fDomKnown[dst] ? fDomCard[dst] : maxDom;
						instPersist = fSlotBoundFor(c, fMultiLane[dst]);
					}
					case OP_LANE_STATE_INIT, OP_LANE_STATE_WALK -> {
						long c = vDomKnown[dst] ? vDomCard[dst] : maxDom;
						instPersist = vSlotBoundFor(c, vLaneK[dst], 0);
					}
					case OP_LANE_STATE_OP -> {
						if (subop == 3 || subop == 4) {
							long c = fDomKnown[dst] ? fDomCard[dst] : maxDom;
							instPersist = fSlotBoundFor(c, fMultiLane[dst]);
						} else {
							long c = vDomKnown[dst] ? vDomCard[dst] : maxDom;
							instPersist = vSlotBoundFor(c, vLaneK[dst], 0);
						}
					}
					case OP_COLLECT -> {
						maxOutputSlot = Math.max(maxOutputSlot, immLo + 1);
						if (subop == SUBOP_COLLECT_SCALAR) {
							resultBytes = safeAdd(resultBytes, ALIGN_128);
							instPersist = 256L;
							outputLiveBytes = safeAdd(outputLiveBytes, 256L);
						} else if (subop == SUBOP_COLLECT_FRONTIER_BITSET) {
							long c = fDomKnown[s1] ? fDomCard[s1] : maxDom;
							long res = align128(safeAdd(safeMul(denseBytesFor(c), 2L), ALIGN_128));
							resultBytes = safeAdd(resultBytes, res);
							instPersist = res;
							instNonRewoundTmp = safeMul(c, 4L);
							outputLiveBytes = safeAdd(outputLiveBytes, res);
						} else if (subop == SUBOP_COLLECT_FRONTIER_IDS) {
							long c = fDomKnown[s1] ? fDomCard[s1] : maxDom;
							long res = align128(vSlotBoundFor(c, 0, 0));
							resultBytes = safeAdd(resultBytes, res);
							instPersist = res;
							instNonRewoundTmp = safeMul(c, 4L);
							outputLiveBytes = safeAdd(outputLiveBytes, res);
						} else {
							boolean masked = (flags & FLAG_MASKED_S3) != 0;
							long c = masked
									? (fDomKnown[s3] ? fDomCard[s3] : maxDom)
									: (vDomKnown[s1] ? vDomCard[s1] : maxDom);
							long res = align128(vSlotBoundFor(c, vLaneK[s1], vEmbDim[s1]));
							resultBytes = safeAdd(resultBytes, res);
							if (masked) {
								instPersist = res;
								instNonRewoundTmp = safeMul(c, 4L);
								outputLiveBytes = safeAdd(outputLiveBytes, res);
							} else {
								instPersist = ZERO_COPY_V_HEADER;
								outputLiveBytes = safeAdd(outputLiveBytes, ZERO_COPY_V_HEADER);
							}
						}
					}
					default -> {
					}
				}

				long instPeak = safeAdd(safeAdd(instPersist, instNonRewoundTmp), instRewound);
				if (instPeak > singleInstPeak) {
					singleInstPeak = instPeak;
				}
				if (instRewound > maxRewoundTransient) {
					maxRewoundTransient = instRewound;
				}
				if (!inMorsel) {
					straightNonRewoundSum = safeAdd(straightNonRewoundSum, safeAdd(instPersist, instNonRewoundTmp));
				}

				pc += ext ? 2 : 1;
			}
		}

		long liveBytes = 0L;
		long spillLiveBytes = 0L;
		boolean anyMultiLane = false;
		int maxLaneK = 0;
		int maxProgEmbDim = 0;
		for (int r = 0; r < 16; r++) {
			if (fMultiLane[r]) {
				anyMultiLane = true;
			}
			if (vLaneK[r] > maxLaneK) {
				maxLaneK = vLaneK[r];
			}
			if (vEmbDim[r] > maxProgEmbDim) {
				maxProgEmbDim = vEmbDim[r];
			}
		}
		int trackedLim = Math.min(maxSpillSlots, TRACKED_SPILLS);
		for (int s = 0; s < trackedLim; s++) {
			if (spillMultiLane[s]) {
				anyMultiLane = true;
			}
			if (spillLaneK[s] > maxLaneK) {
				maxLaneK = spillLaneK[s];
			}
			if (spillEmbDim[s] > maxProgEmbDim) {
				maxProgEmbDim = spillEmbDim[s];
			}
		}

		if (hasCall) {
			long savedPerFrame = hasFull16Call ? 16L : 8L;
			long totalRegSlots = 16L + 16L * savedPerFrame;
			long fMax = fSlotBoundFor(maxDom, anyMultiLane);
			long vMax = vSlotBoundFor(maxDom, maxLaneK, maxProgEmbDim);
			spillLiveBytes = safeMul(maxSpillSlots, Math.max(fMax, vMax));
			liveBytes = safeAdd(safeAdd(safeMul(totalRegSlots, fMax), safeMul(totalRegSlots, vMax)),
					safeAdd(spillLiveBytes, outputLiveBytes));
		} else {
			for (int r = 0; r < 16; r++) {
				if (fScratch[r]) {
					liveBytes = safeAdd(liveBytes, fSlotBoundFor(fDomKnown[r] ? fDomCard[r] : maxDom, fMultiLane[r]));
				} else if (fUsed[r]) {
					liveBytes = safeAdd(liveBytes, ZERO_COPY_F_HEADER);
				}
				if (vScratch[r]) {
					liveBytes = safeAdd(liveBytes,
							vSlotBoundFor(vDomKnown[r] ? vDomCard[r] : maxDom, vLaneK[r], vEmbDim[r]));
				} else if (vUsed[r]) {
					liveBytes = safeAdd(liveBytes, ZERO_COPY_V_HEADER);
				}
			}
			for (int s = 0; s < trackedLim; s++) {
				if (!spillF[s] && !spillV[s]) {
					continue;
				}
				long sc = spillDomKnown[s] ? spillDomCard[s] : maxDom;
				long sb = 0L;
				if (spillF[s]) {
					sb = Math.max(sb, fSlotBoundFor(sc, spillMultiLane[s]));
				}
				if (spillV[s]) {
					sb = Math.max(sb, vSlotBoundFor(sc, spillLaneK[s], spillEmbDim[s]));
				}
				spillLiveBytes = safeAdd(spillLiveBytes, sb);
			}
			if (maxSpillSlots > TRACKED_SPILLS) {
				long maxSlot = Math.max(fSlotBoundFor(maxDom, anyMultiLane),
						vSlotBoundFor(maxDom, maxLaneK, maxProgEmbDim));
				spillLiveBytes = safeAdd(spillLiveBytes, safeMul(maxSpillSlots - TRACKED_SPILLS, maxSlot));
			}
			liveBytes = safeAdd(liveBytes, safeAdd(spillLiveBytes, outputLiveBytes));
		}

		long execCompact = safeAdd(safeAdd(liveBytes, safeMul(2L, singleInstPeak)), 4096L);
		long execArena = execCompact;
		if (!hasBackEdge && !hasCall && !hasMorsel) {
			long execStraight = safeAdd(safeAdd(straightNonRewoundSum, maxRewoundTransient),
					safeAdd(spillLiveBytes, 4096L));
			execArena = Math.min(execCompact, execStraight);
		}
		long morselTls = hasMorsel ? 136192L : 0L;
		long scratchBytes = align128(safeAdd(safeAdd(execArena, morselTls), safeAdd(codeBytes, 4096L)));
		resultBytes = align128(Math.max(ALIGN_128, resultBytes));

		return new MemoryPlan(scratchBytes, resultBytes, maxDom, Math.max(1, maxOutputSlot));
	}

	private static boolean markCard(boolean[] used, boolean[] knownArr, long[] cardArr, int reg, long card,
			boolean known, long maxDom) {
		boolean changed = false;
		if (!used[reg]) {
			used[reg] = true;
			changed = true;
		}
		if (known) {
			if (!knownArr[reg]) {
				knownArr[reg] = true;
				cardArr[reg] = card;
				changed = true;
			} else if (card > cardArr[reg]) {
				cardArr[reg] = card;
				changed = true;
			}
		} else {
			if (!knownArr[reg] || cardArr[reg] < maxDom) {
				knownArr[reg] = true;
				cardArr[reg] = maxDom;
				changed = true;
			}
		}
		return changed;
	}
}
