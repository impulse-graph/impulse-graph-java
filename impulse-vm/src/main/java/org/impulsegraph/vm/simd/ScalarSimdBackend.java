package org.impulsegraph.vm.simd;

/**
 * Pure {@code java.base} scalar fallback implementation of {@link SimdBackend}.
 * Used automatically when {@code --add-modules jdk.incubator.vector} is not
 * enabled or when {@code -Dimpulse.simd=false} is specified for differential
 * testing.
 */
public final class ScalarSimdBackend implements SimdBackend {

	public static final ScalarSimdBackend INSTANCE = new ScalarSimdBackend();

	private ScalarSimdBackend() {
	}

	@Override
	public boolean isVectorized() {
		return false;
	}

	@Override
	public void f64ArithVec(int subop, double[] a, double[] b, double[] out, int n) {
		switch (subop) {
			case 0 -> {
				for (int i = 0; i < n; i++)
					out[i] = a[i] + b[i];
			}
			case 1 -> {
				for (int i = 0; i < n; i++)
					out[i] = a[i] - b[i];
			}
			case 2 -> {
				for (int i = 0; i < n; i++)
					out[i] = a[i] * b[i];
			}
			case 3 -> {
				for (int i = 0; i < n; i++)
					out[i] = (b[i] == 0.0) ? Double.NaN : (a[i] / b[i]);
			}
			default -> {
			}
		}
	}

	@Override
	public void f64ArithScalar(int subop, double[] a, double bSc, double[] out, int n) {
		switch (subop) {
			case 0 -> {
				for (int i = 0; i < n; i++)
					out[i] = a[i] + bSc;
			}
			case 1 -> {
				for (int i = 0; i < n; i++)
					out[i] = a[i] - bSc;
			}
			case 2 -> {
				for (int i = 0; i < n; i++)
					out[i] = a[i] * bSc;
			}
			case 3 -> {
				if (bSc == 0.0) {
					for (int i = 0; i < n; i++)
						out[i] = Double.NaN;
				} else {
					for (int i = 0; i < n; i++)
						out[i] = a[i] / bSc;
				}
			}
			default -> {
			}
		}
	}

	@Override
	public void f64ArithUnary(int subop, double[] a, double[] out, int n) {
		switch (subop) {
			case 8 -> {
				for (int i = 0; i < n; i++)
					out[i] = -a[i];
			}
			case 9 -> {
				for (int i = 0; i < n; i++)
					out[i] = Math.abs(a[i]);
			}
			case 10 -> {
				for (int i = 0; i < n; i++)
					out[i] = (a[i] < 0.0) ? Double.NaN : Math.sqrt(a[i]);
			}
			default -> {
			}
		}
	}

	@Override
	public void f64ArithVecValid(int subop, double[] a, double[] b, long[] aValid, long[] bValid, double[] out,
			long[] outValid, int n) {
		int vwords = (n + 63) >>> 6;
		for (int w = 0; w < vwords; w++) {
			long inM = ((aValid != null) ? aValid[w] : -1L) & ((bValid != null) ? bValid[w] : -1L);
			int base = w << 6;
			int cnt = Math.min(64, n - base);
			if (cnt < 64)
				inM &= (1L << cnt) - 1L;
			if (inM == 0L) {
				outValid[w] = 0L;
				continue;
			}
			long nonNan = 0L;
			for (int j = 0; j < cnt; j++) {
				double r = switch (subop) {
					case 0 -> a[base + j] + b[base + j];
					case 1 -> a[base + j] - b[base + j];
					case 2 -> a[base + j] * b[base + j];
					case 3 -> (b[base + j] == 0.0) ? Double.NaN : (a[base + j] / b[base + j]);
					default -> Double.NaN;
				};
				out[base + j] = r;
				if (r == r)
					nonNan |= (1L << j);
			}
			outValid[w] = inM & nonNan;
		}
	}

