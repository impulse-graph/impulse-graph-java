package org.impulsegraph.compiler.impscm;

import org.impulsegraph.storage.csr.BinarySnapshotLoader;
import org.impulsegraph.storage.csr.DefaultSnapshotBuilder;
import org.impulsegraph.storage.csr.GraphSnapshot;
import org.impulsegraph.storage.csr.RelationSnapshot;
import org.impulsegraph.vm.ImpulseInterpreter;
import org.impulsegraph.vm.ImpulseSnapshotAdapter;
import org.impulsegraph.vm.ImpulseSnapshotView;
import org.impulsegraph.vm.ImpulseWorkspace;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import org.impulsegraph.api.memory.OffHeapArena;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;

import static org.impulsegraph.vm.ImpulseIsaTables.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies Item 3: Conjunctive Filter Splitting in {@link ImpScmCompiler}:
 * <ol>
 * <li>Mixed indexed + unindexed conjuncts on {@code domain-all} ->
 * {@code OP_INDEX_SCAN} + {@code OP_NODE_FILTER} (no
 * {@code OP_INIT_DOMAIN_SPAN}, no {@code OP_LOAD_COLUMN}).</li>
 * <li>Indexed {@code BETWEEN} + unindexed residual (3-way and nested
 * {@code and}) -> {@code OP_INDEX_SCAN.between_cc} +
 * {@code OP_NODE_FILTER}.</li>
 * <li>Multi-index intersection -> 2 {@code OP_INDEX_SCAN} +
 * {@code OP_SET_OP.intersect}.</li>
 * <li>Non-{@code domain-all} frontier (after {@code walk}) -> chained
 * {@code OP_NODE_FILTER} without {@code OP_LOAD_COLUMN}.</li>
 * <li>Mixed indexed + complex general-vector predicate (including
 * {@code (or ...)} and {@code (= (attr u "idx_a") (attr u "idx_b"))}) ->
 * {@code OP_INDEX_SCAN} + vector predicate + {@code OP_SET_OP.intersect}.</li>
 * <li>3VL NULL soundness on nullable {@code unidx_c} and constant-false
 * conjunct folding with DCE eliminating {@code OP_INDEX_SCAN}.</li>
 * </ol>
 */
class ImpScmConjunctiveFilterTest {

	private static final byte TYPE_I64 = (byte) 0x04;
	private static final byte TYPE_I64_NULLABLE = (byte) (0x04 | 0x80);

	private static int countOpcode(long[] codeWords, int targetOp) {
		int count = 0;
		for (int i = 0; i < codeWords.length; i++) {
			long w = codeWords[i];
			int op = (int) (w & 0xFFL);
			int flags = (int) ((w >>> 12) & 0x0FL);
			if (op == targetOp) {
				count++;
			}
			if ((flags & FLAG_EXTENDED) != 0) {
				i++;
			}
		}
		return count;
	}

	private static int countOpcodeSubop(long[] codeWords, int targetOp, int targetSubop) {
		int count = 0;
		for (int i = 0; i < codeWords.length; i++) {
			long w = codeWords[i];
			int op = (int) (w & 0xFFL);
			int subop = (int) ((w >>> 8) & 0x0FL);
			int flags = (int) ((w >>> 12) & 0x0FL);
			if (op == targetOp && subop == targetSubop) {
				count++;
			}
			if ((flags & FLAG_EXTENDED) != 0) {
				i++;
			}
		}
		return count;
	}

	private static byte[] packLongs(long[] vals) {
		ByteBuffer bb = ByteBuffer.allocate(vals.length * 8).order(ByteOrder.LITTLE_ENDIAN);
		for (long v : vals) {
			bb.putLong(v);
		}
		return bb.array();
	}

