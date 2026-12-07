package org.impulsegraph.compiler;

import org.impulsegraph.api.context.GraphContext;
import org.impulsegraph.api.context.QueryParams;
import org.impulsegraph.api.context.QueryResult;
import org.impulsegraph.api.memory.OffHeapArena;
import org.impulsegraph.api.memory.OffHeapSlice;
import org.impulsegraph.api.statement.RowReader;
import org.impulsegraph.compiler.cel.CelAstNode;
import org.impulsegraph.compiler.cel.CelParser;
import org.impulsegraph.compiler.cypher.CypherCompiler;
import org.impulsegraph.compiler.cypher.CypherLexer;
import org.impulsegraph.compiler.cypher.CypherParser;
import org.impulsegraph.compiler.datalog.ImpLogCompiler;
import org.impulsegraph.compiler.impk.ImpKCompiler;
import org.impulsegraph.compiler.impscm.ImpScmCompiler;
import org.impulsegraph.storage.csr.BinarySnapshotLoader;
import org.impulsegraph.storage.csr.DefaultSnapshotBuilder;
import org.impulsegraph.storage.csr.GraphSnapshot;
import org.impulsegraph.storage.csr.RelationSnapshot;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Wave 7.3 frontend security & semantics hardening regression suite covering
 * Cypher, ImpK, ImpLog, and CEL ({@code CRIT-19..22}, {@code HIGH-34..41},
 * {@code MED-14}, {@code MED-15}). Uses strictly {@link OffHeapArena} and
 * {@link OffHeapSlice} with zero raw FFM imports.
 */
@DisplayName("Wave 7.3: Frontend Security & Semantics Hardening Regressions")
class Wave7FrontendsHardeningTest {

	private static final byte TYPE_I64 = (byte) 0x04;
	private static final byte TYPE_VAR_STRING = (byte) 0x0B;
	private static final byte TYPE_F32_VEC = (byte) 0x0C;
	private static final byte TYPE_DECIMAL64 = (byte) 0x15;

	private static byte[] longsToLE(long... vals) {
		ByteBuffer buf = ByteBuffer.allocate(vals.length * 8).order(ByteOrder.LITTLE_ENDIAN);
		for (long v : vals) {
			buf.putLong(v);
		}
		return buf.array();
	}

	private static byte[] floatsToLE(float... vals) {
		ByteBuffer buf = ByteBuffer.allocate(vals.length * 4).order(ByteOrder.LITTLE_ENDIAN);
		for (float v : vals) {
			buf.putFloat(v);
		}
		return buf.array();
	}

