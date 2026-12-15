package org.impulsegraph.vm.multilane;

import org.impulsegraph.api.multilane.CounterfactualLaneSpec;
import org.impulsegraph.api.multilane.CounterfactualPolarity;
import org.impulsegraph.api.multilane.MultiLaneBatchResult;
import org.impulsegraph.vm.ImpulseFrontier;
import org.impulsegraph.vm.ImpulseInterpreter;
import org.impulsegraph.vm.ImpulseIsaTables;
import org.impulsegraph.vm.ImpulseSnapshotView;
import org.impulsegraph.vm.ImpulseVector;
import org.impulsegraph.vm.ImpulseWorkspace;

import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Chunked {@code N > 64} multi-lane counterfactual executor over native 64-lane Pillar 5 VM opcodes
 * ({@code OP_LANE_WALK} subops {@code 7} and {@code 9}), matching C++ {@code vm_multilane_batch.cpp} bit-for-bit.
 */
public final class MultiLaneBatchExecutor {

    private MultiLaneBatchExecutor() {}

    private static long packWord(int op, int sub, int flags, int dst, int s1, int s2, int s3, int immLo, int immHi) {
        return (op & 0xFFL)
                | ((sub & 0xFL) << 8)
                | ((flags & 0xFL) << 12)
                | ((s1 & 0xFL) << 16)
                | ((dst & 0xFL) << 20)
                | ((s3 & 0xFL) << 24)
                | ((s2 & 0xFL) << 28)
                | ((immLo & 0xFFFFL) << 32)
                | ((immHi & 0xFFFFL) << 48);
    }

