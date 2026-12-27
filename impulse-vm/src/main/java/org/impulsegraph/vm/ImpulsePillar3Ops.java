package org.impulsegraph.vm;

import java.util.Arrays;
import org.impulsegraph.api.memory.OffHeapSlice;

import static org.impulsegraph.vm.ImpulseIsaTables.*;

/**
 * Normative Pillar 3 Evaluator ({@code 0x30}–{@code 0x3B}, 11 opcodes / 71
 * subops) for ImpulseVM v0.11.0.
 *
 * <p>
 * Bit-identical to {@code V11_eval_p3} in {@code impulse-ocaml}:
 * {@code OP_WALK}, {@code OP_WALK_FILTERED}, {@code OP_DEGREE},
 * {@code OP_SPMV}, {@code OP_WALK_MORSEL}, {@code OP_FILTER_MORSEL},
 * {@code OP_MORSEL_COMMIT}, {@code OP_MORSEL_END}, {@code OP_SAMPLE_NEIGHBORS},
 * {@code OP_HAS_TOPOLOGY}, and {@code OP_GRAPH_KERNEL}.
 */
public final class ImpulsePillar3Ops {

	public static final int RESULT_UNHANDLED = 0;
	public static final int RESULT_STEPPED = 1;

	private ImpulsePillar3Ops() {
	}

	public static int step(ImpulseWorkspace ws, ImpulseInterpreter.SnapshotBinding bind, long[] program, long w,
			long[] stepsRef, long maxSteps) {
		final int op = (int) (w & 0xFFL);
		final int subop = (int) ((w >>> 8) & 0xFL);
		final int flags = (int) ((w >>> 12) & 0xFL);
		final int s1 = (int) ((w >>> 16) & 0xFL);
		final int dst = (int) ((w >>> 20) & 0xFL);
		final int s3 = (int) ((w >>> 24) & 0xFL);
		final int s2 = (int) ((w >>> 28) & 0xFL);
		final int imm32 = (int) (w >>> 32);
		final int imm16Lo = imm32 & 0xFFFF;
		final int imm16Hi = (imm32 >>> 16) & 0xFFFF;

		switch (op) {
			case OP_WALK -> {
				execWalk(ws, bind, subop, flags, dst, s1, s3, imm16Lo, imm16Hi);
				return RESULT_STEPPED;
			}
			case OP_WALK_FILTERED -> {
				execWalkFiltered(ws, bind, subop, flags, dst, s1, s2, s3, imm16Lo, imm16Hi);
				return RESULT_STEPPED;
			}
			case OP_DEGREE -> {
				execDegree(ws, bind, subop, flags, dst, s1, s3, imm16Lo);
				return RESULT_STEPPED;
			}
			case OP_SPMV -> {
				execSpmv(ws, bind, subop, flags, dst, s1, s2, s3, imm16Lo, imm16Hi);
				return RESULT_STEPPED;
			}
			case OP_WALK_MORSEL -> {
				execWalkMorsel(ws, bind, program, subop, flags, s1, s3, imm16Lo, imm16Hi, stepsRef, maxSteps);
				return RESULT_STEPPED;
			}
			case OP_FILTER_MORSEL -> {
				execFilterMorsel(ws, bind, program, s1, imm16Hi, stepsRef, maxSteps);
				return RESULT_STEPPED;
			}
			case OP_MORSEL_COMMIT, OP_MORSEL_END -> {
				ws.status = IMPULSE_VM_ERR_VALIDATION_FAILED;
				return RESULT_STEPPED;
			}
			case OP_SAMPLE_NEIGHBORS -> {
				execSampleNeighbors(ws, bind, subop, dst, s1, s2, imm16Lo, imm16Hi);
				return RESULT_STEPPED;
			}
			case OP_HAS_TOPOLOGY -> {
				execHasTopology(ws, bind, subop, dst, imm16Lo, imm16Hi);
				return RESULT_STEPPED;
			}
			case OP_GRAPH_KERNEL -> {
				execGraphKernel(ws, bind, subop, flags, dst, s1, s2, s3, imm16Lo, imm16Hi);
				return RESULT_STEPPED;
			}
			default -> {
				return RESULT_UNHANDLED;
			}
		}
	}

	private static ImpulseSnapshotView getView(ImpulseInterpreter.SnapshotBinding bind, ImpulseWorkspace ws) {
		if (bind == null || bind.view == null) {
			ws.status = IMPULSE_VM_ERR_NULL_SNAPSHOT;
			return null;
		}
		return bind.view;
	}

	private static ImpulseSnapshotView.RelView getRel(ImpulseInterpreter.SnapshotBinding bind, ImpulseWorkspace ws,
			int rid) {
		ImpulseSnapshotView view = getView(bind, ws);
		if (view == null)
			return null;
		if (rid < 0 || rid >= view.relations.length || view.relations[rid] == null) {
			ws.status = IMPULSE_VM_ERR_OUT_OF_BOUNDS;
			return null;
		}
		return view.relations[rid];
	}

	private static ImpulseFrontier getF1Bit(ImpulseWorkspace ws, int idx) {
		if (!ws.isFInitialized(idx) || ws.fRegs[idx].multiLane) {
			ws.status = IMPULSE_VM_ERR_TYPE_MISMATCH;
			return null;
		}
		return ws.fRegs[idx];
	}

	private static void setScalarFlags(ImpulseWorkspace ws, boolean valid, long val) {
		if (!valid) {
			ws.zf = true;
			ws.nf = true;
		} else {
			ws.zf = (val == 0L);
			ws.nf = false;
		}
	}

	private static double ieeeMinF64(double a, double b) {
		if (a == 0.0 && b == 0.0) {
			return Double.longBitsToDouble(Double.doubleToRawLongBits(a) | Double.doubleToRawLongBits(b));
		}
		return (a < b) ? a : b;
	}

	private static double ieeeMaxF64(double a, double b) {
		if (a == 0.0 && b == 0.0) {
			return Double.longBitsToDouble(Double.doubleToRawLongBits(a) & Double.doubleToRawLongBits(b));
		}
		return (a > b) ? a : b;
	}

	private static void mlSiftDown(long[] nodes, long[] masks, int start, int end) {
		int root = start;
		while ((root << 1) + 1 < end) {
			int child = (root << 1) + 1;
			int swap = root;
			if (nodes[swap] < nodes[child])
				swap = child;
			if (child + 1 < end && nodes[swap] < nodes[child + 1])
				swap = child + 1;
			if (swap == root)
				return;
			long tn = nodes[root];
			nodes[root] = nodes[swap];
			nodes[swap] = tn;
			long tm = masks[root];
			masks[root] = masks[swap];
			masks[swap] = tm;
			root = swap;
		}
	}

	private static int mlSortAndCoalesce(long[] nodes, long[] masks, int count) {
		if (count <= 0)
			return 0;
		for (int i = (count >>> 1) - 1; i >= 0; i--) {
			mlSiftDown(nodes, masks, i, count);
		}
		for (int end = count - 1; end > 0; end--) {
			long tn = nodes[end];
			nodes[end] = nodes[0];
			nodes[0] = tn;
			long tm = masks[end];
			masks[end] = masks[0];
			masks[0] = tm;
			mlSiftDown(nodes, masks, 0, end);
		}
		int w = 0;
		int i = 0;
		while (i < count) {
			long u = nodes[i];
			long m = masks[i];
			i++;
			while (i < count && nodes[i] == u) {
				m |= masks[i];
				i++;
			}
			if (m != 0L) {
				nodes[w] = u;
				masks[w] = m;
				w++;
			}
		}
		return w;
	}

	// --- 0x30 OP_WALK ---
	private static void execWalk(ImpulseWorkspace ws, ImpulseInterpreter.SnapshotBinding bind, int subop, int flags,
			int dst, int s1, int s3, int relId, int imm16Hi) {
		ImpulseSnapshotView.RelView rel = getRel(bind, ws, relId);
		if (rel == null)
			return;
		ImpulseFrontier fSrc = getF1Bit(ws, s1);
		if (fSrc == null)
			return;
		ImpulseSnapshotView view = bind.view;

		boolean endo = (rel.srcDom == rel.tgtDom);
		int inDom = (subop == 1 || subop == 9) ? rel.tgtDom : rel.srcDom;
		int outDom = (subop == 1 || subop == 9) ? rel.srcDom : rel.tgtDom;
		if ((subop == 8 || subop == 9) && !rel.hasCooSegments()) {
			ws.status = IMPULSE_VM_ERR_INVALID_OPERAND;
			return;
		}
		if (subop >= 2 && subop <= 7 && !endo) {
			ws.status = IMPULSE_VM_ERR_DOMAIN_MISMATCH;
			return;
		}
		if (fSrc.domainId != inDom) {
			ws.status = IMPULSE_VM_ERR_DOMAIN_MISMATCH;
			return;
		}
		if (subop == 7 && imm16Hi < 1) {
			ws.status = IMPULSE_VM_ERR_INVALID_OPERAND;
			return;
		}

		int fastOutCard = (int) view.domainCards[outDom];
		int outWords = Math.max(1, (fastOutCard + 63) >>> 6);

		// Zero-alloc fast path for all walk subops (0=fwd, 1=rev, 2=both, 3=fwd_plus,
		// 4=fwd_star, 5=rev_plus, 6=rev_star, 7=fwd_bounded, 8=coo_fwd, 9=coo_rev)
		if (subop >= 0 && subop <= 9) {
			boolean isCoo = (subop == 8 || subop == 9);
			boolean needsRev = (subop == 1 || subop == 2 || subop == 5 || subop == 6);
			boolean needsFwd = (subop == 0 || subop == 2 || subop == 3 || subop == 4 || subop == 7);
			if (isCoo && !rel.hasCooSegments()) {
				ws.status = IMPULSE_VM_ERR_INVALID_OPERAND;
				return;
			}
			if (needsFwd && !rel.hasCsrSegments()) {
				ws.status = IMPULSE_VM_ERR_INVALID_OPERAND;
				return;
			}
			if (needsRev && !rel.hasCscSegments()) {
				ws.status = IMPULSE_VM_ERR_INVALID_OPERAND;
				return;
			}
			ImpulseFrontier fe = null;
			if ((flags & FLAG_MASKED_S3) != 0) {
				fe = getF1Bit(ws, s3);
				if (fe == null)
					return;
				if (fe.domainId != outDom) {
					ws.status = IMPULSE_VM_ERR_DOMAIN_MISMATCH;
					return;
				}
			}
			ImpulseFrontier fd = null;
			if ((flags & FLAG_ACCUM) != 0) {
				fd = getF1Bit(ws, dst);
				if (fd == null)
					return;
				if (fd.domainId != outDom) {
					ws.status = IMPULSE_VM_ERR_DOMAIN_MISMATCH;
					return;
				}
			}
			long[] exclBits = null;
			if (fe != null && !fe.isEmpty()) {
				exclBits = ws.arena.allocLongZeroed(outWords);
				int fc = fe.cardinality();
				int[] fids = ws.arena.allocInt(fc);
				int fn = fe.toSortedArrayInto(fids);
				for (int i = 0; i < fn; i++) {
					int u = fids[i];
					exclBits[u >>> 6] |= (1L << u);
				}
			}
			int csrRows = rel.csrRowCount();
			int cscRows = needsRev ? rel.cscRowCount() : 0;
			int srcCard = fSrc.cardinality();
			int[] curQ = ws.arena.allocInt(srcCard);
			int curLen = fSrc.toSortedArrayInto(curQ);
			boolean stFlag = ws.st;

			// Sparse 1-hop fast path (java#109 & java#112): avoid dense bitset zeroing &
			// full-domain Long.bitCount scan when total outgoing edges << outWords.
			if ((subop == 0 || subop == 1) && exclBits == null && fd == null && curLen <= 64 && outWords > 16) {
				if (trySparseWalk1Hop(ws, rel, subop == 1, curQ, curLen, subop == 1 ? cscRows : csrRows, dst, outDom,
						fastOutCard, outWords)) {
					return;
				}
			}

			long[] outBits = ws.arena.allocLongZeroed(outWords);

			if (subop == 8 || subop == 9) {
				int inCard = (int) view.domainCards[inDom];
				int inWords = Math.max(1, (inCard + 63) >>> 6);
				long[] srcBits = ws.arena.allocLongZeroed(inWords);
				for (int i = 0; i < curLen; i++) {
					int u = curQ[i];
					srcBits[u >>> 6] |= (1L << u);
				}
				int m = rel.cooEdgeCount();
				if (subop == 8) {
					for (int i = 0; i < m; i++) {
						int u = rel.cooSrc(i);
						if (u >= 0 && u < inCard && (srcBits[u >>> 6] & (1L << u)) != 0L) {
							int v = rel.cooTgt(i);
							if (v >= 0 && v < fastOutCard
									&& (exclBits == null || (exclBits[v >>> 6] & (1L << v)) == 0L)) {
								outBits[v >>> 6] |= (1L << v);
							}
						}
					}
				} else {
					for (int i = 0; i < m; i++) {
						int v = rel.cooTgt(i);
						if (v >= 0 && v < inCard && (srcBits[v >>> 6] & (1L << v)) != 0L) {
							int u = rel.cooSrc(i);
							if (u >= 0 && u < fastOutCard
									&& (exclBits == null || (exclBits[u >>> 6] & (1L << u)) == 0L)) {
								outBits[u >>> 6] |= (1L << u);
							}
						}
					}
				}
			} else if (subop == 0) {
				if (rel.edgeIdxWidth == 4 && exclBits == null) {
					if (rel.nodeIdWidth == 4) {
						walkDenseCsrU32(rel.csrRowOffsetsSeg, rel.csrColTargetsSeg, curQ, curLen, csrRows, outBits);
					} else if (rel.nodeIdWidth == 2) {
						walkDenseCsrU16(rel.csrRowOffsetsSeg, rel.csrColTargetsSeg, curQ, curLen, csrRows, outBits);
					} else if (rel.nodeIdWidth == 8) {
						walkDenseCsrU64(rel.csrRowOffsetsSeg, rel.csrColTargetsSeg, curQ, curLen, csrRows, outBits);
					} else {
						walkDenseCsrGeneric(rel, curQ, curLen, csrRows, outBits, null);
					}
				} else {
					walkDenseCsrGeneric(rel, curQ, curLen, csrRows, outBits, exclBits);
				}
			} else if (subop == 1) {
				if (rel.edgeIdxWidth == 4 && exclBits == null) {
					if (rel.cooSrcWidth == 4) {
						walkDenseCsrU32(rel.cscRowOffsetsSeg, rel.cscColSourcesSeg, curQ, curLen, cscRows, outBits);
					} else if (rel.cooSrcWidth == 2) {
						walkDenseCsrU16(rel.cscRowOffsetsSeg, rel.cscColSourcesSeg, curQ, curLen, cscRows, outBits);
					} else if (rel.cooSrcWidth == 8) {
						walkDenseCsrU64(rel.cscRowOffsetsSeg, rel.cscColSourcesSeg, curQ, curLen, cscRows, outBits);
					} else {
						walkDenseCscGeneric(rel, curQ, curLen, cscRows, outBits, null);
					}
				} else {
					walkDenseCscGeneric(rel, curQ, curLen, cscRows, outBits, exclBits);
				}
			} else if (subop == 2) {
				for (int i = 0; i < curLen; i++) {
					int u = curQ[i];
					if (u >= 0 && u < csrRows) {
						int eStart = rel.csrRowOffset(u);
						int eEnd = rel.csrRowOffset(u + 1);
						for (int e = eStart; e < eEnd; e++) {
							int v = rel.csrColTarget(e);
							if (exclBits == null || (exclBits[v >>> 6] & (1L << v)) == 0L) {
								outBits[v >>> 6] |= (1L << v);
							}
						}
					}
					if (u >= 0 && u < cscRows) {
						int eStart = rel.cscRowOffset(u);
						int eEnd = rel.cscRowOffset(u + 1);
						for (int e = eStart; e < eEnd; e++) {
							int v = rel.cscColSource(e);
							if (exclBits == null || (exclBits[v >>> 6] & (1L << v)) == 0L) {
								outBits[v >>> 6] |= (1L << v);
							}
						}
					}
				}
			} else {
				long[] curBits = ws.arena.allocLongZeroed(outWords);
				long[] nextBits = ws.arena.allocLongZeroed(outWords);
				int maxHops = (subop == 7) ? imm16Hi : Integer.MAX_VALUE;
				boolean isRev = (subop == 5 || subop == 6);
				boolean isStar = (subop == 4 || subop == 6);
				boolean converged = false;
				int minW = outWords;
				int maxW = -1;
				for (int i = 0; i < curLen; i++) {
					int u = curQ[i];
					if (u >= 0 && u < fastOutCard) {
						int wi = u >>> 6;
						long bit = 1L << u;
						if (isStar) {
							if (exclBits == null || (exclBits[wi] & bit) == 0L) {
								outBits[wi] |= bit;
								curBits[wi] |= bit;
								if (wi < minW)
									minW = wi;
								if (wi > maxW)
									maxW = wi;
							}
						} else {
							curBits[wi] |= bit;
							if (wi < minW)
								minW = wi;
							if (wi > maxW)
								maxW = wi;
						}
					}
				}
				boolean fast32 = (rel.edgeIdxWidth == 4 && (isRev ? rel.cooSrcWidth == 4 : rel.nodeIdWidth == 4));
				for (int hop = 0; hop < maxHops && minW <= maxW; hop++) {
					if (!isRev) {
						if (fast32) {
							var roSeg = rel.csrRowOffsetsSeg;
							var ctSeg = rel.csrColTargetsSeg;
							for (int w = minW; w <= maxW; w++) {
								long word = curBits[w];
								if (word == 0L)
									continue;
								int base = w << 6;
								do {
									int u = base + Long.numberOfTrailingZeros(word);
									word &= word - 1L;
									if (u < csrRows) {
										int eStart = roSeg.getIntAtIndexLE(u);
										int eEnd = roSeg.getIntAtIndexLE(u + 1);
										for (int e = eStart; e < eEnd; e++) {
											int v = ctSeg.getIntAtIndexLE(e);
											if (v >= 0 && v < fastOutCard) {
												nextBits[v >>> 6] |= (1L << v);
											}
										}
									}
								} while (word != 0L);
							}
						} else {
							for (int w = minW; w <= maxW; w++) {
								long word = curBits[w];
								if (word == 0L)
									continue;
								int base = w << 6;
								do {
									int u = base + Long.numberOfTrailingZeros(word);
									word &= word - 1L;
									if (u < csrRows) {
										int eStart = rel.csrRowOffset(u);
										int eEnd = rel.csrRowOffset(u + 1);
										for (int e = eStart; e < eEnd; e++) {
											int v = rel.csrColTarget(e);
											if (v >= 0 && v < fastOutCard) {
												nextBits[v >>> 6] |= (1L << v);
											}
										}
									}
								} while (word != 0L);
							}
						}
					} else {
						if (fast32) {
							var cscRoSeg = rel.cscRowOffsetsSeg;
							var cscCtSeg = rel.cscColSourcesSeg;
							for (int w = minW; w <= maxW; w++) {
								long word = curBits[w];
								if (word == 0L)
									continue;
								int base = w << 6;
								do {
									int u = base + Long.numberOfTrailingZeros(word);
									word &= word - 1L;
									if (u < cscRows) {
										int eStart = cscRoSeg.getIntAtIndexLE(u);
										int eEnd = cscRoSeg.getIntAtIndexLE(u + 1);
										for (int e = eStart; e < eEnd; e++) {
											int v = cscCtSeg.getIntAtIndexLE(e);
											if (v >= 0 && v < fastOutCard) {
												nextBits[v >>> 6] |= (1L << v);
											}
										}
									}
								} while (word != 0L);
							}
						} else {
							for (int w = minW; w <= maxW; w++) {
								long word = curBits[w];
								if (word == 0L)
									continue;
								int base = w << 6;
								do {
									int u = base + Long.numberOfTrailingZeros(word);
									word &= word - 1L;
									if (u < cscRows) {
										int eStart = rel.cscRowOffset(u);
										int eEnd = rel.cscRowOffset(u + 1);
										for (int e = eStart; e < eEnd; e++) {
											int v = rel.cscColSource(e);
											if (v >= 0 && v < fastOutCard) {
												nextBits[v >>> 6] |= (1L << v);
											}
										}
									}
								} while (word != 0L);
							}
						}
					}
					int nMinW = outWords;
					int nMaxW = -1;
					if (exclBits == null) {
						for (int w = 0; w < outWords; w++) {
							long nw = nextBits[w] & ~outBits[w];
							nextBits[w] = 0L;
							curBits[w] = nw;
							if (nw != 0L) {
								outBits[w] |= nw;
								if (w < nMinW)
									nMinW = w;
								nMaxW = w;
							}
						}
					} else {
						for (int w = 0; w < outWords; w++) {
							long nw = nextBits[w] & ~outBits[w] & ~exclBits[w];
							nextBits[w] = 0L;
							curBits[w] = nw;
							if (nw != 0L) {
								outBits[w] |= nw;
								if (w < nMinW)
									nMinW = w;
								nMaxW = w;
							}
						}
					}
					minW = nMinW;
					maxW = nMaxW;
					if (minW > maxW) {
						converged = true;
						break;
					}
				}
				if (minW > maxW) {
					converged = true;
				}
				stFlag = (subop == 7) ? converged : true;
			}
			if (fd != null && !fd.isEmpty()) {
				int ac = fd.cardinality();
				int[] aids = ws.arena.allocInt(ac);
				int an = fd.toSortedArrayInto(aids);
				for (int i = 0; i < an; i++) {
					int u = aids[i];
					outBits[u >>> 6] |= (1L << u);
				}
			}
			int card = 0;
			for (int w = 0; w < outWords; w++)
				card += Long.bitCount(outBits[w]);
			ws.fRegs[dst].initFromDenseBits(outDom, fastOutCard, outBits, outWords, card, ws.geometry, false);
			ws.setFInitialized(dst, true);
			ws.zf = (card == 0);
			ws.st = stFlag;
			ws.pc++;
			return;
		}
		ws.status = IMPULSE_VM_ERR_INVALID_OPCODE;
	}

	private static boolean trySparseWalk1Hop(ImpulseWorkspace ws, ImpulseSnapshotView.RelView rel, boolean isRev,
			int[] curQ, int curLen, int maxRows, int dst, int outDom, int fastOutCard, int outWords) {
		int totalDeg = 0;
		final int maxSparse = Math.min(256, outWords >>> 3);
		if (rel.edgeIdxWidth == 4) {
			OffHeapSlice roSeg = isRev ? rel.cscRowOffsetsSeg : rel.csrRowOffsetsSeg;
			for (int i = 0; i < curLen; i++) {
				int u = curQ[i];
				if (u >= 0 && u < maxRows) {
					int eStart = roSeg.getIntAtIndexLE(u);
					int eEnd = roSeg.getIntAtIndexLE(u + 1);
					totalDeg += (eEnd - eStart);
					if (totalDeg > maxSparse) {
						return false;
					}
				}
			}
		} else {
			for (int i = 0; i < curLen; i++) {
				int u = curQ[i];
				if (u >= 0 && u < maxRows) {
					int eStart = isRev ? rel.cscRowOffset(u) : rel.csrRowOffset(u);
					int eEnd = isRev ? rel.cscRowOffset(u + 1) : rel.csrRowOffset(u + 1);
					totalDeg += (eEnd - eStart);
					if (totalDeg > maxSparse) {
						return false;
					}
				}
			}
		}
		if (totalDeg == 0) {
			ws.fRegs[dst].resetEmpty(outDom, fastOutCard);
			ws.setFInitialized(dst, true);
			ws.zf = true;
			ws.pc++;
			return true;
		}
		int[] tmp = ws.arena.allocInt(totalDeg);
		int n;
		int colWidth = isRev ? rel.cooSrcWidth : rel.nodeIdWidth;
		if (rel.edgeIdxWidth == 4) {
			OffHeapSlice roSeg = isRev ? rel.cscRowOffsetsSeg : rel.csrRowOffsetsSeg;
			OffHeapSlice ctSeg = isRev ? rel.cscColSourcesSeg : rel.csrColTargetsSeg;
			if (colWidth == 4) {
				n = gatherSparseU32(roSeg, ctSeg, curQ, curLen, maxRows, fastOutCard, tmp);
			} else if (colWidth == 2) {
				n = gatherSparseU16(roSeg, ctSeg, curQ, curLen, maxRows, fastOutCard, tmp);
			} else {
				n = gatherSparseU64(roSeg, ctSeg, curQ, curLen, maxRows, fastOutCard, tmp);
			}
		} else {
			n = 0;
			for (int i = 0; i < curLen; i++) {
				int u = curQ[i];
				if (u >= 0 && u < maxRows) {
					int eStart = isRev ? rel.cscRowOffset(u) : rel.csrRowOffset(u);
					int eEnd = isRev ? rel.cscRowOffset(u + 1) : rel.csrRowOffset(u + 1);
					for (int e = eStart; e < eEnd; e++) {
						int v = isRev ? rel.cscColSource(e) : rel.csrColTarget(e);
						if (v >= 0 && v < fastOutCard) {
							tmp[n++] = v;
						}
					}
				}
			}
		}
		if (n > 1) {
			Arrays.sort(tmp, 0, n);
			int u = 1;
			for (int i = 1; i < n; i++) {
				if (tmp[i] != tmp[u - 1]) {
					tmp[u++] = tmp[i];
				}
			}
			n = u;
		}
		ws.fRegs[dst].initFromValidatedIds(outDom, fastOutCard, tmp, n, ws.geometry, false);
		ws.setFInitialized(dst, true);
		ws.zf = (n == 0);
		ws.pc++;
		return true;
	}

	private static int gatherSparseU32(OffHeapSlice roSeg, OffHeapSlice ctSeg, int[] curQ, int curLen, int maxRows,
			int outCard, int[] out) {
		int n = 0;
		for (int i = 0; i < curLen; i++) {
			int u = curQ[i];
			if (u >= 0 && u < maxRows) {
				int eStart = roSeg.getIntAtIndexLE(u);
				int eEnd = roSeg.getIntAtIndexLE(u + 1);
				for (int e = eStart; e < eEnd; e++) {
					int v = ctSeg.getIntAtIndexLE(e);
					if (v >= 0 && v < outCard) {
						out[n++] = v;
					}
				}
			}
		}
		return n;
	}

	private static int gatherSparseU16(OffHeapSlice roSeg, OffHeapSlice ctSeg, int[] curQ, int curLen, int maxRows,
			int outCard, int[] out) {
		int n = 0;
		for (int i = 0; i < curLen; i++) {
			int u = curQ[i];
			if (u >= 0 && u < maxRows) {
				int eStart = roSeg.getIntAtIndexLE(u);
				int eEnd = roSeg.getIntAtIndexLE(u + 1);
				for (int e = eStart; e < eEnd; e++) {
					int v = Short.toUnsignedInt(ctSeg.getShortAtIndexLE(e));
					if (v < outCard) {
						out[n++] = v;
					}
				}
			}
		}
		return n;
	}

	private static int gatherSparseU64(OffHeapSlice roSeg, OffHeapSlice ctSeg, int[] curQ, int curLen, int maxRows,
			int outCard, int[] out) {
		int n = 0;
		for (int i = 0; i < curLen; i++) {
			int u = curQ[i];
			if (u >= 0 && u < maxRows) {
				int eStart = roSeg.getIntAtIndexLE(u);
				int eEnd = roSeg.getIntAtIndexLE(u + 1);
				for (int e = eStart; e < eEnd; e++) {
					long v64 = ctSeg.getLongAtIndexLE(e);
					if (v64 >= 0L && v64 < outCard) {
						out[n++] = (int) v64;
					}
				}
			}
		}
		return n;
	}

	private static void walkDenseCsrU32(OffHeapSlice roSeg, OffHeapSlice ctSeg, int[] curQ, int curLen, int maxRows,
			long[] outBits) {
		for (int i = 0; i < curLen; i++) {
			int u = curQ[i];
			if (u >= 0 && u < maxRows) {
				int eStart = roSeg.getIntAtIndexLE(u);
				int eEnd = roSeg.getIntAtIndexLE(u + 1);
				for (int e = eStart; e < eEnd; e++) {
					int v = ctSeg.getIntAtIndexLE(e);
					outBits[v >>> 6] |= (1L << v);
				}
			}
		}
	}

	private static void walkDenseCsrU16(OffHeapSlice roSeg, OffHeapSlice ctSeg, int[] curQ, int curLen, int maxRows,
			long[] outBits) {
		for (int i = 0; i < curLen; i++) {
			int u = curQ[i];
			if (u >= 0 && u < maxRows) {
				int eStart = roSeg.getIntAtIndexLE(u);
				int eEnd = roSeg.getIntAtIndexLE(u + 1);
				for (int e = eStart; e < eEnd; e++) {
					int v = Short.toUnsignedInt(ctSeg.getShortAtIndexLE(e));
					outBits[v >>> 6] |= (1L << v);
				}
			}
		}
	}

	private static void walkDenseCsrU64(OffHeapSlice roSeg, OffHeapSlice ctSeg, int[] curQ, int curLen, int maxRows,
			long[] outBits) {
		for (int i = 0; i < curLen; i++) {
			int u = curQ[i];
			if (u >= 0 && u < maxRows) {
				int eStart = roSeg.getIntAtIndexLE(u);
				int eEnd = roSeg.getIntAtIndexLE(u + 1);
				for (int e = eStart; e < eEnd; e++) {
					int v = (int) ctSeg.getLongAtIndexLE(e);
					outBits[v >>> 6] |= (1L << v);
				}
			}
		}
	}

	private static void walkDenseCsrGeneric(ImpulseSnapshotView.RelView rel, int[] curQ, int curLen, int csrRows,
			long[] outBits, long[] exclBits) {
		for (int i = 0; i < curLen; i++) {
			int u = curQ[i];
			if (u >= 0 && u < csrRows) {
				int eStart = rel.csrRowOffset(u);
				int eEnd = rel.csrRowOffset(u + 1);
				for (int e = eStart; e < eEnd; e++) {
					int v = rel.csrColTarget(e);
					int wi = v >>> 6;
					long bit = 1L << v;
					if (exclBits == null || (exclBits[wi] & bit) == 0L) {
						outBits[wi] |= bit;
					}
				}
			}
		}
	}

	private static void walkDenseCscGeneric(ImpulseSnapshotView.RelView rel, int[] curQ, int curLen, int cscRows,
			long[] outBits, long[] exclBits) {
		for (int i = 0; i < curLen; i++) {
			int u = curQ[i];
			if (u >= 0 && u < cscRows) {
				int eStart = rel.cscRowOffset(u);
				int eEnd = rel.cscRowOffset(u + 1);
				for (int e = eStart; e < eEnd; e++) {
					int v = rel.cscColSource(e);
					int wi = v >>> 6;
					long bit = 1L << v;
					if (exclBits == null || (exclBits[wi] & bit) == 0L) {
						outBits[wi] |= bit;
					}
				}
			}
		}
	}

	// --- 0x31 OP_WALK_FILTERED ---
	private static boolean evalEdgePred(ImpulseVector col, ImpulseSnapshotView.OffHeapAttrColumn off, int e, int cmpOp,
			boolean rhsValid, long rhsBits, int rhsTy) {
		boolean valid = (col != null) ? col.isValidAt(e) : (e >= 0 && e < off.count() && off.isValidAt(e));
		if (cmpOp == 6) { // is_not_null
			return valid;
		}
		if (cmpOp == 7) { // is_null
			return !valid;
		}
		if (!rhsValid || !valid) {
			return false;
		}
		int tag = (col != null) ? col.elemTag : off.elemTag();
		return switch (tag) {
			case ImpulseVector.TAG_F64 -> {
				double lv = (col != null) ? col.readF64(e) : off.readF64(e);
				double rv = (rhsTy == SCALAR_U64)
						? ImpulseMath.u64ToF64(rhsBits)
						: ((rhsTy == SCALAR_I64) ? (double) rhsBits : Double.longBitsToDouble(rhsBits));
				if (Double.isNaN(lv) || Double.isNaN(rv))
					yield false;
				yield switch (cmpOp) {
					case 0 -> lv == rv;
					case 1 -> lv != rv;
					case 2 -> lv < rv;
					case 3 -> lv <= rv;
					case 4 -> lv > rv;
					case 5 -> lv >= rv;
					default -> false;
				};
			}
			case ImpulseVector.TAG_I64 -> {
				long lv = (col != null) ? col.i64Data[e] : off.readI64(e);
				int c = Long.compare(lv, rhsBits);
				yield switch (cmpOp) {
					case 0 -> c == 0;
					case 1 -> c != 0;
					case 2 -> c < 0;
					case 3 -> c <= 0;
					case 4 -> c > 0;
					case 5 -> c >= 0;
					default -> false;
				};
			}
			case ImpulseVector.TAG_U64 -> {
				long lv = (col != null) ? col.i64Data[e] : off.readI64(e);
				int c = Long.compareUnsigned(lv, rhsBits);
				yield switch (cmpOp) {
					case 0 -> c == 0;
					case 1 -> c != 0;
					case 2 -> c < 0;
					case 3 -> c <= 0;
					case 4 -> c > 0;
					case 5 -> c >= 0;
					default -> false;
				};
			}
			default -> false;
		};
	}

