package org.impulsegraph.gradle;

/**
 * Gradle plugin entrypoint for Impulse Graph tooling (`io.impulse.graph`).
 *
 * <p>Quarantined for v0.11.0 and deferred to v0.13.0; use {@code impulse-cli}
 * ({@code impulse-graph build}) for snapshot generation.
 */
public class ImpulseGradlePlugin {

    public static final String EXTENSION_NAME = "impulse";
    public static final String TASK_GENERATE = "impulseGenerate";
    public static final String TASK_COMPILE_CSV = "impulseCompileCsv";
    public static final String TASK_INSPECT = "impulseInspect";

    static final String DEFERRED_MESSAGE = "impulse-gradle-plugin is deferred to v0.13.0; use impulse-cli (impulse-graph build) for snapshot generation";

    private final ImpulseExtension extension = new ImpulseExtension();

    public ImpulseExtension getExtension() {
        return extension;
    }

    public GenerateQueryBuildersTask createGenerateTask() {
        throw new UnsupportedOperationException(DEFERRED_MESSAGE);
    }

    public CompileCsvToSnapshotTask createCompileCsvTask() {
        throw new UnsupportedOperationException(DEFERRED_MESSAGE);
    }

    public InspectSnapshotTask createInspectTask() {
        throw new UnsupportedOperationException(DEFERRED_MESSAGE);
    }
}
