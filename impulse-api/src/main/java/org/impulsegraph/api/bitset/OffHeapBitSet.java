package org.impulsegraph.api.bitset;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import org.impulsegraph.api.memory.OffHeapArena;
import org.impulsegraph.api.memory.OffHeapSlice;

public class OffHeapBitSet implements ImpulseBitSet {
	private final OffHeapSlice slice;
	private final int bitCount;
	private final int wordCount;
	private final long lastWordMask;
	private int minWord;
	private int maxWord;

	public OffHeapBitSet(OffHeapArena arena, int bitCount) {
		if (bitCount < 0) {
			throw new IllegalArgumentException("bitCount must be >= 0: " + bitCount);
		}
		this.bitCount = bitCount;
		this.wordCount = (int) (((long) bitCount + 63L) >>> 6);
		int rem = bitCount & 63;
		this.lastWordMask = (rem == 0) ? -1L : ((1L << rem) - 1L);
		this.slice = arena.allocate((long) this.wordCount * 8L, 8L);
		this.minWord = this.wordCount;
		this.maxWord = -1;
	}

	public OffHeapBitSet(OffHeapSlice preAllocated, int bitCount, boolean isZeroed) {
		if (bitCount < 0) {
			throw new IllegalArgumentException("bitCount must be >= 0: " + bitCount);
		}
		this.bitCount = bitCount;
		this.wordCount = (int) (((long) bitCount + 63L) >>> 6);
		int rem = bitCount & 63;
		this.lastWordMask = (rem == 0) ? -1L : ((1L << rem) - 1L);
		long requiredBytes = (long) this.wordCount * 8L;
		if (preAllocated == null || preAllocated.byteSize() < requiredBytes) {
			throw new IllegalArgumentException("preAllocated slice too small: required " + requiredBytes + " bytes");
		}
		this.slice = preAllocated;
		this.minWord = isZeroed ? this.wordCount : 0;
		this.maxWord = isZeroed ? -1 : (this.wordCount - 1);
	}

	public OffHeapBitSet(OffHeapSlice preAllocated, int bitCount) {
		this(preAllocated, bitCount, true);
	}

	public static OffHeapBitSet heapBacked(int bitCount) {
		int cap = Math.max(0, bitCount);
		int words = (int) (((long) cap + 63L) >>> 6);
		return new OffHeapBitSet(OffHeapSlice.ofArray(new long[words]), cap, true);
	}

	public static OffHeapBitSet heapCopy(ImpulseBitSet src) {
		if (src == null) {
			return heapBacked(0);
		}
		int maxBit = -1;
		for (int u = src.nextSetBit(0); u >= 0; u = src.nextSetBit(u + 1)) {
			maxBit = u;
		}
		int cap = (src instanceof OffHeapBitSet obs) ? Math.max(obs.bitCount(), maxBit + 1) : Math.max(1, maxBit + 1);
		OffHeapBitSet copy = heapBacked(cap);
		for (int u = src.nextSetBit(0); u >= 0; u = src.nextSetBit(u + 1)) {
			copy.set(u);
		}
		return copy;
	}

	public OffHeapBitSet(Arena arena, int bitCount) {
		this(OffHeapArena.wrap(arena, false), bitCount);
	}

	public OffHeapBitSet(MemorySegment preAllocated, int bitCount) {
		this(preAllocated, bitCount, false);
	}

	public OffHeapBitSet(MemorySegment preAllocated, int bitCount, boolean isZeroed) {
		this(preAllocated != null ? OffHeapSlice.of(preAllocated) : null, bitCount, isZeroed);
	}

	public int wordCount() {
		return wordCount;
	}

	public int bitCount() {
		return bitCount;
	}

	public int maxPossibleCardinality() {
		if (minWord > maxWord) {
			return 0;
		}
		long span = (long) (maxWord - minWord + 1) << 6;
		return (int) Math.min(bitCount, Math.min(Integer.MAX_VALUE, span));
	}

