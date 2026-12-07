package org.impulsegraph.vm.simd;

/**
 * Binds the active {@link SimdBackend} once at class-load time. Falls back
 * cleanly to {@link ScalarSimdBackend} if {@code -Dimpulse.simd=false} is set
 * or if {@code jdk.incubator.vector} is not present on the module path.
 */
public final class SimdBackendLoader {

	public static final SimdBackend SIMD = load();

	private SimdBackendLoader() {
	}

	private static SimdBackend load() {
		if ("false".equalsIgnoreCase(System.getProperty("impulse.simd"))) {
			return ScalarSimdBackend.INSTANCE;
		}
		try {
			Class<?> cls = Class.forName("org.impulsegraph.vm.simd.VectorSimdBackend");
			return (SimdBackend) cls.getDeclaredConstructor().newInstance();
		} catch (Throwable t) {
			return ScalarSimdBackend.INSTANCE;
		}
	}
}
