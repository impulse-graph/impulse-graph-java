package org.impulsegraph.api.schema;

import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Code generator for producing strongly-typed QueryBuilder Java classes from a
 * {@link GraphSchema}. Generates compile-time type-checked Java classes with
 * IDE auto-complete.
 */
public class SchemaCodeGenerator {

	private static final Set<String> JAVA_KEYWORDS = Set.of("abstract", "assert", "boolean", "break", "byte", "case",
			"catch", "char", "class", "const", "continue", "default", "do", "double", "else", "enum", "extends",
			"final", "finally", "float", "for", "goto", "if", "implements", "import", "instanceof", "int", "interface",
			"long", "native", "new", "package", "private", "protected", "public", "return", "short", "static",
			"strictfp", "super", "switch", "synchronized", "this", "throw", "throws", "transient", "try", "void",
			"volatile", "while", "true", "false", "null", "_");

	private final String packageName;

	public SchemaCodeGenerator(String packageName) {
		Objects.requireNonNull(packageName, "packageName must not be null");
		this.packageName = validatePackageName(packageName);
	}

	/**
	 * Generates a Map of class names -> Java source code contents for all entities
	 * in the schema.
	 */
	public Map<String, String> generateClasses(GraphSchema schema) {
		Objects.requireNonNull(schema, "schema must not be null");

		Map<String, GraphSchema.EntityDef> entitiesByLowerName = new LinkedHashMap<>();
		Set<String> seenClassNames = new HashSet<>();
		for (GraphSchema.EntityDef entity : schema.entities()) {
			Objects.requireNonNull(entity, "entity must not be null");
			validateIdentifier("domain name", entity.name());
			String lower = entity.name().toLowerCase(Locale.ROOT);
			if (entitiesByLowerName.putIfAbsent(lower, entity) != null) {
				throw new IllegalArgumentException("Duplicate domain name in schema: '" + entity.name() + "'");
			}
			String className = capitalize(entity.name()) + "QueryBuilder";
			if (!seenClassNames.add(className)) {
				throw new IllegalArgumentException("Duplicate generated class name: '" + className + "'");
			}
			if (entity.attributes() != null) {
				for (String attrName : entity.attributes().keySet()) {
					validateIdentifier("attribute name", attrName);
				}
			}
		}

		for (GraphSchema.RelationDef rel : schema.relations()) {
			Objects.requireNonNull(rel, "relation must not be null");
			validateIdentifier("relation name", rel.name());
			validateIdentifier("relation source domain", rel.sourceEntity());
			validateIdentifier("relation target domain", rel.targetEntity());
			if (!entitiesByLowerName.containsKey(rel.sourceEntity().toLowerCase(Locale.ROOT))) {
				throw new IllegalArgumentException("Relation '" + rel.name() + "' references undeclared source domain '"
						+ rel.sourceEntity() + "'");
			}
			if (!entitiesByLowerName.containsKey(rel.targetEntity().toLowerCase(Locale.ROOT))) {
				throw new IllegalArgumentException("Relation '" + rel.name() + "' references undeclared target domain '"
						+ rel.targetEntity() + "'");
			}
		}

		Map<String, String> classes = new HashMap<>();
		for (GraphSchema.EntityDef entity : schema.entities()) {
			String className = capitalize(entity.name()) + "QueryBuilder";
			String source = generateEntityClass(schema, entitiesByLowerName, entity, className);
			classes.put(className, source);
		}

		return classes;
	}

