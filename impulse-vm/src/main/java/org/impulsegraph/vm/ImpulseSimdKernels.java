package org.impulsegraph.vm;

import org.impulsegraph.vm.simd.SimdBackend;
import org.impulsegraph.vm.simd.SimdBackendLoader;

/**
 * Pure {@code java.base} static facade delegating all v0.11 morsel and Pillar 4
 * vector kernels to the monomorphically bound {@link SimdBackend}.
 */
final class ImpulseSimdKernels {

	private static final SimdBackend BACKEND = SimdBackendLoader.SIMD;

	private ImpulseSimdKernels() {
	}

	static boolean isVectorized() {
		return BACKEND.isVectorized();
	}

	static void f64ArithVec(int subop, double[] a, double[] b, double[] out, int n) {
		BACKEND.f64ArithVec(subop, a, b, out, n);
	}

	static void f64ArithScalar(int subop, double[] a, double bSc, double[] out, int n) {
		BACKEND.f64ArithScalar(subop, a, bSc, out, n);
	}

	static void f64ArithUnary(int subop, double[] a, double[] out, int n) {
		BACKEND.f64ArithUnary(subop, a, out, n);
	}

	static void f64ArithVecValid(int subop, double[] a, double[] b, long[] aValid, long[] bValid, double[] out,
			long[] outValid, int n) {
		BACKEND.f64ArithVecValid(subop, a, b, aValid, bValid, out, outValid, n);
	}

	static void f64ArithScalarValid(int subop, double[] a, double bSc, long[] aValid, double[] out, long[] outValid,
			int n) {
		BACKEND.f64ArithScalarValid(subop, a, bSc, aValid, out, outValid, n);
	}

	static void f64ArithUnaryValid(int subop, double[] a, long[] aValid, double[] out, long[] outValid, int n) {
		BACKEND.f64ArithUnaryValid(subop, a, aValid, out, outValid, n);
	}

	static void f64PackValidWords(double[] out, long[] aValid, long[] bValid, boolean hasB, boolean bScalarOk,
			long[] outValid, int n) {
		BACKEND.f64PackValidWords(out, aValid, bValid, hasB, bScalarOk, outValid, n);
	}

	static void f64CmpWords(int subop, double[] a, double[] b, boolean scalar, double bSc, boolean bScOk, long[] aValid,
			long[] bValid, long[] outValid, long[] outData, int n) {
		BACKEND.f64CmpWords(subop, a, b, scalar, bSc, bScOk, aValid, bValid, outValid, outData, n);
	}

	static int b2fExtractWords(long[] valid, long[] data, int n, int[] outIds) {
		return BACKEND.b2fExtractWords(valid, data, n, outIds);
	}
}
