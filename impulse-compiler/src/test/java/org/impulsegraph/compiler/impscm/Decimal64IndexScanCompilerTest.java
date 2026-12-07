package org.impulsegraph.compiler.impscm;

import org.impulsegraph.api.memory.OffHeapArena;
import org.impulsegraph.api.memory.OffHeapSlice;
import org.impulsegraph.compiler.cypher.CypherCompiler;
import org.impulsegraph.storage.csr.BinarySnapshotLoader;
import org.impulsegraph.storage.csr.DefaultSnapshotBuilder;
import org.impulsegraph.storage.csr.GraphSnapshot;
import org.impulsegraph.storage.csr.RelationSnapshot;
import org.impulsegraph.vm.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.impulsegraph.vm.ImpulseIsaTables.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Milestone M8b compiler &amp; E2E tests verifying compiled {@code ImpScheme}
 * {@code (index-scan ...)} and {@code openCypher}
 * {@code WHERE a.balance > 19.995d} lowering via {@link DecimalBoundaryFolder}
 * ({@code > 19.995d -> >= 2000}) into {@code 0x54 OP_INDEX_SCAN} with
 * Interpreter &amp; JIT {@code ICTX v2} parity.
 */
class Decimal64IndexScanCompilerTest {

	private static final byte TYPE_DECIMAL64 = (byte) 0x15;

	private static byte[] packLongs(long[] vals) {
		ByteBuffer bb = ByteBuffer.allocate(vals.length * 8).order(ByteOrder.LITTLE_ENDIAN);
		for (long v : vals) {
			bb.putLong(v);
		}
		return bb.array();
	}

	private static boolean containsOpcode(long[] words, int opcode, int subop) {
		for (long w : words) {
			int op = (int) (w & 0xFFL);
			int sub = (int) ((w >>> 8) & 0xFL);
			if (op == opcode && sub == subop) {
				return true;
			}
		}
		return false;
	}

	private static ImpulseWorkspace executeBothAndVerifyParity(ImpScmCompiler.CompileResult cr,
			ImpulseInterpreter.SnapshotBinding bind) {
		ImpulseWorkspace wsInterp = new ImpulseWorkspace(32);
		assertEquals(IMPULSE_VM_OK, ImpulseInterpreter.executeValidated(cr.codeWords(), bind, wsInterp, 100_000L));

		ImpulseWorkspace wsJit = new ImpulseWorkspace(32);
		ImpulseMethodHandleCompiler.CompiledProgram compiled = ImpulseMethodHandleCompiler
				.compileValidated(cr.codeWords(), bind);
		assertTrue(compiled.isValid());
		assertEquals(IMPULSE_VM_OK, compiled.execute(wsJit, 100_000L));
		assertEquals(ImpulseContextHash.compute(wsInterp).logicalHash(),
				ImpulseContextHash.compute(wsJit).logicalHash(), "Interpreter vs JIT ICTX v2 hash parity");
		return wsInterp;
	}

	@Test
	void openCypherAndImpSchemeDecimalBoundaryFolderHitsIndexScan(@TempDir Path tempDir) throws Exception {
		// Balances: [-20.00, 19.99, 20.00, 250.50] (DECIMAL(10, 2))
		long[] balances = {-2_000L, 1_999L, 2_000L, 25_050L};
		final int N = balances.length;

		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot emptyGraph = new GraphSnapshot(arena, Map.of());
			BinarySnapshotLoader.LoadedSnapshot emptyLoaded = new BinarySnapshotLoader.DefaultLoadedSnapshot(0x494D5053,
					(short) 11, emptyGraph, Map.of(), Map.of(), Map.of(), Map.of());

			byte[] bytes = new DefaultSnapshotBuilder().withVersion((short) 11).withDomain(0, "Account", (byte) 0x03, N)
					.withDomainAttribute(0, "balance", TYPE_DECIMAL64, 1, 10, 2, packLongs(balances), null, null)
					.withDomainZoneMapIndex(0, "balance", 2).withDomainPermutationIndex(0, "balance")
					.build(emptyLoaded);
			Path impsPath = tempDir.resolve("cypher_idx_scan.imps");
			Files.write(impsPath, bytes);
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(impsPath, arena).graph();
			ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(snap);
			ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{N}, view);

			// 1. openCypher: WHERE a.balance > 19.995d -> index-scan +
			// DecimalBoundaryFolder (>= 2000)
			String cypher = "MATCH (a:Account) WHERE a.balance > 19.995d RETURN COUNT(a) AS cnt";
			ImpScmCompiler.CompileResult crCypher = CypherCompiler.compileToBytecode(cypher, snap);
			assertTrue(containsOpcode(crCypher.codeWords(), OP_INDEX_SCAN, SUBOP_INDEX_SCAN_GE),
					"Expected DecimalBoundaryFolder to fold > 19.995d into OP_INDEX_SCAN SUBOP_INDEX_SCAN_GE");
			ImpulseWorkspace wsCypher = executeBothAndVerifyParity(crCypher, bind);
			// Accounts with balance >= 20.00: u=2 (20.00), u=3 (250.50) -> count = 2
			assertEquals(2L, wsCypher.outputs.get(0).i64Data[0]);