	private static void execWalkFiltered(ImpulseWorkspace ws, ImpulseInterpreter.SnapshotBinding bind, int subop,
			int flags, int dst, int s1, int s2, int s3, int relId, int attrId) {
		ImpulseSnapshotView.RelView rel = getRel(bind, ws, relId);
		if (rel == null)
			return;
		ImpulseFrontier fSrc = getF1Bit(ws, s1);
		if (fSrc == null)
			return;
		ImpulseSnapshotView view = bind.view;

		boolean isRev = (subop >= 8);
		int cmpOp = subop & 7;
		int inDom = isRev ? rel.tgtDom : rel.srcDom;
		int outDom = isRev ? rel.srcDom : rel.tgtDom;
		if (fSrc.domainId != inDom) {
			ws.status = IMPULSE_VM_ERR_DOMAIN_MISMATCH;
			return;
		}
		ImpulseVector col = rel.edgeAttrs.get(attrId);
		ImpulseSnapshotView.OffHeapAttrColumn offCol = (col == null) ? rel.offHeapEdgeAttrs.get(attrId) : null;
		if (col == null && offCol == null) {
			ws.status = IMPULSE_VM_ERR_OUT_OF_BOUNDS;
			return;
		}

		ImpulseFrontier fe = null;
		if ((flags & FLAG_MASKED_S3) != 0) {
			fe = getF1Bit(ws, s3);
			if (fe == null)
				return;
			if (fe.domainId != outDom) {
				ws.status = IMPULSE_VM_ERR_DOMAIN_MISMATCH;
				return;
			}
		}
		ImpulseFrontier fd = null;
		if ((flags & FLAG_ACCUM) != 0) {
			fd = getF1Bit(ws, dst);
			if (fd == null)
				return;
			if (fd.domainId != outDom) {
				ws.status = IMPULSE_VM_ERR_DOMAIN_MISMATCH;
				return;
			}
		}
		if (!isRev && !rel.hasCsrSegments()) {
			ws.status = IMPULSE_VM_ERR_INVALID_OPERAND;
			return;
		}
		if (isRev && !rel.hasCscSegments()) {
			ws.status = IMPULSE_VM_ERR_INVALID_OPERAND;
			return;
		}
		if (isRev && rel.missingRequiredCscEdgeIds()) {
			ws.status = IMPULSE_VM_ERR_INVALID_OPERAND;
			return;
		}

		boolean rhsValid = (cmpOp <= 5) && ws.isRValid(s2);
		long rhsBits = rhsValid ? ws.rRegs[s2] : 0L;
		int rhsTy = rhsValid ? ws.readRType(s2) : SCALAR_NULL_UNSET;

		int outCard = (int) view.domainCards[outDom];
		int outWords = Math.max(1, (outCard + 63) >>> 6);
		long[] outBits = ws.arena.allocLongZeroed(outWords);
		if (fd != null && !fd.isEmpty()) {
			int ac = fd.cardinality();
			int[] aids = ws.arena.allocInt(Math.max(1, ac));
			int an = fd.toSortedArrayInto(aids);
			for (int i = 0; i < an; i++) {
				int u = aids[i];
				outBits[u >>> 6] |= (1L << u);
			}
		}
		if (!(cmpOp <= 5 && !rhsValid)) {
			int srcCard = fSrc.cardinality();
			int[] srcIds = ws.arena.allocInt(Math.max(1, srcCard));
			int srcLen = fSrc.toSortedArrayInto(srcIds);
			if (!isRev) {
				int csrRows = rel.csrRowCount();
				for (int si = 0; si < srcLen; si++) {
					int u = srcIds[si];
					if (u >= 0 && u < csrRows) {
						int s = rel.csrRowOffset(u), end = rel.csrRowOffset(u + 1);
						for (int e = s; e < end; e++) {
							int v = rel.csrColTarget(e);
							if ((fe == null || !fe.contains(v))
									&& evalEdgePred(col, offCol, e, cmpOp, rhsValid, rhsBits, rhsTy)) {
								outBits[v >>> 6] |= (1L << v);
							}
						}
					}
				}
			} else {
				int cscRows = rel.cscRowCount();
				for (int si = 0; si < srcLen; si++) {
					int v = srcIds[si];
					if (v >= 0 && v < cscRows) {
						int s = rel.cscRowOffset(v), end = rel.cscRowOffset(v + 1);
						for (int p = s; p < end; p++) {
							int u = rel.cscColSource(p);
							int e = rel.cscEdgeId(p);
							if ((fe == null || !fe.contains(u))
									&& evalEdgePred(col, offCol, e, cmpOp, rhsValid, rhsBits, rhsTy)) {
								outBits[u >>> 6] |= (1L << u);
							}
						}
					}
				}
			}
		}

		int card = 0;
		for (int w = 0; w < outWords; w++)
			card += Long.bitCount(outBits[w]);
		ws.fRegs[dst].initFromDenseBits(outDom, outCard, outBits, outWords, card, ws.geometry, false);
		ws.setFInitialized(dst, true);
		ws.zf = (card == 0);
		ws.pc++;
	}

	// --- 0x33 OP_DEGREE ---
	private static void execDegree(ImpulseWorkspace ws, ImpulseInterpreter.SnapshotBinding bind, int subop, int flags,
			int dst, int s1, int s3, int relId) {
		ImpulseSnapshotView.RelView rel = getRel(bind, ws, relId);
		if (rel == null)
			return;
		ImpulseSnapshotView view = bind.view;

		switch (subop) {
			case 0 -> { // .sum_fwd_r
				ImpulseFrontier fSrc = getF1Bit(ws, s1);
				if (fSrc == null)
					return;
				if (fSrc.domainId != rel.srcDom) {
					ws.status = IMPULSE_VM_ERR_DOMAIN_MISMATCH;
					return;
				}
				if (!rel.hasCsrSegments()) {
					ws.status = IMPULSE_VM_ERR_INVALID_OPERAND;
					return;
				}
				int cnt = fSrc.cardinality();
				int[] ids = ws.arena.allocInt(Math.max(1, cnt));
				int nIds = fSrc.toSortedArrayInto(ids);
				long sum = 0L;
				for (int i = 0; i < nIds; i++) {
					int u = ids[i];
					sum += (rel.csrRowOffset(u + 1) - rel.csrRowOffset(u));
				}
				ws.writeR(dst, SCALAR_U64, sum);
				setScalarFlags(ws, true, sum);
				ws.pc++;
			}
			case 1 -> { // .sum_rev_r
				ImpulseFrontier fTgt = getF1Bit(ws, s1);
				if (fTgt == null)
					return;
				if (fTgt.domainId != rel.tgtDom) {
					ws.status = IMPULSE_VM_ERR_DOMAIN_MISMATCH;
					return;
				}
				if (!rel.hasCscSegments()) {
					ws.status = IMPULSE_VM_ERR_INVALID_OPERAND;
					return;
				}
				int cnt = fTgt.cardinality();
				int[] ids = ws.arena.allocInt(Math.max(1, cnt));
				int nIds = fTgt.toSortedArrayInto(ids);
				long sum = 0L;
				for (int i = 0; i < nIds; i++) {
					int v = ids[i];
					sum += (rel.cscRowOffset(v + 1) - rel.cscRowOffset(v));
				}
				ws.writeR(dst, SCALAR_U64, sum);
				setScalarFlags(ws, true, sum);
				ws.pc++;
			}
			case 2 -> { // .vec_fwd_v
				ImpulseFrontier fm = null;
				if ((flags & FLAG_MASKED_S3) != 0) {
					fm = getF1Bit(ws, s3);
					if (fm == null)
						return;
					if (fm.domainId != rel.srcDom) {
						ws.status = IMPULSE_VM_ERR_DOMAIN_MISMATCH;
						return;
					}
				}
				if (!rel.hasCsrSegments()) {
					ws.status = IMPULSE_VM_ERR_INVALID_OPERAND;
					return;
				}
				int n = (int) view.domainCards[rel.srcDom];
				int words = Math.max(1, (n + 63) >>> 6);
				long[] vals = ws.arena.allocLongZeroed(Math.max(1, n));
				long[] valid = ws.arena.allocLongZeroed(words);
				for (int u = 0; u < n; u++) {
					if (fm == null || fm.contains(u)) {
						vals[u] = rel.csrRowOffset(u + 1) - rel.csrRowOffset(u);
						valid[u >>> 6] |= (1L << (u & 63));
					}
				}
				ws.vVectors[dst] = ws.arena.allocU64(vals, n, valid);
				ws.pc++;
			}
			case 3 -> { // .vec_rev_v
				ImpulseFrontier fm = null;
				if ((flags & FLAG_MASKED_S3) != 0) {
					fm = getF1Bit(ws, s3);
					if (fm == null)
						return;
					if (fm.domainId != rel.tgtDom) {
						ws.status = IMPULSE_VM_ERR_DOMAIN_MISMATCH;
						return;
					}
				}
				if (!rel.hasCscSegments()) {
					ws.status = IMPULSE_VM_ERR_INVALID_OPERAND;
					return;
				}
				int n = (int) view.domainCards[rel.tgtDom];
				int words = Math.max(1, (n + 63) >>> 6);
				long[] vals = ws.arena.allocLongZeroed(Math.max(1, n));
				long[] valid = ws.arena.allocLongZeroed(words);
				for (int v = 0; v < n; v++) {
					if (fm == null || fm.contains(v)) {
						vals[v] = rel.cscRowOffset(v + 1) - rel.cscRowOffset(v);
						valid[v >>> 6] |= (1L << (v & 63));
					}
				}
				ws.vVectors[dst] = ws.arena.allocU64(vals, n, valid);
				ws.pc++;
			}
			case 4 -> { // .node_fwd_r
				if (!ws.isRValid(s1)) {
					ws.writeRNull(dst);
					setScalarFlags(ws, false, 0L);
					ws.pc++;
					return;
				}
				long u64 = ws.rRegs[s1];
				long dcard = view.domainCards[rel.srcDom];
				if (u64 < 0L || Long.compareUnsigned(u64, dcard) >= 0) {
					ws.status = IMPULSE_VM_ERR_OUT_OF_BOUNDS;
					return;
				}
				if (!rel.hasCsrSegments()) {
					ws.status = IMPULSE_VM_ERR_INVALID_OPERAND;
					return;
				}
				int u = (int) u64;
				long deg = rel.csrRowOffset(u + 1) - rel.csrRowOffset(u);
				ws.writeR(dst, SCALAR_U64, deg);
				setScalarFlags(ws, true, deg);
				ws.pc++;
			}
			case 5 -> { // .node_rev_r
				if (!ws.isRValid(s1)) {
					ws.writeRNull(dst);
					setScalarFlags(ws, false, 0L);
					ws.pc++;
					return;
				}
				long v64 = ws.rRegs[s1];
				long dcard = view.domainCards[rel.tgtDom];
				if (v64 < 0L || Long.compareUnsigned(v64, dcard) >= 0) {
					ws.status = IMPULSE_VM_ERR_OUT_OF_BOUNDS;
					return;
				}
				if (!rel.hasCscSegments()) {
					ws.status = IMPULSE_VM_ERR_INVALID_OPERAND;
					return;
				}
				int v = (int) v64;
				long deg = rel.cscRowOffset(v + 1) - rel.cscRowOffset(v);
				ws.writeR(dst, SCALAR_U64, deg);
				setScalarFlags(ws, true, deg);
				ws.pc++;
			}
			default -> ws.status = IMPULSE_VM_ERR_INVALID_OPCODE;
		}
	}

	private static boolean spmvWeightValid(ImpulseVector weightCol, ImpulseSnapshotView.OffHeapAttrColumn offWeightCol,
			int e) {
		if (weightCol != null) {
			return e >= 0 && e < weightCol.length && weightCol.isValidAt(e);
		}
		if (offWeightCol != null) {
			return e >= 0 && e < offWeightCol.count() && offWeightCol.isValidAt(e);
		}
		return true;
	}

	private static double spmvWeightVal(ImpulseVector weightCol, ImpulseSnapshotView.OffHeapAttrColumn offWeightCol,
			int e) {
		if (weightCol != null) {
			if (weightCol.elemTag == ImpulseVector.TAG_F64)
				return weightCol.readF64(e);
			if (weightCol.elemTag == ImpulseVector.TAG_U64)
				return ImpulseMath.u64ToF64(weightCol.i64Data[e]);
			return (double) weightCol.i64Data[e];
		}
		if (offWeightCol != null) {
			return offWeightCol.readF64(e);
		}
		return 1.0;
	}

	// --- 0x34 OP_SPMV ---
	private static void execSpmv(ImpulseWorkspace ws, ImpulseInterpreter.SnapshotBinding bind, int subop, int flags,
			int dst, int s1, int s2, int s3, int relId, int attrId) {
		ImpulseSnapshotView.RelView rel = getRel(bind, ws, relId);
		if (rel == null)
			return;
		ImpulseFrontier fSrc = getF1Bit(ws, s1);
		if (fSrc == null)
			return;
		ImpulseSnapshotView view = bind.view;

		boolean isFixpoint = (subop >= 9 && subop <= 12);
		boolean isDag = (subop >= 13 && subop <= 15);
		boolean isRev = (subop == 1 || subop == 3 || subop == 10 || subop == 12);
		int inDom = isRev ? rel.tgtDom : rel.srcDom;
		int outDom = isRev ? rel.srcDom : rel.tgtDom;
		if (!isRev && !rel.hasCsrSegments()) {
			ws.status = IMPULSE_VM_ERR_INVALID_OPERAND;
			return;
		}
		if (isRev && !rel.hasCscSegments()) {
			ws.status = IMPULSE_VM_ERR_INVALID_OPERAND;
			return;
		}
		if ((isFixpoint || isDag) && rel.srcDom != rel.tgtDom) {
			ws.status = IMPULSE_VM_ERR_DOMAIN_MISMATCH;
			return;
		}
		if (fSrc.domainId != inDom) {
			ws.status = IMPULSE_VM_ERR_DOMAIN_MISMATCH;
			return;
		}

		ImpulseFrontier tgtMask = null;
		if ((flags & FLAG_MASKED_S3) != 0) {
			ImpulseFrontier fm = getF1Bit(ws, s3);
			if (fm == null)
				return;
			if (fm.domainId != outDom) {
				ws.status = IMPULSE_VM_ERR_DOMAIN_MISMATCH;
				return;
			}
			tgtMask = fm;
		}

		ImpulseVector weightCol = null;
		ImpulseSnapshotView.OffHeapAttrColumn offWeightCol = null;
		if (attrId >= 0xFFE0 && attrId <= 0xFFEF) {
			weightCol = ws.vVectors[attrId & 0xF];
			if (weightCol == null || (weightCol.elemTag != ImpulseVector.TAG_F64
					&& weightCol.elemTag != ImpulseVector.TAG_I64 && weightCol.elemTag != ImpulseVector.TAG_U64)) {
				ws.status = IMPULSE_VM_ERR_TYPE_MISMATCH;
				return;
			}
			if (weightCol.length != rel.edgeCount()) {
				ws.status = IMPULSE_VM_ERR_OUT_OF_BOUNDS;
				return;
			}
			if (isRev && rel.missingRequiredCscEdgeIds()) {
				ws.status = IMPULSE_VM_ERR_INVALID_OPERAND;
				return;
			}
		} else if (attrId != 0xFFFF) {
			weightCol = rel.edgeAttrs.get(attrId);
			if (weightCol == null) {
				offWeightCol = rel.offHeapEdgeAttrs.get(attrId);
			}
			if (weightCol == null && offWeightCol == null) {
				ws.status = IMPULSE_VM_ERR_OUT_OF_BOUNDS;
				return;
			}
			int wTag = (weightCol != null) ? weightCol.elemTag : offWeightCol.elemTag();
			if (wTag != ImpulseVector.TAG_F64 && wTag != ImpulseVector.TAG_I64 && wTag != ImpulseVector.TAG_U64) {
				ws.status = IMPULSE_VM_ERR_OUT_OF_BOUNDS;
				return;
			}
			if (isRev && rel.missingRequiredCscEdgeIds()) {
				ws.status = IMPULSE_VM_ERR_INVALID_OPERAND;
				return;
			}
		}

		int nIn = (int) view.domainCards[inDom];
		int nOut = (int) view.domainCards[outDom];
		int srcCard = fSrc.cardinality();
		int[] srcIds = ws.arena.allocInt(Math.max(1, srcCard));
		int srcLen = fSrc.toSortedArrayInto(srcIds);
		int outWords = Math.max(1, (nOut + 63) >>> 6);

		if (subop == 7) { // .fwd_first_src
			long[] out = ws.arena.allocLongZeroed(nOut);
			long[] valid = ws.arena.allocLongZeroed(outWords);
			int hits = 0;
			for (int si = 0; si < srcLen; si++) {
				int u = srcIds[si];
				long u64 = u & 0xFFFFFFFFL;
				int s = rel.csrRowOffset(u), end = rel.csrRowOffset(u + 1);
				for (int e = s; e < end; e++) {
					int v = rel.csrColTarget(e);
					if (tgtMask != null && !tgtMask.contains(v))
						continue;
					boolean has = ((valid[v >>> 6] >>> (v & 63)) & 1L) != 0L;
					if (!has) {
						out[v] = u64;
						valid[v >>> 6] |= (1L << (v & 63));
						hits++;
					} else if (Long.compareUnsigned(u64, out[v]) < 0) {
						out[v] = u64;
					}
				}
			}
			ws.vVectors[dst] = ws.arena.allocU64(out, nOut, valid);
			ws.zf = (hits == 0);
			ws.pc++;
			return;
		}

		// RHS snapshot (Jacobi-safe when dst == s2)
		boolean scalarRhs = (flags & FLAG_SCALAR_RHS) != 0;
		boolean scalarValid = scalarRhs && ws.isRValid(s2);
		double scalarVal = scalarValid ? Double.longBitsToDouble(ws.rRegs[s2]) : Double.NaN;
		double[] rhsSnap = null;
		boolean[] rhsSnapValid = null;
		if (!scalarRhs) {
			ImpulseVector rv = ws.vVectors[s2];
			if (rv == null || (rv.elemTag != ImpulseVector.TAG_F64 && rv.elemTag != ImpulseVector.TAG_I64
					&& rv.elemTag != ImpulseVector.TAG_U64)) {
				ws.status = IMPULSE_VM_ERR_TYPE_MISMATCH;
				return;
			}
			if (rv.length < nIn) {
				ws.status = IMPULSE_VM_ERR_OUT_OF_BOUNDS;
				return;
			}
			rhsSnap = ws.arena.allocDouble(nIn);
			rhsSnapValid = ws.arena.allocBool(nIn);
			for (int i = 0; i < nIn; i++) {
				boolean ok = rv.isValidAt(i);
				rhsSnapValid[i] = ok;
				if (ok)
					rhsSnap[i] = (rv.elemTag == ImpulseVector.TAG_F64)
							? rv.readF64(i)
							: (rv.elemTag == ImpulseVector.TAG_U64
									? ImpulseMath.u64ToF64(rv.i64Data[i])
									: (double) rv.i64Data[i]);
			}
		}

		if (isFixpoint) {
			boolean isMin = (subop == 9 || subop == 10);
			double[] out = ws.arena.allocDoubleZeroed(nOut);
			long[] outValid = ws.arena.allocLongZeroed(outWords);
			if (scalarRhs) {
				if (scalarValid && !Double.isNaN(scalarVal)) {
					for (int i = 0; i < nOut; i++) {
						out[i] = scalarVal;
						outValid[i >>> 6] |= (1L << (i & 63));
					}
				}
			} else {
				for (int i = 0; i < nOut; i++) {
					if (rhsSnapValid[i] && !Double.isNaN(rhsSnap[i])) {
						out[i] = rhsSnap[i];
						outValid[i >>> 6] |= (1L << (i & 63));
					}
				}
			}

			int[] fCur = ws.arena.allocInt(Math.max(1, nOut));
			int[] fNext = ws.arena.allocInt(Math.max(1, nOut));
			double[] deltaVal = ws.arena.allocDouble(Math.max(1, nOut));
			long[] inNext = ws.arena.allocLongZeroed(outWords);

			int fCurLen = 0;
			for (int i = 0; i < srcLen; i++) {
				int u = srcIds[i];
				if (u >= 0 && u < nOut && (((outValid[u >>> 6] >>> (u & 63)) & 1L) != 0L) && !Double.isNaN(out[u])) {
					int wi = u >>> 6;
					long bit = 1L << (u & 63);
					if ((inNext[wi] & bit) == 0L) {
						inNext[wi] |= bit;
						fCur[fCurLen++] = u;
					}
				}
			}
			for (int i = 0; i < fCurLen; i++) {
				int u = fCur[i];
				inNext[u >>> 6] &= ~(1L << (u & 63));
			}

			long totalUpdates = 0L;
			int iters = 0;
			int edgeCnt = rel.edgeCount();
			while (fCurLen > 0) {
				if (++iters > nOut) {
					ws.status = IMPULSE_VM_ERR_GAS_EXHAUSTED;
					return;
				}
				int fNextLen = 0;
				if (!isRev) {
					int rowCnt = rel.csrRowCount();
					for (int i = 0; i < fCurLen; i++) {
						int u = fCur[i];
						if (u < 0 || u >= rowCnt)
							continue;
						double du = out[u];
						int s = rel.csrRowOffset(u), end = rel.csrRowOffset(u + 1);
						if (s < 0 || s > end || end > edgeCnt)
							continue;
						for (int e = s; e < end; e++) {
							int v = rel.csrColTarget(e);
							if (v < 0 || v >= nOut || (tgtMask != null && !tgtMask.contains(v)))
								continue;
							if (!spmvWeightValid(weightCol, offWeightCol, e))
								continue;
							double w = spmvWeightVal(weightCol, offWeightCol, e);
							double cand = du + w;
							if (Double.isNaN(cand))
								continue;
							int wi = v >>> 6;
							long bit = 1L << (v & 63);
							boolean has = (outValid[wi] & bit) != 0L;
							boolean improves = !has || Double.isNaN(out[v])
									|| (isMin ? (cand < out[v]) : (cand > out[v]));
							if (improves) {
								if ((inNext[wi] & bit) == 0L) {
									inNext[wi] |= bit;
									deltaVal[v] = cand;
									fNext[fNextLen++] = v;
								} else {
									deltaVal[v] = isMin ? ieeeMinF64(deltaVal[v], cand) : ieeeMaxF64(deltaVal[v], cand);
								}
							}
						}
					}
				} else {
					int rowCnt = rel.cscRowCount();
					for (int i = 0; i < fCurLen; i++) {
						int v = fCur[i];
						if (v < 0 || v >= rowCnt)
							continue;
						double dv = out[v];
						int s = rel.cscRowOffset(v), end = rel.cscRowOffset(v + 1);
						if (s < 0 || s > end || end > edgeCnt)
							continue;
						for (int p = s; p < end; p++) {
							int u = rel.cscColSource(p);
							if (u < 0 || u >= nOut || (tgtMask != null && !tgtMask.contains(u)))
								continue;
							int e = rel.cscEdgeId(p);
							if (!spmvWeightValid(weightCol, offWeightCol, e))
								continue;
							double w = spmvWeightVal(weightCol, offWeightCol, e);
							double cand = dv + w;
							if (Double.isNaN(cand))
								continue;
							int wi = u >>> 6;
							long bit = 1L << (u & 63);
							boolean has = (outValid[wi] & bit) != 0L;
							boolean improves = !has || Double.isNaN(out[u])
									|| (isMin ? (cand < out[u]) : (cand > out[u]));
							if (improves) {
								if ((inNext[wi] & bit) == 0L) {
									inNext[wi] |= bit;
									deltaVal[u] = cand;
									fNext[fNextLen++] = u;
								} else {
									deltaVal[u] = isMin ? ieeeMinF64(deltaVal[u], cand) : ieeeMaxF64(deltaVal[u], cand);
								}
							}
						}
					}
				}
				totalUpdates += fNextLen;
				for (int i = 0; i < fNextLen; i++) {
					int v = fNext[i];
					int wi = v >>> 6;
					long bit = 1L << (v & 63);
					inNext[wi] &= ~bit;
					out[v] = deltaVal[v];
					outValid[wi] |= bit;
				}
				int[] tmp = fCur;
				fCur = fNext;
				fNext = tmp;
				fCurLen = fNextLen;
			}

			ws.vVectors[dst] = ws.arena.allocF64(out, nOut, outValid);
			ws.zf = (totalUpdates == 0L);
			ws.pc++;
			return;
		}

		if (isDag) {
			boolean isDagRev = (subop == 14);
			boolean isMin = (subop == 13 || subop == 14);
			double[] out = ws.arena.allocDoubleZeroed(nOut);
			long[] outValid = ws.arena.allocLongZeroed(outWords);
			if (scalarRhs) {
				if (scalarValid && !Double.isNaN(scalarVal)) {
					for (int i = 0; i < nOut; i++) {
						out[i] = scalarVal;
						outValid[i >>> 6] |= (1L << (i & 63));
					}
				}
			} else {
				for (int i = 0; i < nOut; i++) {
					if (rhsSnapValid[i] && !Double.isNaN(rhsSnap[i])) {
						out[i] = rhsSnap[i];
						outValid[i >>> 6] |= (1L << (i & 63));
					}
				}
			}

			long[] active = ws.arena.allocLongZeroed(outWords);
			for (int i = 0; i < srcLen; i++) {
				int u = srcIds[i];
				if (u >= 0 && u < nOut) {
					active[u >>> 6] |= (1L << (u & 63));
				}
			}

			long totalUpdates = 0L;
			int rowCnt = rel.csrRowCount();
			int edgeCnt = rel.edgeCount();
			if (!isDagRev) {
				for (int u = 0; u < nOut; u++) {
					if (u >= rowCnt)
						continue;
					int ui = u >>> 6;
					long ubit = 1L << (u & 63);
					boolean uActive = (((active[ui] & outValid[ui]) & ubit) != 0L) && !Double.isNaN(out[u]);
					double du = uActive ? out[u] : 0.0;
					int s = rel.csrRowOffset(u), end = rel.csrRowOffset(u + 1);
					if (s < 0 || s > end || end > edgeCnt)
						continue;
					for (int e = s; e < end; e++) {
						int v = rel.csrColTarget(e);
						if (v <= u) {
							ws.status = IMPULSE_VM_ERR_INVALID_OPERAND;
							return;
						}
						if (!uActive || v >= nOut || (tgtMask != null && !tgtMask.contains(v)))
							continue;
						if (!spmvWeightValid(weightCol, offWeightCol, e))
							continue;
						double w = spmvWeightVal(weightCol, offWeightCol, e);
						double cand = du + w;
						if (Double.isNaN(cand))
							continue;
						int vi = v >>> 6;
						long vbit = 1L << (v & 63);
						boolean has = (outValid[vi] & vbit) != 0L;
						boolean improves = !has || Double.isNaN(out[v]) || (isMin ? (cand < out[v]) : (cand > out[v]));
						if (improves) {
							out[v] = cand;
							outValid[vi] |= vbit;
							active[vi] |= vbit;
							totalUpdates++;
						} else if (cand == out[v]) {
							out[v] = isMin ? ieeeMinF64(out[v], cand) : ieeeMaxF64(out[v], cand);
						}
					}
				}
			} else {
				for (int u = nOut - 1; u >= 0; u--) {
					if (u >= rowCnt)
						continue;
					int s = rel.csrRowOffset(u), end = rel.csrRowOffset(u + 1);
					if (s < 0 || s > end || end > edgeCnt)
						continue;
					boolean hasBest = false;
					double bestU = 0.0;
					for (int e = s; e < end; e++) {
						int v = rel.csrColTarget(e);
						if (v <= u) {
							ws.status = IMPULSE_VM_ERR_INVALID_OPERAND;
							return;
						}
						if (v >= nOut)
							continue;
						int vi = v >>> 6;
						long vbit = 1L << (v & 63);
						if (((active[vi] & outValid[vi]) & vbit) == 0L)
							continue;
						double dv = out[v];
						if (Double.isNaN(dv))
							continue;
						if (!spmvWeightValid(weightCol, offWeightCol, e))
							continue;
						double w = spmvWeightVal(weightCol, offWeightCol, e);
						double cand = dv + w;
						if (Double.isNaN(cand))
							continue;
						if (!hasBest) {
							bestU = cand;
							hasBest = true;
						} else {
							bestU = ieeeMinF64(bestU, cand);
						}
					}
					if (hasBest && (tgtMask == null || tgtMask.contains(u))) {
						int ui = u >>> 6;
						long ubit = 1L << (u & 63);
						boolean has = (outValid[ui] & ubit) != 0L;
						if (!has || Double.isNaN(out[u]) || bestU < out[u]) {
							out[u] = bestU;
							outValid[ui] |= ubit;
							active[ui] |= ubit;
							totalUpdates++;
						} else if (bestU == out[u]) {
							out[u] = ieeeMinF64(out[u], bestU);
						}
					}
				}
			}

			ws.vVectors[dst] = ws.arena.allocF64(out, nOut, outValid);
			ws.zf = (totalUpdates == 0L);
			ws.pc++;
			return;
		}

		if (subop == 8) { // .fwd_argmin_plus
			double[] bestCost = ws.arena.allocDouble(nOut);
			long[] bestSrc = ws.arena.allocLongZeroed(nOut);
			long[] valid = ws.arena.allocLongZeroed(outWords);
			int hits = 0;
			for (int si = 0; si < srcLen; si++) {
				int u = srcIds[si];
				if (scalarRhs ? !scalarValid : !rhsSnapValid[u])
					continue;
				double du = scalarRhs ? scalarVal : rhsSnap[u];
				long u64 = u & 0xFFFFFFFFL;
				int s = rel.csrRowOffset(u), end = rel.csrRowOffset(u + 1);
				for (int e = s; e < end; e++) {
					int v = rel.csrColTarget(e);
					if (tgtMask != null && !tgtMask.contains(v))
						continue;
					if (!spmvWeightValid(weightCol, offWeightCol, e))
						continue;
					double w = spmvWeightVal(weightCol, offWeightCol, e);
					double c = du + w;
					if (Double.isNaN(c))
						continue;
					boolean has = ((valid[v >>> 6] >>> (v & 63)) & 1L) != 0L;
					if (!has) {
						bestCost[v] = c;
						bestSrc[v] = u64;
						valid[v >>> 6] |= (1L << (v & 63));
						hits++;
					} else if (c < bestCost[v] || (c == bestCost[v] && Long.compareUnsigned(u64, bestSrc[v]) < 0)) {
						bestCost[v] = c;
						bestSrc[v] = u64;
					}
				}
			}
			ws.vVectors[dst] = ws.arena.allocU64(bestSrc, nOut, valid);
			ws.zf = (hits == 0);
			ws.pc++;
			return;
		}

		boolean isPlusTimes = (subop == 0 || subop == 1);
		ImpulseVector spmvOutVec = ws.acquireSpmvF64Vec(nOut, outWords);
		double[] out = spmvOutVec.f64Data;
		long[] outValid = spmvOutVec.validBits;
		if ((flags & FLAG_ACCUM) != 0) {
			ImpulseVector dv = ws.vVectors[dst];
			if (dv == null) {
				ws.status = IMPULSE_VM_ERR_TYPE_MISMATCH;
				return;
			}
			if (dv.elemTag != ImpulseVector.TAG_F64 || dv.length != nOut) {
				ws.status = IMPULSE_VM_ERR_OUT_OF_BOUNDS;
				return;
			}
			if (dv.f64Data != null) {
				System.arraycopy(dv.f64Data, 0, out, 0, nOut);
			} else {
				for (int i = 0; i < nOut; i++) {
					out[i] = dv.readF64(i);
				}
			}
			for (int i = 0; i < nOut; i++) {
				if (dv.isValidAt(i))
					outValid[i >>> 6] |= (1L << (i & 63));
			}
		} else if (isPlusTimes) {
			for (int i = 0; i < nOut; i++)
				outValid[i >>> 6] |= (1L << (i & 63));
		}

		int hits = 0;
		if (!isRev) {
			for (int si = 0; si < srcLen; si++) {
				int u = srcIds[si];
				if (scalarRhs ? !scalarValid : !rhsSnapValid[u])
					continue;
				double ru = scalarRhs ? scalarVal : rhsSnap[u];
				int s = rel.csrRowOffset(u), end = rel.csrRowOffset(u + 1);
				for (int e = s; e < end; e++) {
					int v = rel.csrColTarget(e);
					if (tgtMask != null && !tgtMask.contains(v))
						continue;
					if (!spmvWeightValid(weightCol, offWeightCol, e))
						continue;
					double w = spmvWeightVal(weightCol, offWeightCol, e);
					double contrib = switch (subop) {
						case 0, 5 -> ru * w;
						case 2, 4 -> ru + w;
						case 6 -> ieeeMaxF64(ru, w);
						default -> ru;
					};
					if (Double.isNaN(contrib))
						continue;
					hits++;
					boolean has = ((outValid[v >>> 6] >>> (v & 63)) & 1L) != 0L;
					switch (subop) {
						case 0 -> {
							double prev = has ? out[v] : 0.0;
							out[v] = prev + contrib;
							outValid[v >>> 6] |= (1L << (v & 63));
						}
						case 2, 6 -> {
							out[v] = has ? ieeeMinF64(out[v], contrib) : contrib;
							outValid[v >>> 6] |= (1L << (v & 63));
						}
						case 4, 5 -> {
							out[v] = has ? ieeeMaxF64(out[v], contrib) : contrib;
							outValid[v >>> 6] |= (1L << (v & 63));
						}
						default -> {
						}
					}
				}
			}
		} else {
			for (int si = 0; si < srcLen; si++) {
				int v = srcIds[si];
				if (scalarRhs ? !scalarValid : !rhsSnapValid[v])
					continue;
				double rv = scalarRhs ? scalarVal : rhsSnap[v];
				int s = rel.cscRowOffset(v), end = rel.cscRowOffset(v + 1);
				for (int p = s; p < end; p++) {
					int u = rel.cscColSource(p);
					if (tgtMask != null && !tgtMask.contains(u))
						continue;
					int e = rel.cscEdgeId(p);
					if (!spmvWeightValid(weightCol, offWeightCol, e))
						continue;
					double w = spmvWeightVal(weightCol, offWeightCol, e);
					double contrib = (subop == 1) ? (rv * w) : (rv + w);
					if (Double.isNaN(contrib))
						continue;
					hits++;
					boolean has = ((outValid[u >>> 6] >>> (u & 63)) & 1L) != 0L;
					if (subop == 1) {
						double prev = has ? out[u] : 0.0;
						out[u] = prev + contrib;
						outValid[u >>> 6] |= (1L << (u & 63));
					} else {
						out[u] = has ? ieeeMinF64(out[u], contrib) : contrib;
						outValid[u >>> 6] |= (1L << (u & 63));
					}
				}
			}
		}

		if (subop == 0 || subop == 1) {
			for (int i = 0; i < nOut; i++) {
				int wi = i >>> 6;
				long bit = 1L << (i & 63);
				if ((outValid[wi] & bit) != 0L && Double.isNaN(out[i])) {
					out[i] = 0.0;
					outValid[wi] &= ~bit;
				}
			}
		}

		ws.vVectors[dst] = spmvOutVec;
		ws.zf = (hits == 0);
		ws.pc++;
	}

