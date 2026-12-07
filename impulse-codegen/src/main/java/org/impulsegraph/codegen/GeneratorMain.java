package org.impulsegraph.codegen;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import org.impulsegraph.api.schema.GraphSchema;
import org.impulsegraph.api.schema.SchemaCodeGenerator;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;

/**
 * CLI and Library Entry Point for Impulse Graph Schema Code Generation.
 */
public class GeneratorMain {

	public static void main(String[] args) {
		if (args.length < 2) {
			System.err.println("Usage: GeneratorMain <yaml-file> <target-folder> [package-name]");
			System.exit(1);
		}

		String yamlPath = args[0];
		String targetFolder = args[1];
		String packageNameOverride = args.length >= 3 ? args[2] : null;

		try {
			generate(yamlPath, targetFolder, packageNameOverride);
			System.out.println("Successfully generated code to " + targetFolder);
		} catch (Exception e) {
			System.err.println("Generation failed: " + e.getMessage());
			e.printStackTrace();
			System.exit(1);
		}
	}

	public static void generate(String yamlPath, String targetFolder) throws IOException {
		generate(yamlPath, targetFolder, null);
	}

	public static void generate(String yamlPath, String targetFolder, String packageNameOverride) throws IOException {
		Path targetPath = Paths.get(targetFolder);
		Files.createDirectories(targetPath);

		File schemaFile = new File(yamlPath);
		if (!schemaFile.exists()) {
			throw new IllegalArgumentException("Schema file not found: " + yamlPath);
		}

		if (schemaFile.length() == 0) {
			throw new IllegalArgumentException("Schema file is empty: " + yamlPath);
		}

		ObjectMapper mapper = new ObjectMapper(new YAMLFactory());
		ManifestModel model = mapper.readValue(schemaFile, ManifestModel.class);
		if (model == null) {
			throw new IllegalArgumentException("Schema file is empty: " + yamlPath);
		}

		String packageName = (packageNameOverride != null && !packageNameOverride.isBlank())
				? packageNameOverride
				: (model.packageName != null && !model.packageName.isBlank()
						? model.packageName
						: "org.impulsegraph.generated");

		String graphName = (model.graphName != null && !model.graphName.isBlank()) ? model.graphName : "ImpulseGraph";

		Map<String, Map<String, String>> entityMap = new LinkedHashMap<>();
		collectDomains(model.domains, entityMap);
		collectDomains(model.nodes, entityMap);

		if (entityMap.isEmpty()) {
			throw new IllegalArgumentException(
					"Schema must define at least one domain under 'domains' or 'nodes': " + yamlPath);
		}

		List<GraphSchema.EntityDef> entities = new ArrayList<>();
		for (Map.Entry<String, Map<String, String>> entry : entityMap.entrySet()) {
			entities.add(new GraphSchema.EntityDef(entry.getKey(), entry.getValue()));
		}

		List<GraphSchema.RelationDef> relations = new ArrayList<>();
		if (model.relations != null) {
			for (Map.Entry<String, ManifestModel.RelationDef> entry : model.relations.entrySet()) {
				ManifestModel.RelationDef rel = entry.getValue();
				if (rel == null) {
					continue;
				}
				relations.add(new GraphSchema.RelationDef(entry.getKey(), rel.source, rel.target));
			}
		}

		GraphSchema schema = new GraphSchema(entities, relations);
		SchemaCodeGenerator generator = new SchemaCodeGenerator(packageName);
		Map<String, String> classes = generator.generateClasses(schema);

		Path packageDir = targetPath.resolve(packageName.replace('.', '/'));
		Files.createDirectories(packageDir);

		for (Map.Entry<String, String> entry : classes.entrySet()) {
			String className = entry.getKey();
			String code = entry.getValue();
			Path javaFile = packageDir.resolve(className + ".java");
			Files.writeString(javaFile, code);
		}

		// Generate GraphSnapshot wrapper class for legacy compatibility
		Path snapshotFile = packageDir.resolve(graphName + "Snapshot.java");
		String snapshotCode = "package " + packageName + ";\n\n" + "/** Generated snapshot class for " + graphName
				+ " */\n" + "public class " + graphName + "Snapshot {\n" + "    public String getName() { return \""
				+ graphName + "\"; }\n" + "}\n";
		Files.writeString(snapshotFile, snapshotCode);
	}

	private static void collectDomains(Map<String, ManifestModel.DomainDef> source,
			Map<String, Map<String, String>> target) {
		if (source == null) {
			return;
		}
		for (Map.Entry<String, ManifestModel.DomainDef> entry : source.entrySet()) {
			if (entry.getKey() == null || entry.getKey().isBlank()) {
				continue;
			}
			ManifestModel.DomainDef def = entry.getValue();
			Map<String, String> attrs = (def != null && def.attributes != null)
					? new LinkedHashMap<>(def.attributes)
					: Map.of();
			target.putIfAbsent(entry.getKey(), attrs);
		}
	}
}