    public static MultiLaneBatchResult execute(
            ImpulseSnapshotView snap,
            int relId,
            int walkSubop,
            long[] defaultSeeds,
            List<CounterfactualLaneSpec> lanes) {
        if (walkSubop != 7 && walkSubop != 9) {
            throw new IllegalArgumentException("walkSubop must be 7 (fwd_edge_masked) or 9 (both_fixpoint_star_masked)");
        }
        if (relId < 0 || relId >= snap.relations.length || snap.relations[relId] == null) {
            throw new IllegalArgumentException("Unknown relation id: " + relId);
        }
        ImpulseSnapshotView.RelView rel = snap.relations[relId];
        int edgeCount = Math.toIntExact(rel.edgeCount);
        int srcDom = rel.srcDom;
        int outDom = (walkSubop == 9) ? rel.srcDom : rel.tgtDom;
        int srcCard = Math.toIntExact(snap.domainCards[srcDom]);

        int nLanes = lanes.size();
        int nWords = (nLanes == 0) ? 0 : ((nLanes + 63) / 64);
        long[] baselineWords = new long[nWords];
        long[] positiveWords = new long[nWords];
        long[] negativeWords = new long[nWords];
        int baselineCount = 0;
        int positiveCount = 0;
        int negativeCount = 0;

        Set<Integer> candidateEdges = new HashSet<>();
        for (int i = 0; i < nLanes; i++) {
            int wi = i >>> 6;
            long bit = 1L << (i & 63);
            CounterfactualLaneSpec spec = lanes.get(i);
            switch (spec.polarity()) {
                case BASELINE -> {
                    baselineCount++;
                    baselineWords[wi] |= bit;
                }
                case POSITIVE -> {
                    positiveCount++;
                    positiveWords[wi] |= bit;
                    for (long e : spec.edgeIds()) {
                        if (e < 0 || e >= edgeCount) {
                            throw new IllegalArgumentException("Candidate edge out of bounds: " + e);
                        }
                        candidateEdges.add((int) e);
                    }
                }
                case NEGATIVE -> {
                    negativeCount++;
                    negativeWords[wi] |= bit;
                    for (long e : spec.edgeIds()) {
                        if (e < 0 || e >= edgeCount) {
                            throw new IllegalArgumentException("Tripped edge out of bounds: " + e);
                        }
                    }
                }
            }
        }

        if (nLanes == 0) {
            return new MultiLaneBatchResult(outDom, 0, 0, 0, 0, 0,
                    baselineWords, positiveWords, negativeWords, new long[0], new long[0]);
        }

        long[] prog = new long[] {
                packWord(ImpulseIsaTables.OP_LANE_WALK, walkSubop, 0, /*dst=*/1, /*s1=*/0, /*s2=*/0, /*s3=*/0, relId, 0),
                packWord(ImpulseIsaTables.OP_HALT, 0, 0, 0, 0, 0, 0, 0, 0)
        };

        int[] domainCardsInt = new int[snap.domainCards.length];
        for (int i = 0; i < snap.domainCards.length; i++) {
            domainCardsInt[i] = Math.toIntExact(snap.domainCards[i]);
        }
        ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(domainCardsInt, snap);
        ImpulseWorkspace ws = new ImpulseWorkspace(2 * 1024 * 1024);
        long[] chunkEdgeMask = new long[edgeCount];
        long[] allValidBits = new long[Math.max(1, (edgeCount + 63) >>> 6)];
        Arrays.fill(allValidBits, -1L);
        if ((edgeCount & 63) != 0) {
            allValidBits[allValidBits.length - 1] = (1L << (edgeCount & 63)) - 1L;
        }

        TreeMap<Long, long[]> merged = new TreeMap<>();
        long[] effDefaultSeeds = (defaultSeeds == null) ? new long[0] : defaultSeeds;

        for (int chunk = 0; chunk < nWords; chunk++) {
            int laneBase = chunk * 64;
            int kc = Math.min(64, nLanes - laneBase);
            long activeMask = (kc == 64) ? -1L : ((1L << kc) - 1L);

            Arrays.fill(chunkEdgeMask, activeMask);
            for (int ce : candidateEdges) {
                chunkEdgeMask[ce] = 0L;
            }
            for (int b = 0; b < kc; b++) {
                CounterfactualLaneSpec spec = lanes.get(laneBase + b);
                long bit = 1L << b;
                if (spec.polarity() == CounterfactualPolarity.POSITIVE) {
                    for (long e : spec.edgeIds()) {
                        chunkEdgeMask[(int) e] |= bit;
                    }
                } else if (spec.polarity() == CounterfactualPolarity.NEGATIVE) {
                    for (long e : spec.edgeIds()) {
                        chunkEdgeMask[(int) e] &= ~bit;
                    }
                }
            }

            TreeMap<Long, Long> seedMap = new TreeMap<>();
            for (int b = 0; b < kc; b++) {
                CounterfactualLaneSpec spec = lanes.get(laneBase + b);
                long[] sNodes = (spec.seedNodes().length == 0) ? effDefaultSeeds : spec.seedNodes();
                long bit = 1L << b;
                for (long u : sNodes) {
                    if (u < 0 || u >= srcCard) {
                        throw new IllegalArgumentException("Seed node out of bounds: " + u);
                    }
                    seedMap.merge(u, bit, (a, c) -> a | c);
                }
            }

            ws.reset();
            int scnt = seedMap.size();
            long[] sNodesArr = new long[scnt];
            long[] sMasksArr = new long[scnt];
            int idx = 0;
            for (Map.Entry<Long, Long> e : seedMap.entrySet()) {
                sNodesArr[idx] = e.getKey();
                sMasksArr[idx] = e.getValue();
                idx++;
            }
            int allocW = (kc <= 8) ? 8 : ((kc <= 16) ? 16 : ((kc <= 32) ? 32 : 64));
            ws.fRegs[0].initMultiLane(srcDom, srcCard, allocW, kc, sNodesArr, sMasksArr, ws.geometry);
            ws.setFInitialized(0, true);
            ws.vVectors[0] = ImpulseVector.ofU64(chunkEdgeMask, allValidBits);

            int rc = ImpulseInterpreter.executeValidated(prog, bind, ws, 1_000_000L);
            if (rc != ImpulseIsaTables.IMPULSE_VM_OK) {
                throw new IllegalStateException("MultiLaneBatchExecutor VM chunk " + chunk + " failed with status=" + rc);
            }

            ImpulseFrontier outF = ws.fRegs[1];
            for (int i = 0; i < outF.mlCount; i++) {
                long m = outF.mlMasks[i] & activeMask;
                if (m == 0L) continue;
                long[] words = merged.computeIfAbsent(outF.mlNodes[i], k -> new long[nWords]);
                words[chunk] |= m;
            }
        }

        long[] outNodes = new long[merged.size()];
        long[] outMasks = new long[merged.size() * nWords];
        int p = 0;
        for (Map.Entry<Long, long[]> e : merged.entrySet()) {
            outNodes[p] = e.getKey();
            System.arraycopy(e.getValue(), 0, outMasks, p * nWords, nWords);
            p++;
        }
        return new MultiLaneBatchResult(
                outDom, nLanes, nWords, baselineCount, positiveCount, negativeCount,
                baselineWords, positiveWords, negativeWords, outNodes, outMasks);
    }
}