	private String generateEntityClass(GraphSchema schema, Map<String, GraphSchema.EntityDef> entitiesByLowerName,
			GraphSchema.EntityDef entity, String className) {
		boolean usesDecimal64 = false;
		if (entity.attributes() != null) {
			for (String attrType : entity.attributes().values()) {
				if (isDecimal64Type(attrType)) {
					usesDecimal64 = true;
					break;
				}
			}
		}

		StringBuilder sb = new StringBuilder();
		sb.append("package ").append(packageName).append(";\n\n");
		sb.append("import org.impulsegraph.api.ArgType;\n");
		if (usesDecimal64) {
			sb.append("import org.impulsegraph.api.Decimal64;\n");
		}
		sb.append("import org.impulsegraph.api.ImpulseQueryBuilder;\n");
		sb.append("import org.impulsegraph.api.schema.TypedQueryBuilder;\n\n");
		sb.append("/**\n");
		sb.append(" * Strongly-typed auto-generated Query Builder for entity: ").append(entity.name()).append("\n");
		sb.append(" * Provides compile-time type checking and IDE auto-complete.\n");
		sb.append(" */\n");
		sb.append("public class ").append(className).append("<R> extends TypedQueryBuilder<Object, R> {\n\n");

		// Constructor
		sb.append("    public ").append(className).append("(ImpulseQueryBuilder<R> builder) {\n");
		sb.append("        super(builder);\n");
		sb.append("    }\n\n");

		sb.append("    public ").append(className).append("(String entityType, ArgType argType) {\n");
		sb.append("        super(entityType, argType);\n");
		sb.append("    }\n\n");

		// Factory Method
		sb.append("    public static ").append(className).append("<Object> from(Object input) {\n");
		sb.append(
				"        ArgType argType = (input instanceof Number) ? ArgType.SINGLE_NODE : ArgType.ROARING_BITSET;\n");
		sb.append("        return new ").append(className).append("<Object>(\"").append(entity.name())
				.append("\", argType);\n");
		sb.append("    }\n\n");

		Set<String> generatedMethods = new HashSet<>();

		// Generate relation traversal methods
		for (GraphSchema.RelationDef rel : schema.getOutgoingRelations(entity.name())) {
			GraphSchema.EntityDef targetEntity = entitiesByLowerName.get(rel.targetEntity().toLowerCase(Locale.ROOT));
			String targetClassName = capitalize(targetEntity.name()) + "QueryBuilder";
			String methodName = "walk" + capitalize(rel.name());
			if (!generatedMethods.add(methodName)) {
				throw new IllegalArgumentException(
						"Duplicate generated method '" + methodName + "' on class " + className);
			}

			sb.append("    public ").append(targetClassName).append("<R> ").append(methodName).append("() {\n");
			sb.append("        this.builder.walkEdge(\"").append(rel.name()).append("\");\n");
			sb.append("        return new ").append(targetClassName).append("<R>(this.builder);\n");
			sb.append("    }\n\n");
		}

		// Generate attribute filter methods
		if (entity.attributes() != null) {
			for (Map.Entry<String, String> attr : entity.attributes().entrySet()) {
				String attrName = attr.getKey();
				String attrType = attr.getValue();
				boolean isDecimal = isDecimal64Type(attrType);
				String javaType = resolveJavaType(attrType);
				String filterMethod = "filter" + capitalize(attrName);
				if (!generatedMethods.add(filterMethod)) {
					throw new IllegalArgumentException(
							"Duplicate generated method '" + filterMethod + "' on class " + className);
				}
				sb.append("    public ").append(className).append("<R> ").append(filterMethod).append("(String op, ")
						.append(javaType).append(" val) {\n");
				if (isDecimal) {
					sb.append("        this.builder.filter(\"node.").append(attrName).append(
							" \" + op + \" decimal(\\\"\" + val.toDecimalString() + \"\\\", \" + val.precision() + \", \" + val.scale() + \")\");\n");
				} else {
					sb.append("        this.builder.filter(\"node.").append(attrName)
							.append(" \" + op + \" \" + val);\n");
				}
				sb.append("        return this;\n");
				sb.append("    }\n\n");
			}
		}

		sb.append("}\n");
		return sb.toString();
	}

	private static String validatePackageName(String pkg) {
		if (pkg.isEmpty()) {
			throw new IllegalArgumentException("Invalid packageName: must not be empty");
		}
		String[] segments = pkg.split("\\.", -1);
		for (String segment : segments) {
			validateIdentifier("package segment", segment);
		}
		return pkg;
	}

	private static void validateIdentifier(String label, String value) {
		if (value == null || value.isEmpty()) {
			throw new IllegalArgumentException("Invalid " + label + ": must not be empty");
		}
		char first = value.charAt(0);
		if (!isAsciiIdentStart(first)) {
			throw new IllegalArgumentException("Invalid " + label + " '" + value + "': illegal start character");
		}
		for (int i = 1; i < value.length(); i++) {
			if (!isAsciiIdentPart(value.charAt(i))) {
				throw new IllegalArgumentException(
						"Invalid " + label + " '" + value + "': illegal character '" + value.charAt(i) + "'");
			}
		}
		if (JAVA_KEYWORDS.contains(value)) {
			throw new IllegalArgumentException("Invalid " + label + " '" + value + "': reserved Java keyword");
		}
	}

	private static boolean isAsciiIdentStart(char c) {
		return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || c == '_';
	}

	private static boolean isAsciiIdentPart(char c) {
		return isAsciiIdentStart(c) || (c >= '0' && c <= '9');
	}

	private static boolean isDecimal64Type(String attrType) {
		if (attrType == null) {
			return false;
		}
		String upper = attrType.trim().toUpperCase(Locale.ROOT);
		return upper.equals("DECIMAL") || upper.equals("DECIMAL64") || upper.startsWith("DECIMAL(")
				|| upper.startsWith("DECIMAL64(") || upper.equals("0X15") || upper.equals("0X95");
	}

	private static String resolveJavaType(String attrType) {
		if (attrType == null) {
			return "Object";
		}
		if (isDecimal64Type(attrType)) {
			return "Decimal64";
		}
		return switch (attrType.trim().toUpperCase(Locale.ROOT)) {
			case "DOUBLE", "FLOAT64" -> "double";
			case "FLOAT", "FLOAT32" -> "float";
			case "INT", "INT32" -> "int";
			case "LONG", "INT64" -> "long";
			default -> "Object";
		};
	}

	private static String capitalize(String str) {
		if (str == null || str.isEmpty())
			return str;
		return Character.toUpperCase(str.charAt(0)) + str.substring(1);
	}
}