	@Override
	public void set(int bitIndex) {
		if (bitIndex < 0 || bitIndex >= bitCount)
			return;
		int wordIndex = bitIndex >> 6;
		long word = slice.getLongAtIndexLE(wordIndex);
		slice.setLongAtIndexLE(wordIndex, word | (1L << bitIndex));
		if (wordIndex < minWord)
			minWord = wordIndex;
		if (wordIndex > maxWord)
			maxWord = wordIndex;
	}

	@Override
	public boolean get(int bitIndex) {
		if (bitIndex < 0 || bitIndex >= bitCount)
			return false;
		int wordIndex = bitIndex >> 6;
		if (wordIndex < minWord || wordIndex > maxWord)
			return false;
		long word = slice.getLongAtIndexLE(wordIndex);
		return (word & (1L << bitIndex)) != 0;
	}

	@Override
	public void clear(int bitIndex) {
		if (bitIndex < 0 || bitIndex >= bitCount)
			return;
		int wordIndex = bitIndex >> 6;
		if (wordIndex >= minWord && wordIndex <= maxWord) {
			long word = slice.getLongAtIndexLE(wordIndex);
			long updated = word & ~(1L << bitIndex);
			slice.setLongAtIndexLE(wordIndex, updated);
			if (updated == 0L && (wordIndex == minWord || wordIndex == maxWord)) {
				tightenBounds();
			}
		}
	}

	@Override
	public void clear() {
		if (minWord <= maxWord) {
			int start = Math.max(0, minWord);
			int end = Math.min(wordCount - 1, maxWord);
			if (start <= end) {
				slice.slice((long) start * 8L, (long) (end - start + 1) * 8L).fill((byte) 0);
			}
			minWord = wordCount;
			maxWord = -1;
		}
	}

	@Override
	public boolean isEmpty() {
		if (minWord > maxWord)
			return true;
		for (int i = minWord; i <= maxWord; i++) {
			if (slice.getLongAtIndexLE(i) != 0L) {
				return false;
			}
		}
		minWord = wordCount;
		maxWord = -1;
		return true;
	}

	@Override
	public long cardinality() {
		if (minWord > maxWord)
			return 0L;
		long count = 0;
		for (int i = minWord; i <= maxWord; i++) {
			count += Long.bitCount(slice.getLongAtIndexLE(i));
		}
		return count;
	}

	@Override
	public int nextSetBit(int fromIndex) {
		if (fromIndex < 0 || fromIndex >= bitCount || minWord > maxWord)
			return -1;
		int u = fromIndex >> 6;
		if (u > maxWord || u >= wordCount)
			return -1;

		long word;
		if (u < minWord) {
			u = minWord;
			word = slice.getLongAtIndexLE(u);
		} else {
			word = slice.getLongAtIndexLE(u) & (0xffffffffffffffffL << fromIndex);
		}
		int limit = Math.min(maxWord, wordCount - 1);
		while (true) {
			if (word != 0L) {
				int idx = (u * 64) + Long.numberOfTrailingZeros(word);
				return idx < bitCount ? idx : -1;
			}
			if (++u > limit)
				return -1;
			word = slice.getLongAtIndexLE(u);
		}
	}

	@Override
	public boolean isSubsetOf(ImpulseBitSet other) {
		if (minWord > maxWord)
			return true;
		if (other instanceof OffHeapBitSet o) {
			int end = Math.min(this.maxWord, this.wordCount - 1);
			for (int w = this.minWord; w <= end; w++) {
				long sw = this.slice.getLongAtIndexLE(w);
				if (sw != 0L) {
					if (w < o.minWord || w > o.maxWord || w >= o.wordCount)
						return false;
					long dw = o.slice.getLongAtIndexLE(w);
					if ((sw & ~dw) != 0L)
						return false;
				}
			}
			return true;
		}
		return ImpulseBitSet.super.isSubsetOf(other);
	}

