package org.impulsegraph.api.spi;

import java.util.Optional;
import java.util.ServiceLoader;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Registry coordinating discovery and access to the active
 * {@link ImpulseQueryCompiler}.
 */
public final class ImpulseCompilerRegistry {

	private static final AtomicReference<ImpulseQueryCompiler> REGISTERED_COMPILER = new AtomicReference<>();

	private ImpulseCompilerRegistry() {
	}

	public static void register(ImpulseQueryCompiler compiler) {
		REGISTERED_COMPILER.set(compiler);
	}

	public static ImpulseQueryCompiler getCompiler() {
		ImpulseQueryCompiler c = REGISTERED_COMPILER.get();
		if (c != null) {
			return c;
		}

		Optional<ImpulseQueryCompiler> first = ServiceLoader.load(ImpulseQueryCompiler.class).findFirst();
		if (first.isEmpty()) {
			first = ServiceLoader.load(ImpulseQueryCompiler.class, ImpulseCompilerRegistry.class.getClassLoader())
					.findFirst();
		}
		if (first.isPresent()) {
			REGISTERED_COMPILER.compareAndSet(null, first.get());
			return REGISTERED_COMPILER.get();
		}

		try {
			Class<?> defaultCls = Class.forName("org.impulsegraph.compiler.spi.DefaultImpulseQueryCompiler");
			ImpulseQueryCompiler compiler = (ImpulseQueryCompiler) defaultCls.getDeclaredConstructor().newInstance();
			REGISTERED_COMPILER.compareAndSet(null, compiler);
			return REGISTERED_COMPILER.get();
		} catch (ReflectiveOperationException | SecurityException e) {
			System.getLogger(ImpulseCompilerRegistry.class.getName()).log(System.Logger.Level.DEBUG,
					"DefaultImpulseQueryCompiler not available via reflection", e);
		}

		throw new IllegalStateException(
				"No ImpulseQueryCompiler registered or discovered on classpath (add impulse-compiler to runtime classpath).");
	}
}