	// --- 0x35 OP_WALK_MORSEL / 0x36 OP_FILTER_MORSEL ---
	private static void execWalkMorsel(ImpulseWorkspace ws, ImpulseInterpreter.SnapshotBinding bind, long[] program,
			int subop, int flags, int s1, int s3, int relId, int endOff, long[] stepsRef, long maxSteps) {
		int hdrPc = ws.pc;
		int endPc = hdrPc + endOff;
		ImpulseSnapshotView.RelView rel = getRel(bind, ws, relId);
		if (rel == null)
			return;
		if (!ws.isFInitialized(s1)) {
			ws.status = IMPULSE_VM_ERR_TYPE_MISMATCH;
			return;
		}
		ImpulseFrontier fSrc = ws.fRegs[s1];
		ImpulseSnapshotView view = bind.view;

		boolean isCoo = (subop == 2 || subop == 3);
		boolean isRev = (subop == 1 || subop == 3);
		if (isCoo && !rel.hasCooSegments()) {
			ws.status = IMPULSE_VM_ERR_INVALID_OPERAND;
			return;
		}
		if (!isCoo && !isRev && !rel.hasCsrSegments()) {
			ws.status = IMPULSE_VM_ERR_INVALID_OPERAND;
			return;
		}
		if (!isCoo && isRev && !rel.hasCscSegments()) {
			ws.status = IMPULSE_VM_ERR_INVALID_OPERAND;
			return;
		}
		if (!isCoo && isRev && rel.missingRequiredCscEdgeIds() && morselBodyUsesEdgeIds(program, hdrPc, endPc)) {
			ws.status = IMPULSE_VM_ERR_INVALID_OPERAND;
			return;
		}
		int inDom = isRev ? rel.tgtDom : rel.srcDom;
		int outDom = isRev ? rel.srcDom : rel.tgtDom;
		if (fSrc.domainId != inDom) {
			ws.status = IMPULSE_VM_ERR_DOMAIN_MISMATCH;
			return;
		}
		if (!isCoo && !isRev && !fSrc.multiLane && (flags & FLAG_MASKED_S3) == 0
				&& canRunForwardMorselZeroAlloc(program, hdrPc, endPc)) {
			runForwardWalkMorselZeroAlloc(ws, bind, view, rel, fSrc, program, hdrPc, endPc, outDom, stepsRef, maxSteps);
			return;
		}

		ImpulseFrontier exclFrontier = null;
		if ((flags & FLAG_MASKED_S3) != 0) {
			ImpulseFrontier fe = getF1Bit(ws, s3);
			if (fe == null)
				return;
			if (fe.domainId != outDom) {
				ws.status = IMPULSE_VM_ERR_DOMAIN_MISMATCH;
				return;
			}
			exclFrontier = fe;
		}

		MorselStreamSession sess = acquireMorselSession(ws, bind, view, program, hdrPc, endPc, outDom, false, stepsRef,
				maxSteps);
		if (isCoo) {
			if (!rel.hasCooSegments()) {
				ws.status = IMPULSE_VM_ERR_INVALID_OPERAND;
				return;
			}
			int inCard = (int) view.domainCards[inDom];
			long[] srcLanes = ws.arena.allocLongZeroed(inCard);
			if (fSrc.multiLane) {
				long[] ns = fSrc.mlSortedNodes();
				long[] ms = fSrc.mlSortedMasks();
				for (int k = 0; k < ns.length; k++) {
					int node = (int) ns[k];
					if (node >= 0 && node < inCard)
						srcLanes[node] = ms[k];
				}
			} else {
				int[] srcIds = ws.arena.allocInt(fSrc.cardinality());
				int srcCnt = fSrc.toSortedArrayInto(srcIds);
				for (int k = 0; k < srcCnt; k++) {
					int u = srcIds[k];
					if (u >= 0 && u < inCard)
						srcLanes[u] = 1L;
				}
			}
			int m = rel.cooEdgeCount();
			for (int i = 0; i < m && ws.status == IMPULSE_VM_OK; i++) {
				int u = rel.cooSrc(i);
				int v = rel.cooTgt(i);
				int eid = rel.cooEdgeId(i);
				if (!isRev) {
					long lm = (u >= 0 && u < inCard) ? srcLanes[u] : 0L;
					if (lm != 0L && (exclFrontier == null || !exclFrontier.contains(v))) {
						sess.push(u & 0xFFFFFFFFL, v & 0xFFFFFFFFL, eid & 0xFFFFFFFFL, lm);
					}
				} else {
					long lm = (v >= 0 && v < inCard) ? srcLanes[v] : 0L;
					if (lm != 0L && (exclFrontier == null || !exclFrontier.contains(u))) {
						sess.push(u & 0xFFFFFFFFL, v & 0xFFFFFFFFL, eid & 0xFFFFFFFFL, lm);
					}
				}
			}
		} else if (!isRev) {
			if (!rel.hasCsrSegments()) {
				ws.status = IMPULSE_VM_ERR_INVALID_OPERAND;
				return;
			}
			if (fSrc.multiLane) {
				long[] ns = fSrc.mlSortedNodes();
				long[] ms = fSrc.mlSortedMasks();
				for (int k = 0; k < ns.length && ws.status == IMPULSE_VM_OK; k++) {
					long lm = ms[k];
					if (lm == 0L)
						continue;
					int u = (int) ns[k];
					int s = rel.csrRowOffset(u), end = rel.csrRowOffset(u + 1);
					for (int e = s; e < end && ws.status == IMPULSE_VM_OK; e++) {
						int v = rel.csrColTarget(e);
						if (exclFrontier == null || !exclFrontier.contains(v)) {
							sess.push(u & 0xFFFFFFFFL, v & 0xFFFFFFFFL, e & 0xFFFFFFFFL, lm);
						}
					}
				}
			} else {
				int[] srcIds = ws.arena.allocInt(fSrc.cardinality());
				int srcCnt = fSrc.toSortedArrayInto(srcIds);
				for (int k = 0; k < srcCnt && ws.status == IMPULSE_VM_OK; k++) {
					int u = srcIds[k];
					int s = rel.csrRowOffset(u), end = rel.csrRowOffset(u + 1);
					for (int e = s; e < end && ws.status == IMPULSE_VM_OK; e++) {
						int v = rel.csrColTarget(e);
						if (exclFrontier == null || !exclFrontier.contains(v)) {
							sess.push(u & 0xFFFFFFFFL, v & 0xFFFFFFFFL, e & 0xFFFFFFFFL, 1L);
						}
					}
				}
			}
		} else {
			if (!rel.hasCscSegments()) {
				ws.status = IMPULSE_VM_ERR_INVALID_OPERAND;
				return;
			}
			if (fSrc.multiLane) {
				long[] ns = fSrc.mlSortedNodes();
				long[] ms = fSrc.mlSortedMasks();
				for (int k = 0; k < ns.length && ws.status == IMPULSE_VM_OK; k++) {
					long lm = ms[k];
					if (lm == 0L)
						continue;
					int v = (int) ns[k];
					int s = rel.cscRowOffset(v), end = rel.cscRowOffset(v + 1);
					for (int p = s; p < end && ws.status == IMPULSE_VM_OK; p++) {
						int u = rel.cscColSource(p);
						int e = rel.cscEdgeId(p);
						if (exclFrontier == null || !exclFrontier.contains(u)) {
							sess.push(u & 0xFFFFFFFFL, v & 0xFFFFFFFFL, e & 0xFFFFFFFFL, lm);
						}
					}
				}
			} else {
				int[] srcIds = ws.arena.allocInt(fSrc.cardinality());
				int srcCnt = fSrc.toSortedArrayInto(srcIds);
				for (int k = 0; k < srcCnt && ws.status == IMPULSE_VM_OK; k++) {
					int v = srcIds[k];
					int s = rel.cscRowOffset(v), end = rel.cscRowOffset(v + 1);
					for (int p = s; p < end && ws.status == IMPULSE_VM_OK; p++) {
						int u = rel.cscColSource(p);
						int e = rel.cscEdgeId(p);
						if (exclFrontier == null || !exclFrontier.contains(u)) {
							sess.push(u & 0xFFFFFFFFL, v & 0xFFFFFFFFL, e & 0xFFFFFFFFL, 1L);
						}
					}
				}
			}
		}
		sess.finish();
	}

	private static boolean morselBodyUsesEdgeIds(long[] program, int hdrPc, int endPc) {
		final int v10MissingMask = 0xFF & ~(1 << (10 - 8));
		for (int p = hdrPc + 1; p < endPc; p++) {
			long w = program[p];
			int op = (int) (w & 0xFFL);
			int subop = (int) ((w >>> 8) & 0xFL);
			int flags = (int) ((w >>> 12) & 0xFL);
			boolean scalar = (flags & FLAG_SCALAR_RHS) != 0;
			int dst = (int) ((w >>> 20) & 0xFL);
			int s1 = (int) ((w >>> 16) & 0xFL);
			int s2 = (int) ((w >>> 28) & 0xFL);
			int s3 = (int) ((w >>> 24) & 0xFL);
			if (op == OP_GATHER_EDGE_ATTR || ImpulseValidator.hasUninitializedMorselVReadMask(op, subop, scalar, dst,
					s1, s2, s3, v10MissingMask)) {
				return true;
			}
			if ((flags & FLAG_EXTENDED) != 0) {
				p++;
			}
		}
		return false;
	}

	private static boolean canRunForwardMorselZeroAlloc(long[] program, int hdrPc, int endPc) {
		for (int p = hdrPc + 1; p < endPc; p++) {
			long w = program[p];
			int op = (int) (w & 0xFFL);
			int subop = (int) ((w >>> 8) & 0xFL);
			int flags = (int) ((w >>> 12) & 0xFL);
			switch (op) {
				case OP_GATHER_EDGE_ATTR -> {
					int s1 = (int) ((w >>> 16) & 0xFL);
					int dst = (int) ((w >>> 20) & 0xFL);
					if (subop != 0 || (flags & FLAG_MASKED_S3) != 0 || dst == s1)
						return false;
				}
				case OP_VEC_CMP -> {
					if (subop > 5 || (flags & FLAG_MASKED_S3) != 0)
						return false;
				}
				case OP_SET_CONVERT -> {
					if (subop != 2)
						return false;
				}
				case OP_MORSEL_COMMIT -> {
					if ((subop != 0 && subop != 8) || (flags & FLAG_ACCUM) != 0)
						return false;
				}
				default -> {
					return false;
				}
			}
		}
		return true;
	}

	private static void runForwardWalkMorselZeroAlloc(ImpulseWorkspace ws, ImpulseInterpreter.SnapshotBinding bind,
			ImpulseSnapshotView view, ImpulseSnapshotView.RelView rel, ImpulseFrontier fSrc, long[] program, int hdrPc,
			int endPc, int defaultDom, long[] stepsRef, long maxSteps) {
		int mMax = Math.max(1, ws.geometry.morselMax());
		int mWords = Math.max(1, (mMax + 63) >>> 6);

		// Pre-scan commit sinks (0..7)
		int commitMaskBits = 0;
		int countMaskBits = 0;
		long[] countAcc = ws.arena.allocLongZeroed(8);
		int[] sinkDom = ws.arena.allocInt(8);
		for (int d = 0; d < 8; d++)
			sinkDom[d] = -1;
		for (int p = hdrPc + 1; p < endPc; p++) {
			long cw = program[p];
			if ((int) (cw & 0xFFL) == OP_MORSEL_COMMIT) {
				int cSub = (int) ((cw >>> 8) & 0xFL);
				int cDst = (int) ((cw >>> 20) & 0xFL);
				if (cSub == 0) {
					int cLo = (int) ((cw >>> 32) & 0xFFFFL);
					int dom = (cLo == 0xFFFF) ? defaultDom : cLo;
					sinkDom[cDst] = dom;
					commitMaskBits |= (1 << cDst);
				} else if (cSub == 8) {
					countMaskBits |= (1 << cDst);
				}
			}
		}

		// Allocate dense bitset per committed sink (zero TreeSet/boxing)
		long[] sinkBits0 = null, sinkBits1 = null, sinkBits2 = null, sinkBits3 = null;
		long[] sinkBits4 = null, sinkBits5 = null, sinkBits6 = null, sinkBits7 = null;
		int[][] sinkOverflow = null;
		int[] sinkOverflowLen = null;
		for (int d = 0; d < 8; d++) {
			if ((commitMaskBits & (1 << d)) != 0 && sinkDom[d] < view.domainCards.length) {
				int dcard = (int) view.domainCards[sinkDom[d]];
				int dw = Math.max(1, (dcard + 63) >>> 6);
				long[] b = ws.arena.allocLongZeroed(dw);
				switch (d) {
					case 0 -> sinkBits0 = b;
					case 1 -> sinkBits1 = b;
					case 2 -> sinkBits2 = b;
					case 3 -> sinkBits3 = b;
					case 4 -> sinkBits4 = b;
					case 5 -> sinkBits5 = b;
					case 6 -> sinkBits6 = b;
					case 7 -> sinkBits7 = b;
				}
			}
		}

		// Allocate reusable chunk buffers ONCE for the entire morsel loop
		long[] m0 = ws.arena.allocLong(mMax);
		long[] m1 = ws.arena.allocLong(mMax);
		long[] m2 = ws.arena.allocLong(mMax);
		long[] m3 = ws.arena.allocLong(mMax);
		long[] allValid = ws.arena.allocValidAllTrue(mMax);
		int[] mf0Ids = ws.arena.allocInt(mMax);
		for (int i = 0; i < mMax; i++) {
			m3[i] = 1L;
			mf0Ids[i] = i;
		}

		ImpulseVector vM0 = ws.arena.allocU64(m0, 0, allValid);
		ImpulseVector vM1 = ws.arena.allocU64(m1, 0, allValid);
		ImpulseVector vM2 = ws.arena.allocU64(m2, 0, allValid);
		ImpulseVector vM3 = ws.arena.allocU64(m3, 0, allValid);

		// Pre-allocate per-register scratch for morsel interior V8..V15 (eliminates
		// register aliasing, 0-alloc)
		int[] scratchFIds = ws.arena.allocInt(mMax);
		ImpulseVector[] gatherVecs = ws.arena.morselGatherVecs;
		ImpulseVector[] cmpVecs = ws.arena.morselCmpVecs;
		Arrays.fill(gatherVecs, null);
		Arrays.fill(cmpVecs, null);
		for (int p = hdrPc + 1; p < endPc; p++) {
			long pw = program[p];
			int pop = (int) (pw & 0xFFL);
			int pdst = (int) ((pw >>> 20) & 0xFL);
			if (pop == OP_GATHER_EDGE_ATTR && gatherVecs[pdst] == null) {
				gatherVecs[pdst] = ws.arena.allocF64(ws.arena.allocDouble(mMax), 0, ws.arena.allocLong(mWords));
				gatherVecs[pdst].i64Data = ws.arena.allocLong(mMax);
			} else if (pop == OP_VEC_CMP && cmpVecs[pdst] == null) {
				cmpVecs[pdst] = ws.arena.allocBool3vl(0, ws.arena.allocLong(mWords), ws.arena.allocLong(mWords));
			}
		}

		if (!rel.hasCsr || !rel.hasCsrSegments()) {
			ws.status = IMPULSE_VM_ERR_INVALID_OPERAND;
			return;
		}
		int srcCard = fSrc.cardinality();
		int[] srcIds = ws.arena.allocInt(srcCard);
		int srcLen = fSrc.toSortedArrayInto(srcIds);

		int srcIdx = 0;
		boolean fast32 = (rel.edgeIdxWidth == 4 && rel.nodeIdWidth == 4);
		OffHeapSlice roSeg = fast32 ? rel.csrRowOffsetsSeg : null;
		OffHeapSlice ctSeg = fast32 ? rel.csrColTargetsSeg : null;
		int edgePos = (srcLen > 0) ? (fast32 ? roSeg.getIntAtIndexLE(srcIds[0]) : rel.csrRowOffset(srcIds[0])) : 0;

		while (ws.status == IMPULSE_VM_OK) {
			// Fill up to mMax edges directly from off-heap CSR (zero intermediate
			// List<long[]>)
			int len = 0;
			if (fast32) {
				while (len < mMax && srcIdx < srcLen) {
					int u = srcIds[srcIdx];
					int eEnd = roSeg.getIntAtIndexLE(u + 1);
					int take = Math.min(eEnd - edgePos, mMax - len);
					long u64 = u & 0xFFFFFFFFL;
					for (int k = 0; k < take; k++) {
						int e = edgePos + k;
						m0[len + k] = u64;
						m1[len + k] = ctSeg.getIntAtIndexLE(e) & 0xFFFFFFFFL;
						m2[len + k] = e & 0xFFFFFFFFL;
					}
					len += take;
					edgePos += take;
					if (edgePos >= eEnd) {
						srcIdx++;
						if (srcIdx < srcLen)
							edgePos = roSeg.getIntAtIndexLE(srcIds[srcIdx]);
					}
				}
			} else {
				while (len < mMax && srcIdx < srcLen) {
					int u = srcIds[srcIdx];
					int eEnd = rel.csrRowOffset(u + 1);
					while (edgePos < eEnd && len < mMax) {
						m0[len] = u & 0xFFFFFFFFL;
						m1[len] = rel.csrColTarget(edgePos) & 0xFFFFFFFFL;
						m2[len] = edgePos & 0xFFFFFFFFL;
						len++;
						edgePos++;
					}
					if (edgePos >= eEnd) {
						srcIdx++;
						if (srcIdx < srcLen)
							edgePos = rel.csrRowOffset(srcIds[srcIdx]);
					}
				}
			}
			if (len == 0)
				break;

			if (stepsRef[0] >= maxSteps) {
				ws.status = IMPULSE_VM_ERR_GAS_EXHAUSTED;
				break;
			}
			stepsRef[0]++;

			int curWords = Math.max(1, (len + 63) >>> 6);
			vM0.length = len;
			vM1.length = len;
			vM2.length = len;
			vM3.length = len;
			ws.vVectors[8] = vM0;
			ws.vVectors[9] = vM1;
			ws.vVectors[10] = vM2;
			ws.vVectors[11] = vM3;
			ws.fRegs[8].initFromValidatedIds(0xFFFF, len, mf0Ids, len, ImpulseGeometry.P0_DEFAULT, true);
			ws.setFInitialized(8, true);
			boolean mf0Mutated = false;

			ws.pc = hdrPc + 1;
			for (int pc = hdrPc + 1; pc < endPc && ws.status == IMPULSE_VM_OK; pc++) {
				ws.pc = pc;
				long w = program[pc];
				int op = (int) (w & 0xFFL);
				int subop = (int) ((w >>> 8) & 0xFL);
				int flags = (int) ((w >>> 12) & 0xFL);
				int s1 = (int) ((w >>> 16) & 0xFL);
				int dst = (int) ((w >>> 20) & 0xFL);
				int s3 = (int) ((w >>> 24) & 0xFL);
				int s2 = (int) ((w >>> 28) & 0xFL);
				int immLo = (int) ((w >>> 32) & 0xFFFFL);
				int immHi = (int) ((w >>> 48) & 0xFFFFL);

				long mProfT0 = 0L;
				if (ImpulseWorkspace.OPCODE_PROFILE) {
					if (op >= 0x20 && op < 128) {
						mProfT0 = System.nanoTime();
					} else if (op < 128) {
						ws.opCalls[op]++;
					}
				}
				switch (op) {
					case OP_GATHER_EDGE_ATTR -> {
						execZeroAllocGatherEdgeAttr(ws, view, immLo, immHi, s1, dst, gatherVecs[dst], allValid, len,
								curWords);
					}
					case OP_VEC_CMP -> {
						ImpulseVector lhs = ws.vVectors[s1];
						if (lhs == null || (lhs.elemTag != ImpulseVector.TAG_F64 && lhs.elemTag != ImpulseVector.TAG_I64
								&& lhs.elemTag != ImpulseVector.TAG_U64)) {
							ws.status = IMPULSE_VM_ERR_TYPE_MISMATCH;
							break;
						}
						boolean scalar = (flags & FLAG_SCALAR_RHS) != 0;
						ImpulseVector vCmp = cmpVecs[dst];
						long[] scratchCmpValid = vCmp.validBits;
						long[] scratchCmpData = vCmp.boolDataBits;
						Arrays.fill(scratchCmpValid, 0, curWords, 0L);
						Arrays.fill(scratchCmpData, 0, curWords, 0L);
						ImpulseVector rv = scalar ? null : ws.vVectors[s2];
						if (lhs.elemTag == ImpulseVector.TAG_F64) {
							boolean rScOk = scalar && ws.isRValid(s2);
							double rSc = rScOk ? Double.longBitsToDouble(ws.rRegs[s2]) : Double.NaN;
							double[] lF64 = lhs.f64Data;
							for (int i = 0; i < len && i < lhs.length; i++) {
								if (!lhs.isValidAt(i))
									continue;
								boolean hasY = scalar
										? rScOk
										: (rv != null && rv.elemTag == ImpulseVector.TAG_F64 && i < rv.length
												&& rv.isValidAt(i));
								if (!hasY)
									continue;
								double x = lF64[i];
								double y = scalar ? rSc : rv.readF64(i);
								if (Double.isNaN(x) || Double.isNaN(y))
									continue;
								boolean res = switch (subop) {
									case 0 -> x == y;
									case 1 -> x != y;
									case 2 -> x < y;
									case 3 -> x <= y;
									case 4 -> x > y;
									case 5 -> x >= y;
									default -> false;
								};
								long bit = 1L << (i & 63);
								scratchCmpValid[i >>> 6] |= bit;
								if (res)
									scratchCmpData[i >>> 6] |= bit;
							}
						} else {
							if (lhs.length < len || (!scalar
									&& (rv == null || rv.elemTag != lhs.elemTag || rv.length != lhs.length))) {
								ImpulsePillar4Ops.step(ws, bind, w);
								break;
							}
							boolean isU64 = (lhs.elemTag == ImpulseVector.TAG_U64);
							boolean rScOk = scalar && ws.isRValid(s2);
							long rSc = rScOk ? ws.rRegs[s2] : 0L;
							long[] lI64 = lhs.i64Data;
							for (int i = 0; i < len && i < lhs.length; i++) {
								if (!lhs.isValidAt(i))
									continue;
								boolean hasY = scalar ? rScOk : rv.isValidAt(i);
								if (!hasY)
									continue;
								long x = lI64[i];
								long y = scalar ? rSc : rv.i64Data[i];
								int cmp = isU64 ? Long.compareUnsigned(x, y) : Long.compare(x, y);
								boolean res = switch (subop) {
									case 0 -> cmp == 0;
									case 1 -> cmp != 0;
									case 2 -> cmp < 0;
									case 3 -> cmp <= 0;
									case 4 -> cmp > 0;
									case 5 -> cmp >= 0;
									default -> false;
								};
								long bit = 1L << (i & 63);
								scratchCmpValid[i >>> 6] |= bit;
								if (res)
									scratchCmpData[i >>> 6] |= bit;
							}
						}
						vCmp.length = len;
						ws.vVectors[dst] = vCmp;
					}
					case OP_SET_CONVERT -> {
						ImpulseVector bv = ws.vVectors[s1];
						if (bv == null || bv.elemTag != ImpulseVector.TAG_BOOL_3VL) {
							ws.status = IMPULSE_VM_ERR_TYPE_MISMATCH;
							break;
						}
						int cnt = 0;
						long[] bValid = bv.validBits;
						long[] bData = bv.boolDataBits;
						for (int wi = 0; wi < curWords; wi++) {
							long m = bValid[wi] & bData[wi];
							int base = wi << 6;
							while (m != 0L) {
								int idx = base + Long.numberOfTrailingZeros(m);
								if (idx < len)
									scratchFIds[cnt++] = idx;
								m &= (m - 1L);
							}
						}
						ws.fRegs[dst].initFromValidatedIds(0xFFFF, len, scratchFIds, cnt, ImpulseGeometry.P0_DEFAULT,
								true);
						ws.setFInitialized(dst, true);
						if (dst == 8) {
							mf0Mutated = true;
						}
					}
					case OP_MORSEL_COMMIT -> {
						boolean masked = (flags & FLAG_MASKED_S3) != 0;
						boolean mf0Active = !masked && mf0Mutated;
						if (subop == 8) { // .count_add_r
							if (!masked && !mf0Active) {
								countAcc[dst] += len;
							} else {
								ImpulseFrontier fm = masked ? ws.fRegs[s3] : ws.fRegs[8];
								if (fm == null || fm.multiLane || !ws.isFInitialized(masked ? s3 : 8)) {
									ws.status = IMPULSE_VM_ERR_TYPE_MISMATCH;
									break;
								}
								countAcc[dst] += fm.cardinality();
							}
							break;
						}
						ImpulseVector ids = ws.vVectors[s1];
						if (ids == null || ids.elemTag != ImpulseVector.TAG_U64) {
							ws.status = IMPULSE_VM_ERR_TYPE_MISMATCH;
							break;
						}
						long[] targetBits = switch (dst) {
							case 0 -> sinkBits0;
							case 1 -> sinkBits1;
							case 2 -> sinkBits2;
							case 3 -> sinkBits3;
							case 4 -> sinkBits4;
							case 5 -> sinkBits5;
							case 6 -> sinkBits6;
							case 7 -> sinkBits7;
							default -> null;
						};
						int dcard = (sinkDom[dst] >= 0 && sinkDom[dst] < view.domainCards.length)
								? (int) view.domainCards[sinkDom[dst]]
								: 0;
						long[] idData = ids.i64Data;
						if (!masked && !mf0Active && ids.validBits == allValid && targetBits != null) {
							for (int i = 0; i < len; i++) {
								long v64 = idData[i];
								if (v64 >= 0L && v64 < dcard) {
									int v = (int) v64;
									int wi = v >>> 6;
									long bit = 1L << (v & 63);
									if ((targetBits[wi] & bit) == 0L) {
										targetBits[wi] |= bit;
									}
								} else {
									if (sinkOverflow == null) {
										sinkOverflow = new int[8][]; // INVARIANT_ALLOW: rare OOB-domain commit
																		// spillover
										sinkOverflowLen = ws.arena.allocIntZeroed(8);
									}
									int curLen = sinkOverflowLen[dst];
									if (sinkOverflow[dst] == null || curLen >= sinkOverflow[dst].length) {
										int ncap = (sinkOverflow[dst] == null) ? 32 : (sinkOverflow[dst].length * 2);
										int[] nb = ws.arena.allocInt(ncap);
										if (curLen > 0)
											System.arraycopy(sinkOverflow[dst], 0, nb, 0, curLen);
										sinkOverflow[dst] = nb;
									}
									sinkOverflow[dst][curLen] = (int) v64;
									sinkOverflowLen[dst] = curLen + 1;
								}
							}
						} else {
							ImpulseFrontier fm = masked ? ws.fRegs[s3] : ws.fRegs[8];
							if (fm == null || fm.multiLane || !ws.isFInitialized(masked ? s3 : 8)) {
								ws.status = IMPULSE_VM_ERR_TYPE_MISMATCH;
								break;
							}
							int nM = fm.toSortedArrayInto(scratchFIds);
							if (targetBits != null) {
								for (int k = 0; k < nM; k++) {
									int i = scratchFIds[k];
									if (ids.isValidAt(i)) {
										long v64 = idData[i];
										if (v64 >= 0L && v64 < dcard) {
											int v = (int) v64;
											int wi = v >>> 6;
											long bit = 1L << (v & 63);
											if ((targetBits[wi] & bit) == 0L) {
												targetBits[wi] |= bit;
											}
										} else {
											if (sinkOverflow == null) {
												sinkOverflow = new int[8][]; // INVARIANT_ALLOW: rare OOB-domain commit
																				// spillover
												sinkOverflowLen = ws.arena.allocIntZeroed(8);
											}
											int curLen = sinkOverflowLen[dst];
											if (sinkOverflow[dst] == null || curLen >= sinkOverflow[dst].length) {
												int ncap = (sinkOverflow[dst] == null)
														? 32
														: (sinkOverflow[dst].length * 2);
												int[] nb = ws.arena.allocInt(ncap);
												if (curLen > 0)
													System.arraycopy(sinkOverflow[dst], 0, nb, 0, curLen);
												sinkOverflow[dst] = nb;
											}
											sinkOverflow[dst][curLen] = (int) v64;
											sinkOverflowLen[dst] = curLen + 1;
										}
									}
								}
							}
						}
					}
				}
				if (ImpulseWorkspace.OPCODE_PROFILE && op >= 0x20 && op < 128) {
					ws.recordOpcode(op, System.nanoTime() - mProfT0);
				}
				if (ws.status == IMPULSE_VM_OK)
					ws.pc = pc + 1;
			}
		}

		// Clean up morsel-private registers 8..15
		for (int k = 8; k < 16; k++) {
			ws.setFInitialized(k, false);
			ws.vVectors[k] = null;
		}
		if (ws.status == IMPULSE_VM_OK) {
			for (int d = 0; d < 8; d++) {
				if ((commitMaskBits & (1 << d)) != 0 && sinkDom[d] >= view.domainCards.length) {
					ws.status = IMPULSE_VM_ERR_OUT_OF_BOUNDS;
					return;
				}
			}
			boolean anyNonEmpty = false;
			for (int d = 0; d < 8; d++) {
				if ((commitMaskBits & (1 << d)) != 0) {
					int dom = sinkDom[d];
					int dcard = (int) view.domainCards[dom];
					int dw = Math.max(1, (dcard + 63) >>> 6);
					long[] b = switch (d) {
						case 0 -> sinkBits0;
						case 1 -> sinkBits1;
						case 2 -> sinkBits2;
						case 3 -> sinkBits3;
						case 4 -> sinkBits4;
						case 5 -> sinkBits5;
						case 6 -> sinkBits6;
						case 7 -> sinkBits7;
						default -> null;
					};
					int card = 0;
					for (int wi = 0; wi < dw; wi++)
						card += Long.bitCount(b[wi]);
					int ovLen = (sinkOverflowLen != null) ? sinkOverflowLen[d] : 0;
					if (ovLen > 0) {
						int[] merged = ws.arena.allocInt(card + ovLen);
						int p = 0;
						for (int wi = 0; wi < dw; wi++) {
							long wv = b[wi];
							int base = wi << 6;
							while (wv != 0L) {
								merged[p++] = base + Long.numberOfTrailingZeros(wv);
								wv &= (wv - 1L);
							}
						}
						System.arraycopy(sinkOverflow[d], 0, merged, p, ovLen);
						p += ovLen;
						Arrays.sort(merged, 0, p);
						int uniq = 0;
						for (int i = 0; i < p; i++) {
							if (i == 0 || merged[i] != merged[i - 1])
								merged[uniq++] = merged[i];
						}
						if (uniq > 0)
							anyNonEmpty = true;
						ws.fRegs[d].initFromValidatedIds(dom, dcard, merged, uniq, ws.geometry, false);
					} else {
						if (card > 0)
							anyNonEmpty = true;
						ws.fRegs[d].initFromDenseBits(dom, dcard, b, dw, card, ws.geometry, false);
					}
					ws.setFInitialized(d, true);
				}
				if ((countMaskBits & (1 << d)) != 0) {
					if (countAcc[d] != 0L)
						anyNonEmpty = true;
					ws.writeR(d, SCALAR_U64, countAcc[d]);
				}
			}
			ws.zf = !anyNonEmpty;
			ws.pc = endPc + 1;
		}
	}

	private static void execFilterMorsel(ImpulseWorkspace ws, ImpulseInterpreter.SnapshotBinding bind, long[] program,
			int s1, int endOff, long[] stepsRef, long maxSteps) {
		int hdrPc = ws.pc;
		int endPc = hdrPc + endOff;
		ImpulseSnapshotView view = getView(bind, ws);
		if (view == null)
			return;
		ImpulseFrontier fSrc = getF1Bit(ws, s1);
		if (fSrc == null)
			return;

		int[] srcIds = ws.arena.allocInt(fSrc.cardinality());
		int srcCnt = fSrc.toSortedArrayInto(srcIds);
		MorselStreamSession sess = acquireMorselSession(ws, bind, view, program, hdrPc, endPc, fSrc.domainId, true,
				stepsRef, maxSteps);
		for (int k = 0; k < srcCnt && ws.status == IMPULSE_VM_OK; k++) {
			sess.push(srcIds[k] & 0xFFFFFFFFL, 0L, 0L, 1L);
		}
		sess.finish();
	}