	/**
	 * Builds a rich multi-domain v0.11 `.imps` snapshot on disk using strictly
	 * {@link OffHeapArena} and {@link OffHeapSlice}:
	 * <ul>
	 * <li>Domain 0 {@code User} (4 nodes):
	 * <ul>
	 * <li>{@code balance}: DECIMAL(10, 2) = [100.00, 500.00, 50.00, 300.00]</li>
	 * <li>{@code score}: I64 = [10, 50, 20, 30]</li>
	 * <li>{@code name}: VAR_STRING = ["alice", "bob", "carol", "dave"]</li>
	 * <li>{@code emb}: F32_VEC(dim=2) = [[0.0, 1.0], [0.9, 0.1], [0.2, 0.8], [0.6,
	 * 0.4]]</li>
	 * </ul>
	 * </li>
	 * <li>Domain 1 {@code Doc} (3 nodes): {@code level}: I64 = [1, 2, 3]</li>
	 * <li>{@code KNOWS} (User -> User): 0->2, 1->2, 2->3, 3->0</li>
	 * <li>{@code LIKES} (User -> User): 0->1, 1->3</li>
	 * <li>{@code MEMBER_OF} (User -> User): 0->1, 1->2</li>
	 * <li>{@code DIRECT_PERM} (User -> Doc): 1->1, 2->0</li>
	 * <li>{@code IMPLIES} (Doc -> Doc): 0->2</li>
	 * <li>{@code TRANSFER} (User -> User): e0: 0->1 (10.00, "USD"), e1: 0->2
	 * (20.00, "EUR"), e2: 1->3 (300.00, "JPY"), e3: 2->0 (5.50, "USD")</li>
	 * </ul>
	 */
	private static Path writeRichSnapshot(Path file) throws Exception {
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			RelationSnapshot knows = new RelationSnapshot(arena, 4, 4, new int[]{0, 1, 2, 3, 4}, new int[]{2, 2, 3, 0});
			RelationSnapshot likes = new RelationSnapshot(arena, 4, 2, new int[]{0, 1, 2, 2, 2}, new int[]{1, 3});
			RelationSnapshot memberOf = new RelationSnapshot(arena, 4, 2, new int[]{0, 1, 2, 2, 2}, new int[]{1, 2});
			RelationSnapshot directPerm = new RelationSnapshot(arena, 4, 2, new int[]{0, 0, 1, 2, 2}, new int[]{1, 0});
			directPerm.setTargetNodeCount(3);
			RelationSnapshot implies = new RelationSnapshot(arena, 3, 1, new int[]{0, 1, 1, 1}, new int[]{2});

			// TRANSFER with DECIMAL(10, 2) `amount` and VAR_STRING `currency`
			int[] tOff = {0, 2, 3, 4, 4};
			int[] tTgt = {1, 2, 3, 0};
			long[] amounts = {1_000L, 2_000L, 30_000L, 550L};
			String[] currencies = {"USD", "EUR", "JPY", "USD"};

			OffHeapSlice rowSeg = arena.allocate((long) tOff.length * 4L, 4L);
			rowSeg.copyFromIntArrayLE(tOff, 0, 0L, tOff.length);
			OffHeapSlice colSeg = arena.allocate((long) tTgt.length * 4L, 4L);
			colSeg.copyFromIntArrayLE(tTgt, 0, 0L, tTgt.length);
			OffHeapSlice amtSeg = arena.allocate((long) amounts.length * 8L, 8L);
			for (int i = 0; i < amounts.length; i++) {
				amtSeg.setLongAtIndexLE(i, amounts[i]);
			}

			ByteArrayOutputStream strOut = new ByteArrayOutputStream();
			int[] curOffs = new int[currencies.length + 1];
			for (int i = 0; i < currencies.length; i++) {
				curOffs[i] = strOut.size();
				byte[] b = currencies[i].getBytes(StandardCharsets.UTF_8);
				strOut.write(b, 0, b.length);
			}
			curOffs[currencies.length] = strOut.size();
			byte[] curBytes = strOut.toByteArray();
			OffHeapSlice curDataSeg = arena.allocate(Math.max(1L, curBytes.length), 1L);
			for (int i = 0; i < curBytes.length; i++) {
				curDataSeg.setByte(i, curBytes[i]);
			}
			OffHeapSlice curOffSeg = arena.allocate((long) curOffs.length * 4L, 4L);
			curOffSeg.copyFromIntArrayLE(curOffs, 0, 0L, curOffs.length);

			RelationSnapshot transfer = new RelationSnapshot(arena, 4, 4, rowSeg, colSeg, OffHeapSlice.NULL,
					OffHeapSlice.NULL, List.of(amtSeg, curDataSeg), List.of(OffHeapSlice.NULL, OffHeapSlice.NULL),
					(byte) 4, (byte) 4, (byte) 4);
			transfer.setAttributeNames(List.of("amount", "currency"));
			transfer.setAttributeTypeCodes(List.of(TYPE_DECIMAL64, TYPE_VAR_STRING));
			transfer.setLoadedAttributes(List.of(
					new BinarySnapshotLoader.LoadedAttribute("amount", TYPE_DECIMAL64, 1, 10, 2, 0, 0, 0, 32L, 0, 0),
					new BinarySnapshotLoader.LoadedAttribute("currency", TYPE_VAR_STRING, 0, 0, 0, 0, 0, 0,
							curBytes.length, 0, curOffs.length * 4L)),
					List.of(OffHeapSlice.NULL, curOffSeg));

			Map<String, RelationSnapshot> rels = new LinkedHashMap<>();
			rels.put("KNOWS", knows);
			rels.put("LIKES", likes);
			rels.put("MEMBER_OF", memberOf);
			rels.put("DIRECT_PERM", directPerm);
			rels.put("IMPLIES", implies);
			rels.put("TRANSFER", transfer);

			GraphSnapshot raw = new GraphSnapshot(arena, rels);
			byte[] bytes = new DefaultSnapshotBuilder().withVersion((short) 11).withCsc(true)
					.withDomain(0, "User", (byte) 0x03, 4)
					.withDomainAttribute(0, "balance", TYPE_DECIMAL64, 1, 10, 2,
							longsToLE(10_000L, 50_000L, 5_000L, 30_000L), null, null)
					.withDomainAttribute(0, "score", TYPE_I64, 1, longsToLE(10L, 50L, 20L, 30L), null, null)
					.withDomainStringAttribute(0, "name", List.of("alice", "bob", "carol", "dave"))
					.withDomainAttribute(0, "emb", TYPE_F32_VEC, 2,
							floatsToLE(0.0f, 1.0f, 0.9f, 0.1f, 0.2f, 0.8f, 0.6f, 0.4f), null, null)
					.withDomain(1, "Doc", (byte) 0x03, 3)
					.withDomainAttribute(1, "level", TYPE_I64, 1, longsToLE(1L, 2L, 3L), null, null)
					.withRelationDomain("KNOWS", 0, 0).withRelationDomain("LIKES", 0, 0)
					.withRelationDomain("MEMBER_OF", 0, 0).withRelationDomain("DIRECT_PERM", 0, 1)
					.withRelationDomain("IMPLIES", 1, 1).withRelationDomain("TRANSFER", 0, 0)
					.build(new BinarySnapshotLoader.DefaultLoadedSnapshot(0x494D5053, (short) 11, raw, Map.of(),
							Map.of(), Map.of(), Map.of()));
			Files.write(file, bytes);
		}
		return file;
	}

	// =========================================================================
	// CRIT-19: Eliminate S-Expression Injection Across All Frontends
	// =========================================================================

	@Test
	@DisplayName("CRIT-19: S-expression injection blocked/escaped across Cypher, ImpK, and ImpLog")
	void crit19SExpressionInjectionHardening(@TempDir Path tempDir) throws Exception {
		Path snapPath = writeRichSnapshot(tempDir.resolve("crit19.imps"));
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(snapPath, arena).graph();

			// 1. Cypher: backticked alias with quotes/parens is escaped cleanly, never
			// injects a second (collect ...)
			String aliasScm = CypherCompiler
					.lowerToImpScheme("MATCH (a:User) RETURN a AS `x\") (collect :scalar \"pwn\" 1)`", snap);
			assertTrue(aliasScm.contains("\\\"pwn\\\""), aliasScm);
			ImpScmCompiler.CompileResult aliasCompiled = ImpScmCompiler.compile(aliasScm, snap);
			long aliasCollects = java.util.Arrays.stream(aliasCompiled.codeWords())
					.filter(w -> (int) (w & 0xFFL) == org.impulsegraph.vm.ImpulseIsaTables.OP_COLLECT).count();
			assertEquals(1L, aliasCollects, "Escaped alias must emit exactly 1 OP_COLLECT: " + aliasScm);
			assertEquals(1, aliasCompiled.outputNames().size(), "Must have exactly 1 output column");

			// Cypher: backticked node variable with S-expr payload is rejected
			assertThrows(IllegalArgumentException.class,
					() -> CypherCompiler.lowerToImpScheme(
							"MATCH (`a) (collect :scalar \"pwn\" 1)`:User) RETURN `a) (collect :scalar \"pwn\" 1)`",
							snap));

			// Cypher: malicious explicitParamTypes key rejected
			assertThrows(IllegalArgumentException.class, () -> CypherCompiler
					.lowerToImpScheme("MATCH (a:User) RETURN a", snap, Map.of("p) (collect :scalar \"pwn\" 1", "I64")));

			// Cypher: string literal with quotes/parens is properly escaped
			String strScm = CypherCompiler.lowerToImpScheme(
					"MATCH (a:User) WHERE a.name = 'foo\" ) (collect :scalar \"pwn\" 1' RETURN a", snap);
			assertTrue(strScm.contains("\\\"pwn\\\""), strScm);
			ImpScmCompiler.CompileResult strCompiled = ImpScmCompiler.compile(strScm, snap);
			long strCollects = java.util.Arrays.stream(strCompiled.codeWords())
					.filter(w -> (int) (w & 0xFFL) == org.impulsegraph.vm.ImpulseIsaTables.OP_COLLECT).count();
			assertEquals(1L, strCollects, "Escaped string literal must emit exactly 1 OP_COLLECT: " + strScm);

			// 2. ImpK: malicious explicitParamTypes key rejected
			assertThrows(IllegalArgumentException.class,
					() -> ImpKCompiler.lowerToImpScheme("x = load(\"User\", \"score\");", snap,
							Map.of("p) (collect :scalar \"pwn\" 1", "I64")));

			// ImpK: string literal in load() is escaped cleanly (never injects an extra
			// (collect ...))
			String impkEsc = ImpKCompiler
					.lowerToImpScheme("x = load(\"User\", \"score\\\") (collect :scalar \\\"pwn\\\" 1\");", snap);
			assertTrue(impkEsc.contains("\\\"pwn\\\""), impkEsc);
			assertFalse(impkEsc.contains("(collect :scalar \"pwn\""), impkEsc);

			// ImpK: synthetic statement with malicious target variable rejected
			assertThrows(IllegalArgumentException.class, () -> ImpKCompiler
					.lowerToImpScheme("x = load(\"User\", \"score\");", snap, Map.of("$bad param", "I64")));

			// 3. ImpLog: malicious explicitParamTypes key rejected
			assertThrows(IllegalArgumentException.class,
					() -> ImpLogCompiler.lowerToImpScheme("reach(X, Y) :- KNOWS(X, Y).", snap,
							Map.of("p) (collect :scalar \"pwn\" 1", "I64")));

			// ImpLog: malicious predicate & variable names rejected
			assertThrows(IllegalArgumentException.class,
					() -> ImpLogCompiler.lowerToImpScheme("r) (collect(X, Y) :- KNOWS(X, Y).", snap));
			assertThrows(IllegalArgumentException.class,
					() -> ImpLogCompiler.lowerToImpScheme("r(X, \"y) (collect\") :- KNOWS(X, \"y) (collect\").", snap));
		}
	}

	// =========================================================================
	// CRIT-20: Cypher Multi-Lane Unbounded Union Rejection
	// =========================================================================

	@Test
	@DisplayName("CRIT-20: Cypher multi-lane unbounded union throws UnsupportedOperationException")
	void crit20MultiLaneUnboundedUnionRejected(@TempDir Path tempDir) throws Exception {
		Path snapPath = writeRichSnapshot(tempDir.resolve("crit20.imps"));
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(snapPath, arena).graph();

			assertThrows(UnsupportedOperationException.class, () -> CypherCompiler
					.lowerToImpScheme("MATCH (a:User)-[:KNOWS|LIKES*]->(b:User) WHERE a.id IN [0, 1] RETURN b", snap));
			assertThrows(IllegalArgumentException.class, () -> CypherCompiler.lowerToImpScheme(
					"MATCH (a:User)-[:KNOWS|LIKES*1..]->(b:User) WHERE a.id IN [0, 1] RETURN b", snap));

			// Bounded multi-lane union remains supported
			String boundedScm = CypherCompiler.lowerToImpScheme(
					"MATCH (a:User)-[:KNOWS|LIKES*1..2]->(b:User) WHERE a.id IN [0, 1] RETURN b", snap);
			assertTrue(boundedScm.contains("lane-walk"), boundedScm);
		}
	}

	// =========================================================================
	// CRIT-21: ImpLog Right-Recursive vs Left-Recursive Transitive Closure
	// =========================================================================

	@Test
	@DisplayName("CRIT-21: ImpLog lowers right-recursive rel* o base before baseRules and executes accurately")
	void crit21ImpLogRightVsLeftRecursion(@TempDir Path tempDir) throws Exception {
		Path snapPath = writeRichSnapshot(tempDir.resolve("crit21.imps"));
		try (OffHeapArena arena = OffHeapArena.ofConfined(); GraphContext ctx = GraphContext.open(snapPath)) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(snapPath, arena).graph();

			// Right-recursive: MEMBER_OF* o DIRECT_PERM
			// User 0 -> MEMBER_OF* -> {0, 1, 2} -> DIRECT_PERM -> Doc {0, 1}
			String rightRec = """
					has_perm(U, P) :- DIRECT_PERM(U, P).
					has_perm(U, P) :- MEMBER_OF(U, G), has_perm(G, P).
					""";
			String scmRight = ImpLogCompiler.lowerToImpScheme(rightRec, snap, Map.of("$seed", "NODE"));
			int memberPos = scmRight.indexOf("(walk :fwd \"MEMBER_OF\"");
			int directPos = scmRight.indexOf("(walk :fwd \"DIRECT_PERM\"");
			assertTrue(memberPos > 0 && directPos > memberPos,
					"Right-recursive step must walk MEMBER_OF :transitive* BEFORE DIRECT_PERM: " + scmRight);

			QueryResult rRight = ctx.impLog(rightRec, QueryParams.builder().bindNode("seed", 0L).build());
			assertTrue(rRight.toBitSet().get(0));
			assertTrue(rRight.toBitSet().get(1));
			assertFalse(rRight.toBitSet().get(2));
			assertEquals(2L, rRight.count());

			// Left-recursive: DIRECT_PERM o IMPLIES*
			// User 2 -> DIRECT_PERM -> Doc {0} -> IMPLIES* -> Doc {0, 2}
			String leftRec = """
					eff_perm(U, P) :- DIRECT_PERM(U, P).
					eff_perm(U, P) :- eff_perm(U, Q), IMPLIES(Q, P).
					""";
			QueryResult rLeft = ctx.impLog(leftRec, QueryParams.builder().bindNode("seed", 2L).build());
			assertTrue(rLeft.toBitSet().get(0));
			assertFalse(rLeft.toBitSet().get(1));
			assertTrue(rLeft.toBitSet().get(2));
			assertEquals(2L, rLeft.count());

			// Mixed left and right recursive rules must be rejected
			String mixed = """
					r(X, Y) :- KNOWS(X, Y).
					r(X, Z) :- r(X, Y), KNOWS(Y, Z).
					r(X, Z) :- KNOWS(X, Y), r(Y, Z).
					""";
			assertThrows(UnsupportedOperationException.class, () -> ImpLogCompiler.lowerToImpScheme(mixed, snap));
		}
	}

	// =========================================================================
	// CRIT-22: ImpLog Binary Negation Soundness & Start-Constraint Ordering
	// =========================================================================

	@Test
	@DisplayName("CRIT-22: ImpLog enforces singleton frontier for binary negation and captures startF after filters")
	void crit22ImpLogNegationSoundness(@TempDir Path tempDir) throws Exception {
		Path snapPath = writeRichSnapshot(tempDir.resolve("crit22.imps"));
		try (OffHeapArena arena = OffHeapArena.ofConfined(); GraphContext ctx = GraphContext.open(snapPath)) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(snapPath, arena).graph();

			String binNeg = "ok(X, Y) :- KNOWS(X, Y), !LIKES(X, Y).";

			// Singleton seed works cleanly: User 0 KNOWS {2}, LIKES {1} -> {2}
			QueryResult rOk = ctx.impLog(binNeg, QueryParams.builder().bindNode("seed", 0L).build());
			assertEquals(1L, rOk.count());
			assertTrue(rOk.toBitSet().get(2));

			// Start-variable filter must run BEFORE startF is captured for negated walk
			String filteredBinNeg = "ok(X, Y) :- User(X, Score), Score >= 50, KNOWS(X, Y), !LIKES(X, Y).";
			String scmFiltered = ImpLogCompiler.lowerToImpScheme(filteredBinNeg, snap, Map.of("$seed", "NODE"));
			int filterIdx = scmFiltered.indexOf("(node-filter ");
			int negWalkIdx = scmFiltered.indexOf("(walk :fwd \"LIKES\"");
			assertTrue(filterIdx > 0 && negWalkIdx > filterIdx,
					"Start-node filter must precede negated walk: " + scmFiltered);
			// Verify the negated walk uses the filtered binding, not the raw unfiltered
			// seed binding
			assertFalse(scmFiltered.contains("(walk :fwd \"LIKES\" __src1)"),
					"Negated walk must not bypass start-node filter: " + scmFiltered);

			// Non-singleton frontiers MUST throw UnsupportedOperationException
			assertThrows(UnsupportedOperationException.class, () -> ImpLogCompiler.lowerToImpScheme(binNeg, snap));
			assertThrows(UnsupportedOperationException.class,
					() -> ImpLogCompiler.lowerToImpScheme(".seed(0, 1).\n" + binNeg, snap));
			assertThrows(UnsupportedOperationException.class,
					() -> ImpLogCompiler.lowerToImpScheme(binNeg, snap, Map.of("$seed", "FRONTIER")));
		}
	}

	// =========================================================================
	// HIGH-34 & HIGH-35: Cypher ORDER BY attr / vector_dot + LIMIT Rank Alignment
	// =========================================================================

	@Test
	@DisplayName("HIGH-34 & HIGH-35: Cypher ORDER BY attr and vector_dot preserve rank order via gather-vec")
	void high34And35CypherTopKAndVectorRerankOrder(@TempDir Path tempDir) throws Exception {
		Path snapPath = writeRichSnapshot(tempDir.resolve("high34_35.imps"));
		try (OffHeapArena arena = OffHeapArena.ofConfined(); GraphContext ctx = GraphContext.open(snapPath)) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(snapPath, arena).graph();

			// HIGH-34: scores = [10, 50, 20, 30] -> DESC LIMIT 3 -> (1, 50), (3, 30), (2,
			// 20)
			String topkQ = "MATCH (a:User) RETURN a, a.score ORDER BY a.score DESC LIMIT 3";
			String topkScm = CypherCompiler.lowerToImpScheme(topkQ, snap);
			assertTrue(topkScm.contains("(gather-vec "), "Must gather attribute in rank order: " + topkScm);

			QueryResult rTopK = ctx.impCypher(topkQ);
			try (RowReader rr = rTopK.rows()) {
				assertEquals(3L, rr.rowCount());
				assertTrue(rr.next());
				assertEquals(1L, rr.getNodeId(0));
				assertEquals(50L, rr.getLong(1));
				assertTrue(rr.next());
				assertEquals(3L, rr.getNodeId(0));
				assertEquals(30L, rr.getLong(1));
				assertTrue(rr.next());
				assertEquals(2L, rr.getNodeId(0));
				assertEquals(20L, rr.getLong(1));
				assertFalse(rr.next());
			}

			// HIGH-34 ASC LIMIT 2 -> scores [10, 20]
			QueryResult rAsc = ctx.impCypher("MATCH (a:User) RETURN a.score ORDER BY a.score ASC LIMIT 2");
			assertArrayEquals(new long[]{10L, 20L}, rAsc.toLongArray());

			// HIGH-35: emb dot [1.0, 0.0] = [0.0, 0.9, 0.2, 0.6] -> DESC LIMIT 2 -> ids [1,
			// 3]
			// 1. RETURN b returns ranked node IDs (NOT float scores)
			QueryResult rVecIds = ctx
					.impCypher("MATCH (b:User) RETURN b ORDER BY vector_dot(b.emb, [1.0, 0.0]) DESC LIMIT 2");
			assertArrayEquals(new long[]{1L, 3L}, rVecIds.toNodeVector());

			// 2. RETURN b, vector_dot(...) returns aligned IDs + scores
			QueryResult rVecPairs = ctx.impCypher("MATCH (b:User) RETURN b, vector_dot(b.emb, [1.0, 0.0]) AS sc "
					+ "ORDER BY vector_dot(b.emb, [1.0, 0.0]) DESC LIMIT 2");
			try (RowReader rr = rVecPairs.rows()) {
				assertEquals(2L, rr.rowCount());
				assertTrue(rr.next());
				assertEquals(1L, rr.getNodeId(0));
				assertEquals(0.9, rr.getDouble(1), 1e-4);
				assertTrue(rr.next());
				assertEquals(3L, rr.getNodeId(0));
				assertEquals(0.6, rr.getDouble(1), 1e-4);
				assertFalse(rr.next());
			}

			// 3. RETURN b.score gathers attribute in ranked vector_dot order -> [50, 30]
			QueryResult rVecAttr = ctx
					.impCypher("MATCH (b:User) RETURN b.score ORDER BY vector_dot(b.emb, [1.0, 0.0]) DESC LIMIT 2");
			assertArrayEquals(new long[]{50L, 30L}, rVecAttr.toLongArray());

			// 4. RETURN COUNT(b) honors LIMIT 2 -> 2 (not 4)
			QueryResult rVecCnt = ctx
					.impCypher("MATCH (b:User) RETURN COUNT(b) ORDER BY vector_dot(b.emb, [1.0, 0.0]) DESC LIMIT 2");
			assertEquals(2L, rVecCnt.count());
		}
	}

	// =========================================================================
	// HIGH-36: Cypher Post-WITH WHERE, Edge SUM Target Mask, Earlier Node & WITH
	// =========================================================================

	@Test
	@DisplayName("HIGH-36: Post-WITH WHERE boundary, earlier node return rejection, edge SUM target mask, WITH forward ref")
	void high36CypherWithAndTargetFilterSemantics(@TempDir Path tempDir) throws Exception {
		Path snapPath = writeRichSnapshot(tempDir.resolve("high36.imps"));
		try (OffHeapArena arena = OffHeapArena.ofConfined(); GraphContext ctx = GraphContext.open(snapPath)) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(snapPath, arena).graph();

			// 1. Post-WITH WHERE on earlier node filters `a` BEFORE walking KNOWS
			// scores: 0->10, 1->50, 2->20, 3->30; KNOWS: 0->2, 1->2, 2->3, 3->0
			// `a.score >= 30` selects a in {1, 3} -> KNOWS reaches b in {2, 0} (NOT 3!)
			String postWithQ = "MATCH (a:User)-[:KNOWS]->(b:User) WITH a, a.score AS sc WHERE sc >= 30 RETURN b";
			String postWithScm = CypherCompiler.lowerToImpScheme(postWithQ, snap);
			int nfIdx = postWithScm.indexOf("(node-filter ");
			int walkIdx = postWithScm.indexOf("(walk :fwd \"KNOWS\"");
			assertTrue(nfIdx > 0 && walkIdx > nfIdx,
					"Post-WITH WHERE on earlier node must execute before downstream walk: " + postWithScm);
			QueryResult rPostWith = ctx.impCypher(postWithQ);
			assertTrue(rPostWith.toBitSet().get(0));
			assertTrue(rPostWith.toBitSet().get(2));
			assertFalse(rPostWith.toBitSet().get(3));

			// 2. Returning earlier node when downstream hops exist fails fast
			assertThrows(UnsupportedOperationException.class, () -> CypherCompiler
					.lowerToImpScheme("MATCH (a:User)-[:KNOWS]->(b:User) WHERE b.score > 20 RETURN a", snap));

			// 3. Edge SUM(r.amount) applies target-node WHERE mask
			// From a=0: 0->1 (10.00, b.score=50), 0->2 (20.00, b.score=20)
			// With b.score >= 30 -> only edge 0->1 -> SUM = 10.00
			QueryResult rEdgeSum = ctx.impCypher(
					"MATCH (a:User)-[r:TRANSFER]->(b:User) WHERE a.id = 0 AND b.score >= 30 RETURN SUM(r.amount)");
			assertEquals(0, rEdgeSum.toDecimal64().toBigDecimal().compareTo(new BigDecimal("10.00")),
					"Target-node WHERE must mask edge SUM, got: " + rEdgeSum.toDecimal64());

			// 4. Forward reference inside WITH aliases rejected
			assertThrows(IllegalArgumentException.class, () -> CypherCompiler
					.lowerToImpScheme("MATCH (a:User) WITH y + 1 AS x, a.score AS y RETURN x", snap));
		}
	}

	// =========================================================================
	// HIGH-37: Multi-Lane 0-Hop IN, IN+vector_ann, Edge String Literal Hoisting
	// =========================================================================

	@Test
	@DisplayName("HIGH-37: Multi-lane 0-hop IN executes cleanly, IN+vector_ann rejected, EXPR edge string literals hoisted")
	void high37CypherMultiLaneZeroHopAndMorselHoisting(@TempDir Path tempDir) throws Exception {
		Path snapPath = writeRichSnapshot(tempDir.resolve("high37.imps"));
		try (OffHeapArena arena = OffHeapArena.ofConfined(); GraphContext ctx = GraphContext.open(snapPath)) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(snapPath, arena).graph();

			// 1. Multi-lane 0-hop IN [0, 2] compiles and executes cleanly
			QueryResult r0Hop = ctx.impCypher("MATCH (a:User) WHERE a.id IN [0, 2] RETURN a");
			assertEquals(2L, r0Hop.count());
			assertTrue(r0Hop.toBitSet().get(0));
			assertTrue(r0Hop.toBitSet().get(2));

			// 2. IN [...] + vector_ann rejected (never silently dropped)
			assertThrows(UnsupportedOperationException.class, () -> CypherCompiler.lowerToImpScheme(
					"MATCH (a:User) WHERE a.id IN [0, 1] AND vector_ann(a.emb, [1.0, 0.0], 2) RETURN a", snap));

			// 3. EXPR edge predicate with string literals hoists strings outside
			// (edge-stream ...) and passes bytecode validation
			// TRANSFER: 0->1 (USD), 0->2 (EUR), 1->3 (JPY), 2->0 (USD) -> USD or EUR =>
			// targets {0, 1, 2}
			String edgeStrQ = "MATCH (a:User)-[r:TRANSFER]->(b:User) "
					+ "WHERE r.currency = 'USD' OR r.currency = 'EUR' RETURN b";
			String edgeStrScm = CypherCompiler.lowerToImpScheme(edgeStrQ, snap);
			int esPos = edgeStrScm.indexOf("(edge-stream ");
			int usdPos = edgeStrScm.indexOf("\"USD\"");
			int eurPos = edgeStrScm.indexOf("\"EUR\"");
			assertTrue(usdPos > 0 && usdPos < esPos && eurPos > 0 && eurPos < esPos,
					"String literals in EXPR edge predicate must be hoisted before edge-stream: " + edgeStrScm);

			QueryResult rEdgeStr = ctx.impCypher(edgeStrQ);
			assertEquals(3L, rEdgeStr.count());
			assertTrue(rEdgeStr.toBitSet().get(0));
			assertTrue(rEdgeStr.toBitSet().get(1));
			assertTrue(rEdgeStr.toBitSet().get(2));
			assertFalse(rEdgeStr.toBitSet().get(3));
		}
	}

	// =========================================================================
	// HIGH-38: Cypher a.id Hardening, Quorum Validation, Accumulator & Param Infer
	// =========================================================================

	@Test
	@DisplayName("HIGH-38: a.id contradictions/negatives, quorum > 0, no .quorum/count() hijack, edge acc & param inference")
	void high38CypherIdQuorumAndTypeInference(@TempDir Path tempDir) throws Exception {
		Path snapPath = writeRichSnapshot(tempDir.resolve("high38.imps"));
		try (OffHeapArena arena = OffHeapArena.ofConfined(); GraphContext ctx = GraphContext.open(snapPath)) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(snapPath, arena).graph();

			// 1. Contradictory a.id = 0 AND a.id = 1 produces empty frontier
			QueryResult rEmpty = ctx.impCypher("MATCH (a:User) WHERE a.id = 0 AND a.id = 1 RETURN a");
			assertEquals(0L, rEmpty.count());

			// 2. Negative a.id rejected
			assertThrows(IllegalArgumentException.class,
					() -> CypherCompiler.lowerToImpScheme("MATCH (a:User) WHERE a.id = -1 RETURN a", snap));

			// 3. quorum <= 0 rejected
			assertThrows(IllegalArgumentException.class, () -> CypherCompiler.lowerToImpScheme(
					"MATCH (a:User)-[:KNOWS]->(b:User) WHERE a.id IN [0, 1] AND quorum >= 0 RETURN b", snap));

			// 4. `.quorum` is a normal attribute, NOT hijacked as multi-lane quorum
			CypherParser.CypherQuery dotQuorum = CypherParser.parse("MATCH (a:User) WHERE a.quorum >= 2 RETURN a");
			assertEquals(1, dotQuorum.wherePredicates().size());
			assertFalse(dotQuorum.wherePredicates().get(0).isQuorum());
			assertEquals("quorum", dotQuorum.wherePredicates().get(0).field());

			// 5. WHERE count(b) >= 2 is NOT hijacked as multi-lane quorum
			assertThrows(UnsupportedOperationException.class,
					() -> CypherParser.parse("MATCH (a:User)-[:KNOWS]->(b:User) WHERE count(b) >= 2 RETURN b"));

			// 6. inferEdgeAccumulatorSpec: SUM(CAST(r.amount AS FLOAT64)) uses f64
			// accumulator -> 10 + 20 + 300 + 5.5 = 335.5
			QueryResult rCastSum = ctx
					.impCypher("MATCH (a:User)-[r:TRANSFER]->(b:User) RETURN SUM(CAST(r.amount AS FLOAT64))");
			assertEquals(335.5, rCastSum.toScalar(), 1e-6);

			// 7. inferParamTypeFromPredicate handles flipped comparisons and EXPR OR
			String flippedScm = CypherCompiler.lowerToImpScheme("MATCH (a:User) WHERE $min < a.balance RETURN a", snap);
			assertTrue(flippedScm.contains("(param $min (decimal 10 2))"), flippedScm);

			String orScm = CypherCompiler
					.lowerToImpScheme("MATCH (a:User) WHERE a.balance > $lo OR a.balance < $hi RETURN a", snap);
			assertTrue(orScm.contains("(param $lo (decimal 10 2))"), orScm);
			assertTrue(orScm.contains("(param $hi (decimal 10 2))"), orScm);
		}
	}

	// =========================================================================
	// HIGH-39 & HIGH-40: ImpK @ vs *, Shadowing, Damped PageRank, LANE_FRONTIER
	// =========================================================================

	@Test
	@DisplayName("HIGH-39 & HIGH-40: ImpK @ vs *, local shadowing, damped PageRank, LANE_FRONTIER tail & AST ident walker")
	void high39And40ImpKSemanticsAndLaneFrontier(@TempDir Path tempDir) throws Exception {
		Path snapPath = writeRichSnapshot(tempDir.resolve("high39_40.imps"));
		try (OffHeapArena arena = OffHeapArena.ofConfined(); GraphContext ctx = GraphContext.open(snapPath)) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(snapPath, arena).graph();

			// HIGH-39: separate AT vs STAR tokens
			List<ImpKCompiler.Token> toks = ImpKCompiler.tokenize("y = A @ x * z;");
			assertTrue(toks.stream().anyMatch(t -> t.type() == ImpKCompiler.TokenType.AT));
			assertTrue(toks.stream().anyMatch(t -> t.type() == ImpKCompiler.TokenType.STAR));

			// HIGH-39: bound local variable shadowing relation name `KNOWS` is NOT
			// miscompiled as spmv
			String shadowScript = """
					KNOWS = load("User", "score");
					out = KNOWS * 2;
					""";
			String shadowScm = ImpKCompiler.lowerToImpScheme(shadowScript, snap);
			assertFalse(shadowScm.contains("(spmv "), "Local var shadowing relation must not emit spmv: " + shadowScm);
			assertArrayEquals(new long[]{20L, 100L, 40L, 60L}, ctx.impK(shadowScript).toLongArray());

			// Using '@' with a bound local variable on LHS must fail fast
			assertThrows(IllegalArgumentException.class, () -> ImpKCompiler.lowerToImpScheme("""
					KNOWS = load("User", "score");
					bad = KNOWS @ KNOWS;
					""", snap));

			// HIGH-39: PAGERANK_STEP honors damping factor natively in ImpScheme
			// KNOWS: 0->2, 1->2, 2->3, 3->0 (out_deg = [1, 1, 1, 1]), pr = [0.25, 0.25,
			// 0.25, 0.25]
			// spmv = [0.25, 0.0, 0.50, 0.25]
			// d=0.85 -> [0.25, 0.0375, 0.4625, 0.25]; d=0.50 -> [0.25, 0.125, 0.375, 0.25]
			QueryParams prParams = QueryParams.builder().bindDoubleVector("pr", new double[]{0.25, 0.25, 0.25, 0.25})
					.build();
			double[] pr85 = ctx.impK("r = pagerank(KNOWS, $pr, 0.85);", prParams).toDoubleArray();
			double[] pr50 = ctx.impK("r = pagerank(KNOWS, $pr, 0.50);", prParams).toDoubleArray();
			assertEquals(4, pr85.length);
			assertEquals(0.25, pr85[0], 1e-6);
			assertEquals(0.0375, pr85[1], 1e-6);
			assertEquals(0.4625, pr85[2], 1e-6);
			assertEquals(0.25, pr85[3], 1e-6);

			assertEquals(0.25, pr50[0], 1e-6);
			assertEquals(0.125, pr50[1], 1e-6);
			assertEquals(0.375, pr50[2], 1e-6);
			assertEquals(0.25, pr50[3], 1e-6);

			// Out-of-range damping rejected
			assertThrows(IllegalArgumentException.class, () -> ImpKCompiler
					.lowerToImpScheme("r = pagerank(KNOWS, $pr, 1.5);", snap, Map.of("$pr", "VEC<F64>")));

			// HIGH-40: ImpK ending in LANE_FRONTIER emits tail expression without invalid
			// (collect :frontier-ids ...)
			String laneTailScript = """
					F0 = lane_seeds([0, 1])
					F1 = lane_spmm(KNOWS, F0, false)
					""";
			String laneTailScm = ImpKCompiler.lowerToImpScheme(laneTailScript, snap);
			assertFalse(laneTailScm.contains("(collect :frontier-ids"),
					"Multi-lane tail must not emit (collect :frontier-ids ...): " + laneTailScm);
			long[] laneMasks = ctx.impK(laneTailScript).toLaneFrontier();
			assertEquals(0L, laneMasks[0]);
			assertEquals(0L, laneMasks[1]);
			assertEquals(0b11L, laneMasks[2]); // both lane 0 (from 0) and lane 1 (from 1) reach node 2
			assertEquals(0L, laneMasks[3]);

			// HIGH-40: AST ident walker ignores string literals `"x"` and `$x` params
			String strParamScm = ImpKCompiler.lowerToImpScheme("""
					x = load("User", "score");
					s = $x + 1;
					""", snap, Map.of("$x", "I64"));
			assertTrue(strParamScm.contains("(collect :scalar \"s\" s)"),
					"$x scalar param must not be misclassified as vector var x: " + strParamScm);

			// HIGH-40: malformed type annotations fail fast
			assertThrows(IllegalArgumentException.class, () -> ImpKCompiler.parse("a : DECIMAL = 1.0d;"));
			assertThrows(IllegalArgumentException.class, () -> ImpKCompiler.parse("a : UNKNOWN = 1.0d;"));
			assertThrows(IllegalArgumentException.class, () -> ImpKCompiler.parse("a = ;"));
		}
	}

	// =========================================================================
	// HIGH-41: ImpLog Unused $seed, Domain Conflict, Const Target, _rev, Validation
	// =========================================================================

	@Test
	@DisplayName("HIGH-41: ImpLog omits unused $seed, rejects domain conflicts, honors const target, strips _rev, rejects malformed lines")
	void high41ImpLogHardening(@TempDir Path tempDir) throws Exception {
		Path snapPath = writeRichSnapshot(tempDir.resolve("high41.imps"));
		try (OffHeapArena arena = OffHeapArena.ofConfined(); GraphContext ctx = GraphContext.open(snapPath)) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(snapPath, arena).graph();

			// 1. Unused $seed hint must NOT emit invalid `(param $seed NODE)`
			String constSeedScm = ImpLogCompiler.lowerToImpScheme("reach(0, Y) :- KNOWS(0, Y).", snap,
					Map.of("$seed", "NODE"));
			assertFalse(constSeedScm.contains("NODE"), "Must not emit raw NODE param type: " + constSeedScm);
			assertFalse(constSeedScm.contains("$seed"), "Must not emit unused $seed param: " + constSeedScm);

			// 2. Conflicting domains on $seed rejected
			String conflictSeed = """
					res(X, Y) :- DIRECT_PERM(X, Y).
					res(X, Y) :- IMPLIES(X, Y).
					""";
			IllegalArgumentException conflictEx = assertThrows(IllegalArgumentException.class,
					() -> ImpLogCompiler.lowerToImpScheme(conflictSeed, snap, Map.of("$seed", "NODE")));
			assertTrue(conflictEx.getMessage().contains("DOMAIN_MISMATCH"), conflictEx.getMessage());

			// 3. Constant target ID `TRANSFER(0, 2)` intersects result frontier with
			// (seed "User" 2)
			// 0 -> {1, 2}, intersected with {2} -> {2}; 0 -> 3 -> empty {}
			QueryResult hitTgt = ctx.impLog("hit(0, 2) :- TRANSFER(0, 2).");
			assertEquals(1L, hitTgt.count());
			assertTrue(hitTgt.toBitSet().get(2));
			assertFalse(hitTgt.toBitSet().get(1));

			QueryResult missTgt = ctx.impLog("miss(0, 3) :- TRANSFER(0, 3).");
			assertEquals(0L, missTgt.count());

			// 4. `_rev` suffix strips `_rev` to resolve underlying relation in reverse
			// KNOWS: 0->2, 1->2, 2->3, 3->0 -> KNOWS_rev from 2 reaches {0, 1}
			String revScm = ImpLogCompiler.lowerToImpScheme("back(X, Y) :- KNOWS_rev(X, Y).", snap,
					Map.of("$seed", "NODE"));
			assertTrue(revScm.contains("(walk :rev \"KNOWS\""), revScm);
			QueryResult revRes = ctx.impLog("back(X, Y) :- KNOWS_rev(X, Y).",
					QueryParams.builder().bindNode("seed", 2L).build());
			assertEquals(2L, revRes.count());
			assertTrue(revRes.toBitSet().get(0));
			assertTrue(revRes.toBitSet().get(1));

			// 5. Reject numeric lambda/variable parameter names and malformed non-':-'
			// lines with PARSE_ERROR
			IllegalArgumentException numVarEx = assertThrows(IllegalArgumentException.class,
					() -> ImpLogCompiler.lowerToImpScheme("bad(0) :- User(0, Score), Score > 10.", snap));
			assertTrue(numVarEx.getMessage().contains("PARSE_ERROR"), numVarEx.getMessage());

			IllegalArgumentException malformedEx = assertThrows(IllegalArgumentException.class,
					() -> ImpLogCompiler.parseRules("reach(X, Y) :- KNOWS(X, Y).\nnot a valid rule line"));
			assertTrue(malformedEx.getMessage().contains("PARSE_ERROR"), malformedEx.getMessage());
		}
	}

	// =========================================================================
	// MED-14: CEL Prefix `not` Lookahead Disambiguation
	// =========================================================================

	@Test
	@DisplayName("MED-14: CelParser disambiguates identifier/call `not` from unary prefix `not`")
	void med14CelNotLookahead() {
		// Binary/index/call forms treat `not` as identifier / function name
		CelAstNode add = CelParser.parse("not + 1");
		assertEquals(CelAstNode.Kind.BINARY_OP, add.kind());
		assertEquals("+", add.text());
		assertEquals(CelAstNode.Kind.IDENTIFIER, add.children().get(0).kind());
		assertEquals("not", add.children().get(0).text());

		CelAstNode sub = CelParser.parse("not - 1");
		assertEquals(CelAstNode.Kind.BINARY_OP, sub.kind());
		assertEquals("-", sub.text());
		assertEquals("not", sub.children().get(0).text());

		CelAstNode idx = CelParser.parse("not[0]");
		assertEquals(CelAstNode.Kind.BINARY_OP, idx.kind());
		assertEquals("[]", idx.text());
		assertEquals("not", idx.children().get(0).text());

		CelAstNode call2 = CelParser.parse("not(x, y)");
		assertEquals(CelAstNode.Kind.FUNCTION_CALL, call2.kind());
		assertEquals("not", call2.text());
		assertEquals(2, call2.children().size());

		CelAstNode call0 = CelParser.parse("not()");
		assertEquals(CelAstNode.Kind.FUNCTION_CALL, call0.kind());
		assertEquals("not", call0.text());
		assertEquals(0, call0.children().size());

		// Valid unary logical NOT forms continue to parse as UNARY_OP("!")
		CelAstNode unaryIdent = CelParser.parse("not x");
		assertEquals(CelAstNode.Kind.UNARY_OP, unaryIdent.kind());
		assertEquals("!", unaryIdent.text());

		CelAstNode unaryParen = CelParser.parse("not (x == 1)");
		assertEquals(CelAstNode.Kind.UNARY_OP, unaryParen.kind());
		assertEquals("!", unaryParen.text());
		assertEquals(CelAstNode.Kind.BINARY_OP, unaryParen.children().get(0).kind());

		CelAstNode unaryNestedCall = CelParser.parse("not (fn(a, b) == 1)");
		assertEquals(CelAstNode.Kind.UNARY_OP, unaryNestedCall.kind());
		assertEquals("!", unaryNestedCall.text());

		CelAstNode unaryMember = CelParser.parse("not a.b");
		assertEquals(CelAstNode.Kind.UNARY_OP, unaryMember.kind());
		assertEquals(CelAstNode.Kind.MEMBER_ACCESS, unaryMember.children().get(0).kind());
	}

	// =========================================================================
	// MED-15: CypherLexer Incomplete Hex/Exponent & CypherParser Long.MIN_VALUE
	// =========================================================================

	@Test
	@DisplayName("MED-15: CypherLexer rejects incomplete 0x/1e and CypherParser handles Long.MIN_VALUE and overflow")
	void med15CypherLexerAndParserNumericHardening() {
		// Incomplete hex & exponent rejected with PARSE_ERROR
		assertThrows(IllegalArgumentException.class, () -> new CypherLexer("0x").nextToken());
		assertThrows(IllegalArgumentException.class, () -> new CypherLexer("0X ").nextToken());
		assertThrows(IllegalArgumentException.class, () -> new CypherLexer("1e").nextToken());
		assertThrows(IllegalArgumentException.class, () -> new CypherLexer("1e+").nextToken());
		assertThrows(IllegalArgumentException.class, () -> new CypherLexer("1.5E-").nextToken());

		// Long.MIN_VALUE parsed cleanly in IN [...] list
		CypherParser.CypherQuery minValQ = CypherParser
				.parse("MATCH (a:User) WHERE a.id IN [-9223372036854775808, 0] RETURN a");
		assertEquals(List.of(Long.MIN_VALUE, 0L), minValQ.wherePredicates().get(0).inValues());

		// Overflow throws IllegalArgumentException with PARSE_ERROR (not raw
		// NumberFormatException)
		IllegalArgumentException ovfList = assertThrows(IllegalArgumentException.class,
				() -> CypherParser.parse("MATCH (a:User) WHERE a.id IN [99999999999999999999] RETURN a"));
		assertFalse(ovfList instanceof NumberFormatException);
		assertTrue(ovfList.getMessage().contains("PARSE_ERROR"), ovfList.getMessage());

		IllegalArgumentException ovfLimit = assertThrows(IllegalArgumentException.class,
				() -> CypherParser.parse("MATCH (a:User) RETURN a ORDER BY a.score DESC LIMIT 99999999999999"));
		assertFalse(ovfLimit instanceof NumberFormatException);
		assertTrue(ovfLimit.getMessage().contains("PARSE_ERROR"), ovfLimit.getMessage());
	}
}
