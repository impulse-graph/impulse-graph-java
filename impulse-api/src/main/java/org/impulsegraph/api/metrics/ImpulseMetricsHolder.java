package org.impulsegraph.api.metrics;

import java.util.concurrent.atomic.AtomicReference;

/**
 * Package-private holder for the active {@link ImpulseMetricsRegistry}
 * singleton so callers cannot mutate the backing {@link AtomicReference}
 * directly.
 */
final class ImpulseMetricsHolder {
	static final AtomicReference<ImpulseMetricsRegistry> INSTANCE = new AtomicReference<>(
			ImpulseMetricsRegistry.NoopMetricsRegistry.INSTANCE);

	private ImpulseMetricsHolder() {
	}
}
