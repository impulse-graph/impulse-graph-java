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

	private static final Set<String> JAVA_KEYWORDS = Set.of("abstract", "assert", "boolean", "break", "byte", "case",
			"catch", "char", "class", "const", "continue", "default", "do", "double", "else", "enum", "extends",
			"final", "finally", "float", "for", "goto", "if", "implements", "import", "instanceof", "int", "interface",
			"long", "native", "new", "package", "private", "protected", "public", "return", "short", "static",
			"strictfp", "super", "switch", "synchronized", "this", "throw", "throws", "transient", "try", "void",
			"volatile", "while", "true", "false", "null", "_");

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
		validatePackageName(packageName);

		String graphName = (model.graphName != null && !model.graphName.isBlank()) ? model.graphName : "ImpulseGraph";
		validateJavaIdentifier("graphName", graphName);

		Map<String, Map<String, String>> entityMap = new LinkedHashMap<>();
		collectDomains(model.domains, entityMap);
		collectDomains(model.nodes, entityMap);

		if (entityMap.isEmpty()) {
			throw new IllegalArgumentException(
					"Schema must define at least one domain under 'domains' or 'nodes': " + yamlPath);
		}

		List<GraphSchema.EntityDef> entities = new ArrayList<>();
		for (Map.Entry<String, Map<String, String>> entry : entityMap.entrySet()) {
			validateJavaIdentifier("domain", entry.getKey());
			for (String attrName : entry.getValue().keySet()) {
				validateJavaIdentifier("attribute on domain '" + entry.getKey() + "'", attrName);
			}
			entities.add(new GraphSchema.EntityDef(entry.getKey(), entry.getValue()));
		}

		List<GraphSchema.RelationDef> relations = new ArrayList<>();
		if (model.relations != null) {
			for (Map.Entry<String, ManifestModel.RelationDef> entry : model.relations.entrySet()) {
				String relName = entry.getKey();
				validateJavaIdentifier("relation", relName);
				ManifestModel.RelationDef rel = entry.getValue();
				if (rel == null) {
					throw new IllegalArgumentException(
							"Relation '" + relName + "' must define both 'source' and 'target' domains");
				}
				if (rel.source == null || rel.source.isBlank()) {
					throw new IllegalArgumentException(
							"Relation '" + relName + "' is missing required 'source' domain");
				}
				if (!entityMap.containsKey(rel.source)) {
					throw new IllegalArgumentException(
							"Relation '" + relName + "' references undeclared source domain '" + rel.source + "'");
				}
				if (rel.target == null || rel.target.isBlank()) {
					throw new IllegalArgumentException(
							"Relation '" + relName + "' is missing required 'target' domain");
				}
				if (!entityMap.containsKey(rel.target)) {
					throw new IllegalArgumentException(
							"Relation '" + relName + "' references undeclared target domain '" + rel.target + "'");
				}
				relations.add(new GraphSchema.RelationDef(relName, rel.source, rel.target));
			}
		}

		GraphSchema schema = new GraphSchema(entities, relations);
		SchemaCodeGenerator generator = new SchemaCodeGenerator(packageName);
		Map<String, String> classes = generator.generateClasses(schema);

		Path targetPath = Paths.get(targetFolder);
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
				throw new IllegalArgumentException("Domain name must not be null or blank");
			}
			ManifestModel.DomainDef def = entry.getValue();
			Map<String, String> attrs = (def != null && def.attributes != null)
					? new LinkedHashMap<>(def.attributes)
					: Map.of();
			target.putIfAbsent(entry.getKey(), attrs);
		}
	}

	private static void validatePackageName(String packageName) {
		if (packageName == null || packageName.isBlank() || packageName.startsWith(".") || packageName.endsWith(".")) {
			throw new IllegalArgumentException("Invalid Java package name: '" + packageName + "'");
		}
		String[] segments = packageName.split("\\.", -1);
		for (String segment : segments) {
			validateJavaIdentifier("package segment in '" + packageName + "'", segment);
		}
	}

	private static void validateJavaIdentifier(String kind, String identifier) {
		if (identifier == null || identifier.isEmpty() || JAVA_KEYWORDS.contains(identifier)
				|| !Character.isJavaIdentifierStart(identifier.charAt(0))) {
			throw new IllegalArgumentException("Invalid Java identifier for " + kind + ": '" + identifier + "'");
		}
		for (int i = 1; i < identifier.length(); i++) {
			if (!Character.isJavaIdentifierPart(identifier.charAt(i))) {
				throw new IllegalArgumentException("Invalid Java identifier for " + kind + ": '" + identifier + "'");
			}
		}
	}
}