	@Override
	public void or(ImpulseBitSet set) {
		if (set instanceof OffHeapBitSet other) {
			if (other.minWord > other.maxWord)
				return;
			int startW = Math.max(0, other.minWord);
			int endW = Math.min(this.wordCount - 1, other.maxWord);
			if (startW > endW)
				return;
			if (startW < this.minWord)
				this.minWord = startW;
			if (endW > this.maxWord)
				this.maxWord = endW;

			for (int w = startW; w <= endW; w++) {
				long w1 = this.slice.getLongAtIndexLE(w);
				long w2 = other.slice.getLongAtIndexLE(w);
				long combined = w1 | w2;
				if (w == this.wordCount - 1) {
					combined &= this.lastWordMask;
				}
				this.slice.setLongAtIndexLE(w, combined);
			}
			tightenBounds();
		} else {
			for (int i = set.nextSetBit(0); i >= 0; i = set.nextSetBit(i + 1)) {
				this.set(i);
			}
		}
	}

	@Override
	public void and(ImpulseBitSet set) {
		if (set instanceof OffHeapBitSet other) {
			if (this.minWord > this.maxWord)
				return;
			if (other.minWord > other.maxWord) {
				this.clear();
				return;
			}
			int startW = Math.max(this.minWord, other.minWord);
			int endW = Math.min(this.maxWord, Math.min(this.wordCount - 1, other.maxWord));
			if (startW > endW) {
				this.clear();
				return;
			}
			for (int w = this.minWord; w < startW; w++) {
				this.slice.setLongAtIndexLE(w, 0L);
			}
			for (int w = endW + 1; w <= this.maxWord; w++) {
				this.slice.setLongAtIndexLE(w, 0L);
			}
			for (int w = startW; w <= endW; w++) {
				long w1 = this.slice.getLongAtIndexLE(w);
				long w2 = other.slice.getLongAtIndexLE(w);
				this.slice.setLongAtIndexLE(w, w1 & w2);
			}
			this.minWord = startW;
			this.maxWord = endW;
			tightenBounds();
		} else {
			for (int i = this.nextSetBit(0); i >= 0; i = this.nextSetBit(i + 1)) {
				if (!set.get(i)) {
					this.clear(i);
				}
			}
		}
	}

	@Override
	public void andNot(ImpulseBitSet set) {
		if (set instanceof OffHeapBitSet other) {
			if (this.minWord > this.maxWord || other.minWord > other.maxWord)
				return;
			int startW = Math.max(this.minWord, other.minWord);
			int endW = Math.min(this.maxWord, Math.min(this.wordCount - 1, other.maxWord));
			if (startW > endW)
				return;
			for (int w = startW; w <= endW; w++) {
				long w1 = this.slice.getLongAtIndexLE(w);
				long w2 = other.slice.getLongAtIndexLE(w);
				this.slice.setLongAtIndexLE(w, w1 & ~w2);
			}
			tightenBounds();
		} else {
			for (int i = set.nextSetBit(0); i >= 0; i = set.nextSetBit(i + 1)) {
				this.clear(i);
			}
		}
	}

	private void tightenBounds() {
		while (minWord <= maxWord && slice.getLongAtIndexLE(minWord) == 0L) {
			minWord++;
		}
		while (maxWord >= minWord && slice.getLongAtIndexLE(maxWord) == 0L) {
			maxWord--;
		}
		if (minWord > maxWord) {
			minWord = wordCount;
			maxWord = -1;
		}
	}

	@Override
	public void forEachSetBit(java.util.function.IntConsumer action) {
		if (minWord > maxWord)
			return;
		int limit = Math.min(maxWord, wordCount - 1);
		for (int u = minWord; u <= limit; u++) {
			long word = slice.getLongAtIndexLE(u);
			while (word != 0) {
				int t = Long.numberOfTrailingZeros(word);
				int idx = (u * 64) + t;
				if (idx < bitCount) {
					action.accept(idx);
				}
				word &= ~(1L << t);
			}
		}
	}
}