	private static MorselStreamSession acquireMorselSession(ImpulseWorkspace ws,
			ImpulseInterpreter.SnapshotBinding bind, ImpulseSnapshotView view, long[] program, int hdrPc, int endPc,
			int defaultDom, boolean isFilter, long[] stepsRef, long maxSteps) {
		MorselStreamSession sess = (MorselStreamSession) ws.reusableMorselSession;
		if (sess == null) {
			sess = new MorselStreamSession(); // INVARIANT_ALLOW: one-time per-workspace lazy init
			ws.reusableMorselSession = sess;
		}
		sess.init(ws, bind, view, program, hdrPc, endPc, defaultDom, isFilter, stepsRef, maxSteps);
		return sess;
	}

	private static final class MorselAccSlot {
		ImpulseFrontier f;
		int[] fOverflow;
		int fOverflowCount;
		int fOverflowCap;
		long[] mlDense;
		long[] mlNodes;
		long[] mlMasks;
		int mlCount;
		int mlCap;
		double[] vF64;
		boolean[] vF64Valid;
		int vF64Len;
		long[] vU64;
		boolean[] vU64Valid;
		int vU64Len;
		long[] vI64;
		boolean[] vI64Valid;
		int vI64Len;

		void reset() {
			f = null;
			fOverflow = null;
			fOverflowCount = 0;
			fOverflowCap = 0;
			mlDense = null;
			mlNodes = null;
			mlMasks = null;
			mlCount = 0;
			mlCap = 0;
			vF64 = null;
			vF64Valid = null;
			vF64Len = 0;
			vU64 = null;
			vU64Valid = null;
			vU64Len = 0;
			vI64 = null;
			vI64Valid = null;
			vI64Len = 0;
		}

		void addFOverflow(ImpulseWorkspace ws, int id) {
			if (fOverflowCount >= fOverflowCap) {
				int ncap = Math.max(32, fOverflowCap * 2);
				int[] nb = ws.arena.allocInt(ncap);
				if (fOverflowCount > 0) {
					System.arraycopy(fOverflow, 0, nb, 0, fOverflowCount);
				}
				fOverflow = nb;
				fOverflowCap = ncap;
			}
			fOverflow[fOverflowCount++] = id;
		}

		void addMlSparse(ImpulseWorkspace ws, long node, long mask) {
			if (mlCount >= mlCap) {
				int ncap = Math.max(64, mlCap * 2);
				long[] nn = ws.arena.allocLong(ncap);
				long[] nm = ws.arena.allocLong(ncap);
				if (mlCount > 0) {
					System.arraycopy(mlNodes, 0, nn, 0, mlCount);
					System.arraycopy(mlMasks, 0, nm, 0, mlCount);
				}
				mlNodes = nn;
				mlMasks = nm;
				mlCap = ncap;
			}
			mlNodes[mlCount] = node;
			mlMasks[mlCount] = mask;
			mlCount++;
		}
	}

	private static final class MorselStreamSession {
		ImpulseWorkspace ws;
		ImpulseInterpreter.SnapshotBinding bind;
		ImpulseSnapshotView view;
		long[] program;
		int hdrPc;
		int endPc;
		boolean isFilter;
		long[] stepsRef;
		long maxSteps;
		int mMax;
		int mWords;

		final MorselAccSlot[] acc;
		long[] accRCnt;
		int[] committedFDom;
		int[] committedMlDom;
		boolean[] committedVF64;
		boolean[] committedVU64;
		boolean[] committedVI64;
		boolean[] committedRCnt;

		long[] m0, m1, m2, m3;
		int[] mf0Ids;
		long[] allValid;
		ImpulseVector vM0, vM1, vM2, vM3;
		final ImpulseVector[] morselSpills;
		int[] maskScratch;
		long[] tmpVBits;
		final ImpulseVector[] scratchVecF64;
		final ImpulseVector[] scratchVecI64;
		final ImpulseVector[] scratchVecU64;
		final ImpulseVector[] scratchVecBool;
		int chunkLen = 0;

		MorselStreamSession() {
			this.acc = new MorselAccSlot[8]; // INVARIANT_ALLOW: one-time per-workspace init
			for (int d = 0; d < 8; d++)
				this.acc[d] = new MorselAccSlot(); // INVARIANT_ALLOW: one-time per-workspace init
			this.morselSpills = new ImpulseVector[16]; // INVARIANT_ALLOW: one-time per-workspace init
			this.scratchVecF64 = new ImpulseVector[8]; // INVARIANT_ALLOW: one-time per-workspace init
			this.scratchVecI64 = new ImpulseVector[8]; // INVARIANT_ALLOW: one-time per-workspace init
			this.scratchVecU64 = new ImpulseVector[8]; // INVARIANT_ALLOW: one-time per-workspace init
			this.scratchVecBool = new ImpulseVector[8]; // INVARIANT_ALLOW: one-time per-workspace init
		}

		void init(ImpulseWorkspace ws, ImpulseInterpreter.SnapshotBinding bind, ImpulseSnapshotView view,
				long[] program, int hdrPc, int endPc, int defaultDom, boolean isFilter, long[] stepsRef,
				long maxSteps) {
			this.ws = ws;
			this.bind = bind;
			this.view = view;
			this.program = program;
			this.hdrPc = hdrPc;
			this.endPc = endPc;
			this.isFilter = isFilter;
			this.stepsRef = stepsRef;
			this.maxSteps = maxSteps;
			this.mMax = Math.max(1, ws.geometry.morselMax());
			this.mWords = Math.max(1, (mMax + 63) >>> 6);
			this.chunkLen = 0;

			for (int d = 0; d < 8; d++)
				this.acc[d].reset();
			Arrays.fill(this.morselSpills, null);
			this.accRCnt = ws.arena.allocLongZeroed(8);
			this.committedFDom = ws.arena.allocInt(8);
			this.committedMlDom = ws.arena.allocInt(8);
			Arrays.fill(committedFDom, 0, 8, -1);
			Arrays.fill(committedMlDom, 0, 8, -1);
			this.committedVF64 = ws.arena.allocBoolZeroed(8);
			this.committedVU64 = ws.arena.allocBoolZeroed(8);
			this.committedVI64 = ws.arena.allocBoolZeroed(8);
			this.committedRCnt = ws.arena.allocBoolZeroed(8);

			boolean[] resetF = ws.arena.allocBoolZeroed(8);
			boolean[] resetMl = ws.arena.allocBoolZeroed(8);
			int[] f64InitMode = ws.arena.allocInt(8); // 0=copy(accum), 1=0.0 valid(scatter_add), 2=null(min/max)
			Arrays.fill(f64InitMode, 0, 8, 0);
			boolean[] resetVU64 = ws.arena.allocBoolZeroed(8);
			boolean[] resetVI64 = ws.arena.allocBoolZeroed(8);
			boolean[] resetR = ws.arena.allocBoolZeroed(8);

			for (int p = hdrPc + 1; p < endPc; p++) {
				long cw = program[p];
				if ((int) (cw & 0xFFL) == OP_MORSEL_COMMIT) {
					int cSub = (int) ((cw >>> 8) & 0xFL);
					int cFlags = (int) ((cw >>> 12) & 0xFL);
					int cDst = (int) ((cw >>> 20) & 0xFL);
					int cLo = (int) ((cw >>> 32) & 0xFFFFL);
					boolean cAccum = (cFlags & FLAG_ACCUM) != 0;
					int dom = (cLo == 0xFFFF) ? defaultDom : cLo;
					switch (cSub) {
						case 0 -> {
							committedFDom[cDst] = dom;
							if (!cAccum)
								resetF[cDst] = true;
						}
						case 1 -> {
							committedMlDom[cDst] = dom;
							if (!cAccum)
								resetMl[cDst] = true;
						}
						case 2 -> {
							committedVF64[cDst] = true;
							if (!cAccum)
								f64InitMode[cDst] = 1;
						}
						case 3, 4 -> {
							committedVF64[cDst] = true;
							if (!cAccum)
								f64InitMode[cDst] = 2;
						}
						case 5, 6, 7 -> {
							committedVU64[cDst] = true;
							if (!cAccum)
								resetVU64[cDst] = true;
						}
						case 8 -> {
							committedRCnt[cDst] = true;
							if (!cAccum)
								resetR[cDst] = true;
						}
						case 9 -> {
							committedVI64[cDst] = true;
							if (!cAccum)
								resetVI64[cDst] = true;
						}
						default -> {
						}
					}
				}
			}

			for (int d = 0; d < 8; d++) {
				MorselAccSlot slot = acc[d];
				if (committedFDom[d] >= 0) {
					int fdom = committedFDom[d];
					int fdcard = (fdom >= 0 && fdom < view.domainCards.length) ? (int) view.domainCards[fdom] : 64;
					ImpulseFrontier af = ws.arena.allocFrontier(Math.max(fdcard, 64));
					if (!resetF[d] && ws.isFInitialized(d) && !ws.fRegs[d].multiLane) {
						af.copyFrom(ws.fRegs[d]);
					} else {
						af.resetEmpty(fdom, fdcard);
					}
					slot.f = af;
				}
				if (committedMlDom[d] >= 0) {
					int mdom = committedMlDom[d];
					int mdcard = (mdom >= 0 && mdom < view.domainCards.length) ? (int) view.domainCards[mdom] : 0;
					if (mdcard > 0 && mdcard <= (1 << 22)) {
						slot.mlDense = ws.arena.allocLongZeroed(mdcard);
					}
					if (!resetMl[d] && ws.isFInitialized(d) && ws.fRegs[d].multiLane) {
						ImpulseFrontier fd = ws.fRegs[d];
						long[] dense = slot.mlDense;
						for (int k = 0; k < fd.mlCount; k++) {
							long u = fd.mlNodes[k];
							long lm = fd.mlMasks[k];
							if (lm == 0L)
								continue;
							if (dense != null && u >= 0L && u < mdcard) {
								dense[(int) u] |= lm;
							} else {
								slot.addMlSparse(ws, u, lm);
							}
						}
					}
				}
				ImpulseVector vd = ws.vVectors[d];
				if (committedVF64[d] && vd != null && vd.elemTag == ImpulseVector.TAG_F64) {
					int vlen = vd.length;
					slot.vF64Len = vlen;
					int mode = f64InitMode[d];
					if (mode == 0) {
						slot.vF64 = ws.arena.allocDouble(vlen);
						if (vd.f64Data != null) {
							System.arraycopy(vd.f64Data, 0, slot.vF64, 0, vlen);
						} else {
							for (int i = 0; i < vlen; i++) {
								slot.vF64[i] = vd.readF64(i);
							}
						}
						slot.vF64Valid = ws.arena.allocBool(vlen);
						for (int i = 0; i < vlen; i++)
							slot.vF64Valid[i] = vd.isValidAt(i);
					} else if (mode == 1) {
						slot.vF64 = ws.arena.allocDoubleZeroed(vlen);
						slot.vF64Valid = null; // Lazy all-valid (0.0) for non-accum scatter_add
					} else {
						slot.vF64 = ws.arena.allocDoubleZeroed(vlen);
						slot.vF64Valid = ws.arena.allocBoolZeroed(vlen); // All-null for non-accum min/max
					}
				}
				if (committedVU64[d] && vd != null
						&& (vd.elemTag == ImpulseVector.TAG_U64 || vd.elemTag == ImpulseVector.TAG_I64)) {
					int vlen = vd.length;
					slot.vU64Len = vlen;
					if (!resetVU64[d]) {
						slot.vU64 = ws.arena.allocLong(vlen);
						System.arraycopy(vd.i64Data, 0, slot.vU64, 0, vlen);
						slot.vU64Valid = ws.arena.allocBool(vlen);
						for (int i = 0; i < vlen; i++)
							slot.vU64Valid[i] = vd.isValidAt(i);
					} else {
						slot.vU64 = ws.arena.allocLongZeroed(vlen);
						slot.vU64Valid = ws.arena.allocBoolZeroed(vlen);
					}
				}
				if (committedVI64[d] && vd != null && vd.elemTag == ImpulseVector.TAG_I64) {
					int vlen = vd.length;
					slot.vI64Len = vlen;
					if (!resetVI64[d]) {
						slot.vI64 = ws.arena.allocLong(vlen);
						System.arraycopy(vd.i64Data, 0, slot.vI64, 0, vlen);
						slot.vI64Valid = ws.arena.allocBool(vlen);
						for (int i = 0; i < vlen; i++)
							slot.vI64Valid[i] = vd.isValidAt(i);
					} else {
						slot.vI64 = ws.arena.allocLongZeroed(vlen);
						slot.vI64Valid = null; // Lazy all-valid (0L) for non-accum scatter_add_chk
					}
				}
				if (committedRCnt[d]) {
					accRCnt[d] = (!resetR[d] && ws.isRValid(d)) ? ws.rRegs[d] : 0L;
				}
			}

			this.m0 = ws.arena.allocLong(mMax);
			this.m1 = ws.arena.allocLong(mMax);
			this.m2 = ws.arena.allocLong(mMax);
			this.m3 = ws.arena.allocLong(mMax);
			this.mf0Ids = ws.arena.allocInt(mMax);
			for (int i = 0; i < mMax; i++)
				mf0Ids[i] = i;
			this.allValid = ws.arena.allocValidAllTrue(mMax);
			this.vM0 = ws.arena.allocU64(m0, 0, allValid);
			this.vM1 = ws.arena.allocU64(m1, 0, allValid);
			this.vM2 = ws.arena.allocU64(m2, 0, allValid);
			this.vM3 = ws.arena.allocU64(m3, 0, allValid);
			this.maskScratch = ws.arena.allocInt(mMax);
			this.tmpVBits = ws.arena.allocLong(mWords);
			for (int r = 0; r < 8; r++) {
				double[] sf = ws.arena.allocDouble(mMax);
				long[] si = ws.arena.allocLong(mMax);
				long[] sv = ws.arena.allocLong(mWords);
				long[] sb = ws.arena.allocLong(mWords);
				scratchVecF64[r] = ws.arena.allocF64(sf, mMax, sv);
				scratchVecI64[r] = ws.arena.allocI64(si, mMax, sv);
				scratchVecU64[r] = ws.arena.allocU64(si, mMax, sv);
				scratchVecBool[r] = ws.arena.allocBool3vl(mMax, sv, sb);
			}
		}

		void push(long u, long v, long eid, long lm) {
			int idx = chunkLen++;
			m0[idx] = u;
			m1[idx] = v;
			m2[idx] = eid;
			m3[idx] = lm;
			if (chunkLen == mMax) {
				flush();
			}
		}

		void flush() {
			int len = chunkLen;
			if (len == 0 || ws.status != IMPULSE_VM_OK) {
				chunkLen = 0;
				return;
			}
			chunkLen = 0;
			if (stepsRef[0] >= maxSteps) {
				ws.status = IMPULSE_VM_ERR_GAS_EXHAUSTED;
				return;
			}
			stepsRef[0]++;
			ws.fRegs[8].initFromValidatedIds(0xFFFF, len, mf0Ids, len, ImpulseGeometry.P0_DEFAULT, true);
			ws.setFInitialized(8, true);
			vM0.length = len;
			ws.vVectors[8] = vM0;
			if (!isFilter) {
				vM1.length = len;
				vM2.length = len;
				ws.vVectors[9] = vM1;
				ws.vVectors[10] = vM2;
			} else {
				ws.vVectors[9] = null;
				ws.vVectors[10] = null;
			}
			vM3.length = len;
			ws.vVectors[11] = vM3;
			Arrays.fill(morselSpills, null);

			ws.pc = hdrPc + 1;
			while (ws.pc < endPc && ws.status == IMPULSE_VM_OK) {
				execMorselBodyInst(this, len, program[ws.pc]);
			}
		}

		void finish() {
			if (chunkLen > 0 && ws.status == IMPULSE_VM_OK) {
				flush();
			}
			// Clean up morsel-private registers 8..15
			for (int k = 8; k < 16; k++) {
				ws.setFInitialized(k, false);
				ws.vVectors[k] = null;
			}

			if (ws.status == IMPULSE_VM_OK) {
				for (int d = 0; d < 8; d++) {
					if (committedFDom[d] >= view.domainCards.length || committedMlDom[d] >= view.domainCards.length) {
						ws.status = IMPULSE_VM_ERR_OUT_OF_BOUNDS;
						return;
					}
				}
				boolean anyNonEmpty = false;
				for (int d = 0; d < 8; d++) {
					MorselAccSlot slot = acc[d];
					if (committedFDom[d] >= 0) {
						int dom = committedFDom[d];
						int dcard = (int) view.domainCards[dom];
						ImpulseFrontier af = slot.f;
						int card = af.cardinality();
						int ovLen = slot.fOverflowCount;
						int[] ids = ws.arena.allocInt(Math.max(1, card + ovLen));
						int nIds = af.toSortedArrayInto(ids);
						if (ovLen > 0) {
							System.arraycopy(slot.fOverflow, 0, ids, nIds, ovLen);
							int tot = nIds + ovLen;
							Arrays.sort(ids, 0, tot);
							int uniq = 0;
							for (int i = 0; i < tot; i++) {
								if (i == 0 || ids[i] != ids[i - 1])
									ids[uniq++] = ids[i];
							}
							nIds = uniq;
						}
						if (nIds > 0)
							anyNonEmpty = true;
						ws.fRegs[d].initFromValidatedIds(dom, dcard, ids, nIds, ws.geometry, false);
						ws.setFInitialized(d, true);
					}
					if (committedMlDom[d] >= 0) {
						int dom = committedMlDom[d];
						int dcard = (int) view.domainCards[dom];
						long[] dense = slot.mlDense;
						if (dense != null && slot.mlCount == 0) {
							int cnt = 0;
							for (int i = 0; i < dcard; i++) {
								if (dense[i] != 0L)
									cnt++;
							}
							if (cnt > 0)
								anyNonEmpty = true;
							long[] ns = ws.arena.allocLong(cnt);
							long[] ms = ws.arena.allocLong(cnt);
							int idx = 0;
							for (int i = 0; i < dcard; i++) {
								long m = dense[i];
								if (m != 0L) {
									ns[idx] = i;
									ms[idx] = m;
									idx++;
								}
							}
							ws.fRegs[d].initMultiLane(dom, dcard, 64, 64, ns, ms, cnt, ws.geometry);
							ws.setFInitialized(d, true);
						} else {
							if (dense != null) {
								for (int i = 0; i < dcard; i++) {
									if (dense[i] != 0L) {
										slot.addMlSparse(ws, i, dense[i]);
									}
								}
							}
							int cnt = mlSortAndCoalesce(slot.mlNodes, slot.mlMasks, slot.mlCount);
							if (cnt > 0)
								anyNonEmpty = true;
							ws.fRegs[d].initMultiLane(dom, dcard, 64, 64, slot.mlNodes, slot.mlMasks, cnt, ws.geometry);
							ws.setFInitialized(d, true);
						}
					}
					if (committedVF64[d] && slot.vF64 != null) {
						int n = slot.vF64Len;
						int vw = Math.max(1, (n + 63) >>> 6);
						long[] vBits = ws.arena.allocLongZeroed(vw);
						if (slot.vF64Valid == null) {
							double[] arr = slot.vF64;
							for (int i = 0; i < n; i++) {
								if (Double.isNaN(arr[i])) {
									arr[i] = 0.0;
								} else {
									vBits[i >>> 6] |= (1L << (i & 63));
									if (arr[i] != 0.0)
										anyNonEmpty = true;
								}
							}
						} else {
							for (int i = 0; i < n; i++) {
								if (slot.vF64Valid[i]) {
									if (Double.isNaN(slot.vF64[i])) {
										slot.vF64[i] = 0.0;
									} else {
										vBits[i >>> 6] |= (1L << (i & 63));
										if (slot.vF64[i] != 0.0)
											anyNonEmpty = true;
									}
								}
							}
						}
						ws.vVectors[d] = ws.arena.allocF64(slot.vF64, n, vBits);
					}
					if (committedVU64[d] && slot.vU64 != null) {
						int n = slot.vU64Len;
						int vw = Math.max(1, (n + 63) >>> 6);
						long[] vBits = ws.arena.allocLongZeroed(vw);
						for (int i = 0; i < n; i++) {
							if (slot.vU64Valid[i]) {
								vBits[i >>> 6] |= (1L << (i & 63));
								anyNonEmpty = true;
							}
						}
						ws.vVectors[d] = ws.arena.allocU64(slot.vU64, n, vBits);
					}
					if (committedVI64[d] && slot.vI64 != null) {
						int n = slot.vI64Len;
						int vw = Math.max(1, (n + 63) >>> 6);
						long[] vBits = ws.arena.allocLongZeroed(vw);
						if (slot.vI64Valid == null) {
							Arrays.fill(vBits, 0, vw, -1L);
							if ((n & 63) != 0)
								vBits[vw - 1] = (1L << (n & 63)) - 1L;
							if (!anyNonEmpty) {
								long[] arr = slot.vI64;
								for (int i = 0; i < n; i++) {
									if (arr[i] != 0L) {
										anyNonEmpty = true;
										break;
									}
								}
							}
						} else {
							for (int i = 0; i < n; i++) {
								if (slot.vI64Valid[i]) {
									vBits[i >>> 6] |= (1L << (i & 63));
									if (slot.vI64[i] != 0L)
										anyNonEmpty = true;
								}
							}
						}
						ws.vVectors[d] = ws.arena.allocI64(slot.vI64, n, vBits);
					}
					if (committedRCnt[d]) {
						if (accRCnt[d] != 0L)
							anyNonEmpty = true;
						ws.writeR(d, SCALAR_U64, accRCnt[d]);
					}
				}
				ws.zf = !anyNonEmpty;
				ws.pc = endPc + 1;
			}
		}
	}

	private static void execMorselScatterF64(ImpulseWorkspace ws, MorselStreamSession sess, int subop, int dst, int s1,
			int s2, boolean scalar, int[] commitIds, int commitCnt) {
		ImpulseVector ids = ws.vVectors[s1];
		MorselAccSlot slot = sess.acc[dst];
		double[] dstArr = slot.vF64;
		if (ids == null || ids.elemTag != ImpulseVector.TAG_U64 || dstArr == null) {
			ws.status = IMPULSE_VM_ERR_TYPE_MISMATCH;
			return;
		}
		ImpulseVector vals = scalar ? null : ws.vVectors[s2];
		boolean[] dstVal = slot.vF64Valid;
		int dstLen = slot.vF64Len;
		if (subop == 2 && !scalar && dstVal == null && vals != null && vals.elemTag == ImpulseVector.TAG_F64
				&& ids.validBits == sess.allValid) {
			long[] idArr = ids.i64Data;
			double[] valArr = vals.f64Data;
			long[] valBits = vals.validBits;
			for (int k = 0; k < commitCnt; k++) {
				int i = commitIds[k];
				if (valBits != null && ((valBits[i >>> 6] >>> (i & 63)) & 1L) == 0L)
					continue;
				double v = valArr[i];
				if (v != v)
					continue;
				long tgt64 = idArr[i];
				int ti = (int) tgt64;
				if (tgt64 < 0L || ti < 0 || ti >= dstLen) {
					ws.status = IMPULSE_VM_ERR_OUT_OF_BOUNDS;
					return;
				}
				// Keep IEEE NaN sticky in dstArr[ti]; canonicalize NaN -> NULL once at morsel
				// commit
				dstArr[ti] = dstArr[ti] + v;
			}
			ws.pc++;
			return;
		}
		if (dstVal == null) {
			dstVal = ws.arena.allocBool(dstLen);
			Arrays.fill(dstVal, 0, dstLen, true);
			slot.vF64Valid = dstVal;
		}
		boolean rOk = scalar && ws.isRValid(s2);
		double rVal = rOk ? Double.longBitsToDouble(ws.rRegs[s2]) : Double.NaN;
		for (int k = 0; k < commitCnt; k++) {
			int i = commitIds[k];
			if (!ids.isValidAt(i))
				continue;
			boolean hasV = scalar
					? (rOk && !Double.isNaN(rVal))
					: (vals != null && vals.elemTag == ImpulseVector.TAG_F64 && vals.isValidAt(i));
			if (!hasV)
				continue;
			double v = scalar ? rVal : vals.readF64(i);
			if (Double.isNaN(v))
				continue;
			long tgt64 = ids.i64Data[i];
			int ti = (int) tgt64;
			if (tgt64 < 0L || ti < 0 || ti >= dstLen) {
				ws.status = IMPULSE_VM_ERR_OUT_OF_BOUNDS;
				return;
			}
			if (subop == 2) {
				double prev = dstVal[ti] ? dstArr[ti] : 0.0;
				dstArr[ti] = prev + v;
				dstVal[ti] = true;
			} else if (subop == 3) {
				dstArr[ti] = dstVal[ti] ? ieeeMinF64(dstArr[ti], v) : v;
				dstVal[ti] = true;
			} else {
				dstArr[ti] = dstVal[ti] ? ieeeMaxF64(dstArr[ti], v) : v;
				dstVal[ti] = true;
			}
		}
		ws.pc++;
	}

