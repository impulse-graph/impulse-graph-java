package org.impulsegraph.api.multilane;

import java.util.Arrays;

/**
 * Unified multi-word result of an {@code N}-lane (including {@code N > 64}) asymmetric counterfactual batch.
 * Stores {@code ceil(N / 64)} 64-bit mask words per reached node with zero 64-lane truncation.
 */
public final class MultiLaneBatchResult {
    private final int domainId;
    private final int laneCount;
    private final int wordCount;
    private final int baselineCount;
    private final int positiveCount;
    private final int negativeCount;
    private final long[] baselineMaskWords;
    private final long[] positiveMaskWords;
    private final long[] negativeMaskWords;
    private final long[] nodes;
    private final long[] masks; // flat [nodes.length * wordCount]

    public MultiLaneBatchResult(
            int domainId,
            int laneCount,
            int wordCount,
            int baselineCount,
            int positiveCount,
            int negativeCount,
            long[] baselineMaskWords,
            long[] positiveMaskWords,
            long[] negativeMaskWords,
            long[] nodes,
            long[] masks) {
        this.domainId = domainId;
        this.laneCount = laneCount;
        this.wordCount = wordCount;
        this.baselineCount = baselineCount;
        this.positiveCount = positiveCount;
        this.negativeCount = negativeCount;
        this.baselineMaskWords = baselineMaskWords;
        this.positiveMaskWords = positiveMaskWords;
        this.negativeMaskWords = negativeMaskWords;
        this.nodes = nodes;
        this.masks = masks;
    }

    public int domainId() { return domainId; }
    public int laneCount() { return laneCount; }
    public int wordCount() { return wordCount; }
    public int baselineCount() { return baselineCount; }
    public int positiveCount() { return positiveCount; }
    public int negativeCount() { return negativeCount; }
    public long[] nodes() { return nodes.clone(); }

    public long[] laneWordsFor(long nodeId) {
        int idx = Arrays.binarySearch(nodes, nodeId);
        if (idx < 0) return null;
        int off = idx * wordCount;
        return Arrays.copyOfRange(masks, off, off + wordCount);
    }

    public boolean isReachedInLane(long nodeId, int laneIdx) {
        if (laneIdx < 0 || laneIdx >= laneCount) return false;
        int idx = Arrays.binarySearch(nodes, nodeId);
        if (idx < 0) return false;
        int wi = laneIdx >>> 6;
        return ((masks[idx * wordCount + wi] >>> (laneIdx & 63)) & 1L) != 0L;
    }

    public long[] reachedNodesForLane(int laneIdx) {
        if (laneIdx < 0 || laneIdx >= laneCount) return new long[0];
        int wi = laneIdx >>> 6;
        long bit = 1L << (laneIdx & 63);
        int cnt = 0;
        for (int i = 0; i < nodes.length; i++) {
            if ((masks[i * wordCount + wi] & bit) != 0L) cnt++;
        }
        long[] out = new long[cnt];
        int p = 0;
        for (int i = 0; i < nodes.length; i++) {
            if ((masks[i * wordCount + wi] & bit) != 0L) out[p++] = nodes[i];
        }
        return out;
    }

    public int totalCountFor(long nodeId) {
        int idx = Arrays.binarySearch(nodes, nodeId);
        if (idx < 0) return 0;
        int off = idx * wordCount;
        int total = 0;
        for (int wi = 0; wi < wordCount; wi++) {
            total += Long.bitCount(masks[off + wi]);
        }
        return total;
    }

    public int positiveCountFor(long nodeId) {
        int idx = Arrays.binarySearch(nodes, nodeId);
        if (idx < 0) return 0;
        int off = idx * wordCount;
        int total = 0;
        for (int wi = 0; wi < wordCount; wi++) {
            total += Long.bitCount(masks[off + wi] & positiveMaskWords[wi]);
        }
        return total;
    }

    public int negativeCountFor(long nodeId) {
        int idx = Arrays.binarySearch(nodes, nodeId);
        if (idx < 0) return 0;
        int off = idx * wordCount;
        int total = 0;
        for (int wi = 0; wi < wordCount; wi++) {
            total += Long.bitCount(masks[off + wi] & negativeMaskWords[wi]);
        }
        return total;
    }

    public long[] quorumNodes(int minLanes) {
        int cnt = 0;
        for (int i = 0; i < nodes.length; i++) {
            int off = i * wordCount;
            int c = 0;
            for (int wi = 0; wi < wordCount; wi++) c += Long.bitCount(masks[off + wi]);
            if (c >= minLanes) cnt++;
        }
        long[] out = new long[cnt];
        int p = 0;
        for (int i = 0; i < nodes.length; i++) {
            int off = i * wordCount;
            int c = 0;
            for (int wi = 0; wi < wordCount; wi++) c += Long.bitCount(masks[off + wi]);
            if (c >= minLanes) out[p++] = nodes[i];
        }
        return out;
    }

    public long[] asymmetricQuorumNodes(int minPositive, int maxNegative) {
        int cnt = 0;
        for (int i = 0; i < nodes.length; i++) {
            int off = i * wordCount;
            int pos = 0, neg = 0;
            for (int wi = 0; wi < wordCount; wi++) {
                long mw = masks[off + wi];
                pos += Long.bitCount(mw & positiveMaskWords[wi]);
                neg += Long.bitCount(mw & negativeMaskWords[wi]);
            }
            if (pos >= minPositive && neg <= maxNegative) cnt++;
        }
        long[] out = new long[cnt];
        int p = 0;
        for (int i = 0; i < nodes.length; i++) {
            int off = i * wordCount;
            int pos = 0, neg = 0;
            for (int wi = 0; wi < wordCount; wi++) {
                long mw = masks[off + wi];
                pos += Long.bitCount(mw & positiveMaskWords[wi]);
                neg += Long.bitCount(mw & negativeMaskWords[wi]);
            }
            if (pos >= minPositive && neg <= maxNegative) out[p++] = nodes[i];
        }
        return out;
    }
}
