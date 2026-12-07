package org.impulsegraph.vm;

import org.impulsegraph.api.memory.OffHeapArena;
import org.impulsegraph.api.memory.OffHeapSlice;
import java.util.Map;

/**
 * Test-only off-heap fixture builder for ImpulseVM v0.11.0 compliance and unit
 * tests.
 *
 * <p>
 * Packs in-memory test CSR arrays (and optionally CSC arrays when
 * {@code buildCsc} is explicitly requested) into off-heap {@link OffHeapSlice}s
 * so production VM opcodes maintain a single zero-copy off-heap execution path
 * with zero topology synthesis.
 */
public final class ImpulseOffHeapFixtureBuilder {

	private static final OffHeapArena SHARED_TEST_ARENA = OffHeapArena.ofAuto();

	private ImpulseOffHeapFixtureBuilder() {
	}

	public static ImpulseSnapshotView.RelView buildRel(int relId, int srcDom, int tgtDom, int tgtDomCard, int[] rowOff,
			long[] colTgt, Map<Integer, ImpulseVector> edgeAttrs, boolean hasCsr, boolean hasCsc, boolean hasCoo,
			boolean hasDense, boolean buildCscSegments) {
		return buildRel(SHARED_TEST_ARENA, relId, srcDom, tgtDom, tgtDomCard, rowOff, colTgt, edgeAttrs, hasCsr, hasCsc,
				hasCoo, hasDense, buildCscSegments);
	}

	public static ImpulseSnapshotView.RelView buildRel(OffHeapArena arena, int relId, int srcDom, int tgtDom,
			int tgtDomCard, int[] rowOff, long[] colTgt, Map<Integer, ImpulseVector> edgeAttrs, boolean hasCsr,
			boolean hasCsc, boolean hasCoo, boolean hasDense, boolean buildCscSegments) {
		return buildRel(arena, relId, srcDom, tgtDom, tgtDomCard, rowOff, colTgt, null, null, null, (byte) 0, edgeAttrs,
				hasCsr, hasCsc, hasCoo, hasDense, buildCscSegments);
	}

	public static ImpulseSnapshotView.RelView buildRel(int relId, int srcDom, int tgtDom, int tgtDomCard, int[] rowOff,
			long[] colTgt, int[] cooSrcs, long[] cooTgts, long[] cooEdgeIds, byte cooOrder,
			Map<Integer, ImpulseVector> edgeAttrs, boolean hasCsr, boolean hasCsc, boolean hasCoo, boolean hasDense,
			boolean buildCscSegments) {
		return buildRel(SHARED_TEST_ARENA, relId, srcDom, tgtDom, tgtDomCard, rowOff, colTgt, cooSrcs, cooTgts,
				cooEdgeIds, cooOrder, edgeAttrs, hasCsr, hasCsc, hasCoo, hasDense, buildCscSegments);
	}

	public static ImpulseSnapshotView.RelView buildRel(OffHeapArena arena, int relId, int srcDom, int tgtDom,
			int tgtDomCard, int[] rowOff, long[] colTgt, int[] cooSrcs, long[] cooTgts, long[] cooEdgeIds,
			byte cooOrder, Map<Integer, ImpulseVector> edgeAttrs, boolean hasCsr, boolean hasCsc, boolean hasCoo,
			boolean hasDense, boolean buildCscSegments) {
		int nSrc = rowOff != null && rowOff.length > 0 ? rowOff.length - 1 : 0;
		int nEdges = colTgt != null ? colTgt.length : 0;

		OffHeapSlice csrOffSeg = arena.allocate((long) (nSrc + 1) * 4L, 8L);
		for (int i = 0; i <= nSrc; i++) {
			csrOffSeg.setIntAtIndexLE(i, rowOff[i]);
		}
		OffHeapSlice csrColSeg = arena.allocate(Math.max(4L, (long) nEdges * 4L), 8L);
		for (int e = 0; e < nEdges; e++) {
			csrColSeg.setIntAtIndexLE(e, (int) colTgt[e]);
		}

		OffHeapSlice cscOffSeg = null;
		OffHeapSlice cscSrcSeg = null;
		OffHeapSlice cscEidSeg = null;
		int cscNodeCount = 0;
		if (buildCscSegments) {
			int nTgt = Math.max(0, tgtDomCard);
			cscNodeCount = nTgt;
			int[] deg = new int[nTgt + 1];
			for (int u = 0; u < nSrc; u++) {
				int s = rowOff[u];
				int end = rowOff[u + 1];
				for (int e = s; e < end; e++) {
					int v = (int) colTgt[e];
					if (v >= 0 && v < nTgt)
						deg[v + 1]++;
				}
			}
			for (int v = 0; v < nTgt; v++)
				deg[v + 1] += deg[v];
			int[] cur = deg.clone();
			int[] srcs = new int[nEdges];
			int[] eids = new int[nEdges];
			for (int u = 0; u < nSrc; u++) {
				int s = rowOff[u];
				int end = rowOff[u + 1];
				for (int e = s; e < end; e++) {
					int v = (int) colTgt[e];
					if (v >= 0 && v < nTgt) {
						int pos = cur[v]++;
						srcs[pos] = u;
						eids[pos] = e;
					}
				}
			}
			cscOffSeg = arena.allocate((long) (nTgt + 1) * 4L, 8L);
			for (int i = 0; i <= nTgt; i++) {
				cscOffSeg.setIntAtIndexLE(i, deg[i]);
			}
			cscSrcSeg = arena.allocate(Math.max(4L, (long) nEdges * 4L), 8L);
			cscEidSeg = arena.allocate(Math.max(4L, (long) nEdges * 4L), 8L);
			for (int e = 0; e < nEdges; e++) {
				cscSrcSeg.setIntAtIndexLE(e, srcs[e]);
				cscEidSeg.setIntAtIndexLE(e, eids[e]);
			}
		}

		OffHeapSlice cooSrcSeg = null;
		OffHeapSlice cooTgtSeg = null;
		OffHeapSlice cooEidSeg = null;
		int cooCount = 0;
		if (hasCoo && cooSrcs != null && cooTgts != null) {
			cooCount = Math.min(cooSrcs.length, cooTgts.length);
			cooSrcSeg = arena.allocate(Math.max(4L, (long) cooCount * 4L), 8L);
			cooTgtSeg = arena.allocate(Math.max(4L, (long) cooCount * 4L), 8L);
			for (int i = 0; i < cooCount; i++) {
				cooSrcSeg.setIntAtIndexLE(i, cooSrcs[i]);
				cooTgtSeg.setIntAtIndexLE(i, (int) cooTgts[i]);
			}
			if (cooEdgeIds != null && cooEdgeIds.length >= cooCount) {
				cooEidSeg = arena.allocate(Math.max(4L, (long) cooCount * 4L), 8L);
				for (int i = 0; i < cooCount; i++) {
					cooEidSeg.setIntAtIndexLE(i, (int) cooEdgeIds[i]);
				}
			}
		}

		return new ImpulseSnapshotView.RelView(relId, srcDom, tgtDom, csrOffSeg, csrColSeg, cscOffSeg, cscSrcSeg,
				cscEidSeg, cooSrcSeg, cooTgtSeg, cooEidSeg, (byte) 4, (byte) 4, (byte) 4, (byte) 4, cooOrder, nSrc,
				cscNodeCount, nEdges, cooCount, edgeAttrs, null, hasCsr, hasCsc, hasCoo, hasDense);
	}
}