	private static void execMorselBodyInst(MorselStreamSession sess, int morselLen, long w) {
		ImpulseWorkspace ws = sess.ws;
		ImpulseInterpreter.SnapshotBinding bind = sess.bind;
		ImpulseSnapshotView view = sess.view;
		MorselAccSlot[] acc = sess.acc;
		long[] accRCnt = sess.accRCnt;
		ImpulseVector[] morselSpills = sess.morselSpills;
		int[] maskScratch = sess.maskScratch;

		int op = (int) (w & 0xFFL);
		int subop = (int) ((w >>> 8) & 0xFL);
		int flags = (int) ((w >>> 12) & 0xFL);
		int s1 = (int) ((w >>> 16) & 0xFL);
		int dst = (int) ((w >>> 20) & 0xFL);
		int s3 = (int) ((w >>> 24) & 0xFL);
		int s2 = (int) ((w >>> 28) & 0xFL);
		int imm32 = (int) (w >>> 32);
		int imm16Lo = imm32 & 0xFFFF;
		int imm16Hi = (imm32 >>> 16) & 0xFFFF;
		boolean masked = (flags & FLAG_MASKED_S3) != 0;
		boolean scalar = (flags & FLAG_SCALAR_RHS) != 0;

		boolean useMask = false;
		int maskCnt = 0;
		if (masked) {
			ImpulseFrontier fm = getF1Bit(ws, s3);
			if (fm == null)
				return;
			if (fm.tier != ImpulseFrontier.TIER_ALL_SPAN) {
				useMask = true;
				maskCnt = fm.toSortedArrayInto(maskScratch);
			}
		}

		switch (op) {
			case OP_NOP -> ws.pc++;
			case OP_SPILL -> {
				if (subop != 2 || imm16Lo < 0 || imm16Lo >= 16) {
					ws.status = IMPULSE_VM_ERR_STACK_OVERFLOW;
					return;
				}
				morselSpills[imm16Lo] = detachMorselScratch(ws, sess, ws.vVectors[s1]);
				ws.pc++;
			}
			case OP_RELOAD -> {
				if (subop != 2 || imm16Lo < 0 || imm16Lo >= 16) {
					ws.status = IMPULSE_VM_ERR_STACK_OVERFLOW;
					return;
				}
				if (morselSpills[imm16Lo] == null) {
					ws.status = IMPULSE_VM_ERR_TYPE_MISMATCH;
					return;
				}
				ws.vVectors[dst] = morselSpills[imm16Lo];
				ws.pc++;
			}
			case OP_JMP -> ws.pc += imm32;
			case OP_JCC -> {
				boolean take = switch (subop) {
					case 6 -> ws.isRValid(s1) && ws.rRegs[s1] != 0L;
					case 7 -> !ws.isRValid(s1) || ws.rRegs[s1] == 0L;
					case 8 -> !ws.isFInitialized(s1) || ws.fRegs[s1].isEmpty();
					case 9 -> ws.isFInitialized(s1) && !ws.fRegs[s1].isEmpty();
					default -> false;
				};
				ws.pc = take ? (ws.pc + imm32) : (ws.pc + 1);
			}
			case OP_MOV -> {
				if (subop == 1) {
					if (!ws.isFInitialized(s1)) {
						ws.status = IMPULSE_VM_ERR_TYPE_MISMATCH;
						return;
					}
					ws.fRegs[dst].copyFrom(ws.fRegs[s1]);
					ws.setFInitialized(dst, true);
					ws.pc++;
				} else if (subop == 2) {
					if (ws.vVectors[s1] == null) {
						ws.status = IMPULSE_VM_ERR_TYPE_MISMATCH;
						return;
					}
					ws.vVectors[dst] = detachMorselScratch(ws, sess, ws.vVectors[s1]);
					ws.pc++;
				} else {
					ws.status = IMPULSE_VM_ERR_INVALID_OPCODE;
				}
			}
			case OP_SWAP -> {
				if (subop == 1) {
					boolean id = ws.isFInitialized(dst), is = ws.isFInitialized(s1);
					ImpulseFrontier t = ws.fRegs[dst];
					ws.fRegs[dst] = ws.fRegs[s1];
					ws.fRegs[s1] = t;
					ws.setFInitialized(dst, is);
					ws.setFInitialized(s1, id);
					ws.pc++;
				} else if (subop == 2) {
					ImpulseVector vd = detachMorselScratch(ws, sess, ws.vVectors[dst]);
					ImpulseVector vs = detachMorselScratch(ws, sess, ws.vVectors[s1]);
					ws.vVectors[dst] = vs;
					ws.vVectors[s1] = vd;
					ws.pc++;
				} else {
					ws.status = IMPULSE_VM_ERR_INVALID_OPCODE;
				}
			}
			case OP_SET_OP -> {
				ImpulseFrontier fa = getF1Bit(ws, s1);
				ImpulseFrontier fb = getF1Bit(ws, s2);
				if (fa == null || fb == null)
					return;
				int words = Math.max(1, (morselLen + 63) >>> 6);
				long[] ba = ws.arena.allocLongZeroed(words);
				long[] bb = ws.arena.allocLongZeroed(words);
				long[] out = ws.arena.allocLongZeroed(words);
				int na = fa.toSortedArrayInto(maskScratch);
				for (int i = 0; i < na; i++) {
					int u = maskScratch[i];
					if (u >= 0 && u < morselLen)
						ba[u >>> 6] |= (1L << u);
				}
				int nb = fb.toSortedArrayInto(maskScratch);
				for (int i = 0; i < nb; i++) {
					int u = maskScratch[i];
					if (u >= 0 && u < morselLen)
						bb[u >>> 6] |= (1L << u);
				}
				int card = 0;
				for (int wi = 0; wi < words; wi++) {
					long v = switch (subop) {
						case 0 -> ba[wi] | bb[wi];
						case 1 -> ba[wi] & bb[wi];
						case 2 -> ba[wi] & ~bb[wi];
						case 3 -> ba[wi] ^ bb[wi];
						default -> 0L;
					};
					out[wi] = v;
					card += Long.bitCount(v);
				}
				ws.fRegs[dst].initFromDenseBits(0xFFFF, morselLen, out, words, card, ImpulseGeometry.P0_DEFAULT, true);
				ws.setFInitialized(dst, true);
				ws.pc++;
			}
			case OP_SET_COMPLEMENT -> {
				ImpulseFrontier fa = getF1Bit(ws, s1);
				if (fa == null)
					return;
				int words = Math.max(1, (morselLen + 63) >>> 6);
				long[] ba = ws.arena.allocLongZeroed(words);
				int na = fa.toSortedArrayInto(maskScratch);
				for (int i = 0; i < na; i++) {
					int u = maskScratch[i];
					if (u >= 0 && u < morselLen)
						ba[u >>> 6] |= (1L << u);
				}
				int card = 0;
				for (int wi = 0; wi < words; wi++) {
					long v = ~ba[wi];
					if (wi == words - 1 && (morselLen & 63) != 0) {
						v &= (1L << (morselLen & 63)) - 1L;
					} else if (morselLen == 0) {
						v = 0L;
					}
					ba[wi] = v;
					card += Long.bitCount(v);
				}
				ws.fRegs[dst].initFromDenseBits(0xFFFF, morselLen, ba, words, card, ImpulseGeometry.P0_DEFAULT, true);
				ws.setFInitialized(dst, true);
				ws.pc++;
			}
			case OP_GATHER_NODE_ATTR, OP_GATHER_EDGE_ATTR -> {
				execMorselGatherAttr(ws, bind, view, sess, op, dst, s1, imm16Lo, imm16Hi, morselLen, useMask,
						maskScratch, maskCnt, w);
			}
			case OP_COALESCE -> {
				ImpulseVector lhs = ws.vVectors[s1];
				if (lhs == null) {
					ws.status = IMPULSE_VM_ERR_TYPE_MISMATCH;
					return;
				}
				int words = Math.max(1, (morselLen + 63) >>> 6);
				long[] vBits = ws.arena.allocLongZeroed(words);
				int iterCnt = useMask ? maskCnt : morselLen;
				if (lhs.elemTag == ImpulseVector.TAG_F64) {
					double[] out = ws.arena.allocDoubleZeroed(morselLen);
					ImpulseVector rv = scalar ? null : ws.vVectors[s2];
					boolean rScOk = scalar && ws.isRValid(s2) && !Double.isNaN(Double.longBitsToDouble(ws.rRegs[s2]));
					double rSc = rScOk ? Double.longBitsToDouble(ws.rRegs[s2]) : 0.0;
					for (int k = 0; k < iterCnt; k++) {
						int i = useMask ? maskScratch[k] : k;
						if (i >= morselLen)
							continue;
						if (i < lhs.length && lhs.isValidAt(i)) {
							out[i] = lhs.readF64(i);
							vBits[i >>> 6] |= (1L << (i & 63));
						} else if (scalar) {
							if (rScOk) {
								out[i] = rSc;
								vBits[i >>> 6] |= (1L << (i & 63));
							}
						} else if (rv != null && rv.elemTag == ImpulseVector.TAG_F64 && i < rv.length
								&& rv.isValidAt(i)) {
							out[i] = rv.readF64(i);
							vBits[i >>> 6] |= (1L << (i & 63));
						}
					}
					ws.vVectors[dst] = ws.arena.allocF64(out, morselLen, vBits);
					ws.pc++;
				} else if (lhs.elemTag == ImpulseVector.TAG_I64 || lhs.elemTag == ImpulseVector.TAG_U64) {
					long[] out = ws.arena.allocLongZeroed(morselLen);
					ImpulseVector rv = scalar ? null : ws.vVectors[s2];
					for (int k = 0; k < iterCnt; k++) {
						int i = useMask ? maskScratch[k] : k;
						if (i >= morselLen)
							continue;
						if (i < lhs.length && lhs.isValidAt(i)) {
							out[i] = lhs.i64Data[i];
							vBits[i >>> 6] |= (1L << (i & 63));
						} else if (scalar) {
							if (ws.isRValid(s2)) {
								out[i] = ws.rRegs[s2];
								vBits[i >>> 6] |= (1L << (i & 63));
							}
						} else if (rv != null && rv.elemTag == lhs.elemTag && i < rv.length && rv.isValidAt(i)) {
							out[i] = rv.i64Data[i];
							vBits[i >>> 6] |= (1L << (i & 63));
						}
					}
					ws.vVectors[dst] = (lhs.elemTag == ImpulseVector.TAG_I64)
							? ws.arena.allocI64(out, morselLen, vBits)
							: ws.arena.allocU64(out, morselLen, vBits);
					ws.pc++;
				} else {
					ws.status = IMPULSE_VM_ERR_TYPE_MISMATCH;
				}
			}
			case OP_VEC_MATH_ARITH -> {
				ImpulseVector lhs = ws.vVectors[s1];
				if (lhs == null || lhs.elemTag != ImpulseVector.TAG_F64) {
					ws.status = IMPULSE_VM_ERR_TYPE_MISMATCH;
					return;
				}
				int words = Math.max(1, (morselLen + 63) >>> 6);
				boolean reuseDst = (dst >= 8 && dst < 16);
				double[] out = reuseDst ? sess.scratchVecF64[dst - 8].f64Data : ws.arena.allocDoubleZeroed(morselLen);
				long[] vBits = sess.tmpVBits;
				ImpulseVector rv = scalar ? null : ws.vVectors[s2];
				boolean rScOk = scalar && ws.isRValid(s2) && !Double.isNaN(Double.longBitsToDouble(ws.rRegs[s2]));
				double rSc = rScOk ? Double.longBitsToDouble(ws.rRegs[s2]) : 0.0;
				if (!useMask && lhs.f64Data != null && lhs.length >= morselLen
						&& (subop <= 3 || subop == 8 || subop == 9 || subop == 10)
						&& (subop >= 8 || scalar || (rv != null && rv.elemTag == ImpulseVector.TAG_F64
								&& rv.f64Data != null && rv.length >= morselLen))) {
					if (subop >= 8) {
						ImpulseSimdKernels.f64ArithUnaryValid(subop, lhs.f64Data, lhs.validBits, out, vBits, morselLen);
					} else if (scalar) {
						if (rScOk) {
							ImpulseSimdKernels.f64ArithScalarValid(subop, lhs.f64Data, rSc, lhs.validBits, out, vBits,
									morselLen);
						} else {
							Arrays.fill(vBits, 0, words, 0L);
						}
					} else {
						ImpulseSimdKernels.f64ArithVecValid(subop, lhs.f64Data, rv.f64Data, lhs.validBits, rv.validBits,
								out, vBits, morselLen);
					}
				} else {
					Arrays.fill(vBits, 0, words, 0L);
					int iterCnt = useMask ? maskCnt : morselLen;
					for (int k = 0; k < iterCnt; k++) {
						int i = useMask ? maskScratch[k] : k;
						if (i >= morselLen || i >= lhs.length || !lhs.isValidAt(i))
							continue;
						double x = lhs.readF64(i);
						double r;
						if (subop == 8)
							r = -x;
						else if (subop == 9)
							r = Math.abs(x);
						else if (subop == 10) {
							if (x < 0.0)
								continue;
							r = Math.sqrt(x);
						} else {
							boolean hasY = scalar
									? rScOk
									: (rv != null && rv.elemTag == ImpulseVector.TAG_F64 && i < rv.length
											&& rv.isValidAt(i));
							if (!hasY)
								continue;
							double y = scalar ? rSc : rv.readF64(i);
							r = switch (subop) {
								case 0 -> x + y;
								case 1 -> x - y;
								case 2 -> x * y;
								case 3 -> (y == 0.0) ? Double.NaN : (x / y);
								case 6 -> ieeeMinF64(x, y);
								case 7 -> ieeeMaxF64(x, y);
								default -> Double.NaN;
							};
						}
						if (!Double.isNaN(r)) {
							out[i] = r;
							vBits[i >>> 6] |= (1L << (i & 63));
						}
					}
				}
				if (reuseDst) {
					ImpulseVector sv = sess.scratchVecF64[dst - 8];
					System.arraycopy(vBits, 0, sv.validBits, 0, words);
					sv.length = morselLen;
					ws.vVectors[dst] = sv;
				} else {
					long[] vb = ws.arena.allocLong(words);
					System.arraycopy(vBits, 0, vb, 0, words);
					ws.vVectors[dst] = ws.arena.allocF64(out, morselLen, vb);
				}
				ws.pc++;
			}
			case OP_VEC_CMP -> {
				ImpulseVector lhs = ws.vVectors[s1];
				if (lhs != null && (lhs.elemTag == ImpulseVector.TAG_I64 || lhs.elemTag == ImpulseVector.TAG_U64)) {
					ImpulsePillar4Ops.step(ws, bind, w);
					return;
				}
				if (lhs == null || lhs.elemTag != ImpulseVector.TAG_F64) {
					ws.status = IMPULSE_VM_ERR_TYPE_MISMATCH;
					return;
				}
				int words = Math.max(1, (morselLen + 63) >>> 6);
				boolean reuseDst = (dst >= 8 && dst < 16);
				long[] valid = sess.tmpVBits;
				long[] data = reuseDst ? sess.scratchVecBool[dst - 8].boolDataBits : ws.arena.allocLongZeroed(words);
				ImpulseVector rv = scalar ? null : ws.vVectors[s2];
				boolean rScOk = scalar && ws.isRValid(s2);
				double rSc = rScOk ? Double.longBitsToDouble(ws.rRegs[s2]) : Double.NaN;
				if (!useMask && subop <= 5 && lhs.f64Data != null && lhs.length >= morselLen && (scalar || (rv != null
						&& rv.elemTag == ImpulseVector.TAG_F64 && rv.f64Data != null && rv.length >= morselLen))) {
					ImpulseSimdKernels.f64CmpWords(subop, lhs.f64Data, rv != null ? rv.f64Data : null, scalar, rSc,
							rScOk, lhs.validBits, rv != null ? rv.validBits : null, valid, data, morselLen);
				} else {
					Arrays.fill(valid, 0, words, 0L);
					Arrays.fill(data, 0, words, 0L);
					int iterCnt = useMask ? maskCnt : morselLen;
					for (int k = 0; k < iterCnt; k++) {
						int i = useMask ? maskScratch[k] : k;
						if (i >= morselLen || i >= lhs.length || !lhs.isValidAt(i))
							continue;
						boolean hasY = scalar
								? rScOk
								: (rv != null && rv.elemTag == ImpulseVector.TAG_F64 && i < rv.length
										&& rv.isValidAt(i));
						if (!hasY)
							continue;
						double x = lhs.readF64(i);
						double y = scalar ? rSc : rv.readF64(i);
						if (Double.isNaN(x) || Double.isNaN(y))
							continue;
						boolean res = switch (subop) {
							case 0 -> x == y;
							case 1 -> x != y;
							case 2 -> x < y;
							case 3 -> x <= y;
							case 4 -> x > y;
							case 5 -> x >= y;
							default -> false;
						};
						long bit = 1L << (i & 63);
						valid[i >>> 6] |= bit;
						if (res)
							data[i >>> 6] |= bit;
					}
				}
				if (reuseDst) {
					ImpulseVector sv = sess.scratchVecBool[dst - 8];
					System.arraycopy(valid, 0, sv.validBits, 0, words);
					sv.length = morselLen;
					ws.vVectors[dst] = sv;
				} else {
					long[] vb = ws.arena.allocLong(words);
					System.arraycopy(valid, 0, vb, 0, words);
					ws.vVectors[dst] = ws.arena.allocBool3vl(morselLen, vb, data);
				}
				ws.pc++;
			}
			case OP_SET_CONVERT -> {
				if (subop == 2) { // .b2f
					ImpulseVector bv = ws.vVectors[s1];
					if (bv == null || bv.elemTag != ImpulseVector.TAG_BOOL_3VL) {
						ws.status = IMPULSE_VM_ERR_TYPE_MISMATCH;
						return;
					}
					int cnt = ImpulseSimdKernels.b2fExtractWords(bv.validBits, bv.boolDataBits, bv.length, maskScratch);
					ws.fRegs[dst].initFromValidatedIds(0xFFFF, morselLen, maskScratch, cnt, ImpulseGeometry.P0_DEFAULT,
							true);
					ws.setFInitialized(dst, true);
					ws.pc++;
				} else {
					ws.status = IMPULSE_VM_ERR_INVALID_OPCODE;
				}
			}
			case OP_MORSEL_COMMIT -> {
				int commitCnt;
				int[] commitIds;
				if (masked) {
					if (useMask) {
						commitIds = maskScratch;
						commitCnt = maskCnt;
					} else {
						commitIds = sess.mf0Ids;
						commitCnt = morselLen;
					}
				} else if (ws.isFInitialized(8) && !ws.fRegs[8].multiLane) {
					commitIds = maskScratch;
					commitCnt = ws.fRegs[8].toSortedArrayInto(maskScratch);
				} else {
					commitIds = maskScratch;
					commitCnt = 0;
				}
				switch (subop) {
					case 0 -> { // .yield_frontier
						ImpulseVector ids = ws.vVectors[s1];
						if (ids == null || ids.elemTag != ImpulseVector.TAG_U64) {
							ws.status = IMPULSE_VM_ERR_TYPE_MISMATCH;
							return;
						}
						ImpulseFrontier af = acc[dst].f;
						int dcard = af.domainCard;
						for (int k = 0; k < commitCnt; k++) {
							int i = commitIds[k];
							if (ids.isValidAt(i)) {
								long tgt64 = ids.i64Data[i];
								if (tgt64 >= 0L && tgt64 < dcard) {
									af.add((int) tgt64);
								} else {
									acc[dst].addFOverflow(ws, (int) tgt64);
								}
							}
						}
						ws.pc++;
					}
					case 1 -> { // .yield_lane_or
						ImpulseVector ids = ws.vVectors[s1];
						ImpulseVector lms = scalar ? null : ws.vVectors[s2];
						if (ids == null || ids.elemTag != ImpulseVector.TAG_U64 || (!scalar && (lms == null
								|| (lms.elemTag != ImpulseVector.TAG_U64 && lms.elemTag != ImpulseVector.TAG_I64)))) {
							ws.status = IMPULSE_VM_ERR_TYPE_MISMATCH;
							return;
						}
						boolean rOk = scalar && ws.isRValid(s2);
						long rVal = rOk ? ws.rRegs[s2] : 0L;
						MorselAccSlot slot = acc[dst];
						long[] dense = slot.mlDense;
						int mdom = sess.committedMlDom[dst];
						int dlen = (dense != null && mdom >= 0 && mdom < view.domainCards.length)
								? (int) view.domainCards[mdom]
								: 0;
						if (dense != null && !scalar && commitIds == null && ids.validBits == null
								&& lms.validBits == null && ids.length >= commitCnt && lms.length >= commitCnt) {
							long[] idArr = ids.i64Data;
							long[] lmArr = lms.i64Data;
							for (int i = 0; i < commitCnt; i++) {
								long lm = lmArr[i];
								if (lm != 0L) {
									long tgt = idArr[i];
									if (tgt >= 0L && tgt < dlen) {
										dense[(int) tgt] |= lm;
									} else {
										slot.addMlSparse(ws, tgt, lm);
									}
								}
							}
						} else {
							for (int k = 0; k < commitCnt; k++) {
								int i = (commitIds != null) ? commitIds[k] : k;
								if (!ids.isValidAt(i))
									continue;
								boolean hasLm = scalar ? rOk : lms.isValidAt(i);
								if (!hasLm)
									continue;
								long lm = scalar ? rVal : lms.i64Data[i];
								if (lm != 0L) {
									long tgt = ids.i64Data[i];
									if (dense != null && tgt >= 0L && tgt < dlen) {
										dense[(int) tgt] |= lm;
									} else {
										slot.addMlSparse(ws, tgt, lm);
									}
								}
							}
						}
						ws.pc++;
					}
					case 2, 3, 4 -> { // .scatter_add / min / max
						execMorselScatterF64(ws, sess, subop, dst, s1, s2, scalar, commitIds, commitCnt);
					}
					case 5, 6, 7 -> { // .scatter_min_src / argmin / argmax
						ImpulseVector ids = ws.vVectors[s1];
						MorselAccSlot slot = acc[dst];
						if (ids == null || ids.elemTag != ImpulseVector.TAG_U64 || slot.vU64 == null) {
							ws.status = IMPULSE_VM_ERR_TYPE_MISMATCH;
							return;
						}
						ImpulseVector vals = scalar ? null : ws.vVectors[s2];
						long[] dstArr = slot.vU64;
						boolean[] dstVal = slot.vU64Valid;
						int dstLen = slot.vU64Len;
						for (int k = 0; k < commitCnt; k++) {
							int i = commitIds[k];
							if (!ids.isValidAt(i))
								continue;
							boolean hasV = scalar
									? ws.isRValid(s2)
									: (vals != null && (vals.elemTag == ImpulseVector.TAG_U64
											|| vals.elemTag == ImpulseVector.TAG_I64) && vals.isValidAt(i));
							if (!hasV)
								continue;
							long v = scalar ? ws.rRegs[s2] : vals.i64Data[i];
							long tgt64 = ids.i64Data[i];
							int ti = (int) tgt64;
							if (tgt64 < 0L || ti < 0 || ti >= dstLen) {
								ws.status = IMPULSE_VM_ERR_OUT_OF_BOUNDS;
								return;
							}
							if (!dstVal[ti]) {
								dstArr[ti] = v;
								dstVal[ti] = true;
							} else if (subop == 5 || subop == 6) {
								if (Long.compareUnsigned(v, dstArr[ti]) < 0)
									dstArr[ti] = v;
							} else {
								if (Long.compareUnsigned(v, dstArr[ti]) > 0)
									dstArr[ti] = v;
							}
						}
						ws.pc++;
					}
					case 8 -> { // .count_add_r
						accRCnt[dst] += commitCnt;
						ws.pc++;
					}
					case 9 -> { // .scatter_add_chk
						ImpulseVector ids = ws.vVectors[s1];
						MorselAccSlot slot = acc[dst];
						long[] dstArr = slot.vI64;
						ImpulseVector vals = scalar ? null : ws.vVectors[s2];
						boolean s2Ok = scalar || (vals != null && vals.elemTag == ImpulseVector.TAG_I64);
						if (ids == null || ids.elemTag != ImpulseVector.TAG_U64 || dstArr == null || !s2Ok) {
							ws.status = IMPULSE_VM_ERR_TYPE_MISMATCH;
							return;
						}
						boolean[] dstVal = slot.vI64Valid;
						int dstLen = slot.vI64Len;
						boolean rValid = scalar && ws.isRValid(s2);
						long rVal = rValid ? ws.rRegs[s2] : 0L;
						for (int k = 0; k < commitCnt; k++) {
							int i = commitIds[k];
							if (!ids.isValidAt(i))
								continue;
							if (scalar ? !rValid : !vals.isValidAt(i))
								continue;
							long v = scalar ? rVal : vals.i64Data[i];
							long tgt64 = ids.i64Data[i];
							if (tgt64 < 0L || tgt64 >= dstLen) {
								ws.status = IMPULSE_VM_ERR_OUT_OF_BOUNDS;
								return;
							}
							int ti = (int) tgt64;
							long prev = (dstVal == null || dstVal[ti]) ? dstArr[ti] : 0L;
							long sum = prev + v;
							if (((prev ^ sum) & (v ^ sum)) < 0L) {
								ws.status = IMPULSE_VM_ERR_ARITHMETIC_OVERFLOW;
								return;
							}
							dstArr[ti] = sum;
							if (dstVal != null)
								dstVal[ti] = true;
						}
						ws.pc++;
					}
					default -> ws.status = IMPULSE_VM_ERR_INVALID_OPCODE;
				}
			}
			case OP_GATHER_VEC, OP_VEC_3VL_OP, OP_VEC_STR_PRED, OP_VEC_MATH_EXP_LOG, OP_VEC_MATH_TRIG_HYP,
					OP_VEC_MATH_ACT, OP_VEC_INT_BITWISE, OP_VEC_TERNARY, OP_VEC_BLEND, OP_VEC_DECIMAL_ALU,
					OP_VEC_POINT -> {
				ImpulsePillar4Ops.step(ws, bind, w);
			}
			case OP_VEC_LUT2D -> {
				ImpulsePillar4Ops.execVecLut2d(ws, sess.program, w);
			}
			case OP_VECTOR_RERANK -> {
				ImpulsePillar5Ops.step(ws, bind, w);
			}
			default -> ws.status = IMPULSE_VM_ERR_INVALID_OPCODE;
		}
	}

	private static ImpulseVector detachMorselScratch(ImpulseWorkspace ws, MorselStreamSession sess, ImpulseVector v) {
		if (v == null) {
			return null;
		}
		boolean isPooled = false;
		for (int i = 0; i < 8; i++) {
			if (v == sess.scratchVecF64[i] || v == sess.scratchVecI64[i] || v == sess.scratchVecU64[i]
					|| v == sess.scratchVecBool[i]) {
				isPooled = true;
				break;
			}
		}
		if (!isPooled) {
			return v;
		}
		int len = v.length;
		int words = Math.max(1, (len + 63) >>> 6);
		long[] vb = ws.arena.allocLong(words);
		System.arraycopy(v.validBits, 0, vb, 0, words);
		return switch (v.elemTag) {
			case ImpulseVector.TAG_F64 -> {
				double[] d = ws.arena.allocDouble(len);
				if (v.f64Data != null) {
					System.arraycopy(v.f64Data, 0, d, 0, len);
				} else {
					for (int i = 0; i < len; i++) {
						d[i] = v.readF64(i);
					}
				}
				yield ws.arena.allocF64(d, len, vb);
			}
			case ImpulseVector.TAG_I64 -> {
				long[] d = ws.arena.allocLong(len);
				System.arraycopy(v.i64Data, 0, d, 0, len);
				yield ws.arena.allocI64(d, len, vb);
			}
			case ImpulseVector.TAG_U64 -> {
				long[] d = ws.arena.allocLong(len);
				System.arraycopy(v.i64Data, 0, d, 0, len);
				yield ws.arena.allocU64(d, len, vb);
			}
			case ImpulseVector.TAG_BOOL_3VL -> {
				long[] b = ws.arena.allocLong(words);
				System.arraycopy(v.boolDataBits, 0, b, 0, words);
				yield ws.arena.allocBool3vl(len, vb, b);
			}
			default -> v;
		};
	}

	// --- 0x39 OP_SAMPLE_NEIGHBORS ---
	private static void execZeroAllocGatherEdgeAttr(ImpulseWorkspace ws, ImpulseSnapshotView view, int relId,
			int attrIdx, int s1, int dst, ImpulseVector vGather, long[] allValid, int len, int curWords) {
		ImpulseVector idxV = ws.vVectors[s1];
		if (idxV == null || idxV.elemTag != ImpulseVector.TAG_U64) {
			ws.status = IMPULSE_VM_ERR_TYPE_MISMATCH;
			return;
		}
		if (idxV.length < len) {
			ws.status = IMPULSE_VM_ERR_OUT_OF_BOUNDS;
			return;
		}
		if (relId >= view.relations.length || view.relations[relId] == null) {
			ws.status = IMPULSE_VM_ERR_OUT_OF_BOUNDS;
			return;
		}
		ImpulseSnapshotView.RelView gr = view.relations[relId];
		ImpulseVector col = gr.edgeAttrs.get(attrIdx);
		ImpulseSnapshotView.OffHeapAttrColumn offCol = (col == null) ? gr.offHeapEdgeAttrs.get(attrIdx) : null;
		if (col == null && offCol == null) {
			ws.status = IMPULSE_VM_ERR_OUT_OF_BOUNDS;
			return;
		}
		long[] scratchValid = vGather.validBits;
		long[] idxData = idxV.i64Data;
		int colLen = (col != null) ? col.length : offCol.count();
		if (offCol != null && !offCol.nullable() && (idxV.validBits == null || idxV.validBits == allValid)) {
			int base = offCol.typeCode() & 0x7F;
			OffHeapSlice seg = offCol.dataSeg();
			Arrays.fill(scratchValid, 0, curWords, -1L);
			if ((len & 63) != 0)
				scratchValid[curWords - 1] = (1L << (len & 63)) - 1L;
			if (base == 6 || base == 7 || base == 10) {
				boolean ok = (base == 6)
						? gatherEdgeOffHeapF32(seg, idxData, colLen, len, vGather.f64Data, scratchValid)
						: gatherEdgeOffHeapF64(seg, idxData, colLen, len, vGather.f64Data, scratchValid);
				if (!ok) {
					ws.status = IMPULSE_VM_ERR_OUT_OF_BOUNDS;
					return;
				}
				vGather.elemTag = ImpulseVector.TAG_F64;
				vGather.length = len;
				ws.vVectors[dst] = vGather;
				return;
			} else if ((base >= 1 && base <= 4) || base == 8 || base == 9 || base == 21) {
				boolean ok = switch (base) {
					case 1 -> gatherEdgeOffHeapI8(seg, idxData, colLen, len, vGather.i64Data);
					case 2 -> gatherEdgeOffHeapI16(seg, idxData, colLen, len, vGather.i64Data);
					case 3 -> gatherEdgeOffHeapI32(seg, idxData, colLen, len, vGather.i64Data);
					default -> gatherEdgeOffHeapI64(seg, idxData, colLen, len, vGather.i64Data);
				};
				if (!ok) {
					ws.status = IMPULSE_VM_ERR_OUT_OF_BOUNDS;
					return;
				}
				vGather.elemTag = (base <= 4 || base == 21) ? ImpulseVector.TAG_I64 : ImpulseVector.TAG_U64;
				vGather.length = len;
				ws.vVectors[dst] = vGather;
				return;
			}
		}
		Arrays.fill(scratchValid, 0, curWords, 0L);
		int tag = (col != null) ? col.elemTag : offCol.elemTag();
		if (tag == ImpulseVector.TAG_F64) {
			double[] scratchF64 = vGather.f64Data;
			for (int i = 0; i < len; i++) {
				if (!idxV.isValidAt(i))
					continue;
				long e64 = idxData[i];
				if (e64 < 0L || e64 >= colLen) {
					ws.status = IMPULSE_VM_ERR_OUT_OF_BOUNDS;
					return;
				}
				int e = (int) e64;
				boolean ok = (col != null) ? col.isValidAt(e) : offCol.isValidAt(e);
				if (ok) {
					scratchF64[i] = (col != null) ? col.readF64(e) : offCol.readF64(e);
					scratchValid[i >>> 6] |= (1L << (i & 63));
				}
			}
			vGather.elemTag = ImpulseVector.TAG_F64;
		} else if (tag == ImpulseVector.TAG_I64 || tag == ImpulseVector.TAG_U64) {
			long[] scratchI64 = vGather.i64Data;
			for (int i = 0; i < len; i++) {
				if (!idxV.isValidAt(i))
					continue;
				long e64 = idxData[i];
				if (e64 < 0L || e64 >= colLen) {
					ws.status = IMPULSE_VM_ERR_OUT_OF_BOUNDS;
					return;
				}
				int e = (int) e64;
				boolean ok = (col != null) ? col.isValidAt(e) : offCol.isValidAt(e);
				if (ok) {
					scratchI64[i] = (col != null) ? col.i64Data[e] : offCol.readI64(e);
					scratchValid[i >>> 6] |= (1L << (i & 63));
				}
			}
			vGather.elemTag = tag;
		} else if (tag == ImpulseVector.TAG_STR) {
			String[] outStr = ws.arena.allocStringZeroed(len);
			for (int i = 0; i < len; i++) {
				if (!idxV.isValidAt(i))
					continue;
				long e64 = idxData[i];
				if (e64 < 0L || e64 >= colLen) {
					ws.status = IMPULSE_VM_ERR_OUT_OF_BOUNDS;
					return;
				}
				int e = (int) e64;
				boolean ok = (col != null) ? col.isValidAt(e) : offCol.isValidAt(e);
				if (ok) {
					outStr[i] = (col != null) ? col.strData[e] : offCol.readString(e);
				}
			}
			ws.vVectors[dst] = ws.arena.allocStr(outStr, len);
			return;
		} else {
			ws.status = IMPULSE_VM_ERR_TYPE_MISMATCH;
			return;
		}
		vGather.length = len;
		ws.vVectors[dst] = vGather;
	}

	private static boolean gatherEdgeOffHeapF64(OffHeapSlice seg, long[] idxData, int colLen, int len,
			double[] scratchF64, long[] scratchValid) {
		for (int i = 0; i < len; i++) {
			long e64 = idxData[i];
			if (e64 < 0L || e64 >= colLen)
				return false;
			double d = seg.getDoubleAtIndexLE(e64);
			if (Double.isNaN(d)) {
				scratchF64[i] = 0.0;
				scratchValid[i >>> 6] &= ~(1L << (i & 63));
			} else {
				scratchF64[i] = d;
			}
		}
		return true;
	}

	private static boolean gatherEdgeOffHeapF32(OffHeapSlice seg, long[] idxData, int colLen, int len,
			double[] scratchF64, long[] scratchValid) {
		for (int i = 0; i < len; i++) {
			long e64 = idxData[i];
			if (e64 < 0L || e64 >= colLen)
				return false;
			float f = seg.getFloatAtIndexLE(e64);
			if (Float.isNaN(f)) {
				scratchF64[i] = 0.0;
				scratchValid[i >>> 6] &= ~(1L << (i & 63));
			} else {
				scratchF64[i] = f;
			}
		}
		return true;
	}

	private static boolean gatherEdgeOffHeapI8(OffHeapSlice seg, long[] idxData, int colLen, int len,
			long[] scratchI64) {
		for (int i = 0; i < len; i++) {
			long e64 = idxData[i];
			if (e64 < 0L || e64 >= colLen)
				return false;
			scratchI64[i] = seg.getByte(e64);
		}
		return true;
	}

	private static boolean gatherEdgeOffHeapI16(OffHeapSlice seg, long[] idxData, int colLen, int len,
			long[] scratchI64) {
		for (int i = 0; i < len; i++) {
			long e64 = idxData[i];
			if (e64 < 0L || e64 >= colLen)
				return false;
			scratchI64[i] = seg.getShortAtIndexLE(e64);
		}
		return true;
	}

	private static boolean gatherEdgeOffHeapI32(OffHeapSlice seg, long[] idxData, int colLen, int len,
			long[] scratchI64) {
		for (int i = 0; i < len; i++) {
			long e64 = idxData[i];
			if (e64 < 0L || e64 >= colLen)
				return false;
			scratchI64[i] = seg.getIntAtIndexLE(e64);
		}
		return true;
	}

	private static boolean gatherEdgeOffHeapI64(OffHeapSlice seg, long[] idxData, int colLen, int len,
			long[] scratchI64) {
		for (int i = 0; i < len; i++) {
			long e64 = idxData[i];
			if (e64 < 0L || e64 >= colLen)
				return false;
			scratchI64[i] = seg.getLongAtIndexLE(e64);
		}
		return true;
	}

