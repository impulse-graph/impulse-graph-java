package org.impulsegraph.vm.simd;

/**
 * Monomorphic SIMD backend SPI isolating {@code jdk.incubator.vector} from the
 * rest of {@code impulse-vm}. Bound once at class-load time via
 * {@link SimdBackendLoader#SIMD} so HotSpot C2 CHA inlines all calls without
 * virtual dispatch overhead.
 */
public interface SimdBackend {

	boolean isVectorized();

	void f64ArithVec(int subop, double[] a, double[] b, double[] out, int n);

	void f64ArithScalar(int subop, double[] a, double bSc, double[] out, int n);

	void f64ArithUnary(int subop, double[] a, double[] out, int n);

	void f64ArithVecValid(int subop, double[] a, double[] b, long[] aValid, long[] bValid, double[] out,
			long[] outValid, int n);

	void f64ArithScalarValid(int subop, double[] a, double bSc, long[] aValid, double[] out, long[] outValid, int n);

	void f64ArithUnaryValid(int subop, double[] a, long[] aValid, double[] out, long[] outValid, int n);

	void f64PackValidWords(double[] out, long[] aValid, long[] bValid, boolean hasB, boolean bScalarOk, long[] outValid,
			int n);

	void f64CmpWords(int subop, double[] a, double[] b, boolean scalar, double bSc, boolean bScOk, long[] aValid,
			long[] bValid, long[] outValid, long[] outData, int n);

	int b2fExtractWords(long[] valid, long[] data, int n, int[] outIds);
}
