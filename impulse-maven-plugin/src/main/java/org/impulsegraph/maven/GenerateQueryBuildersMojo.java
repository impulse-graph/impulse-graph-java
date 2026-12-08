package org.impulsegraph.maven;

import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugins.annotations.LifecyclePhase;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.project.MavenProject;
import org.impulsegraph.codegen.GeneratorMain;

import java.io.File;

/**
 * Maven Mojo for generating strongly-typed Impulse Graph query builder Java
 * source files during build.
 */
@Mojo(name = "generate", defaultPhase = LifecyclePhase.GENERATE_SOURCES, threadSafe = true)
public class GenerateQueryBuildersMojo extends AbstractMojo {

	@Parameter(property = "schemaFile", defaultValue = "${project.basedir}/src/main/resources/schema.yaml")
	private File schemaFile;

	@Parameter(property = "outputDirectory", defaultValue = "${project.build.directory}/generated-sources/impulse")
	private File outputDirectory;

	/**
	 * Optional Java package override. When omitted (null/blank), the
	 * {@code package} declared in {@code schema.yaml} is used, falling back to
	 * {@code org.impulsegraph.generated} only if neither is set.
	 */
	@Parameter(property = "packageName")
	private String packageName;

	@Parameter(defaultValue = "${project}", required = true, readonly = true)
	private MavenProject project;

	void setSchemaFile(File schemaFile) {
		this.schemaFile = schemaFile;
	}

	void setOutputDirectory(File outputDirectory) {
		this.outputDirectory = outputDirectory;
	}

	void setPackageName(String packageName) {
		this.packageName = packageName;
	}

	void setProject(MavenProject project) {
		this.project = project;
	}

	@Override
	public void execute() throws MojoExecutionException {
		if (schemaFile == null || !schemaFile.exists()) {
			throw new MojoExecutionException(
					"Schema file not found: " + (schemaFile != null ? schemaFile.getAbsolutePath() : "null"));
		}
		if (outputDirectory == null) {
			throw new MojoExecutionException("Output directory must not be null");
		}

		try {
			getLog().info("Generating strongly-typed Impulse Query Builders to " + outputDirectory.getAbsolutePath());
			GeneratorMain.generate(schemaFile.getAbsolutePath(), outputDirectory.getAbsolutePath(), packageName);

			if (project != null) {
				project.addCompileSourceRoot(outputDirectory.getAbsolutePath());
				getLog().info("Added compile source root: " + outputDirectory.getAbsolutePath());
			}

		} catch (Exception e) {
			throw new MojoExecutionException("Failed to generate Impulse query builder source files", e);
		}
	}
}