	private static void execMorselGatherAttr(ImpulseWorkspace ws, ImpulseInterpreter.SnapshotBinding bind,
			ImpulseSnapshotView view, MorselStreamSession sess, int op, int dst, int s1, int imm16Lo, int imm16Hi,
			int morselLen, boolean useMask, int[] maskScratch, int maskCnt, long w) {
		ImpulseVector idxVec = ws.vVectors[s1];
		if (idxVec == null || idxVec.elemTag != ImpulseVector.TAG_U64) {
			ws.status = IMPULSE_VM_ERR_TYPE_MISMATCH;
			return;
		}
		if (idxVec.length < morselLen) {
			ws.status = IMPULSE_VM_ERR_OUT_OF_BOUNDS;
			return;
		}
		ImpulseVector col;
		ImpulseSnapshotView.OffHeapAttrColumn offCol = null;
		if (op == OP_GATHER_NODE_ATTR) {
			col = view.getNodeAttr(imm16Lo, imm16Hi);
			if (col == null)
				offCol = view.getOffHeapNodeAttr(imm16Lo, imm16Hi);
		} else {
			if (imm16Lo >= view.relations.length || view.relations[imm16Lo] == null) {
				ws.status = IMPULSE_VM_ERR_OUT_OF_BOUNDS;
				return;
			}
			col = view.relations[imm16Lo].edgeAttrs.get(imm16Hi);
			if (col == null)
				offCol = view.relations[imm16Lo].offHeapEdgeAttrs.get(imm16Hi);
		}
		if (col == null && offCol == null) {
			ws.status = IMPULSE_VM_ERR_OUT_OF_BOUNDS;
			return;
		}
		int colLen = (col != null) ? col.length : offCol.count();
		int words = Math.max(1, (morselLen + 63) >>> 6);
		boolean reuseDst = (dst >= 8 && dst < 16) && (dst != s1);

		// Fast single-pass non-nullable unmasked off-heap gather (F32/F64 & I8..U64)
		if (!useMask && offCol != null && !offCol.nullable() && idxVec.validBits == sess.allValid) {
			int base = offCol.typeCode() & 0x7F;
			long[] idxs = idxVec.i64Data;
			OffHeapSlice seg = offCol.dataSeg();
			if (base == 6 || base == 7 || base == 10) {
				double[] out = reuseDst ? sess.scratchVecF64[dst - 8].f64Data : ws.arena.allocDoubleZeroed(morselLen);
				long[] vBits = reuseDst ? sess.scratchVecF64[dst - 8].validBits : ws.arena.allocLong(words);
				Arrays.fill(vBits, 0, words, -1L);
				if ((morselLen & 63) != 0)
					vBits[words - 1] = (1L << (morselLen & 63)) - 1L;
				if (base == 7 || base == 10) {
					for (int i = 0; i < morselLen; i++) {
						long id = idxs[i];
						if (id < 0 || id >= colLen) {
							ws.status = IMPULSE_VM_ERR_OUT_OF_BOUNDS;
							return;
						}
						double d = seg.getDoubleAtIndexLE(id);
						if (Double.isNaN(d)) {
							out[i] = 0.0;
							vBits[i >>> 6] &= ~(1L << (i & 63));
						} else {
							out[i] = d;
						}
					}
				} else {
					for (int i = 0; i < morselLen; i++) {
						long id = idxs[i];
						if (id < 0 || id >= colLen) {
							ws.status = IMPULSE_VM_ERR_OUT_OF_BOUNDS;
							return;
						}
						float f = seg.getFloatAtIndexLE(id);
						if (Float.isNaN(f)) {
							out[i] = 0.0;
							vBits[i >>> 6] &= ~(1L << (i & 63));
						} else {
							out[i] = f;
						}
					}
				}
				if (reuseDst) {
					ImpulseVector sv = sess.scratchVecF64[dst - 8];
					sv.length = morselLen;
					ws.vVectors[dst] = sv;
				} else {
					ws.vVectors[dst] = ws.arena.allocF64(out, morselLen, vBits);
				}
				ws.pc++;
				return;
			} else if ((base >= 1 && base <= 4) || base == 8 || base == 9 || base == 21) {
				long[] out = reuseDst ? sess.scratchVecI64[dst - 8].i64Data : ws.arena.allocLongZeroed(morselLen);
				long[] vBits = reuseDst ? sess.scratchVecI64[dst - 8].validBits : ws.arena.allocLong(words);
				Arrays.fill(vBits, 0, words, -1L);
				if ((morselLen & 63) != 0)
					vBits[words - 1] = (1L << (morselLen & 63)) - 1L;
				switch (base) {
					case 1 -> {
						for (int i = 0; i < morselLen; i++) {
							long id = idxs[i];
							if (id < 0 || id >= colLen) {
								ws.status = IMPULSE_VM_ERR_OUT_OF_BOUNDS;
								return;
							}
							out[i] = seg.getByte(id);
						}
					}
					case 2 -> {
						for (int i = 0; i < morselLen; i++) {
							long id = idxs[i];
							if (id < 0 || id >= colLen) {
								ws.status = IMPULSE_VM_ERR_OUT_OF_BOUNDS;
								return;
							}
							out[i] = seg.getShortAtIndexLE(id);
						}
					}
					case 3 -> {
						for (int i = 0; i < morselLen; i++) {
							long id = idxs[i];
							if (id < 0 || id >= colLen) {
								ws.status = IMPULSE_VM_ERR_OUT_OF_BOUNDS;
								return;
							}
							out[i] = seg.getIntAtIndexLE(id);
						}
					}
					default -> {
						for (int i = 0; i < morselLen; i++) {
							long id = idxs[i];
							if (id < 0 || id >= colLen) {
								ws.status = IMPULSE_VM_ERR_OUT_OF_BOUNDS;
								return;
							}
							out[i] = seg.getLongAtIndexLE(id);
						}
					}
				}
				if (reuseDst) {
					ImpulseVector sv = (base <= 4 || base == 21)
							? sess.scratchVecI64[dst - 8]
							: sess.scratchVecU64[dst - 8];
					sv.length = morselLen;
					ws.vVectors[dst] = sv;
				} else {
					ws.vVectors[dst] = (base <= 4 || base == 21)
							? ws.arena.allocI64(out, morselLen, vBits)
							: ws.arena.allocU64(out, morselLen, vBits);
				}
				ws.pc++;
				return;
			}
		}

		if (useMask) {
			for (int k = 0; k < maskCnt; k++) {
				int i = maskScratch[k];
				if (i < morselLen && idxVec.isValidAt(i)) {
					long id = idxVec.i64Data[i];
					if (id < 0 || id >= colLen) {
						ws.status = IMPULSE_VM_ERR_OUT_OF_BOUNDS;
						return;
					}
				}
			}
		} else {
			for (int i = 0; i < morselLen; i++) {
				if (idxVec.isValidAt(i)) {
					long id = idxVec.i64Data[i];
					if (id < 0 || id >= colLen) {
						ws.status = IMPULSE_VM_ERR_OUT_OF_BOUNDS;
						return;
					}
				}
			}
		}
		long[] vBits = reuseDst ? sess.scratchVecF64[dst - 8].validBits : ws.arena.allocLongZeroed(words);
		if (reuseDst)
			Arrays.fill(vBits, 0, words, 0L);
		if (offCol != null) {
			int base = offCol.typeCode() & 0x7F;
			if (base == 6 || base == 7 || base == 10) {
				double[] out = reuseDst ? sess.scratchVecF64[dst - 8].f64Data : ws.arena.allocDoubleZeroed(morselLen);
				if (useMask) {
					for (int k = 0; k < maskCnt; k++) {
						int i = maskScratch[k];
						if (i < morselLen && idxVec.isValidAt(i)) {
							int id = (int) idxVec.i64Data[i];
							if (offCol.isValidAt(id)) {
								out[i] = offCol.readF64(id);
								vBits[i >>> 6] |= (1L << (i & 63));
							}
						}
					}
				} else {
					for (int i = 0; i < morselLen; i++) {
						if (idxVec.isValidAt(i)) {
							int id = (int) idxVec.i64Data[i];
							if (offCol.isValidAt(id)) {
								out[i] = offCol.readF64(id);
								vBits[i >>> 6] |= (1L << (i & 63));
							}
						}
					}
				}
				if (reuseDst) {
					ImpulseVector sv = sess.scratchVecF64[dst - 8];
					sv.length = morselLen;
					ws.vVectors[dst] = sv;
				} else {
					ws.vVectors[dst] = ws.arena.allocF64(out, morselLen, vBits);
				}
			} else if ((base >= 1 && base <= 4) || base == 8 || base == 9 || base == 21) {
				long[] out = reuseDst ? sess.scratchVecI64[dst - 8].i64Data : ws.arena.allocLongZeroed(morselLen);
				if (useMask) {
					for (int k = 0; k < maskCnt; k++) {
						int i = maskScratch[k];
						if (i < morselLen && idxVec.isValidAt(i)) {
							int id = (int) idxVec.i64Data[i];
							if (offCol.isValidAt(id)) {
								out[i] = offCol.readI64(id);
								vBits[i >>> 6] |= (1L << (i & 63));
							}
						}
					}
				} else {
					for (int i = 0; i < morselLen; i++) {
						if (idxVec.isValidAt(i)) {
							int id = (int) idxVec.i64Data[i];
							if (offCol.isValidAt(id)) {
								out[i] = offCol.readI64(id);
								vBits[i >>> 6] |= (1L << (i & 63));
							}
						}
					}
				}
				if (reuseDst) {
					ImpulseVector sv = (base <= 4 || base == 21)
							? sess.scratchVecI64[dst - 8]
							: sess.scratchVecU64[dst - 8];
					sv.length = morselLen;
					ws.vVectors[dst] = sv;
				} else {
					ws.vVectors[dst] = (base <= 4 || base == 21)
							? ws.arena.allocI64(out, morselLen, vBits)
							: ws.arena.allocU64(out, morselLen, vBits);
				}
			} else if (base == 11) {
				ImpulsePillar4Ops.step(ws, bind, w);
				return;
			} else {
				ws.status = IMPULSE_VM_ERR_OUT_OF_BOUNDS;
				return;
			}
		} else if (col.elemTag == ImpulseVector.TAG_F64) {
			double[] out = reuseDst ? sess.scratchVecF64[dst - 8].f64Data : ws.arena.allocDoubleZeroed(morselLen);
			if (useMask) {
				for (int k = 0; k < maskCnt; k++) {
					int i = maskScratch[k];
					if (i < morselLen && idxVec.isValidAt(i)) {
						int id = (int) idxVec.i64Data[i];
						if (col.isValidAt(id)) {
							out[i] = col.readF64(id);
							vBits[i >>> 6] |= (1L << (i & 63));
						}
					}
				}
			} else {
				for (int i = 0; i < morselLen; i++) {
					if (idxVec.isValidAt(i)) {
						int id = (int) idxVec.i64Data[i];
						if (col.isValidAt(id)) {
							out[i] = col.readF64(id);
							vBits[i >>> 6] |= (1L << (i & 63));
						}
					}
				}
			}
			if (reuseDst) {
				ImpulseVector sv = sess.scratchVecF64[dst - 8];
				sv.length = morselLen;
				ws.vVectors[dst] = sv;
			} else {
				ws.vVectors[dst] = ws.arena.allocF64(out, morselLen, vBits);
			}
		} else if (col.elemTag == ImpulseVector.TAG_I64 || col.elemTag == ImpulseVector.TAG_U64) {
			long[] out = reuseDst ? sess.scratchVecI64[dst - 8].i64Data : ws.arena.allocLongZeroed(morselLen);
			if (useMask) {
				for (int k = 0; k < maskCnt; k++) {
					int i = maskScratch[k];
					if (i < morselLen && idxVec.isValidAt(i)) {
						int id = (int) idxVec.i64Data[i];
						if (col.isValidAt(id)) {
							out[i] = col.i64Data[id];
							vBits[i >>> 6] |= (1L << (i & 63));
						}
					}
				}
			} else {
				for (int i = 0; i < morselLen; i++) {
					if (idxVec.isValidAt(i)) {
						int id = (int) idxVec.i64Data[i];
						if (col.isValidAt(id)) {
							out[i] = col.i64Data[id];
							vBits[i >>> 6] |= (1L << (i & 63));
						}
					}
				}
			}
			if (reuseDst) {
				ImpulseVector sv = (col.elemTag == ImpulseVector.TAG_I64)
						? sess.scratchVecI64[dst - 8]
						: sess.scratchVecU64[dst - 8];
				sv.length = morselLen;
				ws.vVectors[dst] = sv;
			} else {
				ws.vVectors[dst] = (col.elemTag == ImpulseVector.TAG_I64)
						? ws.arena.allocI64(out, morselLen, vBits)
						: ws.arena.allocU64(out, morselLen, vBits);
			}
		} else if (col.elemTag == ImpulseVector.TAG_STR) {
			String[] out = ws.arena.allocString(morselLen);
			Arrays.fill(out, 0, morselLen, null);
			if (useMask) {
				for (int k = 0; k < maskCnt; k++) {
					int i = maskScratch[k];
					if (i < morselLen && idxVec.isValidAt(i)) {
						int id = (int) idxVec.i64Data[i];
						if (col.isValidAt(id)) {
							out[i] = col.strData[id];
							vBits[i >>> 6] |= (1L << (i & 63));
						}
					}
				}
			} else {
				for (int i = 0; i < morselLen; i++) {
					if (idxVec.isValidAt(i)) {
						int id = (int) idxVec.i64Data[i];
						if (col.isValidAt(id)) {
							out[i] = col.strData[id];
							vBits[i >>> 6] |= (1L << (i & 63));
						}
					}
				}
			}
			ImpulseVector sv = ws.arena.allocStr(out, morselLen);
			sv.validBits = vBits;
			ws.vVectors[dst] = sv;
		} else {
			ws.status = IMPULSE_VM_ERR_OUT_OF_BOUNDS;
			return;
		}
		ws.pc++;
	}

	private static long splitMixSample(long seed, long u, long j) {
		long z = seed ^ (u * 0x9E3779B97F4A7C15L) ^ (j * 0xBF58476D1CE4E5B9L);
		z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
		z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
		return z ^ (z >>> 31);
	}

	private static void execSampleNeighbors(ImpulseWorkspace ws, ImpulseInterpreter.SnapshotBinding bind, int subop,
			int dst, int s1, int s2, int relId, int k) {
		ImpulseSnapshotView.RelView rel = getRel(bind, ws, relId);
		if (rel == null)
			return;
		if (!ws.isRValid(s2)) {
			ws.status = IMPULSE_VM_ERR_INVALID_OPERAND;
			return;
		}
		long seed = ws.rRegs[s2];
		ImpulseSnapshotView view = bind.view;

		switch (subop) {
			case 0 -> { // .frontier_wor
				ImpulseFrontier fSrc = getF1Bit(ws, s1);
				if (fSrc == null)
					return;
				if (fSrc.domainId != rel.srcDom) {
					ws.status = IMPULSE_VM_ERR_DOMAIN_MISMATCH;
					return;
				}
				if (k <= 0) {
					ws.status = IMPULSE_VM_ERR_INVALID_OPERAND;
					return;
				}
				if (!rel.hasCsrSegments()) {
					ws.status = IMPULSE_VM_ERR_INVALID_OPERAND;
					return;
				}
				int tgtCard = (int) view.domainCards[rel.tgtDom];
				int tgtWords = Math.max(1, (tgtCard + 63) >>> 6);
				long[] outBits = ws.arena.allocLongZeroed(tgtWords);
				int srcCard = fSrc.cardinality();
				int[] srcIds = ws.arena.allocInt(Math.max(1, srcCard));
				int srcLen = fSrc.toSortedArrayInto(srcIds);
				// Epoch-stamped open-addressed hash table for Floyd's algorithm without HashSet
				int htCap = 16;
				while (htCap < k * 2)
					htCap <<= 1;
				int htMask = htCap - 1;
				int[] htKeys = ws.arena.allocInt(htCap);
				int[] htEpoch = ws.arena.allocIntZeroed(htCap);
				int curEpoch = 0;
				for (int si = 0; si < srcLen; si++) {
					int u = srcIds[si];
					int lo = rel.csrRowOffset(u), hi = rel.csrRowOffset(u + 1);
					int deg = hi - lo;
					if (deg <= k) {
						for (int e = lo; e < hi; e++) {
							int v = rel.csrColTarget(e);
							outBits[v >>> 6] |= (1L << v);
						}
					} else {
						curEpoch++;
						if (curEpoch == 0) {
							Arrays.fill(htEpoch, 0, htCap, 0);
							curEpoch = 1;
						}
						for (int t = deg - k; t < deg; t++) {
							long r = splitMixSample(seed, u & 0xFFFFFFFFL, t);
							int p = (int) Long.remainderUnsigned(r, t + 1L);
							int idx = (p * 0x9E3779B9) & htMask;
							boolean found = false;
							while (htEpoch[idx] == curEpoch) {
								if (htKeys[idx] == p) {
									found = true;
									break;
								}
								idx = (idx + 1) & htMask;
							}
							int pick = found ? t : p;
							int ins = (pick * 0x9E3779B9) & htMask;
							while (htEpoch[ins] == curEpoch) {
								if (htKeys[ins] == pick)
									break;
								ins = (ins + 1) & htMask;
							}
							htEpoch[ins] = curEpoch;
							htKeys[ins] = pick;
							int v = rel.csrColTarget(lo + pick);
							outBits[v >>> 6] |= (1L << v);
						}
					}
				}
				int card = 0;
				for (int wi = 0; wi < tgtWords; wi++)
					card += Long.bitCount(outBits[wi]);
				ws.fRegs[dst].initFromDenseBits(rel.tgtDom, tgtCard, outBits, tgtWords, card, ws.geometry, false);
				ws.setFInitialized(dst, true);
				ws.zf = (card == 0);
				ws.pc++;
			}
			case 1 -> { // .vec_wr
				ImpulseVector seeds = ws.vVectors[s1];
				if (seeds == null
						|| (seeds.elemTag != ImpulseVector.TAG_U64 && seeds.elemTag != ImpulseVector.TAG_I64)) {
					ws.status = IMPULSE_VM_ERR_TYPE_MISMATCH;
					return;
				}
				if (k <= 0) {
					ws.status = IMPULSE_VM_ERR_INVALID_OPERAND;
					return;
				}
				if (!rel.hasCsrSegments()) {
					ws.status = IMPULSE_VM_ERR_INVALID_OPERAND;
					return;
				}
				int n = seeds.length;
				long total64 = (long) n * (long) k;
				if (total64 > Integer.MAX_VALUE) {
					ws.status = IMPULSE_VM_ERR_BUFFER_OVERFLOW;
					return;
				}
				int total = (int) total64;
				long[] out = ws.arena.allocLongZeroed(total);
				long[] valid = ws.arena.allocLongZeroed(Math.max(1, (total + 63) >>> 6));
				boolean anyValid = false;
				long dcard = view.domainCards[rel.srcDom];
				for (int i = 0; i < n; i++) {
					if (!seeds.isValidAt(i))
						continue;
					long u64 = seeds.i64Data[i];
					if (u64 < 0L || Long.compareUnsigned(u64, dcard) >= 0) {
						ws.status = IMPULSE_VM_ERR_OUT_OF_BOUNDS;
						return;
					}
					int u = (int) u64;
					int lo = rel.csrRowOffset(u), hi = rel.csrRowOffset(u + 1);
					int deg = hi - lo;
					if (deg > 0) {
						for (int j = 0; j < k; j++) {
							long r = splitMixSample(seed, u64, j);
							int idx = (int) Long.remainderUnsigned(r, deg);
							int pos = i * k + j;
							out[pos] = rel.csrColTarget(lo + idx) & 0xFFFFFFFFL;
							valid[pos >>> 6] |= (1L << (pos & 63));
							anyValid = true;
						}
					}
				}
				ws.vVectors[dst] = ws.arena.allocU64(out, total, valid);
				ws.zf = !anyValid;
				ws.pc++;
			}
			case 2, 3 -> { // .rw_step_fwd / .rw_step_stay
				ImpulseVector walkers = ws.vVectors[s1];
				if (walkers == null
						|| (walkers.elemTag != ImpulseVector.TAG_U64 && walkers.elemTag != ImpulseVector.TAG_I64)) {
					ws.status = IMPULSE_VM_ERR_TYPE_MISMATCH;
					return;
				}
				if (!rel.hasCsrSegments()) {
					ws.status = IMPULSE_VM_ERR_INVALID_OPERAND;
					return;
				}
				boolean stay = (subop == 3);
				int n = walkers.length;
				long[] out = ws.arena.allocLongZeroed(n);
				long[] valid = ws.arena.allocLongZeroed(Math.max(1, (n + 63) >>> 6));
				boolean anyValid = false;
				long dcard = view.domainCards[rel.srcDom];
				for (int i = 0; i < n; i++) {
					if (!walkers.isValidAt(i))
						continue;
					long u64 = walkers.i64Data[i];
					if (u64 < 0L || Long.compareUnsigned(u64, dcard) >= 0) {
						ws.status = IMPULSE_VM_ERR_OUT_OF_BOUNDS;
						return;
					}
					int u = (int) u64;
					int lo = rel.csrRowOffset(u), hi = rel.csrRowOffset(u + 1);
					int deg = hi - lo;
					if (deg == 0) {
						if (stay) {
							out[i] = u64;
							valid[i >>> 6] |= (1L << (i & 63));
							anyValid = true;
						}
					} else {
						long r = splitMixSample(seed, u64, i);
						int idx = (int) Long.remainderUnsigned(r, deg);
						out[i] = rel.csrColTarget(lo + idx) & 0xFFFFFFFFL;
						valid[i >>> 6] |= (1L << (i & 63));
						anyValid = true;
					}
				}
				ws.vVectors[dst] = ws.arena.allocU64(out, n, valid);
				ws.zf = !anyValid;
				ws.pc++;
			}
			default -> ws.status = IMPULSE_VM_ERR_INVALID_OPCODE;
		}
	}

	// --- 0x3A OP_HAS_TOPOLOGY ---
	private static void execHasTopology(ImpulseWorkspace ws, ImpulseInterpreter.SnapshotBinding bind, int subop,
			int dst, int lo, int hi) {
		ImpulseSnapshotView view = getView(bind, ws);
		if (view == null)
			return;
		long val;
		switch (subop) {
			case 0 ->
				val = (lo < view.relations.length && view.relations[lo] != null && view.relations[lo].hasCsr) ? 1L : 0L;
			case 1 ->
				val = (lo < view.relations.length && view.relations[lo] != null && view.relations[lo].hasCsc) ? 1L : 0L;
			case 2 ->
				val = (lo < view.relations.length && view.relations[lo] != null && view.relations[lo].hasCoo) ? 1L : 0L;
			case 3 -> val = (lo < view.relations.length && view.relations[lo] != null && view.relations[lo].hasDense)
					? 1L
					: 0L;
			case 4 -> val = view.hasKeyCatalog(lo) ? 1L : 0L;
			case 5 -> val = view.hasNodeAttr(lo, hi) ? 1L : 0L;
			case 6 -> val = (lo < view.relations.length && view.relations[lo] != null
					&& (view.relations[lo].edgeAttrs.containsKey(hi)
							|| view.relations[lo].offHeapEdgeAttrs.containsKey(hi))) ? 1L : 0L;
			case 7 -> val = view.hasIndex(lo, hi) ? 1L : 0L;
			case 8 -> {
				if (lo >= view.domainCards.length) {
					ws.status = IMPULSE_VM_ERR_OUT_OF_BOUNDS;
					return;
				}
				val = view.domainCards[lo];
			}
			case 9 -> {
				if (lo >= view.relations.length || view.relations[lo] == null) {
					ws.status = IMPULSE_VM_ERR_OUT_OF_BOUNDS;
					return;
				}
				val = view.relations[lo].edgeCount();
			}
			default -> {
				ws.status = IMPULSE_VM_ERR_INVALID_OPCODE;
				return;
			}
		}
		ws.writeR(dst, SCALAR_U64, val);
		setScalarFlags(ws, true, val);
		ws.pc++;
	}

	// --- 0x3B OP_GRAPH_KERNEL ---
	private static int ufFind(int[] parent, int x) {
		while (parent[x] != x) {
			parent[x] = parent[parent[x]];
			x = parent[x];
		}
		return x;
	}

	private static final double[] GK_POW10_NEG = {1e0, 1e-1, 1e-2, 1e-3, 1e-4, 1e-5, 1e-6, 1e-7, 1e-8, 1e-9, 1e-10,
			1e-11, 1e-12};

	private static void execGraphKernel(ImpulseWorkspace ws, ImpulseInterpreter.SnapshotBinding bind, int subop,
			int flags, int dst, int s1, int s2, int s3, int relId, int imm16Hi) {
		ImpulseSnapshotView.RelView rel = getRel(bind, ws, relId);
		if (rel == null)
			return;
		if (rel.srcDom != rel.tgtDom) {
			ws.status = IMPULSE_VM_ERR_DOMAIN_MISMATCH;
			return;
		}
		ImpulseSnapshotView view = bind.view;
		int dom = rel.srcDom;
		int n = (int) view.domainCards[dom];

		ImpulseFrontier maskFrontier = null;
		if ((flags & FLAG_MASKED_S3) != 0) {
			ImpulseFrontier fm = getF1Bit(ws, s3);
			if (fm == null)
				return;
			if (fm.domainId != dom) {
				ws.status = IMPULSE_VM_ERR_DOMAIN_MISMATCH;
				return;
			}
			maskFrontier = fm;
		}

		if (!rel.hasCsr || !rel.hasCsrSegments()) {
			ws.status = IMPULSE_VM_ERR_INVALID_OPERAND;
			return;
		}

		int words = Math.max(1, (n + 63) >>> 6);
		switch (subop) {
			case 0 -> gkCcAfforest(ws, rel, maskFrontier, dst, n, words);
			case 1, 2, 3, 4 -> gkKcoreAndTriangles(ws, rel, maskFrontier, subop, dst, dom, n, words, imm16Hi);
			case 5, 6 -> gkBfs(ws, rel, maskFrontier, subop, dst, s1, dom, n, words, imm16Hi);
			case 7 -> gkSsspDelta(ws, rel, maskFrontier, dst, s1, dom, n, words, imm16Hi);
			case 8 -> gkPagerankPull(ws, rel, maskFrontier, dst, s1, n, words, imm16Hi);
			case 9 -> gkScc(ws, rel, maskFrontier, dst, n, words);
			case 10 -> gkTopoSort(ws, rel, maskFrontier, dst, n, words);
			case 11 -> gkLpa(ws, rel, maskFrontier, dst, n, words, imm16Hi);
			case 12 -> gkMsfBoruvka(ws, rel, maskFrontier, dst, n, imm16Hi);
			case 13 -> gkPprAcl(ws, rel, maskFrontier, dst, s1, s2, dom, n, words, imm16Hi);
			case 14, 15 -> gkLinkPred(ws, rel, maskFrontier, subop, dst, s1, n, words);
			default -> ws.status = IMPULSE_VM_ERR_INVALID_OPCODE;
		}
	}

	private static void gkCcAfforest(ImpulseWorkspace ws, ImpulseSnapshotView.RelView rel, ImpulseFrontier maskFrontier,
			int dst, int n, int words) {
		int[] parent = ws.arena.allocInt(Math.max(1, n));
		for (int i = 0; i < n; i++)
			parent[i] = i;

		final boolean isSym = (rel.sectionFeatures & ImpulseSnapshotView.RelView.SECTION_FEAT_SYMMETRIC) != 0L;
		final int effDop = ImpulseParallel.effectiveDop(ws, rel);
		final boolean usePar = (effDop > 1 && n >= 2048);
		final ImpulseFrontier fmRef = maskFrontier;
		final int kRounds = 2;
		// Phase 1: neighbor sampling (first k = 2 neighbors per vertex) + compression
		for (int r = 0; r < kRounds; r++) {
			final int round = r;
			if (usePar) {
				ImpulseParallel.parallelForChunks(effDop, n, 512, (wid, lo, hi) -> {
					for (int u = lo; u < hi; u++) {
						if (fmRef != null && !fmRef.contains(u))
							continue;
						int s = rel.csrRowOffset(u), end = rel.csrRowOffset(u + 1);
						if (s + round < end) {
							int v = rel.csrColTarget(s + round);
							if (v != u && v >= 0 && v < n && (fmRef == null || fmRef.contains(v))) {
								parUfLink(parent, u, v);
							}
						}
					}
				});
				parUfCompress(parent, n, effDop);
			} else {
				for (int u = 0; u < n; u++) {
					if (maskFrontier != null && !maskFrontier.contains(u))
						continue;
					int s = rel.csrRowOffset(u), end = rel.csrRowOffset(u + 1);
					if (s + r < end) {
						int v = rel.csrColTarget(s + r);
						if (v != u && v >= 0 && v < n && (maskFrontier == null || maskFrontier.contains(v))) {
							int ra = ufFind(parent, u);
							int rb = ufFind(parent, v);
							if (ra != rb) {
								if (ra < rb)
									parent[rb] = ra;
								else
									parent[ra] = rb;
							}
						}
					}
				}
				for (int u = 0; u < n; u++) {
					parent[u] = ufFind(parent, u);
				}
			}
		}

		// Phase 2: giant-component mode sampling & skip on symmetric CSR with large V
		boolean skipModal = false;
		int modalRoot = 0;
		if (isSym && n >= 2048) {
			final int kSamples = 1024;
			int[] sampleRoots = ws.arena.allocInt(kSamples);
			int sampleCnt = 0;
			int step = n / kSamples;
			for (int i = 0; i < kSamples; i++) {
				int u = i * step;
				if (u < n && (maskFrontier == null || maskFrontier.contains(u))) {
					sampleRoots[sampleCnt++] = parent[u];
				}
			}
			if (sampleCnt >= 64) {
				int cand = 0, votes = 0;
				for (int i = 0; i < sampleCnt; i++) {
					if (votes == 0) {
						cand = sampleRoots[i];
						votes = 1;
					} else if (sampleRoots[i] == cand)
						votes++;
					else
						votes--;
				}
				int freq = 0;
				for (int i = 0; i < sampleCnt; i++) {
					if (sampleRoots[i] == cand)
						freq++;
				}
				if (freq * 4 >= sampleCnt) {
					skipModal = true;
					modalRoot = cand;
				}
			}
		}

		// Phase 3: remaining edges (skipping modal giant component on symmetric CSR)
		if (usePar) {
			final boolean sm = skipModal;
			final int mr = modalRoot;
			ImpulseParallel.parallelForChunks(effDop, n, 512, (wid, lo, hi) -> {
				for (int u = lo; u < hi; u++) {
					if (fmRef != null && !fmRef.contains(u))
						continue;
					if (sm && ImpulseParallel.atomicLoadInt(parent, u) == mr)
						continue;
					int s = rel.csrRowOffset(u), end = rel.csrRowOffset(u + 1);
					int eStart = Math.min(s + kRounds, end);
					for (int e = eStart; e < end; e++) {
						int v = rel.csrColTarget(e);
						if (v != u && v >= 0 && v < n && (fmRef == null || fmRef.contains(v))) {
							parUfLink(parent, u, v);
						}
					}
				}
			});
			parUfCompress(parent, n, effDop);
		} else {
			for (int u = 0; u < n; u++) {
				if (maskFrontier != null && !maskFrontier.contains(u))
					continue;
				if (skipModal && parent[u] == modalRoot)
					continue;
				int s = rel.csrRowOffset(u), end = rel.csrRowOffset(u + 1);
				int eStart = Math.min(s + kRounds, end);
				for (int e = eStart; e < end; e++) {
					int v = rel.csrColTarget(e);
					if (v != u && v >= 0 && v < n && (maskFrontier == null || maskFrontier.contains(v))) {
						int ra = ufFind(parent, u);
						int rb = ufFind(parent, v);
						if (ra != rb) {
							if (ra < rb)
								parent[rb] = ra;
							else
								parent[ra] = rb;
						}
					}
				}
			}
		}
		long[] out = ws.arena.allocLongZeroed(n);
		long[] valid = ws.arena.allocLongZeroed(words);
		boolean any = false;
		for (int u = 0; u < n; u++) {
			if (maskFrontier == null || maskFrontier.contains(u)) {
				out[u] = ufFind(parent, u);
				valid[u >>> 6] |= (1L << (u & 63));
				any = true;
			}
		}
		ws.vVectors[dst] = ws.arena.allocU64(out, n, valid);
		ws.zf = !any;
		ws.pc++;
		return;
	}

	private static void gkBfs(ImpulseWorkspace ws, ImpulseSnapshotView.RelView rel, ImpulseFrontier maskFrontier,
			int subop, int dst, int s1, int dom, int n, int words, int imm16Hi) {
		// Subops 5 & 6: .bfs_levels / .bfs_parent — Direction-Optimizing BFS (fixed
		// O(V) scratch)
		ImpulseFrontier fSrc = getF1Bit(ws, s1);
		if (fSrc == null)
			return;
		if (fSrc.domainId != dom) {
			ws.status = IMPULSE_VM_ERR_DOMAIN_MISMATCH;
			return;
		}
		int[] level = ws.arena.allocInt(Math.max(1, n));
		int[] parent = (subop == 6) ? ws.arena.allocInt(Math.max(1, n)) : null;
		long[] curBits = ws.arena.allocLongZeroed(words);
		long[] nextBits = ws.arena.allocLongZeroed(words);
		for (int i = 0; i < n; i++)
			level[i] = -1;
		if (parent != null) {
			for (int i = 0; i < n; i++)
				parent[i] = -1;
		}
		long curCnt = 0L;
		boolean anyReached = false;
		for (int u = 0; u < n; u++) {
			if (fSrc.contains(u) && (maskFrontier == null || maskFrontier.contains(u))) {
				level[u] = 0;
				if (parent != null)
					parent[u] = u;
				curBits[u >>> 6] |= (1L << (u & 63));
				curCnt++;
				anyReached = true;
			}
		}
		final int maxDepth = (imm16Hi == 0) ? Integer.MAX_VALUE : imm16Hi;
		final int effDop = ImpulseParallel.effectiveDop(ws, rel);
		final ImpulseFrontier fmRef = maskFrontier;
		final boolean hasCsc = rel.hasCsc && rel.hasCscSegments();
		int depth = 0;
		while (curCnt > 0L && depth < maxDepth) {
			final int nextD = depth + 1;
			Arrays.fill(nextBits, 0, words, 0L);
			long nextCnt = 0L;
			final boolean usePull = hasCsc && (curCnt * 14L > n);
			if (usePull) {
				if (effDop > 1 && n >= 2048) {
					final long[] curRef = curBits;
					final long[] nxtRef = nextBits;
					final int[] lvlRef = level;
					final int[] parRef = parent;
					final long[] workerCnts = ws.arena.allocLongZeroed(effDop * 8);
					ImpulseParallel.parallelForChunks(effDop, words, 32, (wid, wLo, wHi) -> {
						long localCnt = 0L;
						for (int wi = wLo; wi < wHi; wi++) {
							int vBase = wi << 6;
							int vEnd = Math.min(vBase + 64, n);
							long outW = 0L;
							for (int v = vBase; v < vEnd; v++) {
								if (lvlRef[v] != -1 || (fmRef != null && !fmRef.contains(v)))
									continue;
								int rs = rel.cscRowOffset(v), re = rel.cscRowOffset(v + 1);
								int minP = Integer.MAX_VALUE;
								for (int e = rs; e < re; e++) {
									int u = rel.cscColSource(e);
									if (u >= 0 && u < n && ((curRef[u >>> 6] & (1L << (u & 63))) != 0L)) {
										if (u < minP)
											minP = u;
										if (parRef == null)
											break;
									}
								}
								if (minP != Integer.MAX_VALUE) {
									lvlRef[v] = nextD;
									if (parRef != null)
										parRef[v] = minP;
									outW |= (1L << (v & 63));
									localCnt++;
								}
							}
							nxtRef[wi] = outW;
						}
						if (localCnt > 0L)
							workerCnts[wid * 8] += localCnt;
					});
					for (int w = 0; w < effDop; w++)
						nextCnt += workerCnts[w * 8];
				} else {
					for (int v = 0; v < n; v++) {
						if (level[v] != -1 || (maskFrontier != null && !maskFrontier.contains(v)))
							continue;
						int rs = rel.cscRowOffset(v), re = rel.cscRowOffset(v + 1);
						int minP = Integer.MAX_VALUE;
						for (int e = rs; e < re; e++) {
							int u = rel.cscColSource(e);
							if (u >= 0 && u < n && ((curBits[u >>> 6] & (1L << (u & 63))) != 0L)) {
								if (u < minP)
									minP = u;
								if (parent == null)
									break;
							}
						}
						if (minP != Integer.MAX_VALUE) {
							level[v] = nextD;
							if (parent != null)
								parent[v] = minP;
							nextBits[v >>> 6] |= (1L << (v & 63));
							nextCnt++;
						}
					}
				}
			} else {
				for (int wi = 0; wi < words; wi++) {
					long bw = curBits[wi];
					while (bw != 0L) {
						int bit = Long.numberOfTrailingZeros(bw);
						bw &= (bw - 1L);
						int u = (wi << 6) | bit;
						if (u >= n)
							break;
						int rs = rel.csrRowOffset(u), re = rel.csrRowOffset(u + 1);
						for (int e = rs; e < re; e++) {
							int v = rel.csrColTarget(e);
							if (v < 0 || v >= n || (maskFrontier != null && !maskFrontier.contains(v)))
								continue;
							if (level[v] == -1) {
								level[v] = nextD;
								if (parent != null)
									parent[v] = u;
								nextBits[v >>> 6] |= (1L << (v & 63));
								nextCnt++;
							} else if (parent != null && level[v] == nextD && u < parent[v]) {
								parent[v] = u;
							}
						}
					}
				}
			}
			long[] tmpB = curBits;
			curBits = nextBits;
			nextBits = tmpB;
			curCnt = nextCnt;
			depth++;
		}
		long[] out = ws.arena.allocLong(Math.max(1, n));
		long[] valid = ws.arena.allocLongZeroed(words);
		int[] srcArr = (subop == 5) ? level : parent;
		for (int i = 0; i < n; i++) {
			out[i] = srcArr[i];
			valid[i >>> 6] |= (1L << (i & 63));
		}
		ws.vVectors[dst] = ws.arena.allocI64(out, n, valid);
		ws.zf = !anyReached;
		ws.pc++;
		return;
	}

