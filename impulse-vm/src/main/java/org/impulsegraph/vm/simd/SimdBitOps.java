package org.impulsegraph.vm.simd;

/**
 * Shared pure-Java bit-extraction helper decoupled from
 * {@link ScalarSimdBackend} so {@link VectorSimdBackend} never loads
 * {@code ScalarSimdBackend} into the class hierarchy (preserving C2 CHA
 * monomorphism).
 */
final class SimdBitOps {

	private SimdBitOps() {
	}

	static int b2fExtractWords(long[] valid, long[] data, int n, int[] outIds) {
		int vwords = (n + 63) >>> 6;
		int cnt = 0;
		for (int w = 0; w < vwords; w++) {
			long m = ((valid != null) ? valid[w] : -1L) & data[w];
			int base = w << 6;
			int rem = n - base;
			if (rem < 64) {
				m &= (1L << rem) - 1L;
			}
			while (m != 0L) {
				int tz = Long.numberOfTrailingZeros(m);
				outIds[cnt++] = base + tz;
				m &= (m - 1L);
			}
		}
		return cnt;
	}
}