	@Override
	public void f64ArithScalarValid(int subop, double[] a, double bSc, long[] aValid, double[] out, long[] outValid,
			int n) {
		int vwords = (n + 63) >>> 6;
		if (subop == 3 && bSc == 0.0) {
			for (int w = 0; w < vwords; w++)
				outValid[w] = 0L;
			return;
		}
		for (int w = 0; w < vwords; w++) {
			long inM = (aValid != null) ? aValid[w] : -1L;
			int base = w << 6;
			int cnt = Math.min(64, n - base);
			if (cnt < 64)
				inM &= (1L << cnt) - 1L;
			if (inM == 0L) {
				outValid[w] = 0L;
				continue;
			}
			long nonNan = 0L;
			for (int j = 0; j < cnt; j++) {
				double r = switch (subop) {
					case 0 -> a[base + j] + bSc;
					case 1 -> a[base + j] - bSc;
					case 2 -> a[base + j] * bSc;
					case 3 -> a[base + j] / bSc;
					default -> Double.NaN;
				};
				out[base + j] = r;
				if (r == r)
					nonNan |= (1L << j);
			}
			outValid[w] = inM & nonNan;
		}
	}

	@Override
	public void f64ArithUnaryValid(int subop, double[] a, long[] aValid, double[] out, long[] outValid, int n) {
		int vwords = (n + 63) >>> 6;
		for (int w = 0; w < vwords; w++) {
			long inM = (aValid != null) ? aValid[w] : -1L;
			int base = w << 6;
			int cnt = Math.min(64, n - base);
			if (cnt < 64)
				inM &= (1L << cnt) - 1L;
			if (inM == 0L) {
				outValid[w] = 0L;
				continue;
			}
			long nonNan = 0L;
			for (int j = 0; j < cnt; j++) {
				double x = a[base + j];
				double r = switch (subop) {
					case 8 -> -x;
					case 9 -> Math.abs(x);
					case 10 -> (x < 0.0) ? Double.NaN : Math.sqrt(x);
					default -> Double.NaN;
				};
				out[base + j] = r;
				if (r == r)
					nonNan |= (1L << j);
			}
			outValid[w] = inM & nonNan;
		}
	}

	@Override
	public void f64PackValidWords(double[] out, long[] aValid, long[] bValid, boolean hasB, boolean bScalarOk,
			long[] outValid, int n) {
		int vwords = (n + 63) >>> 6;
		for (int w = 0; w < vwords; w++) {
			long inM = (aValid != null) ? aValid[w] : -1L;
			if (hasB) {
				inM &= (bValid != null) ? bValid[w] : (bScalarOk ? -1L : 0L);
			}
			int base = w << 6;
			int cnt = Math.min(64, n - base);
			if (cnt < 64) {
				inM &= (1L << cnt) - 1L;
			}
			if (inM == 0L) {
				outValid[w] = 0L;
				continue;
			}
			long nonNan = 0L;
			for (int j = 0; j < cnt; j++) {
				double x = out[base + j];
				if (x == x)
					nonNan |= (1L << j);
			}
			outValid[w] = inM & nonNan;
		}
	}

	@Override
	public void f64CmpWords(int subop, double[] a, double[] b, boolean scalar, double bSc, boolean bScOk, long[] aValid,
			long[] bValid, long[] outValid, long[] outData, int n) {
		int vwords = (n + 63) >>> 6;
		if ((scalar && (!bScOk || Double.isNaN(bSc))) || subop < 0 || subop > 5) {
			for (int w = 0; w < vwords; w++) {
				outValid[w] = 0L;
				outData[w] = 0L;
			}
			return;
		}
		for (int w = 0; w < vwords; w++) {
			long inM = (aValid != null) ? aValid[w] : -1L;
			if (!scalar) {
				inM &= (bValid != null) ? bValid[w] : -1L;
			}
			int base = w << 6;
			int cnt = Math.min(64, n - base);
			if (cnt < 64) {
				inM &= (1L << cnt) - 1L;
			}
			if (inM == 0L) {
				outValid[w] = 0L;
				outData[w] = 0L;
				continue;
			}
			long vm = 0L;
			long dm = 0L;
			for (int j = 0; j < cnt; j++) {
				double x = a[base + j];
				double y = scalar ? bSc : b[base + j];
				if (x == x && y == y) {
					vm |= (1L << j);
					boolean r = switch (subop) {
						case 0 -> x == y;
						case 1 -> x != y;
						case 2 -> x < y;
						case 3 -> x <= y;
						case 4 -> x > y;
						case 5 -> x >= y;
						default -> false;
					};
					if (r)
						dm |= (1L << j);
				}
			}
			outValid[w] = inM & vm;
			outData[w] = inM & dm;
		}
	}

	@Override
	public int b2fExtractWords(long[] valid, long[] data, int n, int[] outIds) {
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
