package org.impulsegraph.compiler.impscm;

import org.impulsegraph.storage.csr.BinarySnapshotLoader;
import org.impulsegraph.storage.csr.DefaultSnapshotBuilder;
import org.impulsegraph.storage.csr.GraphSnapshot;
import org.impulsegraph.storage.csr.RelationSnapshot;
import org.impulsegraph.vm.ImpulseInterpreter;
import org.impulsegraph.vm.ImpulseSnapshotAdapter;
import org.impulsegraph.vm.ImpulseSnapshotView;
import org.impulsegraph.vm.ImpulseValidator;
import org.impulsegraph.vm.ImpulseWorkspace;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import org.impulsegraph.api.memory.OffHeapArena;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.impulsegraph.compiler.impscm.ImpScmCompiler.*;
import static org.impulsegraph.vm.ImpulseIsaTables.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies Item 6: Advisory Cost-Based {@code .imps} Statistics
 * ({@link ImpScmCompiler#OPT_COST_BASED_PLANNING}, Bit 6).
 */
class ImpScmCostBasedStatsTest {

	private static final byte TYPE_I64 = (byte) 0x04;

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

	private static List<Integer> collectOpcodeAttrIds(long[] codeWords, int targetOp) {
		List<Integer> attrIds = new ArrayList<>();
		for (int i = 0; i < codeWords.length; i++) {
			long w = codeWords[i];
			int op = (int) (w & 0xFFL);
			int flags = (int) ((w >>> 12) & 0x0FL);
			if (op == targetOp) {
				attrIds.add((int) ((w >>> 48) & 0xFFFFL));
			}
			if ((flags & FLAG_EXTENDED) != 0) {
				i++;
			}
		}
		return attrIds;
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
	 * <li>attr 0: {@code idx_a} (indexed, Permutation): {5, 10, 20, 30, 50,
	 * 95}</li>
	 * <li>attr 1: {@code unidx_a} (unindexed): {1, 5, 5, 10, 20, 30}</li>
	 * <li>attr 2: {@code unidx_b} (unindexed): {5, 10, 20, 30, 50, 95}</li>
	 * </ul>
	 */
	private static Path buildSnapshot(Path dir, String fileName, Map<String, String> metadata) throws Exception {
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			long[] idxA = {5L, 10L, 20L, 30L, 50L, 95L};
			long[] unidxA = {1L, 5L, 5L, 10L, 20L, 30L};
			long[] unidxB = {5L, 10L, 20L, 30L, 50L, 95L};

			RelationSnapshot rel = new RelationSnapshot(arena, 6, 5, new int[]{0, 5, 5, 5, 5, 5, 5},
					new int[]{1, 2, 3, 4, 5});
			GraphSnapshot raw = new GraphSnapshot(arena, Map.of("LINK", rel));
			DefaultSnapshotBuilder builder = new DefaultSnapshotBuilder().withVersion((short) 11)
					.withDomain(0, "Node", (byte) 0x03, 6L).withDomainAttribute(0, "idx_a", TYPE_I64, packLongs(idxA))
					.withDomainAttribute(0, "unidx_a", TYPE_I64, packLongs(unidxA))
					.withDomainAttribute(0, "unidx_b", TYPE_I64, packLongs(unidxB))
					.withDomainPermutationIndex(0, "idx_a");
			for (Map.Entry<String, String> entry : metadata.entrySet()) {
				builder.withMetadata(entry.getKey(), entry.getValue());
			}
			byte[] bytes = builder.build(new BinarySnapshotLoader.DefaultLoadedSnapshot(0x494D5053, (short) 11, raw,
					Map.of(), Map.of(), Map.of(), Map.of()));
			Path path = dir.resolve(fileName);
			Files.write(path, bytes);
			return path;
		}
	}

	private static long[] executeIds(CompileResult cr, ImpulseInterpreter.SnapshotBinding bind) {
		assertEquals(IMPULSE_VM_OK, ImpulseValidator.validate(cr.codeWords()).status(),
				"Compiled bytecode must pass ImpulseValidator");
		ImpulseWorkspace ws = new ImpulseWorkspace(16);
		ImpulseInterpreter.execute(cr.codeWords(), bind, ws);
		assertEquals(IMPULSE_VM_OK, ws.status, "VM execution must succeed");
		long[] ids = Arrays.copyOf(ws.outputs.get(0).i64Data, ws.outputs.get(0).length);
		Arrays.sort(ids);
		return ids;
	}

	@Test
	void highSelectivitySkipsIndexScanAndLowSelectivityUsesIndexScan(@TempDir Path tempDir) throws Exception {
		Path path = buildSnapshot(tempDir, "cbo_index.imps",
				Map.of("impulse.stats.attr.0.0", "{\"min\":0,\"max\":100,\"ndv\":100}"));
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(path, arena).graph();
			ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(snap);
			ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{6}, view);

			// sel = (100 - 10) / 100 = 0.90 > 0.50 -> skips OP_INDEX_SCAN with OPT_DEFAULT
			String qHigh = """
					(query
					  (let ([f (node-filter (domain-all "Node")
					             (lambda (u) (>= (attr u "idx_a") 10)))])
					    (collect :frontier-ids "ids" f)))
					""";
			CompileResult crHighDefault = compile(qHigh, snap, OPT_DEFAULT);
			assertEquals(0, countOpcode(crHighDefault.codeWords(), OP_INDEX_SCAN));
			assertEquals(1, countOpcode(crHighDefault.codeWords(), OP_NODE_FILTER));

			// Disabling OPT_COST_BASED_PLANNING restores OP_INDEX_SCAN == 1
			CompileResult crHighNoCbo = compile(qHigh, snap, OPT_DEFAULT & ~OPT_COST_BASED_PLANNING);
			assertEquals(1, countOpcode(crHighNoCbo.codeWords(), OP_INDEX_SCAN));
			assertEquals(0, countOpcode(crHighNoCbo.codeWords(), OP_NODE_FILTER));

			long[] expectedHigh = {1L, 2L, 3L, 4L, 5L};
			assertArrayEquals(expectedHigh, executeIds(crHighDefault, bind));
			assertArrayEquals(expectedHigh, executeIds(crHighNoCbo, bind));
			assertArrayEquals(expectedHigh, executeIds(compile(qHigh, snap, OPT_NONE), bind));

			// sel = (100 - 90) / 100 = 0.10 <= 0.50 -> keeps OP_INDEX_SCAN == 1
			String qLow = """
					(query
					  (let ([f (node-filter (domain-all "Node")
					             (lambda (u) (>= (attr u "idx_a") 90)))])
					    (collect :frontier-ids "ids" f)))
					""";
			CompileResult crLowDefault = compile(qLow, snap, OPT_DEFAULT);
			assertEquals(1, countOpcode(crLowDefault.codeWords(), OP_INDEX_SCAN));
			assertEquals(0, countOpcode(crLowDefault.codeWords(), OP_NODE_FILTER));
			assertArrayEquals(new long[]{5L}, executeIds(crLowDefault, bind));
			assertArrayEquals(new long[]{5L}, executeIds(compile(qLow, snap, OPT_NONE), bind));

			// High-selectivity BETWEEN (10..90 -> sel = 0.80 > 0.50) skips OP_INDEX_SCAN
			String qBetweenHigh = """
					(query
					  (let ([f (node-filter (domain-all "Node")
					             (lambda (u) (and (>= (attr u "idx_a") 10) (<= (attr u "idx_a") 90))))])
					    (collect :frontier-ids "ids" f)))
					""";
			CompileResult crBetweenHigh = compile(qBetweenHigh, snap, OPT_DEFAULT);
			assertEquals(0, countOpcode(crBetweenHigh.codeWords(), OP_INDEX_SCAN));
			assertEquals(2, countOpcode(crBetweenHigh.codeWords(), OP_NODE_FILTER));
			CompileResult crBetweenHighNoCbo = compile(qBetweenHigh, snap, OPT_DEFAULT & ~OPT_COST_BASED_PLANNING);
			assertEquals(1, countOpcode(crBetweenHighNoCbo.codeWords(), OP_INDEX_SCAN));
			assertArrayEquals(new long[]{1L, 2L, 3L, 4L}, executeIds(crBetweenHigh, bind));
			assertArrayEquals(new long[]{1L, 2L, 3L, 4L}, executeIds(crBetweenHighNoCbo, bind));
		}
	}

	@Test
	void conjunctOrderingPrefersMoreSelectiveResidualFirst(@TempDir Path tempDir) throws Exception {
		// attr 1 = unidx_a (ndv=100 -> EQ sel = 0.01)
		// attr 2 = unidx_b (min=0, max=100 -> >= 10 sel = 0.90)
		Path path = buildSnapshot(tempDir, "cbo_order.imps",
				Map.of("impulse.stats.attr.0.1", "{\"min\":0,\"max\":100,\"ndv\":100}", "impulse.stats.attr.0.2",
						"{\"min\":0,\"max\":100,\"ndv\":100}"));
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(path, arena).graph();
			ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(snap);
			ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{6}, view);

			String q = """
					(query
					  (let ([f (node-filter (domain-all "Node")
					             (lambda (u)
					               (and (>= (attr u "unidx_b") 10)
					                    (= (attr u "unidx_a") 5))))])
					    (collect :frontier-ids "ids" f)))
					""";
			CompileResult crCboOn = compile(q, snap, OPT_DEFAULT);
			CompileResult crCboOff = compile(q, snap, OPT_DEFAULT & ~OPT_COST_BASED_PLANNING);

			// CBO ON: unidx_a (attrId=1, sel=0.01) emitted BEFORE unidx_b (attrId=2,
			// sel=0.90)
			assertEquals(List.of(1, 2), collectOpcodeAttrIds(crCboOn.codeWords(), OP_NODE_FILTER));
			// CBO OFF: original AST order preserved -> unidx_b (attrId=2) before unidx_a
			// (attrId=1)
			assertEquals(List.of(2, 1), collectOpcodeAttrIds(crCboOff.codeWords(), OP_NODE_FILTER));

			long[] expected = {1L, 2L};
			assertArrayEquals(expected, executeIds(crCboOn, bind));
			assertArrayEquals(expected, executeIds(crCboOff, bind));
			assertArrayEquals(expected, executeIds(compile(q, snap, OPT_NONE), bind));
		}
	}

	@Test
	void missingAndMalformedStatsDegradeGracefullyWithoutChangingBytecode(@TempDir Path tempDir) throws Exception {
		String q = """
				(query
				  (let ([f (node-filter (domain-all "Node")
				             (lambda (u)
				               (and (>= (attr u "idx_a") 10)
				                    (>= (attr u "unidx_b") 10)
				                    (= (attr u "unidx_a") 5))))])
				    (collect :frontier-ids "ids" f)))
				""";

		List<Map<String, String>> badCases = List.of(Map.of(),
				Map.of("impulse.stats.attr.0.0", "{bad", "impulse.stats.attr.0.1", "", "impulse.stats.attr.0.2", "[]"),
				Map.of("impulse.stats.attr.0.0", "{\"min\":100,\"max\":10}", "impulse.stats.attr.0.1", "{\"ndv\":0}",
						"impulse.stats.attr.0.2", "{\"min\":1e500,\"max\":100,\"ndv\":-5}"));

		int idx = 0;
		for (Map<String, String> meta : badCases) {
			Path path = buildSnapshot(tempDir, "cbo_bad_" + (idx++) + ".imps", meta);
			try (OffHeapArena arena = OffHeapArena.ofConfined()) {
				GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(path, arena).graph();
				CompileResult crDefault = compile(q, snap, OPT_DEFAULT);
				CompileResult crNoCbo = compile(q, snap, OPT_DEFAULT & ~OPT_COST_BASED_PLANNING);
				assertArrayEquals(crNoCbo.impbBytes(), crDefault.impbBytes(),
						"Missing/malformed stats must produce byte-identical .impb to CBO OFF");
			}
		}
	}

	@Test
	void poisonedAndAdversarialStatsNeverAlterQueryCorrectness(@TempDir Path tempDir) throws Exception {
		// Actual idx_a values are {5, 10, 20, 30, 50, 95}; actual unidx_a values are
		// {1, 5, 5, 10, 20, 30}
		// Poison 1: claims values are in [1000, 2000] with ndv=50000, count=50000
		Path poison1 = buildSnapshot(tempDir, "cbo_poison1.imps",
				Map.of("impulse.stats.attr.0.0", "{\"min\":1000,\"max\":2000,\"ndv\":50000,\"count\":50000}",
						"impulse.stats.attr.0.1", "{\"min\":1000,\"max\":2000,\"ndv\":50000,\"count\":50000}",
						"impulse.stats.attr.0.2", "{\"min\":1000,\"max\":2000,\"ndv\":50000,\"count\":50000}"));
		// Poison 2: claims values are in [0, 10] with ndv=1, count=0
		Path poison2 = buildSnapshot(tempDir, "cbo_poison2.imps",
				Map.of("impulse.stats.attr.0.0", "{\"min\":0,\"max\":10,\"ndv\":1,\"count\":0}",
						"impulse.stats.attr.0.1", "{\"min\":0,\"max\":10,\"ndv\":1,\"count\":0}",
						"impulse.stats.attr.0.2", "{\"min\":0,\"max\":10,\"ndv\":1,\"count\":0}"));

		List<String> queries = List.of("""
				(query
				  (let ([f (node-filter (domain-all "Node") (lambda (u) (>= (attr u "idx_a") 10)))])
				    (collect :frontier-ids "ids" f)))
				""", """
				(query
				  (let ([f (node-filter (domain-all "Node") (lambda (u) (<= (attr u "idx_a") 50)))])
				    (collect :frontier-ids "ids" f)))
				""", """
				(query
				  (let ([f (node-filter (domain-all "Node")
				             (lambda (u)
				               (and (>= (attr u "idx_a") 10)
				                    (<= (attr u "idx_a") 50)
				                    (= (attr u "unidx_a") 5))))])
				    (collect :frontier-ids "ids" f)))
				""");

		for (Path p : List.of(poison1, poison2)) {
			try (OffHeapArena arena = OffHeapArena.ofConfined()) {
				GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(p, arena).graph();
				ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(snap);
				ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{6}, view);
				for (String q : queries) {
					long[] expected = executeIds(compile(q, snap, OPT_NONE), bind);
					long[] actual = executeIds(compile(q, snap, OPT_DEFAULT), bind);
					assertArrayEquals(expected, actual,
							"Poisoned stats must NEVER change query results on " + p.getFileName());
				}
			}
		}
	}

	@Test
	void graphSnapshotOutDegreePercentileSupportsNewAndLegacyKeys(@TempDir Path tempDir) throws Exception {
		Path pathNew = buildSnapshot(tempDir, "out_deg_new.imps", Map.of("impulse.stats.relation.0.out_degree",
				"{\"min\":0,\"max\":200,\"mean\":12.4,\"p50\":8,\"p90\":42,\"p95\":77,\"p99\":150}"));
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(pathNew, arena).graph();
			assertEquals(8, snap.getEstimatedOutDegreePercentile(0, 0.50));
			assertEquals(42, snap.getEstimatedOutDegreePercentile(0, 0.90));
			assertEquals(77, snap.getEstimatedOutDegreePercentile(0, 0.95));
			assertEquals(150, snap.getEstimatedOutDegreePercentile(0, 0.99));
			assertEquals(200, snap.getEstimatedOutDegreePercentile(0, 1.00));
			assertEquals(-1, snap.getEstimatedOutDegreePercentile(0, 1.01));
			assertEquals(-1, snap.getEstimatedOutDegreePercentile(0, 99.0));
			assertEquals(-1, snap.getEstimatedOutDegreePercentile(0, -0.01));
			assertEquals(-1, snap.getEstimatedOutDegreePercentile(0, Double.NaN));
			assertEquals(-1, snap.getEstimatedOutDegreePercentile(0, 0.25));
			assertEquals(-1, snap.getEstimatedOutDegreePercentile(99, 0.99));
		}

		Path pathLegacy = buildSnapshot(tempDir, "out_deg_legacy.imps",
				Map.of("stats.out_degree.0", "{\"pct_50\": 12, \"pct_90\": 48, \"pct_99\": 150}"));
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(pathLegacy, arena).graph();
			assertEquals(12, snap.getEstimatedOutDegreePercentile(0, 0.50));
			assertEquals(48, snap.getEstimatedOutDegreePercentile(0, 0.90));
			assertEquals(150, snap.getEstimatedOutDegreePercentile(0, 0.99));
			assertEquals(-1, snap.getEstimatedOutDegreePercentile(0, 0.25));
		}
	}
}
