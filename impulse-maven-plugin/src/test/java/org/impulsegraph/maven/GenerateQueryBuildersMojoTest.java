package org.impulsegraph.maven;

import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.project.MavenProject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class GenerateQueryBuildersMojoTest {

	@TempDir
	Path tempDir;

	@Test
	public void testSchemaPackageRespectedWhenMojoPackageNameUnset() throws Exception {
		Path schema = tempDir.resolve("schema.yaml");
		Files.writeString(schema, """
				graphName: SocialGraph
				package: com.acme.social
				domains:
				  User:
				    attributes:
				      age: INT32
				relations:
				  knows:
				    source: User
				    target: User
				""");
		Path outDir = tempDir.resolve("gen-schema-pkg");
		MavenProject project = new MavenProject();

		GenerateQueryBuildersMojo mojo = new GenerateQueryBuildersMojo();
		mojo.setSchemaFile(schema.toFile());
		mojo.setOutputDirectory(outDir.toFile());
		mojo.setProject(project);
		// packageName intentionally left null
		mojo.execute();

		Path expectedBuilder = outDir.resolve("com/acme/social/UserQueryBuilder.java");
		assertTrue(Files.exists(expectedBuilder), "Should generate into schema.yaml package com.acme.social");
		assertTrue(Files.readString(expectedBuilder).startsWith("package com.acme.social;"));
		assertFalse(Files.exists(outDir.resolve("org/impulsegraph/generated/UserQueryBuilder.java")),
				"Default package must not override schema.yaml package");
		assertTrue(project.getCompileSourceRoots().contains(outDir.toFile().getAbsolutePath()));
	}

	@Test
	public void testExplicitMojoPackageNameOverridesSchemaPackage() throws Exception {
		Path schema = tempDir.resolve("schema-override.yaml");
		Files.writeString(schema, """
				graphName: SocialGraph
				package: com.acme.social
				domains:
				  User:
				""");
		Path outDir = tempDir.resolve("gen-override-pkg");

		GenerateQueryBuildersMojo mojo = new GenerateQueryBuildersMojo();
		mojo.setSchemaFile(schema.toFile());
		mojo.setOutputDirectory(outDir.toFile());
		mojo.setPackageName("com.override.graph");
		mojo.execute();

		Path overriddenBuilder = outDir.resolve("com/override/graph/UserQueryBuilder.java");
		assertTrue(Files.exists(overriddenBuilder), "Explicit Mojo packageName must override schema.yaml");
		assertTrue(Files.readString(overriddenBuilder).startsWith("package com.override.graph;"));
		assertFalse(Files.exists(outDir.resolve("com/acme/social/UserQueryBuilder.java")));
	}

	@Test
	public void testFallsBackToDefaultPackageWhenNeitherMojoNorSchemaSpecifiesOne() throws Exception {
		Path schema = tempDir.resolve("schema-no-pkg.yaml");
		Files.writeString(schema, """
				graphName: DefaultPkgGraph
				domains:
				  Node:
				""");
		Path outDir = tempDir.resolve("gen-default-pkg");

		GenerateQueryBuildersMojo mojo = new GenerateQueryBuildersMojo();
		mojo.setSchemaFile(schema.toFile());
		mojo.setOutputDirectory(outDir.toFile());
		mojo.execute();

		Path defaultBuilder = outDir.resolve("org/impulsegraph/generated/NodeQueryBuilder.java");
		assertTrue(Files.exists(defaultBuilder), "Should fall back to org.impulsegraph.generated");
		assertTrue(Files.readString(defaultBuilder).startsWith("package org.impulsegraph.generated;"));
	}

	@Test
	public void testMissingSchemaFileThrowsMojoExecutionException() {
		GenerateQueryBuildersMojo mojo = new GenerateQueryBuildersMojo();
		mojo.setSchemaFile(tempDir.resolve("missing.yaml").toFile());
		mojo.setOutputDirectory(tempDir.resolve("out").toFile());

		MojoExecutionException ex = assertThrows(MojoExecutionException.class, mojo::execute);
		assertEquals(true, ex.getMessage().contains("Schema file not found"));
	}
}