	/**
	 * Builds a 6-node {@code Node} snapshot with:
	 * <ul>
	 * <li>{@code idx_a}: I64 with 0x01 Permutation index: {5, 10, 20, 20, 30,
	 * 50}</li>
	 * <li>{@code idx_b}: I64 with 0x02 ZoneMap index: {50, 10, 100, 200, 150,
	 * 50}</li>
	 * <li>{@code unidx_c}: nullable I64 (unindexed): {1, 1, 1, 2, NULL, 1} (node 4
	 * is NULL; raw payload is 1 to verify validity bitmap is honored!)</li>
	 * <li>{@code unidx_d}: non-nullable I64 (unindexed): {0, 1, 2, 3, 4, 5}</li>
	 * <li>{@code LINK}: edges 0 -> {1, 2, 3, 4, 5}</li>
	 * </ul>
	 */
	private static Path buildSnapshot(Path dir) throws Exception {
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			long[] idxA = {5L, 10L, 20L, 20L, 30L, 50L};
			long[] idxB = {50L, 10L, 100L, 200L, 150L, 50L};
			// Node 4 has raw value 1L but validity bit 4 = 0 (NULL)
			long[] unidxC = {1L, 1L, 1L, 2L, 1L, 1L};
			byte[] unidxCValid = new byte[]{(byte) 0b0010_1111}; // bits 0,1,2,3,5 valid; bit 4 NULL
			long[] unidxD = {0L, 1L, 2L, 3L, 4L, 5L};

			RelationSnapshot rel = new RelationSnapshot(arena, 6, 5, new int[]{0, 5, 5, 5, 5, 5, 5},
					new int[]{1, 2, 3, 4, 5});
			GraphSnapshot raw = new GraphSnapshot(arena, Map.of("LINK", rel));
			byte[] bytes = new DefaultSnapshotBuilder().withVersion((short) 11).withDomain(0, "Node", (byte) 0x03, 6L)
					.withDomainAttribute(0, "idx_a", TYPE_I64, packLongs(idxA))
					.withDomainAttribute(0, "idx_b", TYPE_I64, packLongs(idxB))
					.withDomainAttribute(0, "unidx_c", TYPE_I64_NULLABLE, 1, packLongs(unidxC), null, unidxCValid)
					.withDomainAttribute(0, "unidx_d", TYPE_I64, packLongs(unidxD))
					.withDomainPermutationIndex(0, "idx_a").withDomainZoneMapIndex(0, "idx_b", 2)
					.build(new BinarySnapshotLoader.DefaultLoadedSnapshot(0x494D5053, (short) 11, raw, Map.of(),
							Map.of(), Map.of(), Map.of()));
			Path path = dir.resolve("conjunctive_nodes.imps");
			Files.write(path, bytes);
			return path;
		}
	}

	private static long[] runQuery(ImpScmCompiler.CompileResult cr, ImpulseInterpreter.SnapshotBinding bind) {
		return runQuery(cr, bind, Map.of());
	}

	private static long[] runQuery(ImpScmCompiler.CompileResult cr, ImpulseInterpreter.SnapshotBinding bind,
			Map<Integer, ImpulseWorkspace.ParamScalar> params) {
		ImpulseWorkspace ws = new ImpulseWorkspace(16);
		ws.params.putAll(params);
		ImpulseInterpreter.execute(cr.codeWords(), bind, ws);
		assertEquals(IMPULSE_VM_OK, ws.status, "VM execution must succeed");
		long[] out = Arrays.copyOf(ws.outputs.get(0).i64Data, ws.outputs.get(0).length);
		Arrays.sort(out);
		return out;
	}

	@Test
	void mixedIndexedAndUnindexedUsesIndexScanAndNodeFilter(@TempDir Path tempDir) throws Exception {
		Path path = buildSnapshot(tempDir);
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(path, arena).graph();
			ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(snap);
			ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{6}, view);

			String q = "(query (let ([f (node-filter (domain-all \"Node\") "
					+ "(lambda (u) (and (>= (attr u \"idx_a\") 10) (= (attr u \"unidx_c\") 1))))]) "
					+ "(collect :frontier-ids \"hits\" f)))";

			var crOpt = ImpScmCompiler.compile(q, snap, true);
			var crNoOpt = ImpScmCompiler.compile(q, snap, false);

			assertEquals(1, countOpcode(crOpt.codeWords(), OP_INDEX_SCAN));
			assertEquals(1, countOpcode(crOpt.codeWords(), OP_NODE_FILTER));
			assertEquals(0, countOpcode(crOpt.codeWords(), OP_INIT_DOMAIN_SPAN));
			assertEquals(0, countOpcode(crOpt.codeWords(), OP_LOAD_COLUMN));

			long[] expected = {1L, 2L, 5L}; // node 0: idx_a=5; node 3: unidx_c=2; node 4: unidx_c=NULL
			assertArrayEquals(expected, runQuery(crOpt, bind));
			assertArrayEquals(expected, runQuery(crNoOpt, bind));
		}
	}

	@Test
	void indexedBetweenPlusUnindexedResidualThreeWayAndNestedAnd(@TempDir Path tempDir) throws Exception {
		Path path = buildSnapshot(tempDir);
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(path, arena).graph();
			ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(snap);
			ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{6}, view);

			// 3-way flat (and ...)
			String qFlat = "(query (let ([f (node-filter (domain-all \"Node\") "
					+ "(lambda (u) (and (>= (attr u \"idx_a\") 10) (= (attr u \"unidx_c\") 1) (<= (attr u \"idx_a\") 30))))]) "
					+ "(collect :frontier-ids \"hits\" f)))";

			// Nested (and (and ...) ...)
			String qNested = "(query (let ([f (node-filter (domain-all \"Node\") "
					+ "(lambda (u) (and (and (>= (attr u \"idx_a\") 10) (= (attr u \"unidx_c\") 1)) (<= (attr u \"idx_a\") 30))))]) "
					+ "(collect :frontier-ids \"hits\" f)))";

			long[] expected = {1L, 2L}; // node 4 has idx_a=30 but unidx_c=NULL; node 5 has idx_a=50

			for (String q : new String[]{qFlat, qNested}) {
				var crOpt = ImpScmCompiler.compile(q, snap, true);
				var crNoOpt = ImpScmCompiler.compile(q, snap, false);

				assertEquals(1, countOpcodeSubop(crOpt.codeWords(), OP_INDEX_SCAN, SUBOP_INDEX_SCAN_BETWEEN_CC));
				assertEquals(1, countOpcode(crOpt.codeWords(), OP_INDEX_SCAN));
				assertEquals(1, countOpcode(crOpt.codeWords(), OP_NODE_FILTER));
				assertEquals(0, countOpcode(crOpt.codeWords(), OP_INIT_DOMAIN_SPAN));
				assertEquals(0, countOpcode(crOpt.codeWords(), OP_LOAD_COLUMN));

				assertArrayEquals(expected, runQuery(crOpt, bind));
				assertArrayEquals(expected, runQuery(crNoOpt, bind));
			}
		}
	}

	@Test
	void multiIndexIntersectionUsesTwoIndexScansAndSetOpIntersect(@TempDir Path tempDir) throws Exception {
		Path path = buildSnapshot(tempDir);
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(path, arena).graph();
			ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(snap);
			ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{6}, view);

			String q = "(query (let ([f (node-filter (domain-all \"Node\") "
					+ "(lambda (u) (and (= (attr u \"idx_a\") 20) (>= (attr u \"idx_b\") 100))))]) "
					+ "(collect :frontier-ids \"hits\" f)))";

			var crOpt = ImpScmCompiler.compile(q, snap, true);
			var crNoOpt = ImpScmCompiler.compile(q, snap, false);

			assertEquals(2, countOpcode(crOpt.codeWords(), OP_INDEX_SCAN));
			assertEquals(1, countOpcodeSubop(crOpt.codeWords(), OP_SET_OP, SUBOP_SET_OP_INTERSECT));
			assertEquals(0, countOpcode(crOpt.codeWords(), OP_INIT_DOMAIN_SPAN));
			assertEquals(0, countOpcode(crOpt.codeWords(), OP_NODE_FILTER));
			assertEquals(0, countOpcode(crOpt.codeWords(), OP_LOAD_COLUMN));

			long[] expected = {2L, 3L}; // idx_a==20 -> {2,3}, idx_b>=100 -> {2,3,4}
			assertArrayEquals(expected, runQuery(crOpt, bind));
			assertArrayEquals(expected, runQuery(crNoOpt, bind));
		}
	}

	@Test
	void nonDomainAllFrontierChainsNodeFiltersWithoutLoadColumn(@TempDir Path tempDir) throws Exception {
		Path path = buildSnapshot(tempDir);
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(path, arena).graph();
			ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(snap);
			ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{6}, view);

			// Seed 0 -> walk LINK -> {1, 2, 3, 4, 5}, then filter (unidx_c > 0 AND idx_a <
			// 40)
			String q = "(query (let ([s (seed \"Node\" 0)] " + "[w (walk :fwd \"LINK\" s)] "
					+ "[f (node-filter w (lambda (u) (and (> (attr u \"unidx_c\") 0) (< (attr u \"idx_a\") 40))))]) "
					+ "(collect :frontier-ids \"hits\" f)))";

			var crOpt = ImpScmCompiler.compile(q, snap, true);
			var crNoOpt = ImpScmCompiler.compile(q, snap, false);

			assertEquals(0, countOpcode(crOpt.codeWords(), OP_INDEX_SCAN));
			assertEquals(2, countOpcode(crOpt.codeWords(), OP_NODE_FILTER));
			assertEquals(0, countOpcode(crOpt.codeWords(), OP_LOAD_COLUMN));

			long[] expected = {1L, 2L, 3L}; // node 4: unidx_c=NULL; node 5: idx_a=50
			assertArrayEquals(expected, runQuery(crOpt, bind));
			assertArrayEquals(expected, runQuery(crNoOpt, bind));
		}
	}

	@Test
	void mixedIndexedAndGeneralVectorPredicateUsesIndexScanAndIntersect(@TempDir Path tempDir) throws Exception {
		Path path = buildSnapshot(tempDir);
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(path, arena).graph();
			ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(snap);
			ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{6}, view);

			// Case 1: indexed + (or ...)
			String qOr = "(query (let ([f (node-filter (domain-all \"Node\") "
					+ "(lambda (u) (and (>= (attr u \"idx_a\") 10) "
					+ "(or (= (attr u \"unidx_c\") 1) (= (attr u \"unidx_c\") 2)))))]) "
					+ "(collect :frontier-ids \"hits\" f)))";

			var crOrOpt = ImpScmCompiler.compile(qOr, snap, true);
			var crOrNoOpt = ImpScmCompiler.compile(qOr, snap, false);

			assertEquals(1, countOpcode(crOrOpt.codeWords(), OP_INDEX_SCAN));
			assertEquals(1, countOpcodeSubop(crOrOpt.codeWords(), OP_SET_OP, SUBOP_SET_OP_INTERSECT));
			assertEquals(0, countOpcode(crOrOpt.codeWords(), OP_INIT_DOMAIN_SPAN));

			long[] expectedOr = {1L, 2L, 3L, 5L}; // node 0: idx_a=5; node 4: unidx_c=NULL
			assertArrayEquals(expectedOr, runQuery(crOrOpt, bind));
			assertArrayEquals(expectedOr, runQuery(crOrNoOpt, bind));

			// Case 2: indexed + column-vs-column comparison (= (attr u "idx_a") (attr u
			// "idx_b"))
			// Tests the lamVar guard in extractSimpleAttrCmp!
			String qColCmp = "(query (let ([f (node-filter (domain-all \"Node\") "
					+ "(lambda (u) (and (>= (attr u \"idx_a\") 10) (= (attr u \"idx_a\") (attr u \"idx_b\")))))]) "
					+ "(collect :frontier-ids \"hits\" f)))";

			var crColOpt = ImpScmCompiler.compile(qColCmp, snap, true);
			var crColNoOpt = ImpScmCompiler.compile(qColCmp, snap, false);

			assertEquals(1, countOpcode(crColOpt.codeWords(), OP_INDEX_SCAN));
			assertEquals(1, countOpcodeSubop(crColOpt.codeWords(), OP_SET_OP, SUBOP_SET_OP_INTERSECT));
			assertEquals(0, countOpcode(crColOpt.codeWords(), OP_INIT_DOMAIN_SPAN));

			long[] expectedCol = {1L, 5L}; // node 1: 10==10; node 5: 50==50
			assertArrayEquals(expectedCol, runQuery(crColOpt, bind));
			assertArrayEquals(expectedCol, runQuery(crColNoOpt, bind));
		}
	}

	@Test
	void threeValuedNullSoundnessAndConstantFalseDceElimination(@TempDir Path tempDir) throws Exception {
		Path path = buildSnapshot(tempDir);
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(path, arena).graph();
			ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(snap);
			ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{6}, view);

			// 3VL NULL soundness: node 4 has unidx_c = NULL (even though raw payload is 1).
			// Both (!= (attr u "unidx_c") 2) and (= (attr u "unidx_c") 1) MUST exclude node
			// 4!
			String qNe = "(query (let ([f (node-filter (domain-all \"Node\") "
					+ "(lambda (u) (and (>= (attr u \"idx_a\") 10) (!= (attr u \"unidx_c\") 2))))]) "
					+ "(collect :frontier-ids \"hits\" f)))";
			var crNeOpt = ImpScmCompiler.compile(qNe, snap, true);
			var crNeNoOpt = ImpScmCompiler.compile(qNe, snap, false);

			assertEquals(1, countOpcode(crNeOpt.codeWords(), OP_INDEX_SCAN));
			assertEquals(1, countOpcode(crNeOpt.codeWords(), OP_NODE_FILTER));
			long[] expectedNe = {1L, 2L, 5L}; // node 4 excluded due to NULL!
			assertArrayEquals(expectedNe, runQuery(crNeOpt, bind));
			assertArrayEquals(expectedNe, runQuery(crNeNoOpt, bind));

			// Constant-false conjunct: (and (>= (attr u "idx_a") 10) (= 1 0))
			// Folds to OP_FSEED.empty and backward DCE eliminates OP_INDEX_SCAN!
			String qConstFalse = "(query (let ([f (node-filter (domain-all \"Node\") "
					+ "(lambda (u) (and (>= (attr u \"idx_a\") 10) (= 1 0))))]) "
					+ "(collect :frontier-ids \"hits\" f)))";
			var crFalseOpt = ImpScmCompiler.compile(qConstFalse, snap, true);
			var crFalseNoOpt = ImpScmCompiler.compile(qConstFalse, snap, false);

			assertEquals(0, countOpcode(crFalseOpt.codeWords(), OP_INDEX_SCAN),
					"DCE must eliminate dead OP_INDEX_SCAN when constant-false conjunct folds to empty");
			assertEquals(0, countOpcode(crFalseOpt.codeWords(), OP_NODE_FILTER));
			assertEquals(0, countOpcode(crFalseOpt.codeWords(), OP_INIT_DOMAIN_SPAN));
			assertEquals(1, countOpcode(crFalseOpt.codeWords(), OP_FSEED));
			assertEquals(3, crFalseOpt.codeWords().length, "Must collapse to OP_FSEED.empty + OP_COLLECT + OP_HALT");

			assertArrayEquals(new long[0], runQuery(crFalseOpt, bind));
			assertArrayEquals(new long[0], runQuery(crFalseNoOpt, bind));
		}
	}

	@Test
	void flippedComparisonsFoldToIndexedBetween(@TempDir Path tempDir) throws Exception {
		Path path = buildSnapshot(tempDir);
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(path, arena).graph();
			ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(snap);
			ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{6}, view);

			String q = "(query (let ([f (node-filter (domain-all \"Node\") "
					+ "(lambda (u) (and (<= 10 (attr u \"idx_a\")) (>= 30 (attr u \"idx_a\")))))]) "
					+ "(collect :frontier-ids \"hits\" f)))";

			var crOpt = ImpScmCompiler.compile(q, snap, true);
			var crNoOpt = ImpScmCompiler.compile(q, snap, false);

			assertEquals(1, countOpcodeSubop(crOpt.codeWords(), OP_INDEX_SCAN, SUBOP_INDEX_SCAN_BETWEEN_CC));
			assertEquals(1, countOpcode(crOpt.codeWords(), OP_INDEX_SCAN));
			assertEquals(0, countOpcode(crOpt.codeWords(), OP_INIT_DOMAIN_SPAN));
			assertEquals(0, countOpcode(crOpt.codeWords(), OP_NODE_FILTER));
			assertEquals(0, countOpcode(crOpt.codeWords(), OP_LOAD_COLUMN));

			long[] expected = {1L, 2L, 3L, 4L}; // idx_a: 10, 20, 20, 30
			assertArrayEquals(expected, runQuery(crOpt, bind));
			assertArrayEquals(expected, runQuery(crNoOpt, bind));
		}
	}

	@Test
	void mixedIndexedAndScalarBoolNonConstAndConstFolded(@TempDir Path tempDir) throws Exception {
		Path path = buildSnapshot(tempDir);
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(path, arena).graph();
			ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(snap);
			ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{6}, view);

			// Case 1: Mixed indexed + non-const SCALAR_BOOL (> $p 5)
			String qDyn = "(query (param $p i64) (let ([f (node-filter (domain-all \"Node\") "
					+ "(lambda (u) (and (>= (attr u \"idx_a\") 10) (> $p 5))))]) "
					+ "(collect :frontier-ids \"hits\" f)))";

			var crDynOpt = ImpScmCompiler.compile(qDyn, snap, true);
			var crDynNoOpt = ImpScmCompiler.compile(qDyn, snap, false);

			assertEquals(1, countOpcode(crDynOpt.codeWords(), OP_INDEX_SCAN));
			assertEquals(1, countOpcodeSubop(crDynOpt.codeWords(), OP_VEC_INIT, SUBOP_VEC_INIT_DOM_BOOL_3VL));
			assertEquals(1, countOpcodeSubop(crDynOpt.codeWords(), OP_SET_OP, SUBOP_SET_OP_INTERSECT));

			var pTrue = Map.of(0, new ImpulseWorkspace.ParamScalar(SCALAR_I64, true, 10L));
			var pFalse = Map.of(0, new ImpulseWorkspace.ParamScalar(SCALAR_I64, true, 3L));
			long[] expectedTrue = {1L, 2L, 3L, 4L, 5L};
			assertArrayEquals(expectedTrue, runQuery(crDynOpt, bind, pTrue));
			assertArrayEquals(expectedTrue, runQuery(crDynNoOpt, bind, pTrue));
			assertArrayEquals(new long[0], runQuery(crDynOpt, bind, pFalse));
			assertArrayEquals(new long[0], runQuery(crDynNoOpt, bind, pFalse));

			// Case 2: Mixed indexed + multi-const SCALAR_BOOL (= 1 0) and (= 2 2)
			// Const-folds SCALAR_BOOL `and` to false -> OP_FSEED.empty + DCE eliminates
			// OP_INDEX_SCAN!
			String qConstAnd = "(query (let ([f (node-filter (domain-all \"Node\") "
					+ "(lambda (u) (and (>= (attr u \"idx_a\") 10) (= 1 0) (= 2 2))))]) "
					+ "(collect :frontier-ids \"hits\" f)))";

			var crConstOpt = ImpScmCompiler.compile(qConstAnd, snap, true);
			var crConstNoOpt = ImpScmCompiler.compile(qConstAnd, snap, false);

			assertEquals(0, countOpcode(crConstOpt.codeWords(), OP_INDEX_SCAN));
			assertEquals(0, countOpcode(crConstOpt.codeWords(), OP_VEC_INIT));
			assertEquals(1, countOpcode(crConstOpt.codeWords(), OP_FSEED));
			assertEquals(3, crConstOpt.codeWords().length);

			assertArrayEquals(new long[0], runQuery(crConstOpt, bind));
			assertArrayEquals(new long[0], runQuery(crConstNoOpt, bind));

			// Case 3: Mixed indexed + null literal as sole residual general conjunct ->
			// OP_FSEED.empty + DCE
			String qNullConj = "(query (let ([f (node-filter (domain-all \"Node\") "
					+ "(lambda (u) (and (>= (attr u \"idx_a\") 10) null)))]) " + "(collect :frontier-ids \"hits\" f)))";

			var crNullOpt = ImpScmCompiler.compile(qNullConj, snap, true);
			var crNullNoOpt = ImpScmCompiler.compile(qNullConj, snap, false);

			assertEquals(0, countOpcode(crNullOpt.codeWords(), OP_INDEX_SCAN));
			assertEquals(0, countOpcode(crNullOpt.codeWords(), OP_INIT_DOMAIN_SPAN));
			assertEquals(1, countOpcode(crNullOpt.codeWords(), OP_FSEED));
			assertArrayEquals(new long[0], runQuery(crNullOpt, bind));
			assertArrayEquals(new long[0], runQuery(crNullNoOpt, bind));
		}
	}
}
