package org.impulsegraph.codegen;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.io.JsonEOFException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.util.TokenBuffer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class CodegenVerificationTest {

	@TempDir
	Path tempDir;

	@Test
	public void testSocialGraphGeneration() throws IOException {
		Path yamlPath = Paths.get("src/test/resources/schemas/social-graph.yaml");
		GeneratorMain.generate(yamlPath.toString(), tempDir.toString());

		Path generatedFile = tempDir.resolve("org/impulsegraph/example/social/SocialGraphSnapshot.java");
		assertTrue(generatedFile.toFile().exists(), "Generated SocialGraphSnapshot.java should exist");
	}

	@Test
	public void testMinimalGraphGeneration() throws IOException {
		Path yamlPath = Paths.get("src/test/resources/schemas/minimal-graph.yaml");
		GeneratorMain.generate(yamlPath.toString(), tempDir.toString());

		Path generatedFile = tempDir.resolve("org/impulsegraph/example/minimal/MinimalGraphSnapshot.java");
		assertTrue(generatedFile.toFile().exists(), "Generated MinimalGraphSnapshot.java should exist");
	}

	@Test
	public void testDecimal64AttributeCodegen() throws IOException {
		String yaml = """
				graphName: LedgerGraph
				version: 1.0
				package: org.impulsegraph.example.ledger
				domains:
				  Account:
				    attributes:
				      balance: DECIMAL(10, 2)
				      notional: DECIMAL64(18, 2)
				      fee: 0x15
				      adjustment: 0x95
				      active: BOOLEAN
				relations:
				  transfer:
				    source: Account
				    target: Account
				""";
		Path yamlPath = tempDir.resolve("ledger-graph.yaml");
		Files.writeString(yamlPath, yaml);

		Path outDir = tempDir.resolve("out");
		GeneratorMain.generate(yamlPath.toString(), outDir.toString());

		Path qbFile = outDir.resolve("org/impulsegraph/example/ledger/AccountQueryBuilder.java");
		assertTrue(Files.exists(qbFile), "Generated AccountQueryBuilder.java should exist");
		String code = Files.readString(qbFile);
		assertTrue(code.contains("import org.impulsegraph.api.Decimal64;"), "Should import Decimal64");
		assertTrue(code.contains("public AccountQueryBuilder<R> filterBalance(String op, Decimal64 val)"),
				"DECIMAL(10, 2) should map to Decimal64");
		assertTrue(code.contains("public AccountQueryBuilder<R> filterNotional(String op, Decimal64 val)"),
				"DECIMAL64(18, 2) should map to Decimal64");
		assertTrue(code.contains("public AccountQueryBuilder<R> filterFee(String op, Decimal64 val)"),
				"0x15 should map to Decimal64");
		assertTrue(code.contains("public AccountQueryBuilder<R> filterAdjustment(String op, Decimal64 val)"),
				"0x95 should map to Decimal64");
		assertTrue(code.contains(
				"decimal(\\\"\" + val.toDecimalString() + \"\\\", \" + val.precision() + \", \" + val.scale() + \")"),
				"Should emit exact CEL decimal(\"digits\", P, S) literal");
		assertTrue(code.contains("public AccountQueryBuilder<R> filterActive(String op, Object val)"),
				"Unmapped types should fall back to Object");
	}

	@Test
	public void testEmptySchemaRejectedAndEmptyDomainBlockSafe() throws IOException {
		Path emptyYaml = tempDir.resolve("empty.yaml");
		Files.writeString(emptyYaml, "");
		assertThrows(IllegalArgumentException.class,
				() -> GeneratorMain.generate(emptyYaml.toString(), tempDir.resolve("out-empty").toString()));

		Path noDomainsYaml = tempDir.resolve("nodomains.yaml");
		Files.writeString(noDomainsYaml, "graphName: EmptyGraph\npackage: org.impulsegraph.example.empty\n");
		assertThrows(IllegalArgumentException.class,
				() -> GeneratorMain.generate(noDomainsYaml.toString(), tempDir.resolve("out-nodomains").toString()));

		Path emptyBlockYaml = tempDir.resolve("empty-block.yaml");
		Files.writeString(emptyBlockYaml, """
				graphName: BareGraph
				package: org.impulsegraph.example.bare
				domains:
				  BareNode:
				""");
		Path bareOut = tempDir.resolve("out-bare");
		GeneratorMain.generate(emptyBlockYaml.toString(), bareOut.toString());
		assertTrue(Files.exists(bareOut.resolve("org/impulsegraph/example/bare/BareNodeQueryBuilder.java")));
	}

	@Test
	public void testMissingOrUndeclaredRelationDomainsRejected() throws IOException {
		Path unknownSource = tempDir.resolve("unknown-source.yaml");
		Files.writeString(unknownSource, """
				graphName: BadSource
				package: org.impulsegraph.example.bad
				domains:
				  User:
				relations:
				  follows:
				    source: Ghost
				    target: User
				""");
		IllegalArgumentException srcEx = assertThrows(IllegalArgumentException.class,
				() -> GeneratorMain.generate(unknownSource.toString(), tempDir.resolve("out-src").toString()));
		assertTrue(srcEx.getMessage().contains("Ghost"), srcEx.getMessage());

		Path unknownTarget = tempDir.resolve("unknown-target.yaml");
		Files.writeString(unknownTarget, """
				graphName: BadTarget
				package: org.impulsegraph.example.bad
				domains:
				  User:
				relations:
				  follows:
				    source: User
				    target: Phantom
				""");
		IllegalArgumentException tgtEx = assertThrows(IllegalArgumentException.class,
				() -> GeneratorMain.generate(unknownTarget.toString(), tempDir.resolve("out-tgt").toString()));
		assertTrue(tgtEx.getMessage().contains("Phantom"), tgtEx.getMessage());

		Path missingTarget = tempDir.resolve("missing-target.yaml");
		Files.writeString(missingTarget, """
				graphName: MissingTarget
				package: org.impulsegraph.example.bad
				domains:
				  User:
				relations:
				  follows:
				    source: User
				""");
		assertThrows(IllegalArgumentException.class,
				() -> GeneratorMain.generate(missingTarget.toString(), tempDir.resolve("out-missing").toString()));

		Path nullRel = tempDir.resolve("null-rel.yaml");
		Files.writeString(nullRel, """
				graphName: NullRel
				package: org.impulsegraph.example.bad
				domains:
				  User:
				relations:
				  emptyRel:
				""");
		assertThrows(IllegalArgumentException.class,
				() -> GeneratorMain.generate(nullRel.toString(), tempDir.resolve("out-nullrel").toString()));
	}

	@Test
	public void testInvalidIdentifiersRejected() throws IOException {
		Path badPackage = tempDir.resolve("bad-pkg.yaml");
		Files.writeString(badPackage, """
				graphName: SafeGraph
				package: org.impulsegraph.class.bad
				domains:
				  User:
				""");
		assertThrows(IllegalArgumentException.class,
				() -> GeneratorMain.generate(badPackage.toString(), tempDir.resolve("out-pkg").toString()));

		Path badGraph = tempDir.resolve("bad-graph.yaml");
		Files.writeString(badGraph, """
				graphName: ../EvilGraph
				package: org.impulsegraph.example
				domains:
				  User:
				""");
		assertThrows(IllegalArgumentException.class,
				() -> GeneratorMain.generate(badGraph.toString(), tempDir.resolve("out-graph").toString()));

		Path badDomain = tempDir.resolve("bad-domain.yaml");
		Files.writeString(badDomain, """
				graphName: SafeGraph
				package: org.impulsegraph.example
				domains:
				  "User; drop":
				""");
		assertThrows(IllegalArgumentException.class,
				() -> GeneratorMain.generate(badDomain.toString(), tempDir.resolve("out-dom").toString()));

		Path badRelation = tempDir.resolve("bad-rel.yaml");
		Files.writeString(badRelation, """
				graphName: SafeGraph
				package: org.impulsegraph.example
				domains:
				  User:
				relations:
				  "bad-rel":
				    source: User
				    target: User
				""");
		assertThrows(IllegalArgumentException.class,
				() -> GeneratorMain.generate(badRelation.toString(), tempDir.resolve("out-rel").toString()));
	}

	@Test
	@Timeout(value = 5, unit = TimeUnit.SECONDS)
	public void testAttributesDeserializerTruncatedJsonEofDoesNotLoop() throws IOException {
		ObjectMapper jsonMapper = new ObjectMapper(new JsonFactory());
		ManifestModel.AttributesDeserializer deserializer = new ManifestModel.AttributesDeserializer();

		// 1. Truncated outer attributes JSON stream (EOF returns null before
		// END_OBJECT)
		String truncatedOuter = "{\"domains\":{\"User\":{\"attributes\":{\"age\":\"INT32\"";
		assertThrows(IOException.class, () -> jsonMapper.readValue(truncatedOuter, ManifestModel.class));

		// 2. Truncated nested attribute metadata object (EOF returns null inside inner
		// loop)
		String truncatedInner = "{\"domains\":{\"User\":{\"attributes\":{\"age\":{\"type\":\"INT32\"";
		assertThrows(IOException.class, () -> jsonMapper.readValue(truncatedInner, ManifestModel.class));

		// 3. Direct TokenBuffer EOF (returns null directly from nextToken() without
		// throwing)
		TokenBuffer outerBuf = new TokenBuffer(jsonMapper, false);
		outerBuf.writeStartObject();
		outerBuf.writeFieldName("age");
		outerBuf.writeString("INT32");
		// Deliberately omit writeEndObject() to trigger null token at EOF
		try (JsonParser p = outerBuf.asParser()) {
			assertTrue(p.nextToken() == JsonToken.START_OBJECT);
			assertThrows(JsonEOFException.class,
					() -> deserializer.deserialize(p, jsonMapper.getDeserializationContext()));
		}

		// 4. Direct TokenBuffer EOF inside nested attribute object
		TokenBuffer innerBuf = new TokenBuffer(jsonMapper, false);
		innerBuf.writeStartObject();
		innerBuf.writeFieldName("age");
		innerBuf.writeStartObject();
		innerBuf.writeFieldName("type");
		innerBuf.writeString("INT32");
		// Deliberately omit both writeEndObject() calls
		try (JsonParser p = innerBuf.asParser()) {
			assertTrue(p.nextToken() == JsonToken.START_OBJECT);
			assertThrows(JsonEOFException.class,
					() -> deserializer.deserialize(p, jsonMapper.getDeserializationContext()));
		}
	}
}
