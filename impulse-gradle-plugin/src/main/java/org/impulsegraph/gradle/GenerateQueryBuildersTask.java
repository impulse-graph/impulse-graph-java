package org.impulsegraph.gradle;

import java.io.File;

/**
 * Quarantined Gradle task placeholder for query-builder code generation
 * ({@code impulseGenerate}).
 *
 * <p>
 * Deferred to v0.13.0; use {@code impulse-maven-plugin} or
 * {@code impulse-codegen} directly for code generation, and {@code impulse-cli}
 * ({@code impulse-graph build}) for snapshot generation.
 */
public class GenerateQueryBuildersTask {

	private File schemaFile;
	private File outputDirectory;
	private String packageName = "org.impulsegraph.generated";

	public void setSchemaFile(File schemaFile) {
		this.schemaFile = schemaFile;
	}

	public void setOutputDirectory(File outputDirectory) {
		this.outputDirectory = outputDirectory;
	}

	public void setPackageName(String packageName) {
		this.packageName = packageName;
	}

	public void generate() throws Exception {
		throw new UnsupportedOperationException(ImpulseGradlePlugin.DEFERRED_MESSAGE);
	}
}