			// 2. Direct ImpScheme: (index-scan "Account" "balance" > (dec "19.995" 5 3))
			String scm = """
					(query
					  (let ([f0 (index-scan "Account" "balance" > (dec "19.995" 5 3))])
					    (collect :scalar "cnt" (cardinality f0))))
					""";
			ImpScmCompiler.CompileResult crScm = ImpScmCompiler.compile(scm, snap, true);
			assertTrue(containsOpcode(crScm.codeWords(), OP_INDEX_SCAN, SUBOP_INDEX_SCAN_GE));
			ImpulseWorkspace wsScm = executeBothAndVerifyParity(crScm, bind);
			assertEquals(2L, wsScm.outputs.get(0).i64Data[0]);

			// 3. Direct ImpScheme: between with DecimalBoundaryFolder on both bounds
			// 19.995d <= balance <= 250.505d -> [2000, 25050] -> u=2, u=3 -> count = 2
			String scmBetween = """
					(query
					  (let ([f0 (index-scan "Account" "balance" between (dec "19.995" 5 3) (dec "250.505" 6 3))])
					    (collect :scalar "cnt" (cardinality f0))))
					""";
			ImpScmCompiler.CompileResult crBetween = ImpScmCompiler.compile(scmBetween, snap, true);
			assertTrue(containsOpcode(crBetween.codeWords(), OP_INDEX_SCAN, SUBOP_INDEX_SCAN_BETWEEN_CC));
			ImpulseWorkspace wsBetween = executeBothAndVerifyParity(crBetween, bind);
			assertEquals(2L, wsBetween.outputs.get(0).i64Data[0]);
		}
	}

	@Test
	void auditRegressionsCypherFallbackAndBetweenTypeMismatch(@TempDir Path tempDir) throws Exception {
		long[] bals = {-2_000L, 1_999L, 2_000L, 25_050L};
		long[] limits = {1_000L, 2_000L, 1_500L, 30_000L};
		ByteBuffer floats = ByteBuffer.allocate(4 * 8).order(ByteOrder.LITTLE_ENDIAN);
		for (double d : new double[]{1.0, 2.0, 3.0, 4.0}) {
			floats.putDouble(d);
		}
		final int N = 4;

		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot emptyGraph = new GraphSnapshot(arena, Map.of());
			BinarySnapshotLoader.LoadedSnapshot emptyLoaded = new BinarySnapshotLoader.DefaultLoadedSnapshot(0x494D5053,
					(short) 11, emptyGraph, Map.of(), Map.of(), Map.of(), Map.of());

			byte[] bytes = new DefaultSnapshotBuilder().withVersion((short) 11).withDomain(0, "Account", (byte) 0x03, N)
					.withDomainAttribute(0, "balance", TYPE_DECIMAL64, 1, 10, 2, packLongs(bals), null, null)
					.withDomainAttribute(0, "cap", TYPE_DECIMAL64, 1, 10, 2, packLongs(limits), null, null)
					.withDomainAttribute(0, "score", (byte) 0x07, 1, 0, 0, floats.array(), null, null)
					.withDomainZoneMapIndex(0, "balance", 2).withDomainZoneMapIndex(0, "score", 2)
					.withDomain(1, "Ledger", (byte) 0x03, N)
					.withDomainAttribute(1, "balance", TYPE_DECIMAL64, 1, 10, 2, packLongs(limits), null, null)
					.withDomainZoneMapIndex(1, "balance", 2).build(emptyLoaded);
			Path p = tempDir.resolve("audit_regressions.imps");
			Files.write(p, bytes);
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(p, arena).graph();
			ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(snap);
			ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{N, N}, view);

			// 1. HIGH #3: Cypher with non-scalar RHS (a.balance > a.cap) must fall back
			// to node-filter, NOT OP_INDEX_SCAN
			ImpScmCompiler.CompileResult crAttrRhs = CypherCompiler
					.compileToBytecode("MATCH (a:Account) WHERE a.balance > a.cap RETURN COUNT(a) AS cnt", snap);
			assertFalse(containsOpcode(crAttrRhs.codeWords(), OP_INDEX_SCAN, SUBOP_INDEX_SCAN_GT),
					"Attribute-to-attribute WHERE must fall back to node-filter, not OP_INDEX_SCAN");
			ImpulseWorkspace wsAttrRhs = executeBothAndVerifyParity(crAttrRhs, bind);
			// u=2: 2000 > 1500 -> count = 1
			assertEquals(1L, wsAttrRhs.outputs.get(0).i64Data[0]);

			// 2. HIGH #3: Cypher predicate referencing another variable (b.balance >
			// 100.00d) must NOT trigger index-scan on startVar 'a'
			OffHeapSlice relRow = arena.allocate(5L * 4L, 4L);
			int[] rowVals = {0, 1, 1, 1, 1};
			for (int i = 0; i < rowVals.length; i++) {
				relRow.setIntAtIndexLE(i, rowVals[i]);
			}
			OffHeapSlice relCol = arena.allocate(4L, 4L);
			relCol.setIntAtIndexLE(0, 3);
			RelationSnapshot rel = new RelationSnapshot(arena, N, 1, relRow, relCol, OffHeapSlice.NULL,
					OffHeapSlice.NULL, List.of(), List.of(), (byte) 4, (byte) 4, (byte) 4);
			GraphSnapshot relGraph = new GraphSnapshot(arena, Map.of("TRANSFER", rel));
			byte[] bytesWithRel = new DefaultSnapshotBuilder().withVersion((short) 11)
					.withDomain(0, "Account", (byte) 0x03, N)
					.withDomainAttribute(0, "balance", TYPE_DECIMAL64, 1, 10, 2, packLongs(bals), null, null)
					.withDomainZoneMapIndex(0, "balance", 2).build(new BinarySnapshotLoader.DefaultLoadedSnapshot(
							0x494D5053, (short) 11, relGraph, Map.of(), Map.of(), Map.of(), Map.of()));
			Path pRel = tempDir.resolve("audit_rel.imps");
			Files.write(pRel, bytesWithRel);
			GraphSnapshot snapRel = BinarySnapshotLoader.loadSnapshot(pRel, arena).graph();
			// Target alias 'b' predicate must lower to post-walk node-filter on target
			// domain (never OP_INDEX_SCAN on startVar 'a') and return exact results with
			// Interpreter/JIT parity.
			var crTarget = CypherCompiler.compileToBytecode(
					"MATCH (a:Account)-[r:TRANSFER]->(b:Account) WHERE b.balance > 100.00d RETURN COUNT(b) AS cnt",
					snapRel);
			assertFalse(containsOpcode(crTarget.codeWords(), OP_INDEX_SCAN, SUBOP_INDEX_SCAN_GT),
					"Target-alias predicate b.balance > 100.00d must NOT push down to OP_INDEX_SCAN on 'a'");
			assertTrue(containsOpcode(crTarget.codeWords(), OP_WALK, SUBOP_WALK_FWD),
					"Target-alias query must traverse TRANSFER via OP_WALK.fwd");
			assertTrue(containsOpcode(crTarget.codeWords(), OP_NODE_FILTER, SUBOP_NODE_FILTER_GT),
					"Target-alias decimal predicate must emit post-walk OP_NODE_FILTER.gt");
			ImpulseSnapshotView viewRel = ImpulseSnapshotAdapter.from(snapRel);
			ImpulseInterpreter.SnapshotBinding bindRel = new ImpulseInterpreter.SnapshotBinding(new int[]{N}, viewRel);
			ImpulseWorkspace wsTarget = executeBothAndVerifyParity(crTarget, bindRel);
			// Single edge 0 -> 3; node 3 has balance 250.50 > 100.00 -> count = 1
			assertEquals(1L, wsTarget.outputs.get(0).i64Data[0]);

			var crTargetFilteredOut = CypherCompiler.compileToBytecode(
					"MATCH (a:Account)-[r:TRANSFER]->(b:Account) WHERE b.balance > 500.00d RETURN COUNT(b) AS cnt",
					snapRel);
			assertFalse(containsOpcode(crTargetFilteredOut.codeWords(), OP_INDEX_SCAN, SUBOP_INDEX_SCAN_GT),
					"Target-alias predicate b.balance > 500.00d must NOT push down to OP_INDEX_SCAN on 'a'");
			ImpulseWorkspace wsTargetEmpty = executeBothAndVerifyParity(crTargetFilteredOut, bindRel);
			// Node 3 has balance 250.50 <= 500.00 -> count = 0
			assertEquals(0L, wsTargetEmpty.outputs.get(0).i64Data[0]);

			// 3. HIGH #4: ImpScmCompiler rejecting `between` with DECIMAL bounds on
			// FLOAT64 column
			String badBetween = """
					(query
					  (let ([f0 (index-scan "Account" "score" between (dec "1.0" 2 1) (dec "3.0" 2 1))])
					    (collect :scalar "cnt" (cardinality f0))))
					""";
			IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
					() -> ImpScmCompiler.compile(badBetween, snap, true));
			assertTrue(ex.getMessage().startsWith("TYPE_MISMATCH"), ex.getMessage());
		}
	}
}
