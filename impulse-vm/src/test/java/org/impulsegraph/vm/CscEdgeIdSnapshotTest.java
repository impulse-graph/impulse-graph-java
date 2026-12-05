package org.impulsegraph.vm;

import org.impulsegraph.spec.v0_11.ImpulseLayoutsV0_11;
import org.impulsegraph.storage.csr.BinarySnapshotLoader;
import org.impulsegraph.storage.csr.DefaultSnapshotBuilder;
import org.impulsegraph.storage.csr.GraphSnapshot;
import org.impulsegraph.storage.csr.RelationSnapshot;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies v0.11 {@code csc_edge_id_offset} (0xB8) /
 * {@code IMPULSE_SECTION_FEAT_CSC_EDGE_IDS} (0x400) end-to-end round-trip and
 * fail-fast guards on legacy snapshots lacking {@code csc_edge_id}.
 */
class CscEdgeIdSnapshotTest {

	private static long enc(int op, int flags, int subop, int dst, int s1, int s2, int s3, long imm32) {
		return ImpulseIsaTables.encode(op, flags, subop, dst, s1, s2, s3, (int) imm32);
	}

	private static Path writeWeightedGraphSnapshot(Path outFile, short version) throws Exception {
		// 4 nodes: 0, 1, 2, 3
		// CSR edges:
		// e=0: 0 -> 2 (w=10.0)
		// e=1: 0 -> 3 (w=100.0)
		// e=2: 1 -> 2 (w=3.0)
		// e=3: 2 -> 3 (w=7.0)
		// CSC order has non-identity csc_edge_id permutation: [0, 2, 1, 3]
		try (Arena arena = Arena.ofShared()) {
			int[] rowOff = {0, 2, 3, 4, 4};
			int[] colTgt = {2, 3, 2, 3};
			double[] weights = {10.0, 100.0, 3.0, 7.0};

			MemorySegment roSeg = arena.allocate(rowOff.length * 4L, 8);
			for (int i = 0; i < rowOff.length; i++) {
				roSeg.set(ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN), i * 4L, rowOff[i]);
			}
			MemorySegment ctSeg = arena.allocate(colTgt.length * 4L, 8);
			for (int i = 0; i < colTgt.length; i++) {
				ctSeg.set(ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN), i * 4L, colTgt[i]);
			}
			MemorySegment wSeg = arena.allocate(weights.length * 8L, 8);
			for (int i = 0; i < weights.length; i++) {
				wSeg.set(ValueLayout.JAVA_DOUBLE_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN), i * 8L, weights[i]);
			}

			RelationSnapshot rel = new RelationSnapshot(arena, 4, 4, roSeg, ctSeg, MemorySegment.NULL,
					MemorySegment.NULL, List.of(wSeg), List.of(), (byte) 4, (byte) 4, (byte) 4);
			rel.setAttributeNames(List.of("weight"));
			rel.setAttributeTypeCodes(List.of((byte) 7)); // FLOAT64

			GraphSnapshot graph = new GraphSnapshot(arena, Map.of("edge", rel));
			byte[] bytes = new DefaultSnapshotBuilder().withVersion(version).withCsc(true)
					.withDomain(0, "Node", (byte) 0x03, 4L).withRelationDomain("edge", 0, 0)
					.build(new BinarySnapshotLoader.DefaultLoadedSnapshot(ImpulseLayoutsV0_11.SPEC_MAGIC, version,
							graph, Map.of(), Map.of(), Map.of(), Map.of()));
			Files.write(outFile, bytes);
			return outFile;
		}
	}

	@Test
	@DisplayName("v0.11 .imps with non-identity csc_edge_id executes OP_SPMV.rev_plus_times and rev_min_plus accurately")
	void testV11CscEdgeIdRoundTrip(@TempDir Path tempDir) throws Exception {
		Path file = writeWeightedGraphSnapshot(tempDir.resolve("v11_csc_eid.imps"), (short) 11);

		try (Arena arena = Arena.ofShared()) {
			BinarySnapshotLoader.LoadedSnapshot loaded = BinarySnapshotLoader.loadSnapshot(file, arena);
			assertEquals((short) 11, loaded.version());

			ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(loaded.graph());
			ImpulseSnapshotView.RelView rv = view.relations[0];
			assertTrue(rv.hasCsr);
			assertTrue(rv.hasCsc);
			assertNotNull(rv.cscEdgeIdsSeg, "v0.11 snapshot with CSC must bind cscEdgeIdsSeg");
			assertEquals(0, rv.cscEdgeId(0));
			assertEquals(2, rv.cscEdgeId(1));
			assertEquals(1, rv.cscEdgeId(2));
			assertEquals(3, rv.cscEdgeId(3));

			int[] domCards = {(int) view.domainCards[0]};
			ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(domCards, view);
			ImpulseWorkspace ws = new ImpulseWorkspace(16);

			// Seed V0 = [0.0, 0.0, 1.0, 2.0] and F0 = {2, 3}
			ws.vVectors[0] = ImpulseVector.ofF64(new double[]{0.0, 0.0, 1.0, 2.0}, new long[]{0xFL});

			// OP_SPMV.rev_plus_times (subop=1, relId=0, attrId=0) -> V1
			long[] progPlusTimes = new long[]{enc(0x20, 0, 1, 0, 0, 0, 0, 2), // F0 = {2}
					enc(0x20, 0, 1, 1, 0, 0, 0, 3), // F1 = {3}
					enc(0x22, 0, 0, 2, 0, 1, 0, 0), // F2 = {2, 3}
					enc(0x34, 0, 1, 1, 2, 0, 0, 0), // V1 = SPMV.rev_plus_times(F2, V0, rel=0, attr=0)
					enc(0x00, 0, 0, 0, 0, 0, 0, 0)};
			assertEquals(ImpulseIsaTables.IMPULSE_VM_OK,
					ImpulseInterpreter.executeValidated(progPlusTimes, bind, ws, 10000L));
			// Node 0: 1.0*10.0 + 2.0*100.0 = 210.0 (identity bug would give 16.0)
			// Node 1: 1.0*3.0 = 3.0 (identity bug would give 100.0)
			// Node 2: 2.0*7.0 = 14.0
			assertEquals(210.0, ws.vVectors[1].f64Data[0], 1e-9);
			assertEquals(3.0, ws.vVectors[1].f64Data[1], 1e-9);
			assertEquals(14.0, ws.vVectors[1].f64Data[2], 1e-9);

			// OP_SPMV.rev_min_plus (subop=3, relId=0, attrId=0) -> V2
			ws.reset();
			ws.vVectors[0] = ImpulseVector.ofF64(new double[]{0.0, 0.0, 1.0, 2.0}, new long[]{0xFL});
			long[] progMinPlus = new long[]{enc(0x20, 0, 1, 0, 0, 0, 0, 2), enc(0x20, 0, 1, 1, 0, 0, 0, 3),
					enc(0x22, 0, 0, 2, 0, 1, 0, 0), enc(0x34, 0, 3, 2, 2, 0, 0, 0), // V2 = SPMV.rev_min_plus(F2, V0,
																					// rel=0, attr=0)
					enc(0x00, 0, 0, 0, 0, 0, 0, 0)};
			assertEquals(ImpulseIsaTables.IMPULSE_VM_OK,
					ImpulseInterpreter.executeValidated(progMinPlus, bind, ws, 10000L));
			// Node 0: min(1+10, 2+100) = 11.0 (identity bug would give 5.0)
			// Node 1: 1+3 = 4.0 (identity bug would give 101.0)
			// Node 2: 2+7 = 9.0
			assertEquals(11.0, ws.vVectors[2].f64Data[0], 1e-9);
			assertEquals(4.0, ws.vVectors[2].f64Data[1], 1e-9);
			assertEquals(9.0, ws.vVectors[2].f64Data[2], 1e-9);
		}
	}

	@Test
	@DisplayName("Legacy v0.10 .imps without csc_edge_id fails fast on reverse edge-attr ops while OP_WALK.rev succeeds")
	void testLegacyWithoutCscEdgeIdsFailsFast(@TempDir Path tempDir) throws Exception {
		Path file = writeWeightedGraphSnapshot(tempDir.resolve("v10_no_csc_eid.imps"), (short) 10);

		try (Arena arena = Arena.ofShared()) {
			BinarySnapshotLoader.LoadedSnapshot loaded = BinarySnapshotLoader.loadSnapshot(file, arena);
			assertEquals((short) 10, loaded.version());

			ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(loaded.graph());
			ImpulseSnapshotView.RelView rv = view.relations[0];
			assertTrue(rv.hasCsc);
			assertNull(rv.cscEdgeIdsSeg, "v0.10 snapshot has no csc_edge_id section");

			int[] domCards = {(int) view.domainCards[0]};
			ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(domCards, view);
			ImpulseWorkspace ws = new ImpulseWorkspace(16);

			// 1. Structural reverse OP_WALK.rev (0x30, subop=1) MUST still succeed
			long[] walkRev = new long[]{enc(0x20, 0, 1, 0, 0, 0, 0, 2), // F0 = {2}
					enc(0x30, 0, 1, 1, 0, 0, 0, 0), // F1 = WALK.rev(F0, rel=0)
					enc(0x00, 0, 0, 0, 0, 0, 0, 0)};
			assertEquals(ImpulseIsaTables.IMPULSE_VM_OK,
					ImpulseInterpreter.executeValidated(walkRev, bind, ws, 10000L));
			assertArrayEquals(new int[]{0, 1}, ws.fRegs[1].toSortedArray());

			// 2. OP_SPMV.rev_plus_times (attr=0) MUST fail fast with INVALID_OPERAND
			ws.reset();
			ws.vVectors[0] = ImpulseVector.ofF64(new double[]{0.0, 0.0, 1.0, 2.0}, new long[]{0xFL});
			long[] spmvRev = new long[]{enc(0x20, 0, 1, 0, 0, 0, 0, 2), enc(0x34, 0, 1, 1, 0, 0, 0, 0),
					enc(0x00, 0, 0, 0, 0, 0, 0, 0)};
			assertEquals(ImpulseIsaTables.IMPULSE_VM_ERR_INVALID_OPERAND,
					ImpulseInterpreter.executeValidated(spmvRev, bind, ws, 10000L));

			// 3. OP_SPMV.rev_min_plus (attr=0) MUST fail fast with INVALID_OPERAND
			ws.reset();
			ws.vVectors[0] = ImpulseVector.ofF64(new double[]{0.0, 0.0, 1.0, 2.0}, new long[]{0xFL});
			long[] spmvMinRev = new long[]{enc(0x20, 0, 1, 0, 0, 0, 0, 2), enc(0x34, 0, 3, 1, 0, 0, 0, 0),
					enc(0x00, 0, 0, 0, 0, 0, 0, 0)};
			assertEquals(ImpulseIsaTables.IMPULSE_VM_ERR_INVALID_OPERAND,
					ImpulseInterpreter.executeValidated(spmvMinRev, bind, ws, 10000L));

			// 4. OP_WALK_FILTERED.rev (subop=8 = rev_gt, attr=0) MUST fail fast with
			// INVALID_OPERAND
			ws.reset();
			ws.writeR(2, ImpulseIsaTables.SCALAR_F64, Double.doubleToRawLongBits(5.0));
			long[] walkFilteredRev = new long[]{enc(0x20, 0, 1, 0, 0, 0, 0, 2), enc(0x31, 0, 8, 1, 0, 2, 0, 0),
					enc(0x00, 0, 0, 0, 0, 0, 0, 0)};
			assertEquals(ImpulseIsaTables.IMPULSE_VM_ERR_INVALID_OPERAND,
					ImpulseInterpreter.executeValidated(walkFilteredRev, bind, ws, 10000L));

			// 5a. Structural OP_WALK_MORSEL.rev (no OP_GATHER_EDGE_ATTR / V10 read) MUST
			// still succeed even on an attributed relation without csc_edge_ids
			ws.reset();
			long[] morselRevStruct = new long[]{enc(0x20, 0, 1, 0, 0, 0, 0, 2), enc(0x35, 0, 1, 0, 0, 0, 0, (1L << 16)),
					enc(0x38, 0, 0, 0, 0, 0, 0, (1L << 16)), enc(0x00, 0, 0, 0, 0, 0, 0, 0)};
			assertEquals(ImpulseIsaTables.IMPULSE_VM_OK,
					ImpulseInterpreter.executeValidated(morselRevStruct, bind, ws, 10000L));

			// 5b. OP_WALK_MORSEL.rev with OP_GATHER_EDGE_ATTR MUST fail fast with
			// INVALID_OPERAND
			ws.reset();
			long[] morselRevGatherEdge = new long[]{enc(0x20, 0, 1, 0, 0, 0, 0, 2),
					enc(0x35, 0, 1, 0, 0, 0, 0, (2L << 16)),
					enc(ImpulseIsaTables.OP_GATHER_EDGE_ATTR, 0, 0, 12, 10, 0, 0, 0),
					enc(0x38, 0, 0, 0, 0, 0, 0, (2L << 16)), enc(0x00, 0, 0, 0, 0, 0, 0, 0)};
			assertEquals(ImpulseIsaTables.IMPULSE_VM_ERR_INVALID_OPERAND,
					ImpulseInterpreter.executeValidated(morselRevGatherEdge, bind, ws, 10000L));

			// 5c. OP_WALK_MORSEL.rev reading V10 MUST fail fast with INVALID_OPERAND
			ws.reset();
			long[] morselRevReadV10 = new long[]{enc(0x20, 0, 1, 0, 0, 0, 0, 2),
					enc(0x35, 0, 1, 0, 0, 0, 0, (2L << 16)), enc(ImpulseIsaTables.OP_MOV, 0, 2, 12, 10, 0, 0, 0),
					enc(0x38, 0, 0, 0, 0, 0, 0, (2L << 16)), enc(0x00, 0, 0, 0, 0, 0, 0, 0)};
			assertEquals(ImpulseIsaTables.IMPULSE_VM_ERR_INVALID_OPERAND,
					ImpulseInterpreter.executeValidated(morselRevReadV10, bind, ws, 10000L));
		}
	}
}