	private static void gkSsspDelta(ImpulseWorkspace ws, ImpulseSnapshotView.RelView rel, ImpulseFrontier maskFrontier,
			int dst, int s1, int dom, int n, int words, int imm16Hi) {
		// Subop 7: .sssp_delta — Fixed-memory O(V) indexed min-heap SSSP
		ImpulseFrontier fSrc = getF1Bit(ws, s1);
		if (fSrc == null)
			return;
		if (fSrc.domainId != dom) {
			ws.status = IMPULSE_VM_ERR_DOMAIN_MISMATCH;
			return;
		}
		ImpulseVector weightCol = null;
		ImpulseSnapshotView.OffHeapAttrColumn offWeightCol = null;
		if (imm16Hi != 0xFFFF) {
			weightCol = rel.edgeAttrs.get(imm16Hi);
			if (weightCol == null) {
				offWeightCol = rel.offHeapEdgeAttrs.get(imm16Hi);
			}
			if (weightCol == null && offWeightCol == null) {
				ws.status = IMPULSE_VM_ERR_OUT_OF_BOUNDS;
				return;
			}
			int wTag = (weightCol != null) ? weightCol.elemTag : offWeightCol.elemTag();
			if (wTag != ImpulseVector.TAG_I64 && wTag != ImpulseVector.TAG_U64 && wTag != ImpulseVector.TAG_F64) {
				ws.status = IMPULSE_VM_ERR_TYPE_MISMATCH;
				return;
			}
		}
		double[] dist = ws.arena.allocDouble(Math.max(1, n));
		int[] heap = ws.arena.allocInt(Math.max(1, n));
		int[] pos = ws.arena.allocInt(Math.max(1, n));
		for (int i = 0; i < n; i++) {
			dist[i] = Double.POSITIVE_INFINITY;
			pos[i] = -1;
		}
		int hsz = 0;
		boolean anyReached = false;
		for (int u = 0; u < n; u++) {
			if (fSrc.contains(u) && (maskFrontier == null || maskFrontier.contains(u))) {
				dist[u] = 0.0;
				int idx = hsz++;
				heap[idx] = u;
				pos[u] = idx;
				while (idx > 0) {
					int p = (idx - 1) >>> 1;
					int pu = heap[p];
					if (dist[pu] <= dist[u])
						break;
					heap[idx] = pu;
					pos[pu] = idx;
					idx = p;
				}
				heap[idx] = u;
				pos[u] = idx;
				anyReached = true;
			}
		}
		while (hsz > 0) {
			int u = heap[0];
			pos[u] = -1;
			hsz--;
			if (hsz > 0) {
				int last = heap[hsz];
				double dl = dist[last];
				int idx = 0;
				for (;;) {
					int l = (idx << 1) + 1;
					if (l >= hsz)
						break;
					int r = l + 1;
					int best = (r < hsz && dist[heap[r]] < dist[heap[l]]) ? r : l;
					if (dl <= dist[heap[best]])
						break;
					heap[idx] = heap[best];
					pos[heap[idx]] = idx;
					idx = best;
				}
				heap[idx] = last;
				pos[last] = idx;
			}
			double du = dist[u];
			int rs = rel.csrRowOffset(u), re = rel.csrRowOffset(u + 1);
			for (int e = rs; e < re; e++) {
				int v = rel.csrColTarget(e);
				if (v < 0 || v >= n || (maskFrontier != null && !maskFrontier.contains(v)))
					continue;
				double ew = 1.0;
				if (imm16Hi != 0xFFFF) {
					int wLen = (weightCol != null) ? weightCol.length : offWeightCol.count();
					if (e >= wLen) {
						ws.status = IMPULSE_VM_ERR_OUT_OF_BOUNDS;
						return;
					}
					if (!spmvWeightValid(weightCol, offWeightCol, e)) {
						ws.status = IMPULSE_VM_ERR_INVALID_OPERAND;
						return;
					}
					ew = spmvWeightVal(weightCol, offWeightCol, e);
				}
				if (!Double.isFinite(ew) || ew < 0.0) {
					ws.status = IMPULSE_VM_ERR_INVALID_OPERAND;
					return;
				}
				double nd = du + ew;
				if (nd < dist[v]) {
					dist[v] = nd;
					int idx = pos[v];
					if (idx < 0) {
						idx = hsz++;
						heap[idx] = v;
						pos[v] = idx;
					}
					while (idx > 0) {
						int p = (idx - 1) >>> 1;
						int pu = heap[p];
						if (dist[pu] <= nd)
							break;
						heap[idx] = pu;
						pos[pu] = idx;
						idx = p;
					}
					heap[idx] = v;
					pos[v] = idx;
				}
			}
		}
		long[] valid = ws.arena.allocLongZeroed(words);
		for (int i = 0; i < n; i++)
			valid[i >>> 6] |= (1L << (i & 63));
		ws.vVectors[dst] = ws.arena.allocF64(dist, n, valid);
		ws.zf = !anyReached;
		ws.pc++;
		return;
	}

	private static void gkPagerankPull(ImpulseWorkspace ws, ImpulseSnapshotView.RelView rel,
			ImpulseFrontier maskFrontier, int dst, int s1, int n, int words, int imm16Hi) {
		// Subop 8: .pagerank_pull — Fused Pull PageRank (constant ping-pong O(V)
		// scratch)
		if (!ws.isRValid(s1) || ws.readRType(s1) != SCALAR_F64) {
			ws.status = IMPULSE_VM_ERR_TYPE_MISMATCH;
			return;
		}
		final double damp = Double.longBitsToDouble(ws.rRegs[s1]);
		if (Double.isNaN(damp) || damp <= 0.0 || damp >= 1.0) {
			ws.status = IMPULSE_VM_ERR_INVALID_OPERAND;
			return;
		}
		final int iters = (imm16Hi == 0) ? 20 : imm16Hi;
		double[] rCur = ws.arena.allocDouble(Math.max(1, n));
		double[] rNext = ws.arena.allocDouble(Math.max(1, n));
		int[] outDeg = ws.arena.allocIntZeroed(Math.max(1, n));
		int activeN = 0;
		for (int u = 0; u < n; u++) {
			if (maskFrontier != null && !maskFrontier.contains(u))
				continue;
			activeN++;
			int rs = rel.csrRowOffset(u), re = rel.csrRowOffset(u + 1);
			if (maskFrontier == null) {
				outDeg[u] = re - rs;
			} else {
				int deg = 0;
				for (int e = rs; e < re; e++) {
					int v = rel.csrColTarget(e);
					if (v >= 0 && v < n && maskFrontier.contains(v))
						deg++;
				}
				outDeg[u] = deg;
			}
		}
		if (activeN == 0) {
			Arrays.fill(rCur, 0, n, 0.0);
		} else {
			final double invN = 1.0 / (double) activeN;
			for (int u = 0; u < n; u++)
				rCur[u] = (maskFrontier == null || maskFrontier.contains(u)) ? invN : 0.0;
			final boolean usePull = rel.hasCsc && rel.hasCscSegments();
			final int effDop = ImpulseParallel.effectiveDop(ws, rel);
			final ImpulseFrontier fmRef = maskFrontier;
			for (int it = 0; it < iters; it++) {
				double dangling = 0.0;
				for (int u = 0; u < n; u++) {
					if ((maskFrontier == null || maskFrontier.contains(u)) && outDeg[u] == 0)
						dangling += rCur[u];
				}
				final double base = ((1.0 - damp) + damp * dangling) * invN;
				if (usePull) {
					final double[] curRef = rCur;
					final double[] nxtRef = rNext;
					if (effDop > 1 && n >= 2048) {
						ImpulseParallel.parallelForChunks(effDop, n, 1024, (wid, lo, hi) -> {
							for (int v = lo; v < hi; v++) {
								if (fmRef != null && !fmRef.contains(v)) {
									nxtRef[v] = 0.0;
									continue;
								}
								double acc = base;
								int rs = rel.cscRowOffset(v), re = rel.cscRowOffset(v + 1);
								for (int e = rs; e < re; e++) {
									int u = rel.cscColSource(e);
									if (u >= 0 && u < n && (fmRef == null || fmRef.contains(u)) && outDeg[u] > 0) {
										acc += damp * (curRef[u] / (double) outDeg[u]);
									}
								}
								nxtRef[v] = acc;
							}
						});
					} else {
						for (int v = 0; v < n; v++) {
							if (maskFrontier != null && !maskFrontier.contains(v)) {
								rNext[v] = 0.0;
								continue;
							}
							double acc = base;
							int rs = rel.cscRowOffset(v), re = rel.cscRowOffset(v + 1);
							for (int e = rs; e < re; e++) {
								int u = rel.cscColSource(e);
								if (u >= 0 && u < n && (maskFrontier == null || maskFrontier.contains(u))
										&& outDeg[u] > 0) {
									acc += damp * (rCur[u] / (double) outDeg[u]);
								}
							}
							rNext[v] = acc;
						}
					}
				} else {
					for (int v = 0; v < n; v++)
						rNext[v] = (maskFrontier == null || maskFrontier.contains(v)) ? base : 0.0;
					for (int u = 0; u < n; u++) {
						if ((maskFrontier != null && !maskFrontier.contains(u)) || outDeg[u] == 0)
							continue;
						double contrib = damp * (rCur[u] / (double) outDeg[u]);
						int rs = rel.csrRowOffset(u), re = rel.csrRowOffset(u + 1);
						for (int e = rs; e < re; e++) {
							int v = rel.csrColTarget(e);
							if (v >= 0 && v < n && (maskFrontier == null || maskFrontier.contains(v))) {
								rNext[v] += contrib;
							}
						}
					}
				}
				double[] tmpP = rCur;
				rCur = rNext;
				rNext = tmpP;
			}
		}
		long[] valid = ws.arena.allocLongZeroed(words);
		for (int i = 0; i < n; i++)
			valid[i >>> 6] |= (1L << (i & 63));
		ws.vVectors[dst] = ws.arena.allocF64(rCur, n, valid);
		ws.zf = (activeN == 0);
		ws.pc++;
		return;
	}

	private static void gkScc(ImpulseWorkspace ws, ImpulseSnapshotView.RelView rel, ImpulseFrontier maskFrontier,
			int dst, int n, int words) {
		// Subop 9: .scc_fb_color — Iterative Kosaraju SCC directly over CSR+CSC
		if (!rel.hasCsc || !rel.hasCscSegments()) {
			ws.status = IMPULSE_VM_ERR_INVALID_OPERAND;
			return;
		}
		int[] stk = ws.arena.allocInt(Math.max(1, n));
		int[] cur = ws.arena.allocInt(Math.max(1, n));
		int[] order = ws.arena.allocInt(Math.max(1, n));
		int[] comp = ws.arena.allocInt(Math.max(1, n));
		long[] vis = ws.arena.allocLongZeroed(words);
		int ordLen = 0;
		for (int start = 0; start < n; start++) {
			if ((maskFrontier != null && !maskFrontier.contains(start))
					|| ((vis[start >>> 6] & (1L << (start & 63))) != 0L))
				continue;
			int sp = 0;
			vis[start >>> 6] |= (1L << (start & 63));
			stk[sp] = start;
			cur[sp] = rel.csrRowOffset(start);
			sp++;
			while (sp > 0) {
				int u = stk[sp - 1];
				int re = rel.csrRowOffset(u + 1);
				if (cur[sp - 1] < re) {
					int e = cur[sp - 1]++;
					int v = rel.csrColTarget(e);
					if (v >= 0 && v < n && (maskFrontier == null || maskFrontier.contains(v))
							&& ((vis[v >>> 6] & (1L << (v & 63))) == 0L)) {
						vis[v >>> 6] |= (1L << (v & 63));
						stk[sp] = v;
						cur[sp] = rel.csrRowOffset(v);
						sp++;
					}
				} else {
					order[ordLen++] = u;
					sp--;
				}
			}
		}
		Arrays.fill(comp, 0, n, -1);
		for (int idx = ordLen - 1; idx >= 0; idx--) {
			int root = order[idx];
			if (comp[root] != -1)
				continue;
			int qHead = 0, qTail = 0;
			int minId = root;
			comp[root] = root;
			stk[qTail++] = root;
			while (qHead < qTail) {
				int u = stk[qHead++];
				if (u < minId)
					minId = u;
				int rs = rel.cscRowOffset(u), re = rel.cscRowOffset(u + 1);
				for (int e = rs; e < re; e++) {
					int p = rel.cscColSource(e);
					if (p >= 0 && p < n && (maskFrontier == null || maskFrontier.contains(p)) && comp[p] == -1) {
						comp[p] = root;
						stk[qTail++] = p;
					}
				}
			}
			for (int j = 0; j < qTail; j++)
				comp[stk[j]] = minId;
		}
		long[] out = ws.arena.allocLongZeroed(Math.max(1, n));
		long[] valid = ws.arena.allocLongZeroed(words);
		boolean any = false;
		for (int u = 0; u < n; u++) {
			if (maskFrontier == null || maskFrontier.contains(u)) {
				out[u] = comp[u];
				valid[u >>> 6] |= (1L << (u & 63));
				any = true;
			}
		}
		ws.vVectors[dst] = ws.arena.allocU64(out, n, valid);
		ws.zf = !any;
		ws.pc++;
		return;
	}

	private static void gkTopoSort(ImpulseWorkspace ws, ImpulseSnapshotView.RelView rel, ImpulseFrontier maskFrontier,
			int dst, int n, int words) {
		// Subop 10: .topo_sort — Kahn topological sort with min-ID min-heap
		int[] inDeg = ws.arena.allocIntZeroed(Math.max(1, n));
		int[] heap = ws.arena.allocInt(Math.max(1, n));
		int activeN = 0;
		for (int u = 0; u < n; u++) {
			if (maskFrontier != null && !maskFrontier.contains(u))
				continue;
			activeN++;
			int rs = rel.csrRowOffset(u), re = rel.csrRowOffset(u + 1);
			for (int e = rs; e < re; e++) {
				int v = rel.csrColTarget(e);
				if (v >= 0 && v < n && (maskFrontier == null || maskFrontier.contains(v)))
					inDeg[v]++;
			}
		}
		int hsz = 0;
		for (int u = 0; u < n; u++) {
			if ((maskFrontier == null || maskFrontier.contains(u)) && inDeg[u] == 0) {
				int idx = hsz++;
				while (idx > 0) {
					int p = (idx - 1) >>> 1;
					if (heap[p] <= u)
						break;
					heap[idx] = heap[p];
					idx = p;
				}
				heap[idx] = u;
			}
		}
		long[] out = ws.arena.allocLongZeroed(Math.max(1, n));
		long[] valid = ws.arena.allocLongZeroed(words);
		int emitted = 0;
		while (hsz > 0) {
			int u = heap[0];
			int last = heap[--hsz];
			if (hsz > 0) {
				int idx = 0;
				for (;;) {
					int l = (idx << 1) + 1;
					if (l >= hsz)
						break;
					int r = l + 1;
					int best = (r < hsz && heap[r] < heap[l]) ? r : l;
					if (last <= heap[best])
						break;
					heap[idx] = heap[best];
					idx = best;
				}
				heap[idx] = last;
			}
			out[u] = emitted++;
			valid[u >>> 6] |= (1L << (u & 63));
			int rs = rel.csrRowOffset(u), re = rel.csrRowOffset(u + 1);
			for (int e = rs; e < re; e++) {
				int v = rel.csrColTarget(e);
				if (v >= 0 && v < n && (maskFrontier == null || maskFrontier.contains(v))) {
					if (--inDeg[v] == 0) {
						int idx = hsz++;
						while (idx > 0) {
							int p = (idx - 1) >>> 1;
							if (heap[p] <= v)
								break;
							heap[idx] = heap[p];
							idx = p;
						}
						heap[idx] = v;
					}
				}
			}
		}
		if (emitted < activeN) {
			ws.status = IMPULSE_VM_ERR_INVALID_OPERAND;
			return;
		}
		ws.vVectors[dst] = ws.arena.allocU64(out, n, valid);
		ws.zf = (activeN == 0);
		ws.pc++;
		return;
	}

	private static int lpaPickMode(int[] buf, int off, int cnt) {
		if (cnt == 1)
			return buf[off];
		if (cnt == 2)
			return Math.min(buf[off], buf[off + 1]);
		if (cnt <= 24) {
			for (int i = off + 1; i < off + cnt; i++) {
				int key = buf[i];
				int j = i;
				while (j > off && buf[j - 1] > key) {
					buf[j] = buf[j - 1];
					j--;
				}
				buf[j] = key;
			}
		} else {
			Arrays.sort(buf, off, off + cnt);
		}
		int bestL = buf[off], bestC = 1;
		int curL = buf[off], curC = 1;
		for (int j = off + 1; j < off + cnt; j++) {
			if (buf[j] == curL) {
				curC++;
			} else {
				if (curC > bestC) {
					bestC = curC;
					bestL = curL;
				}
				curL = buf[j];
				curC = 1;
			}
		}
		if (curC > bestC) {
			bestC = curC;
			bestL = curL;
		}
		return bestL;
	}

	private static void gkLpa(ImpulseWorkspace ws, ImpulseSnapshotView.RelView rel, ImpulseFrontier maskFrontier,
			int dst, int n, int words, int imm16Hi) {
		// Subop 11: .lpa — Synchronous deterministic Label Propagation (min-label
		// tie-break; parallelized across effDop with per-worker 256-int slice + hub
		// tail)
		final int iters = (imm16Hi == 0) ? 10 : imm16Hi;
		int[] lbl = ws.arena.allocInt(Math.max(1, n));
		int[] nxt = ws.arena.allocInt(Math.max(1, n));
		int maxDeg = 1;
		int activeN = 0;
		for (int u = 0; u < n; u++) {
			lbl[u] = u;
			if (maskFrontier != null && !maskFrontier.contains(u))
				continue;
			activeN++;
			int d = rel.csrRowOffset(u + 1) - rel.csrRowOffset(u);
			if (d > maxDeg)
				maxDeg = d;
		}
		final int effDop = ImpulseParallel.effectiveDop(ws, rel);
		final int stackCap = 256;
		int[] nbrBuf = ws.arena.allocInt(maxDeg);
		int[] workerBuf = (effDop > 1 && n >= 2048) ? ws.arena.allocInt(effDop * stackCap) : null;
		int[] workerFlags = (effDop > 1 && n >= 2048) ? ws.arena.allocInt(effDop * 16) : null;
		for (int it = 0; it < iters; it++) {
			boolean changed = false;
			if (effDop > 1 && n >= 2048) {
				Arrays.fill(workerFlags, 0, effDop * 16, 0);
				final int[] lblCur = lbl;
				final int[] nxtCur = nxt;
				final ImpulseFrontier fmRef = maskFrontier;
				ImpulseParallel.parallelForChunks(effDop, n, 1024, (wid, uLo, uHi) -> {
					int base = wid * stackCap;
					int localChg = 0;
					int localHub = 0;
					for (int u = uLo; u < uHi; u++) {
						if (fmRef != null && !fmRef.contains(u)) {
							nxtCur[u] = u;
							continue;
						}
						int rs = rel.csrRowOffset(u), re = rel.csrRowOffset(u + 1);
						if (re - rs > stackCap) {
							localHub = 1;
							continue;
						}
						int cnt = 0;
						for (int e = rs; e < re; e++) {
							int v = rel.csrColTarget(e);
							if (v >= 0 && v < n && (fmRef == null || fmRef.contains(v))) {
								workerBuf[base + cnt++] = lblCur[v];
							}
						}
						if (cnt == 0) {
							nxtCur[u] = lblCur[u];
						} else {
							int bestL = lpaPickMode(workerBuf, base, cnt);
							nxtCur[u] = bestL;
							if (bestL != lblCur[u])
								localChg = 1;
						}
					}
					if (localChg != 0)
						workerFlags[wid * 16] = 1;
					if (localHub != 0)
						workerFlags[wid * 16 + 1] = 1;
				});
				boolean hasHubs = false;
				for (int w = 0; w < effDop; w++) {
					if (workerFlags[w * 16] != 0)
						changed = true;
					if (workerFlags[w * 16 + 1] != 0)
						hasHubs = true;
				}
				if (hasHubs) {
					for (int u = 0; u < n; u++) {
						if (maskFrontier != null && !maskFrontier.contains(u))
							continue;
						int rs = rel.csrRowOffset(u), re = rel.csrRowOffset(u + 1);
						if (re - rs <= stackCap)
							continue;
						int cnt = 0;
						for (int e = rs; e < re; e++) {
							int v = rel.csrColTarget(e);
							if (v >= 0 && v < n && (maskFrontier == null || maskFrontier.contains(v))) {
								nbrBuf[cnt++] = lbl[v];
							}
						}
						if (cnt == 0) {
							nxt[u] = lbl[u];
						} else {
							int bestL = lpaPickMode(nbrBuf, 0, cnt);
							nxt[u] = bestL;
							if (bestL != lbl[u])
								changed = true;
						}
					}
				}
			} else {
				for (int u = 0; u < n; u++) {
					if (maskFrontier != null && !maskFrontier.contains(u)) {
						nxt[u] = u;
						continue;
					}
					int cnt = 0;
					int rs = rel.csrRowOffset(u), re = rel.csrRowOffset(u + 1);
					for (int e = rs; e < re; e++) {
						int v = rel.csrColTarget(e);
						if (v >= 0 && v < n && (maskFrontier == null || maskFrontier.contains(v))) {
							nbrBuf[cnt++] = lbl[v];
						}
					}
					if (cnt == 0) {
						nxt[u] = lbl[u];
					} else {
						int bestL = lpaPickMode(nbrBuf, 0, cnt);
						nxt[u] = bestL;
						if (bestL != lbl[u])
							changed = true;
					}
				}
			}
			int[] tmpP = lbl;
			lbl = nxt;
			nxt = tmpP;
			if (!changed)
				break;
		}
		long[] out = ws.arena.allocLongZeroed(Math.max(1, n));
		long[] valid = ws.arena.allocLongZeroed(words);
		for (int u = 0; u < n; u++) {
			if (maskFrontier == null || maskFrontier.contains(u)) {
				out[u] = lbl[u];
				valid[u >>> 6] |= (1L << (u & 63));
			}
		}
		ws.vVectors[dst] = ws.arena.allocU64(out, n, valid);
		ws.zf = (activeN == 0);
		ws.pc++;
		return;
	}

	private static void gkMsfBoruvka(ImpulseWorkspace ws, ImpulseSnapshotView.RelView rel, ImpulseFrontier maskFrontier,
			int dst, int n, int imm16Hi) {
		// Subop 12: .msf_boruvka — Boruvka Minimum Spanning Forest total weight in
		// R[dst] (flattened read-only parent[], parallel striped-lock edge scan)
		ImpulseVector weightCol = null;
		ImpulseSnapshotView.OffHeapAttrColumn offWeightCol = null;
		if (imm16Hi != 0xFFFF) {
			weightCol = rel.edgeAttrs.get(imm16Hi);
			if (weightCol == null) {
				offWeightCol = rel.offHeapEdgeAttrs.get(imm16Hi);
			}
			if (weightCol == null && offWeightCol == null) {
				ws.status = IMPULSE_VM_ERR_OUT_OF_BOUNDS;
				return;
			}
			int wTag = (weightCol != null) ? weightCol.elemTag : offWeightCol.elemTag();
			if (wTag != ImpulseVector.TAG_I64 && wTag != ImpulseVector.TAG_U64 && wTag != ImpulseVector.TAG_F64) {
				ws.status = IMPULSE_VM_ERR_TYPE_MISMATCH;
				return;
			}
		}
		final int[] parent = ws.arena.allocInt(Math.max(1, n));
		final long[] bestWBits = ws.arena.allocLong(Math.max(1, n));
		final int[] bestU = ws.arena.allocInt(Math.max(1, n));
		final int[] bestV = ws.arena.allocInt(Math.max(1, n));
		for (int i = 0; i < n; i++)
			parent[i] = i;
		final long infBits = Double.doubleToRawLongBits(Double.POSITIVE_INFINITY);
		final long oneBits = Double.doubleToRawLongBits(1.0);
		final int effDop = ImpulseParallel.effectiveDop(ws, rel);
		final int[] stripeLocks = (effDop > 1 && n >= 2048) ? ws.arena.allocIntZeroed(1024) : null;
		final int[] parErr = (effDop > 1 && n >= 2048) ? ws.arena.allocIntZeroed(1) : null;
		final ImpulseVector wColRef = weightCol;
		final ImpulseSnapshotView.OffHeapAttrColumn offWColRef = offWeightCol;
		final boolean weighted = (imm16Hi != 0xFFFF);
		final ImpulseFrontier fmRef = maskFrontier;
		double totalW = 0.0;
		int selected = 0;
		boolean progress = true;
		while (progress) {
			progress = false;
			// Flatten parent[] once per round so edge scan uses pure read-only O(1)
			// parent[u]
			for (int i = 0; i < n; i++) {
				int r = i;
				while (parent[r] != r)
					r = parent[r];
				parent[i] = r;
				bestWBits[i] = infBits;
				bestU[i] = -1;
				bestV[i] = -1;
			}
			if (effDop > 1 && n >= 2048) {
				parErr[0] = IMPULSE_VM_OK;
				ImpulseParallel.parallelForChunks(effDop, n, 1024, (wid, uLo, uHi) -> {
					if (ImpulseParallel.atomicLoadInt(parErr, 0) != IMPULSE_VM_OK)
						return;
					for (int u = uLo; u < uHi; u++) {
						if (fmRef != null && !fmRef.contains(u))
							continue;
						int ru = parent[u];
						int rs = rel.csrRowOffset(u), re = rel.csrRowOffset(u + 1);
						if (!weighted) {
							for (int e = rs; e < re; e++) {
								int v = rel.csrColTarget(e);
								if (v < 0 || v >= n || v == u || (fmRef != null && !fmRef.contains(v)))
									continue;
								int rv = parent[v];
								if (ru != rv) {
									int a = Math.min(u, v), b = Math.max(u, v);
									gkMsfConsiderPar(ru, a, b, 1.0, oneBits, bestWBits, bestU, bestV, stripeLocks);
									gkMsfConsiderPar(rv, a, b, 1.0, oneBits, bestWBits, bestU, bestV, stripeLocks);
								}
							}
						} else {
							int wLen = (wColRef != null) ? wColRef.length : offWColRef.count();
							for (int e = rs; e < re; e++) {
								int v = rel.csrColTarget(e);
								if (v < 0 || v >= n || v == u || (fmRef != null && !fmRef.contains(v)))
									continue;
								if (e >= wLen) {
									ImpulseParallel.atomicCasInt(parErr, 0, IMPULSE_VM_OK,
											IMPULSE_VM_ERR_OUT_OF_BOUNDS);
									return;
								}
								if (!spmvWeightValid(wColRef, offWColRef, e)) {
									ImpulseParallel.atomicCasInt(parErr, 0, IMPULSE_VM_OK,
											IMPULSE_VM_ERR_INVALID_OPERAND);
									return;
								}
								double ew = spmvWeightVal(wColRef, offWColRef, e);
								if (!Double.isFinite(ew) || ew < 0.0) {
									ImpulseParallel.atomicCasInt(parErr, 0, IMPULSE_VM_OK,
											IMPULSE_VM_ERR_INVALID_OPERAND);
									return;
								}
								int rv = parent[v];
								if (ru != rv) {
									int a = Math.min(u, v), b = Math.max(u, v);
									long ewBits = Double.doubleToRawLongBits(ew);
									gkMsfConsiderPar(ru, a, b, ew, ewBits, bestWBits, bestU, bestV, stripeLocks);
									gkMsfConsiderPar(rv, a, b, ew, ewBits, bestWBits, bestU, bestV, stripeLocks);
								}
							}
						}
					}
				});
				int errCode = ImpulseParallel.atomicLoadInt(parErr, 0);
				if (errCode != IMPULSE_VM_OK) {
					ws.status = errCode;
					return;
				}
			} else {
				for (int u = 0; u < n; u++) {
					if (maskFrontier != null && !maskFrontier.contains(u))
						continue;
					int ru = parent[u];
					int rs = rel.csrRowOffset(u), re = rel.csrRowOffset(u + 1);
					if (!weighted) {
						for (int e = rs; e < re; e++) {
							int v = rel.csrColTarget(e);
							if (v < 0 || v >= n || v == u || (maskFrontier != null && !maskFrontier.contains(v)))
								continue;
							int rv = parent[v];
							if (ru != rv) {
								int a = Math.min(u, v), b = Math.max(u, v);
								double curRu = Double.longBitsToDouble(bestWBits[ru]);
								if (1.0 < curRu || (1.0 == curRu
										&& (bestU[ru] < 0 || a < bestU[ru] || (a == bestU[ru] && b < bestV[ru])))) {
									bestWBits[ru] = oneBits;
									bestU[ru] = a;
									bestV[ru] = b;
								}
								double curRv = Double.longBitsToDouble(bestWBits[rv]);
								if (1.0 < curRv || (1.0 == curRv
										&& (bestU[rv] < 0 || a < bestU[rv] || (a == bestU[rv] && b < bestV[rv])))) {
									bestWBits[rv] = oneBits;
									bestU[rv] = a;
									bestV[rv] = b;
								}
							}
						}
					} else {
						int wLen = (weightCol != null) ? weightCol.length : offWeightCol.count();
						for (int e = rs; e < re; e++) {
							int v = rel.csrColTarget(e);
							if (v < 0 || v >= n || v == u || (maskFrontier != null && !maskFrontier.contains(v)))
								continue;
							if (e >= wLen) {
								ws.status = IMPULSE_VM_ERR_OUT_OF_BOUNDS;
								return;
							}
							if (!spmvWeightValid(weightCol, offWeightCol, e)) {
								ws.status = IMPULSE_VM_ERR_INVALID_OPERAND;
								return;
							}
							double ew = spmvWeightVal(weightCol, offWeightCol, e);
							if (!Double.isFinite(ew) || ew < 0.0) {
								ws.status = IMPULSE_VM_ERR_INVALID_OPERAND;
								return;
							}
							int rv = parent[v];
							if (ru != rv) {
								int a = Math.min(u, v), b = Math.max(u, v);
								long ewBits = Double.doubleToRawLongBits(ew);
								double curRu = Double.longBitsToDouble(bestWBits[ru]);
								if (ew < curRu || (ew == curRu
										&& (bestU[ru] < 0 || a < bestU[ru] || (a == bestU[ru] && b < bestV[ru])))) {
									bestWBits[ru] = ewBits;
									bestU[ru] = a;
									bestV[ru] = b;
								}
								double curRv = Double.longBitsToDouble(bestWBits[rv]);
								if (ew < curRv || (ew == curRv
										&& (bestU[rv] < 0 || a < bestU[rv] || (a == bestU[rv] && b < bestV[rv])))) {
									bestWBits[rv] = ewBits;
									bestU[rv] = a;
									bestV[rv] = b;
								}
							}
						}
					}
				}
			}
			for (int c = 0; c < n; c++) {
				if (bestU[c] >= 0) {
					int ra = ufFind(parent, bestU[c]), rb = ufFind(parent, bestV[c]);
					if (ra != rb) {
						if (ra < rb)
							parent[rb] = ra;
						else
							parent[ra] = rb;
						totalW += Double.longBitsToDouble(bestWBits[c]);
						selected++;
						progress = true;
					}
				}
			}
		}
		ws.writeR(dst, SCALAR_F64, Double.doubleToRawLongBits(totalW));
		ws.zf = (selected == 0);
		ws.nf = false;
		ws.pc++;
		return;
	}

	private static void gkMsfConsiderPar(int cu, int a, int b, double ew, long ewBits, long[] bestWBits, int[] bestU,
			int[] bestV, int[] stripeLocks) {
		double curW = Double.longBitsToDouble(ImpulseParallel.atomicLoadLong(bestWBits, cu));
		if (ew > curW)
			return;
		int lk = cu & 1023;
		while (!ImpulseParallel.atomicCasInt(stripeLocks, lk, 0, 1)) {
			Thread.onSpinWait();
		}
		try {
			double lockedW = Double.longBitsToDouble(ImpulseParallel.atomicLoadLong(bestWBits, cu));
			if (ew < lockedW
					|| (ew == lockedW && (bestU[cu] < 0 || a < bestU[cu] || (a == bestU[cu] && b < bestV[cu])))) {
				bestU[cu] = a;
				bestV[cu] = b;
				ImpulseParallel.atomicStoreLong(bestWBits, cu, ewBits);
			}
		} finally {
			ImpulseParallel.atomicStoreReleaseInt(stripeLocks, lk, 0);
		}
	}

