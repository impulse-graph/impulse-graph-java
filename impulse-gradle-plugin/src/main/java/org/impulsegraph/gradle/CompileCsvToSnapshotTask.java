package org.impulsegraph.gradle;

import java.io.File;

/**
 * Quarantined Gradle task placeholder for CSV-to-snapshot compilation (`impulseCompileCsv`).
 *
 * <p>Deferred to v0.13.0; use {@code impulse-cli} ({@code impulse-graph build}) for
 * snapshot generation.
 */
public class CompileCsvToSnapshotTask {

    private File csvFile;
    private File outputFile;

    public void setCsvFile(File csvFile) {
        this.csvFile = csvFile;
    }

    public void setOutputFile(File outputFile) {
        this.outputFile = outputFile;
    }

    public void compileCsv() throws Exception {
        throw new UnsupportedOperationException(ImpulseGradlePlugin.DEFERRED_MESSAGE);
    }
}