	private static void gkPprAcl(ImpulseWorkspace ws, ImpulseSnapshotView.RelView rel, ImpulseFrontier maskFrontier,
			int dst, int s1, int s2, int dom, int n, int words, int imm16Hi) {
		// Subop 13: .ppr_acl — Andersen-Chung-Lang Local Push PPR (fixed O(V) scratch)
		ImpulseFrontier fSrc = getF1Bit(ws, s1);
		if (fSrc == null)
			return;
		if (fSrc.domainId != dom) {
			ws.status = IMPULSE_VM_ERR_DOMAIN_MISMATCH;
			return;
		}
		if (!ws.isRValid(s2) || ws.readRType(s2) != SCALAR_F64) {
			ws.status = IMPULSE_VM_ERR_TYPE_MISMATCH;
			return;
		}
		final double alpha = Double.longBitsToDouble(ws.rRegs[s2]);
		if (Double.isNaN(alpha) || alpha <= 0.0 || alpha >= 1.0) {
			ws.status = IMPULSE_VM_ERR_INVALID_OPERAND;
			return;
		}
		final int expK = (imm16Hi == 0) ? 4 : Math.min(12, imm16Hi);
		final double eps = GK_POW10_NEG[expK];

		double[] out = ws.arena.allocDoubleZeroed(Math.max(1, n));
		double[] rArr = ws.arena.allocDoubleZeroed(Math.max(1, n));
		int[] outDeg = ws.arena.allocIntZeroed(Math.max(1, n));
		int[] q = ws.arena.allocInt(Math.max(1, n));
		long[] inQ = ws.arena.allocLongZeroed(words);
		for (int u = 0; u < n; u++) {
			if (maskFrontier != null && !maskFrontier.contains(u))
				continue;
			int rs = rel.csrRowOffset(u), re = rel.csrRowOffset(u + 1);
			if (maskFrontier == null) {
				outDeg[u] = re - rs;
			} else {
				int deg = 0;
				for (int e = rs; e < re; e++) {
					int v = rel.csrColTarget(e);
					if (v >= 0 && v < n && maskFrontier.contains(v))
						deg++;
				}
				outDeg[u] = deg;
			}
		}
		int seedCnt = 0;
		for (int u = 0; u < n; u++) {
			if (fSrc.contains(u) && (maskFrontier == null || maskFrontier.contains(u)))
				seedCnt++;
		}
		int qHead = 0, qTail = 0, qCnt = 0;
		if (seedCnt > 0) {
			double initR = 1.0 / (double) seedCnt;
			for (int u = 0; u < n; u++) {
				if (fSrc.contains(u) && (maskFrontier == null || maskFrontier.contains(u))) {
					rArr[u] = initR;
					double thresh = eps * (double) Math.max(1, outDeg[u]);
					if (rArr[u] >= thresh && ((inQ[u >>> 6] & (1L << (u & 63))) == 0L)) {
						inQ[u >>> 6] |= (1L << (u & 63));
						q[qTail] = u;
						qTail = (qTail + 1 == n) ? 0 : (qTail + 1);
						qCnt++;
					}
				}
			}
		}
		final long maxPushes = Math.max(100000L, 64L * (long) n);
		long pushes = 0L;
		while (qCnt > 0 && pushes < maxPushes) {
			int u = q[qHead];
			qHead = (qHead + 1 == n) ? 0 : (qHead + 1);
			qCnt--;
			inQ[u >>> 6] &= ~(1L << (u & 63));
			int deg = outDeg[u];
			double thresh = eps * (double) Math.max(1, deg);
			if (rArr[u] >= thresh) {
				pushes++;
				double ru = rArr[u];
				rArr[u] = 0.0;
				out[u] += alpha * ru;
				if (deg > 0) {
					double share = (1.0 - alpha) * ru / (double) deg;
					int rs = rel.csrRowOffset(u), re = rel.csrRowOffset(u + 1);
					for (int e = rs; e < re; e++) {
						int v = rel.csrColTarget(e);
						if (v >= 0 && v < n && (maskFrontier == null || maskFrontier.contains(v))) {
							rArr[v] += share;
							double vt = eps * (double) Math.max(1, outDeg[v]);
							if (rArr[v] >= vt && ((inQ[v >>> 6] & (1L << (v & 63))) == 0L)) {
								inQ[v >>> 6] |= (1L << (v & 63));
								q[qTail] = v;
								qTail = (qTail + 1 == n) ? 0 : (qTail + 1);
								qCnt++;
							}
						}
					}
				}
			}
		}
		long[] valid = ws.arena.allocLongZeroed(words);
		for (int i = 0; i < n; i++)
			valid[i >>> 6] |= (1L << (i & 63));
		ws.vVectors[dst] = ws.arena.allocF64(out, n, valid);
		ws.zf = (seedCnt == 0);
		ws.pc++;
		return;
	}

	private static void gkLinkPred(ImpulseWorkspace ws, ImpulseSnapshotView.RelView rel, ImpulseFrontier maskFrontier,
			int subop, int dst, int s1, int n, int words) {
		// Subops 14 & 15: .link_pred_cn (V_U64) / .link_pred_jaccard (V_F64)
		int rty = ws.readRType(s1);
		if (!ws.isRValid(s1) || (rty != SCALAR_I64 && rty != SCALAR_U64)) {
			ws.status = IMPULSE_VM_ERR_TYPE_MISMATCH;
			return;
		}
		long rawS = ws.rRegs[s1];
		if (rawS < 0L || rawS >= (long) n) {
			ws.status = IMPULSE_VM_ERR_OUT_OF_BOUNDS;
			return;
		}
		int sNode = (int) rawS;
		long[] nsBits = ws.arena.allocLongZeroed(words);
		int[] seen = ws.arena.allocIntZeroed(Math.max(1, n));
		int degS = 0;
		if (maskFrontier == null || maskFrontier.contains(sNode)) {
			int rs = rel.csrRowOffset(sNode), re = rel.csrRowOffset(sNode + 1);
			for (int e = rs; e < re; e++) {
				int w = rel.csrColTarget(e);
				if (w >= 0 && w < n && w != sNode && (maskFrontier == null || maskFrontier.contains(w))
						&& ((nsBits[w >>> 6] & (1L << (w & 63))) == 0L)) {
					nsBits[w >>> 6] |= (1L << (w & 63));
					degS++;
				}
			}
		}
		long[] outU64 = (subop == 14) ? ws.arena.allocLongZeroed(Math.max(1, n)) : null;
		double[] outF64 = (subop == 15) ? ws.arena.allocDoubleZeroed(Math.max(1, n)) : null;
		long[] valid = ws.arena.allocLongZeroed(words);
		int epoch = 0;
		boolean anyNz = false;
		for (int u = 0; u < n; u++) {
			if (maskFrontier != null && !maskFrontier.contains(u))
				continue;
			if (++epoch == 0) {
				Arrays.fill(seen, 0, n, 0);
				epoch = 1;
			}
			int cn = 0;
			int degU = 0;
			int rs = rel.csrRowOffset(u), re = rel.csrRowOffset(u + 1);
			for (int e = rs; e < re; e++) {
				int w = rel.csrColTarget(e);
				if (w >= 0 && w < n && w != u && (maskFrontier == null || maskFrontier.contains(w))
						&& seen[w] != epoch) {
					seen[w] = epoch;
					degU++;
					if ((nsBits[w >>> 6] & (1L << (w & 63))) != 0L)
						cn++;
				}
			}
			if (cn > 0)
				anyNz = true;
			if (subop == 14) {
				outU64[u] = cn;
			} else {
				int denom = degS + degU - cn;
				outF64[u] = (denom == 0) ? 0.0 : ((double) cn / (double) denom);
			}
			valid[u >>> 6] |= (1L << (u & 63));
		}
		ws.vVectors[dst] = (subop == 14) ? ws.arena.allocU64(outU64, n, valid) : ws.arena.allocF64(outF64, n, valid);
		ws.zf = !anyNz;
		ws.pc++;
		return;
	}

	private static void gkKcoreAndTriangles(ImpulseWorkspace ws, ImpulseSnapshotView.RelView rel,
			ImpulseFrontier maskFrontier, int subop, int dst, int dom, int n, int words, int imm16Hi) {
		// Fast path: when relation declares SECTION_FEAT_SIMPLE_UNDIRECTED and
		// unmasked,
		// run zero-copy directly on off-heap CSR with O(V) scratch (zero 2*E copy!).
		final boolean directCsr = rel.isSimpleUndirectedCsr() && maskFrontier == null;
		int[] adjOff = null;
		int[] adjNbrs = null;
		int[] adjEnd = null;
		if (!directCsr) {
			// Build deduplicated simple undirected adjacency in flat arena arrays (zero
			// heap collections)
			adjOff = ws.arena.allocIntZeroed(n + 1);
			for (int u = 0; u < n; u++) {
				if (maskFrontier != null && !maskFrontier.contains(u))
					continue;
				int s = rel.csrRowOffset(u), end = rel.csrRowOffset(u + 1);
				for (int e = s; e < end; e++) {
					int v = rel.csrColTarget(e);
					if (v != u && v >= 0 && v < n && (maskFrontier == null || maskFrontier.contains(v))) {
						adjOff[u + 1]++;
						adjOff[v + 1]++;
					}
				}
			}
			long totalAdjLong = 0L;
			for (int u = 0; u < n; u++) {
				totalAdjLong += (adjOff[u + 1] & 0xFFFFFFFFL);
				if (totalAdjLong > Integer.MAX_VALUE) {
					ws.status = IMPULSE_VM_ERR_BUFFER_OVERFLOW;
					return;
				}
				adjOff[u + 1] = (int) totalAdjLong;
			}
			int totalAdj = (int) totalAdjLong;
			adjNbrs = ws.arena.allocInt(Math.max(1, totalAdj));
			int[] writePos = ws.arena.allocInt(Math.max(1, n));
			System.arraycopy(adjOff, 0, writePos, 0, n);
			for (int u = 0; u < n; u++) {
				if (maskFrontier != null && !maskFrontier.contains(u))
					continue;
				int s = rel.csrRowOffset(u), end = rel.csrRowOffset(u + 1);
				for (int e = s; e < end; e++) {
					int v = rel.csrColTarget(e);
					if (v != u && v >= 0 && v < n && (maskFrontier == null || maskFrontier.contains(v))) {
						adjNbrs[writePos[u]++] = v;
						adjNbrs[writePos[v]++] = u;
					}
				}
			}
			adjEnd = ws.arena.allocInt(Math.max(1, n));
			final int dedupDop = ImpulseParallel.effectiveDop(ws, rel);
			if (dedupDop > 1 && n >= 2048) {
				final int[] aOffD = adjOff;
				final int[] aNbrsD = adjNbrs;
				final int[] aEndD = adjEnd;
				ImpulseParallel.parallelForChunks(dedupDop, n, 1024, (wid, uLoD, uHiD) -> {
					for (int u = uLoD; u < uHiD; u++) {
						int lo = aOffD[u], hi = aOffD[u + 1];
						if (hi - lo > 1) {
							Arrays.sort(aNbrsD, lo, hi);
							int w = lo + 1;
							for (int i = lo + 1; i < hi; i++) {
								if (aNbrsD[i] != aNbrsD[w - 1])
									aNbrsD[w++] = aNbrsD[i];
							}
							aEndD[u] = w;
						} else {
							aEndD[u] = hi;
						}
					}
				});
			} else {
				for (int u = 0; u < n; u++) {
					int lo = adjOff[u], hi = adjOff[u + 1];
					if (hi - lo > 1) {
						Arrays.sort(adjNbrs, lo, hi);
						int w = lo + 1;
						for (int i = lo + 1; i < hi; i++) {
							if (adjNbrs[i] != adjNbrs[w - 1])
								adjNbrs[w++] = adjNbrs[i];
						}
						adjEnd[u] = w;
					} else {
						adjEnd[u] = hi;
					}
				}
			}
		}

		switch (subop) {
			case 1 -> gkKcoreNums(ws, rel, maskFrontier, dst, n, words, directCsr, adjOff, adjNbrs, adjEnd);
			case 2 -> gkKcoreFrontier(ws, rel, maskFrontier, dst, dom, n, imm16Hi, directCsr, adjOff, adjNbrs, adjEnd);
			case 3, 4 -> gkTriCount(ws, rel, maskFrontier, subop, dst, n, words, directCsr, adjOff, adjNbrs, adjEnd);
			default -> ws.status = IMPULSE_VM_ERR_INVALID_OPCODE;
		}
	}

	private static void gkKcoreNums(ImpulseWorkspace ws, ImpulseSnapshotView.RelView rel, ImpulseFrontier maskFrontier,
			int dst, int n, int words, boolean directCsr, int[] adjOff, int[] adjNbrs, int[] adjEnd) {
		int[] deg = ws.arena.allocInt(Math.max(1, n));
		int[] core = ws.arena.allocIntZeroed(Math.max(1, n));
		boolean[] removed = ws.arena.allocBoolZeroed(Math.max(1, n));
		int activeCount = 0;
		int maxDeg = 0;
		for (int u = 0; u < n; u++) {
			if (maskFrontier != null && !maskFrontier.contains(u)) {
				deg[u] = -1;
				removed[u] = true;
			} else {
				int du = directCsr ? (rel.csrRowOffset(u + 1) - rel.csrRowOffset(u)) : (adjEnd[u] - adjOff[u]);
				deg[u] = du;
				if (du > maxDeg) {
					maxDeg = du;
				}
				activeCount++;
			}
		}
		int[] bin = ws.arena.allocIntZeroed(maxDeg + 1);
		for (int u = 0; u < n; u++) {
			if (!removed[u]) {
				bin[deg[u]]++;
			}
		}
		int startPos = 0;
		for (int d = 0; d <= maxDeg; d++) {
			int num = bin[d];
			bin[d] = startPos;
			startPos += num;
		}
		int[] pos = ws.arena.allocIntZeroed(Math.max(1, n));
		int[] vert = ws.arena.allocIntZeroed(Math.max(1, activeCount));
		for (int u = 0; u < n; u++) {
			if (!removed[u]) {
				int du = deg[u];
				int p = bin[du]++;
				pos[u] = p;
				vert[p] = u;
			}
		}
		for (int d = maxDeg; d >= 1; d--) {
			bin[d] = bin[d - 1];
		}
		bin[0] = 0;
		for (int idx = 0; idx < activeCount; idx++) {
			int v = vert[idx];
			int dv = deg[v];
			core[v] = dv;
			removed[v] = true;
			int lo = directCsr ? rel.csrRowOffset(v) : adjOff[v];
			int hi = directCsr ? rel.csrRowOffset(v + 1) : adjEnd[v];
			for (int i = lo; i < hi; i++) {
				int u = directCsr ? rel.csrColTarget(i) : adjNbrs[i];
				if (u >= 0 && u < n && !removed[u] && deg[u] > dv) {
					int du = deg[u];
					int pu = pos[u];
					int pw = bin[du];
					int wv = vert[pw];
					if (u != wv) {
						pos[u] = pw;
						vert[pu] = wv;
						pos[wv] = pu;
						vert[pw] = u;
					}
					bin[du]++;
					deg[u] = du - 1;
				}
			}
		}
		long[] out = ws.arena.allocLongZeroed(n);
		long[] valid = ws.arena.allocLongZeroed(words);
		boolean anyPos = false;
		for (int u = 0; u < n; u++) {
			if (maskFrontier == null || maskFrontier.contains(u)) {
				out[u] = core[u];
				valid[u >>> 6] |= (1L << (u & 63));
				if (core[u] > 0)
					anyPos = true;
			}
		}
		ws.vVectors[dst] = ws.arena.allocU64(out, n, valid);
		ws.zf = !anyPos;
		ws.pc++;
	}

	private static void gkKcoreFrontier(ImpulseWorkspace ws, ImpulseSnapshotView.RelView rel,
			ImpulseFrontier maskFrontier, int dst, int dom, int n, int imm16Hi, boolean directCsr, int[] adjOff,
			int[] adjNbrs, int[] adjEnd) {
		int kThresh = imm16Hi;
		int[] deg = ws.arena.allocInt(Math.max(1, n));
		int[] queue = ws.arena.allocInt(Math.max(1, n));
		boolean[] removed = ws.arena.allocBoolZeroed(Math.max(1, n));
		int qHead = 0, qTail = 0;
		for (int u = 0; u < n; u++) {
			if (maskFrontier != null && !maskFrontier.contains(u)) {
				removed[u] = true;
			} else {
				int du = directCsr ? (rel.csrRowOffset(u + 1) - rel.csrRowOffset(u)) : (adjEnd[u] - adjOff[u]);
				deg[u] = du;
				if (du < kThresh) {
					removed[u] = true;
					queue[qTail++] = u;
				}
			}
		}
		while (qHead < qTail) {
			int u = queue[qHead++];
			int lo = directCsr ? rel.csrRowOffset(u) : adjOff[u];
			int hi = directCsr ? rel.csrRowOffset(u + 1) : adjEnd[u];
			for (int i = lo; i < hi; i++) {
				int v = directCsr ? rel.csrColTarget(i) : adjNbrs[i];
				if (v >= 0 && v < n && !removed[v]) {
					if (--deg[v] < kThresh) {
						removed[v] = true;
						queue[qTail++] = v;
					}
				}
			}
		}
		int cnt = 0;
		for (int u = 0; u < n; u++) {
			if (!removed[u]) {
				queue[cnt++] = u;
			}
		}
		ws.fRegs[dst].initFromValidatedIds(dom, n, queue, cnt, ws.geometry, true);
		ws.setFInitialized(dst, true);
		ws.zf = (cnt == 0);
		ws.pc++;
	}

	private static void gkTriCount(ImpulseWorkspace ws, ImpulseSnapshotView.RelView rel, ImpulseFrontier maskFrontier,
			int subop, int dst, int n, int words, boolean directCsr, int[] adjOff, int[] adjNbrs, int[] adjEnd) {
		final long[] triU = (subop == 4) ? ws.arena.allocLongZeroed(n) : null;
		final int effDop = ImpulseParallel.effectiveDop(ws, rel);
		final ImpulseFrontier fmRef = maskFrontier;
		final int[] aOff = adjOff;
		final int[] aNbrs = adjNbrs;
		final int[] aEnd = adjEnd;
		final int[] dagOff = ws.arena.allocIntZeroed(n + 1);

		// Pass 1: count DODG out-degree per vertex
		if (effDop > 1 && n >= 2048) {
			ImpulseParallel.parallelForChunks(effDop, n, 1024, (wid, uLoB, uHiB) -> {
				for (int u = uLoB; u < uHiB; u++) {
					if (fmRef != null && !fmRef.contains(u))
						continue;
					int uLo = directCsr ? rel.csrRowOffset(u) : aOff[u];
					int uHi = directCsr ? rel.csrRowOffset(u + 1) : aEnd[u];
					int lu = uHi - uLo;
					if (lu < 2)
						continue;
					int cnt = 0;
					for (int iv = uLo; iv < uHi; iv++) {
						int v = directCsr ? rel.csrColTarget(iv) : aNbrs[iv];
						if (v < 0 || v >= n)
							continue;
						int lv = directCsr ? (rel.csrRowOffset(v + 1) - rel.csrRowOffset(v)) : (aEnd[v] - aOff[v]);
						if (lu < lv || (lu == lv && u < v))
							cnt++;
					}
					dagOff[u + 1] = cnt;
				}
			});
		} else {
			for (int u = 0; u < n; u++) {
				if (fmRef != null && !fmRef.contains(u))
					continue;
				int uLo = directCsr ? rel.csrRowOffset(u) : aOff[u];
				int uHi = directCsr ? rel.csrRowOffset(u + 1) : aEnd[u];
				int lu = uHi - uLo;
				if (lu < 2)
					continue;
				int cnt = 0;
				for (int iv = uLo; iv < uHi; iv++) {
					int v = directCsr ? rel.csrColTarget(iv) : aNbrs[iv];
					if (v < 0 || v >= n)
						continue;
					int lv = directCsr ? (rel.csrRowOffset(v + 1) - rel.csrRowOffset(v)) : (aEnd[v] - aOff[v]);
					if (lu < lv || (lu == lv && u < v))
						cnt++;
				}
				dagOff[u + 1] = cnt;
			}
		}

		long eDagLong = 0L;
		for (int u = 0; u < n; u++) {
			eDagLong += dagOff[u + 1];
			dagOff[u + 1] = (int) eDagLong;
		}
		// Cap transient DODG allocation at 512 MB (128M edges); fall back gracefully to
		// zero-O(E)-scratch streaming DODG-on-the-fly intersection on larger graphs.
		final boolean useDodg = (eDagLong <= 128_000_000L);
		final int eDag = useDodg ? (int) eDagLong : 0;
		final int[] dagNbrs = (useDodg && eDag > 0) ? ws.arena.allocInt(eDag) : null;

		// Pass 2: fill compact sorted N+(u) arrays
		if (useDodg && eDag > 0) {
			if (effDop > 1 && n >= 2048) {
				ImpulseParallel.parallelForChunks(effDop, n, 1024, (wid, uLoB, uHiB) -> {
					for (int u = uLoB; u < uHiB; u++) {
						int pos = dagOff[u];
						int endPos = dagOff[u + 1];
						if (pos == endPos)
							continue;
						int uLo = directCsr ? rel.csrRowOffset(u) : aOff[u];
						int uHi = directCsr ? rel.csrRowOffset(u + 1) : aEnd[u];
						int lu = uHi - uLo;
						for (int iv = uLo; iv < uHi; iv++) {
							int v = directCsr ? rel.csrColTarget(iv) : aNbrs[iv];
							if (v < 0 || v >= n)
								continue;
							int lv = directCsr ? (rel.csrRowOffset(v + 1) - rel.csrRowOffset(v)) : (aEnd[v] - aOff[v]);
							if (lu < lv || (lu == lv && u < v))
								dagNbrs[pos++] = v;
						}
					}
				});
			} else {
				for (int u = 0; u < n; u++) {
					int pos = dagOff[u];
					int endPos = dagOff[u + 1];
					if (pos == endPos)
						continue;
					int uLo = directCsr ? rel.csrRowOffset(u) : aOff[u];
					int uHi = directCsr ? rel.csrRowOffset(u + 1) : aEnd[u];
					int lu = uHi - uLo;
					for (int iv = uLo; iv < uHi; iv++) {
						int v = directCsr ? rel.csrColTarget(iv) : aNbrs[iv];
						if (v < 0 || v >= n)
							continue;
						int lv = directCsr ? (rel.csrRowOffset(v + 1) - rel.csrRowOffset(v)) : (aEnd[v] - aOff[v]);
						if (lu < lv || (lu == lv && u < v))
							dagNbrs[pos++] = v;
					}
				}
			}
		}

		// Pass 3: intersect compact sorted N+(u) and N+(v) (or zero-O(E)-scratch
		// streaming fallback)
		long totalTri = 0L;
		if (useDodg && eDag > 0) {
			if (effDop > 1 && n >= 2048) {
				final long[] workerTris = ws.arena.allocLongZeroed(effDop * 8);
				ImpulseParallel.parallelForChunks(effDop, n, 64, (wid, uLoB, uHiB) -> {
					long localTri = 0L;
					for (int u = uLoB; u < uHiB; u++) {
						int su = dagOff[u], eu = dagOff[u + 1];
						int du = eu - su;
						if (du < 2)
							continue;
						long uTris = 0L;
						for (int iv = su; iv < eu; iv++) {
							int v = dagNbrs[iv];
							int sv = dagOff[v], ev = dagOff[v + 1];
							int dv = ev - sv;
							if (dv == 0)
								continue;
							long vTris = 0L;
							if ((long) dv > (long) du * 16L) {
								for (int iu = su; iu < eu; iu++) {
									int w = dagNbrs[iu];
									if (Arrays.binarySearch(dagNbrs, sv, ev, w) >= 0) {
										localTri++;
										if (triU != null) {
											uTris++;
											vTris++;
											ImpulseParallel.atomicAddLong(triU, w, 1L);
										}
									}
								}
							} else if ((long) du > (long) dv * 16L) {
								for (int jv = sv; jv < ev; jv++) {
									int w = dagNbrs[jv];
									if (Arrays.binarySearch(dagNbrs, su, eu, w) >= 0) {
										localTri++;
										if (triU != null) {
											uTris++;
											vTris++;
											ImpulseParallel.atomicAddLong(triU, w, 1L);
										}
									}
								}
							} else {
								int iu = su, jv = sv;
								while (iu < eu && jv < ev) {
									int wu = dagNbrs[iu];
									int wv = dagNbrs[jv];
									if (wu < wv) {
										iu++;
									} else if (wv < wu) {
										jv++;
									} else {
										localTri++;
										if (triU != null) {
											uTris++;
											vTris++;
											ImpulseParallel.atomicAddLong(triU, wu, 1L);
										}
										iu++;
										jv++;
									}
								}
							}
							if (triU != null && vTris > 0L) {
								ImpulseParallel.atomicAddLong(triU, v, vTris);
							}
						}
						if (triU != null && uTris > 0L) {
							ImpulseParallel.atomicAddLong(triU, u, uTris);
						}
					}
					if (localTri > 0L) {
						workerTris[wid * 8] += localTri;
					}
				});
				for (int w = 0; w < effDop; w++) {
					totalTri += workerTris[w * 8];
				}
			} else {
				for (int u = 0; u < n; u++) {
					int su = dagOff[u], eu = dagOff[u + 1];
					int du = eu - su;
					if (du < 2)
						continue;
					for (int iv = su; iv < eu; iv++) {
						int v = dagNbrs[iv];
						int sv = dagOff[v], ev = dagOff[v + 1];
						int dv = ev - sv;
						if (dv == 0)
							continue;
						if ((long) dv > (long) du * 16L) {
							for (int iu = su; iu < eu; iu++) {
								int w = dagNbrs[iu];
								if (Arrays.binarySearch(dagNbrs, sv, ev, w) >= 0) {
									totalTri++;
									if (triU != null) {
										triU[u]++;
										triU[v]++;
										triU[w]++;
									}
								}
							}
						} else if ((long) du > (long) dv * 16L) {
							for (int jv = sv; jv < ev; jv++) {
								int w = dagNbrs[jv];
								if (Arrays.binarySearch(dagNbrs, su, eu, w) >= 0) {
									totalTri++;
									if (triU != null) {
										triU[u]++;
										triU[v]++;
										triU[w]++;
									}
								}
							}
						} else {
							int iu = su, jv = sv;
							while (iu < eu && jv < ev) {
								int wu = dagNbrs[iu];
								int wv = dagNbrs[jv];
								if (wu < wv) {
									iu++;
								} else if (wv < wu) {
									jv++;
								} else {
									totalTri++;
									if (triU != null) {
										triU[u]++;
										triU[v]++;
										triU[wu]++;
									}
									iu++;
									jv++;
								}
							}
						}
					}
				}
			}
		} else if (!useDodg) {
			totalTri = gkTriCountStreamingFallback(ws, rel, fmRef, directCsr, aOff, aNbrs, aEnd, triU, effDop, n);
		}
		if (subop == 3) {
			ws.writeR(dst, SCALAR_U64, totalTri);
			setScalarFlags(ws, true, totalTri);
			ws.pc++;
		} else {
			long[] valid = ws.arena.allocLongZeroed(words);
			for (int u = 0; u < n; u++) {
				if (maskFrontier == null || maskFrontier.contains(u)) {
					valid[u >>> 6] |= (1L << (u & 63));
				}
			}
			ws.vVectors[dst] = ws.arena.allocU64(triU, n, valid);
			ws.zf = (totalTri == 0L);
			ws.pc++;
		}
	}

	private static long gkTriCountStreamingFallback(ImpulseWorkspace ws, ImpulseSnapshotView.RelView rel,
			ImpulseFrontier fmRef, boolean directCsr, int[] aOff, int[] aNbrs, int[] aEnd, long[] triU, int effDop,
			int n) {
		if (effDop > 1 && n >= 2048) {
			final long[] workerTris = ws.arena.allocLongZeroed(effDop * 8);
			ImpulseParallel.parallelForChunks(effDop, n, 64, (wid, uLoB, uHiB) -> {
				long localTri = 0L;
				for (int u = uLoB; u < uHiB; u++) {
					if (fmRef != null && !fmRef.contains(u))
						continue;
					int uLo = directCsr ? rel.csrRowOffset(u) : aOff[u];
					int uHi = directCsr ? rel.csrRowOffset(u + 1) : aEnd[u];
					int lu = uHi - uLo;
					if (lu < 2)
						continue;
					long uTris = 0L;
					for (int iv = uLo; iv < uHi; iv++) {
						int v = directCsr ? rel.csrColTarget(iv) : aNbrs[iv];
						if (v < 0 || v >= n)
							continue;
						int vLo = directCsr ? rel.csrRowOffset(v) : aOff[v];
						int vHi = directCsr ? rel.csrRowOffset(v + 1) : aEnd[v];
						int lv = vHi - vLo;
						if (lv < 2 || !(lu < lv || (lu == lv && u < v)))
							continue;
						long vTris = 0L;
						if ((long) lv > (long) lu * 16L) {
							for (int iu = uLo; iu < uHi; iu++) {
								int w = directCsr ? rel.csrColTarget(iu) : aNbrs[iu];
								if (w < 0 || w >= n)
									continue;
								int lw = directCsr
										? (rel.csrRowOffset(w + 1) - rel.csrRowOffset(w))
										: (aEnd[w] - aOff[w]);
								if (!(lv < lw || (lv == lw && v < w)))
									continue;
								boolean found = directCsr
										? csrRowContains(rel, vLo, vHi, w)
										: (Arrays.binarySearch(aNbrs, vLo, vHi, w) >= 0);
								if (found) {
									localTri++;
									if (triU != null) {
										uTris++;
										vTris++;
										ImpulseParallel.atomicAddLong(triU, w, 1L);
									}
								}
							}
						} else {
							int iu = uLo, jv = vLo;
							while (iu < uHi && jv < vHi) {
								int wu = directCsr ? rel.csrColTarget(iu) : aNbrs[iu];
								int wv = directCsr ? rel.csrColTarget(jv) : aNbrs[jv];
								if (wu < wv) {
									iu++;
								} else if (wv < wu) {
									jv++;
								} else {
									if (wu >= 0 && wu < n) {
										int lw = directCsr
												? (rel.csrRowOffset(wu + 1) - rel.csrRowOffset(wu))
												: (aEnd[wu] - aOff[wu]);
										if (lv < lw || (lv == lw && v < wu)) {
											localTri++;
											if (triU != null) {
												uTris++;
												vTris++;
												ImpulseParallel.atomicAddLong(triU, wu, 1L);
											}
										}
									}
									iu++;
									jv++;
								}
							}
						}
						if (triU != null && vTris > 0L) {
							ImpulseParallel.atomicAddLong(triU, v, vTris);
						}
					}
					if (triU != null && uTris > 0L) {
						ImpulseParallel.atomicAddLong(triU, u, uTris);
					}
				}
				if (localTri > 0L) {
					workerTris[wid * 8] += localTri;
				}
			});
			long total = 0L;
			for (int w = 0; w < effDop; w++) {
				total += workerTris[w * 8];
			}
			return total;
		}
		long totalTri = 0L;
		for (int u = 0; u < n; u++) {
			if (fmRef != null && !fmRef.contains(u))
				continue;
			int uLo = directCsr ? rel.csrRowOffset(u) : aOff[u];
			int uHi = directCsr ? rel.csrRowOffset(u + 1) : aEnd[u];
			int lu = uHi - uLo;
			if (lu < 2)
				continue;
			for (int iv = uLo; iv < uHi; iv++) {
				int v = directCsr ? rel.csrColTarget(iv) : aNbrs[iv];
				if (v < 0 || v >= n)
					continue;
				int vLo = directCsr ? rel.csrRowOffset(v) : aOff[v];
				int vHi = directCsr ? rel.csrRowOffset(v + 1) : aEnd[v];
				int lv = vHi - vLo;
				if (lv < 2 || !(lu < lv || (lu == lv && u < v)))
					continue;
				if ((long) lv > (long) lu * 16L) {
					for (int iu = uLo; iu < uHi; iu++) {
						int w = directCsr ? rel.csrColTarget(iu) : aNbrs[iu];
						if (w < 0 || w >= n)
							continue;
						int lw = directCsr ? (rel.csrRowOffset(w + 1) - rel.csrRowOffset(w)) : (aEnd[w] - aOff[w]);
						if (!(lv < lw || (lv == lw && v < w)))
							continue;
						boolean found = directCsr
								? csrRowContains(rel, vLo, vHi, w)
								: (Arrays.binarySearch(aNbrs, vLo, vHi, w) >= 0);
						if (found) {
							totalTri++;
							if (triU != null) {
								triU[u]++;
								triU[v]++;
								triU[w]++;
							}
						}
					}
				} else {
					int iu = uLo, jv = vLo;
					while (iu < uHi && jv < vHi) {
						int wu = directCsr ? rel.csrColTarget(iu) : aNbrs[iu];
						int wv = directCsr ? rel.csrColTarget(jv) : aNbrs[jv];
						if (wu < wv) {
							iu++;
						} else if (wv < wu) {
							jv++;
						} else {
							if (wu >= 0 && wu < n) {
								int lw = directCsr
										? (rel.csrRowOffset(wu + 1) - rel.csrRowOffset(wu))
										: (aEnd[wu] - aOff[wu]);
								if (lv < lw || (lv == lw && v < wu)) {
									totalTri++;
									if (triU != null) {
										triU[u]++;
										triU[v]++;
										triU[wu]++;
									}
								}
							}
							iu++;
							jv++;
						}
					}
				}
			}
		}
		return totalTri;
	}

	private static void parUfLink(int[] parent, int u, int v) {
		int p1 = ImpulseParallel.atomicLoadInt(parent, u);
		int p2 = ImpulseParallel.atomicLoadInt(parent, v);
		while (p1 != p2) {
			int hi = Math.max(p1, p2);
			int lo = Math.min(p1, p2);
			if (ImpulseParallel.atomicCasInt(parent, hi, hi, lo)) {
				break;
			}
			p1 = ImpulseParallel.atomicLoadInt(parent, p1);
			p2 = ImpulseParallel.atomicLoadInt(parent, p2);
		}
	}

	private static void parUfCompress(int[] parent, int n, int effDop) {
		ImpulseParallel.parallelForChunks(effDop, n, 1024, (wid, lo, hi) -> {
			for (int u = lo; u < hi; u++) {
				int p = ImpulseParallel.atomicLoadInt(parent, u);
				int gp = ImpulseParallel.atomicLoadInt(parent, p);
				while (p != gp) {
					p = gp;
					gp = ImpulseParallel.atomicLoadInt(parent, p);
				}
				ImpulseParallel.atomicStoreInt(parent, u, p);
			}
		});
	}

	private static boolean csrRowContains(ImpulseSnapshotView.RelView rel, int lo, int hi, int target) {
		int l = lo, r = hi;
		while (l < r) {
			int mid = (l + r) >>> 1;
			int mv = rel.csrColTarget(mid);
			if (mv < target) {
				l = mid + 1;
			} else if (mv > target) {
				r = mid;
			} else {
				return true;
			}
		}
		return false;
	}
}
