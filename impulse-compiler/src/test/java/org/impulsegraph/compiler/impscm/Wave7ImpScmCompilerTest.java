package org.impulsegraph.compiler.impscm;

import org.impulsegraph.api.context.QueryLanguage;
import org.impulsegraph.api.memory.OffHeapArena;
import org.impulsegraph.api.memory.OffHeapSlice;
import org.impulsegraph.api.spi.ImpulseQueryCompiler;
import org.impulsegraph.compiler.disasm.ImpAsmDisassembler;
import org.impulsegraph.compiler.emitter.ProgramBuilder;
import org.impulsegraph.compiler.spi.DefaultImpulseQueryCompiler;
import org.impulsegraph.storage.csr.BinarySnapshotLoader;
import org.impulsegraph.storage.csr.DefaultSnapshotBuilder;
import org.impulsegraph.storage.csr.GraphSnapshot;
import org.impulsegraph.storage.csr.RelationSnapshot;
import org.impulsegraph.vm.ImpulseImpbContainer;
import org.impulsegraph.vm.ImpulseInterpreter;
import org.impulsegraph.vm.ImpulseMath;
import org.impulsegraph.vm.ImpulseSnapshotAdapter;
import org.impulsegraph.vm.ImpulseSnapshotView;
import org.impulsegraph.vm.ImpulseValidator;
import org.impulsegraph.vm.ImpulseVector;
import org.impulsegraph.vm.ImpulseWorkspace;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.impulsegraph.vm.ImpulseIsaTables.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Wave 7.2 regression suite for {@link ImpScmCompiler}, {@link ExprLowerer},
 * {@link DecimalBoundaryFolder}, {@link DefaultImpulseQueryCompiler}, and
 * {@link ImpAsmDisassembler}. Uses strictly {@link OffHeapArena} /
 * {@link OffHeapSlice} (zero raw FFM imports).
 */
class Wave7ImpScmCompilerTest {

	private static final byte TYPE_I64 = 0x04;
	private static final byte TYPE_F64 = 0x07;
	private static final byte TYPE_U64_OFFHEAP = 0x08;
	private static final byte TYPE_DECIMAL64 = 0x15;

	private static byte[] packLongs(long... vals) {
		ByteBuffer bb = ByteBuffer.allocate(vals.length * 8).order(ByteOrder.LITTLE_ENDIAN);
		for (long v : vals) {
			bb.putLong(v);
		}
		return bb.array();
	}

	private static byte[] packDoubles(double... vals) {
		ByteBuffer bb = ByteBuffer.allocate(vals.length * 8).order(ByteOrder.LITTLE_ENDIAN);
		for (double v : vals) {
			bb.putDouble(v);
		}
		return bb.array();
	}

	private static int execute(ImpScmCompiler.CompileResult cr, ImpulseInterpreter.SnapshotBinding bind,
			ImpulseWorkspace ws) {
		ImpulseImpbContainer.decode(cr.impbBytes()).loadIntoWorkspace(ws);
		return ImpulseInterpreter.executeValidated(cr.codeWords(), bind, ws, 100_000L);
	}

	private static int countOpcode(long[] words, int targetOp) {
		int count = 0;
		for (int i = 0; i < words.length; i++) {
			long w = words[i];
			int op = (int) (w & 0xFFL);
			if (op == targetOp) {
				count++;
			}
			if (((w >>> 12) & FLAG_EXTENDED) != 0L) {
				i++;
			}
		}
		return count;
	}

	private static boolean containsOpSubop(long[] words, int targetOp, int targetSubop) {
		for (int i = 0; i < words.length; i++) {
			long w = words[i];
			int op = (int) (w & 0xFFL);
			int sub = (int) ((w >>> 8) & 0xFL);
			if (op == targetOp && sub == targetSubop) {
				return true;
			}
			if (((w >>> 12) & FLAG_EXTENDED) != 0L) {
				i++;
			}
		}
		return false;
	}

	/**
	 * Builds an endo 5-node snapshot ("User" domain) with CSR+CSC relation "LINK"
	 * ({0->1, 0->2, 1->3, 2->3}, node 4 isolated) and attributes: i64col (I64),
	 * u64col (U64, type 0x08), score (F64), price (DECIMAL(10, 2)).
	 */
	private static byte[] buildEndoSnapshotBytes() {
		try (OffHeapArena buildArena = OffHeapArena.ofConfined()) {
			// Edges: 0->1 (e0), 0->2 (e1), 1->3 (e2), 2->3 (e3); node 4 has degree 0
			RelationSnapshot link = new RelationSnapshot(buildArena, 5, 4, new int[]{0, 2, 3, 4, 4, 4},
					new int[]{1, 2, 3, 3});
			GraphSnapshot raw = new GraphSnapshot(buildArena, Map.of("LINK", link));
			return new DefaultSnapshotBuilder().withVersion((short) 11).withDomain(0, "User", (byte) 0x03, 5L)
					.withDomainAttribute(0, "i64col", TYPE_I64, 1, 0, 0,
							packLongs(10L, 20L, (1L << 54) + 1L, 2_000_000_000_000_000_000L, Long.MAX_VALUE - 1L), null,
							null)
					.withDomainAttribute(0, "u64col", TYPE_U64_OFFHEAP, 1, 0, 0, packLongs(0L, 50L, 100L, 200L, -1L),
							null, null)
					.withDomainAttribute(0, "score", TYPE_F64, 1, 0, 0, packDoubles(10.0, 20.0, 30.0, 40.0, 50.0), null,
							null)
					.withDomainAttribute(0, "price", TYPE_DECIMAL64, 1, 10, 2,
							packLongs(1_050L, 2_000L, 3_075L, 4_000L, 5_000L), null, null)
					.withDomainZoneMapIndex(0, "i64col", 2).withRelationDomain("LINK", 0, 0).withCsc(true)
					.build(new BinarySnapshotLoader.DefaultLoadedSnapshot(BinarySnapshotLoader.SNAPSHOT_MAGIC,
							(short) 11, raw, Map.of(), Map.of(), Map.of(), Map.of()));
		}
	}

	/**
	 * Builds a bipartite snapshot: Domain 0 "User" (3 nodes) -> Domain 1 "Item" (4
	 * nodes) via "BUYS" (0->0, 0->1, 1->2, 2->3) with CSR+CSC.
	 */
	private static byte[] buildBipartiteSnapshotBytes() {
		try (OffHeapArena buildArena = OffHeapArena.ofConfined()) {
			OffHeapSlice csrOff = buildArena.allocate(4L * 4L, 4L);
			csrOff.copyFromIntArrayLE(new int[]{0, 2, 3, 4}, 0, 0L, 4);
			OffHeapSlice csrCol = buildArena.allocate(4L * 4L, 4L);
			csrCol.copyFromIntArrayLE(new int[]{0, 1, 2, 3}, 0, 0L, 4);
			RelationSnapshot buys = new RelationSnapshot(buildArena, 3, 4, csrOff, csrCol, OffHeapSlice.NULL,
					OffHeapSlice.NULL, List.of(), List.of(), (byte) 4, (byte) 4, (byte) 4);
			buys.setTargetNodeCount(4);
			GraphSnapshot raw = new GraphSnapshot(buildArena, Map.of("BUYS", buys));
			return new DefaultSnapshotBuilder().withVersion((short) 11).withDomain(0, "User", (byte) 0x03, 3L)
					.withDomainAttribute(0, "budget", TYPE_I64, 1, 0, 0, packLongs(50L, 100L, 10L), null, null)
					.withDomainAttribute(0, "limit", TYPE_DECIMAL64, 1, 10, 2, packLongs(5_000L, 10_000L, 1_000L), null,
							null)
					.withDomain(1, "Item", (byte) 0x03, 4L)
					.withDomainAttribute(1, "cost", TYPE_I64, 1, 0, 0, packLongs(40L, 60L, 90L, 20L), null, null)
					.withDomainAttribute(1, "price", TYPE_DECIMAL64, 1, 10, 2,
							packLongs(4_000L, 6_000L, 9_000L, 2_000L), null, null)
					.withRelationDomain("BUYS", 0, 1).withCsc(true)
					.build(new BinarySnapshotLoader.DefaultLoadedSnapshot(BinarySnapshotLoader.SNAPSHOT_MAGIC,
							(short) 11, raw, Map.of(), Map.of(), Map.of(), Map.of()));
		}
	}

	@Test
	void exprLowererHelpersAndCrit18VecParamTypes() {
		// Public escapeString including NUL
		assertEquals("a\\\\b\\\"c\\nd\\re\\tf\\0g", ExprLowerer.escapeString("a\\b\"c\nd\re\tf\0g"));
		assertEquals("", ExprLowerer.escapeString(""));
		assertEquals("", ExprLowerer.escapeString(null));

		// validateIdentifier
		assertEquals("valid_Var1", ExprLowerer.validateIdentifier("valid_Var1", "alias"));
		assertEquals("_tmp", ExprLowerer.validateIdentifier("_tmp", "alias"));
		assertThrows(IllegalArgumentException.class, () -> ExprLowerer.validateIdentifier(null, "alias"));
		assertThrows(IllegalArgumentException.class, () -> ExprLowerer.validateIdentifier("", "alias"));
		assertThrows(IllegalArgumentException.class, () -> ExprLowerer.validateIdentifier("1bad", "alias"));
		assertThrows(IllegalArgumentException.class, () -> ExprLowerer.validateIdentifier("a b", "alias"));
		assertThrows(IllegalArgumentException.class, () -> ExprLowerer.validateIdentifier("a) (halt", "alias"));

		// CRIT-18: VEC<T> and canonical (vec T) normalization
		assertEquals("(vec bool)", ExprLowerer.normalizeParamType("VEC<BOOL>"));
		assertEquals("(vec bool)", ExprLowerer.normalizeParamType("vec< boolean >"));
		assertEquals("(vec i64)", ExprLowerer.normalizeParamType("VEC<I64>"));
		assertEquals("(vec i64)", ExprLowerer.normalizeParamType("vec < int32 >"));
		assertEquals("(vec u64)", ExprLowerer.normalizeParamType("VEC<UINT64>"));
		assertEquals("(vec f64)", ExprLowerer.normalizeParamType("VEC<DOUBLE>"));
		assertEquals("(vec str)", ExprLowerer.normalizeParamType("VEC<STRING>"));
		assertEquals("(vec (decimal 10 2))", ExprLowerer.normalizeParamType("VEC<DECIMAL(10, 2)>"));
		assertEquals("(vec (decimal 10 2))", ExprLowerer.normalizeParamType("vec< (decimal 10 2) >"));
		assertEquals("(vec i64)", ExprLowerer.normalizeParamType("(vec i64)"));
		assertEquals("(vec (decimal 12 4))", ExprLowerer.normalizeParamType("(vec (decimal 12 4))"));

		// Reject nested vectors, out-of-range precision, overflowed digits, S-expr
		// injection
		assertThrows(IllegalArgumentException.class, () -> ExprLowerer.normalizeParamType("VEC<VEC<I64>>"));
		assertThrows(IllegalArgumentException.class, () -> ExprLowerer.normalizeParamType("(vec (vec i64))"));
		assertThrows(IllegalArgumentException.class, () -> ExprLowerer.normalizeParamType("VEC<DECIMAL(19, 2)>"));
		assertThrows(IllegalArgumentException.class,
				() -> ExprLowerer.normalizeParamType("VEC<DECIMAL(9999999999999999, 2)>"));
		assertThrows(IllegalArgumentException.class, () -> ExprLowerer.normalizeParamType("VEC<i64) (halt>"));
		assertThrows(IllegalArgumentException.class, () -> ExprLowerer.normalizeParamType("(vec i64) (halt)"));
		assertThrows(IllegalArgumentException.class, () -> ExprLowerer.normalizeParamType("VEC<>"));
	}

	@Test
	void crit14BackwardDcePreservesBinaryOperandsOnExpLogBitwiseTrigAndSafeDiv() {
		// 1. OP_VEC_MATH_EXP_LOG.POW (subop=8) with FLAG_SCALAR_RHS reading R[1]
		ProgramBuilder pbPow = new ProgramBuilder();
		pbPow.emitU16(OP_LOAD_COLUMN, SUBOP_LOAD_COLUMN_NODE_ATTR, 0, 0, 0, 0, 0, 0, 0);
		pbPow.emitLoadConstF64(1, 2.0);
		pbPow.emit(OP_VEC_MATH_EXP_LOG, SUBOP_VEC_MATH_EXP_LOG_POW, FLAG_SCALAR_RHS, 2, 0, 1, 0, 0);
		pbPow.emitU16(OP_COLLECT, SUBOP_COLLECT_VEC, 0, 0, 2, 0, 0, 0, 0);
		pbPow.emit(OP_HALT, SUBOP_HALT_OK, 0, 0, 0, 0, 0, 0);
		long[] dcePow = ImpScmCompiler.eliminateDeadCode(pbPow.toWordArray());
		assertEquals(1, countOpcode(dcePow, OP_LOAD_CONST), "DCE must NOT drop live scalar s2 of EXP_LOG.POW");

		// 2. OP_VEC_MATH_EXP_LOG.HYPOT (subop=10) reading V[1]
		ProgramBuilder pbHypot = new ProgramBuilder();
		pbHypot.emitU16(OP_LOAD_COLUMN, SUBOP_LOAD_COLUMN_NODE_ATTR, 0, 0, 0, 0, 0, 0, 0);
		pbHypot.emitU16(OP_LOAD_COLUMN, SUBOP_LOAD_COLUMN_NODE_ATTR, 0, 1, 0, 0, 0, 0, 1);
		pbHypot.emit(OP_VEC_MATH_EXP_LOG, SUBOP_VEC_MATH_EXP_LOG_HYPOT, 0, 2, 0, 1, 0, 0);
		pbHypot.emitU16(OP_COLLECT, SUBOP_COLLECT_VEC, 0, 0, 2, 0, 0, 0, 0);
		pbHypot.emit(OP_HALT, SUBOP_HALT_OK, 0, 0, 0, 0, 0, 0);
		long[] dceHypot = ImpScmCompiler.eliminateDeadCode(pbHypot.toWordArray());
		assertEquals(2, countOpcode(dceHypot, OP_LOAD_COLUMN), "DCE must NOT drop live vector s2 of EXP_LOG.HYPOT");

		// 3. OP_VEC_INT_BITWISE.ROTL (subop=8) & ROTR (subop=9) with FLAG_SCALAR_RHS
		// reading R[1]
		for (int rotSub : new int[]{SUBOP_VEC_INT_BITWISE_ROTL, SUBOP_VEC_INT_BITWISE_ROTR}) {
			ProgramBuilder pbRot = new ProgramBuilder();
			pbRot.emitU16(OP_LOAD_COLUMN, SUBOP_LOAD_COLUMN_NODE_ATTR, 0, 0, 0, 0, 0, 0, 0);
			pbRot.emitLoadConstI64(1, 3L);
			pbRot.emit(OP_VEC_INT_BITWISE, rotSub, FLAG_SCALAR_RHS, 2, 0, 1, 0, 0);
			pbRot.emitU16(OP_COLLECT, SUBOP_COLLECT_VEC, 0, 0, 2, 0, 0, 0, 0);
			pbRot.emit(OP_HALT, SUBOP_HALT_OK, 0, 0, 0, 0, 0, 0);
			long[] dceRot = ImpScmCompiler.eliminateDeadCode(pbRot.toWordArray());
			assertEquals(1, countOpcode(dceRot, OP_LOAD_CONST),
					"DCE must NOT drop live shift amount R[1] for BITWISE subop=" + rotSub);
		}

		// 4. Unary OP_VEC_INT_BITWISE.CLZ (11) / OP_VEC_MATH_TRIG_HYP.SINC (7) drop
		// dead R[1]
		ProgramBuilder pbClz = new ProgramBuilder();
		pbClz.emitU16(OP_LOAD_COLUMN, SUBOP_LOAD_COLUMN_NODE_ATTR, 0, 0, 0, 0, 0, 0, 0);
		pbClz.emitLoadConstI64(1, 99L);
		pbClz.emit(OP_VEC_INT_BITWISE, SUBOP_VEC_INT_BITWISE_CLZ, FLAG_SCALAR_RHS, 2, 0, 1, 0, 0);
		pbClz.emitU16(OP_COLLECT, SUBOP_COLLECT_VEC, 0, 0, 2, 0, 0, 0, 0);
		pbClz.emit(OP_HALT, SUBOP_HALT_OK, 0, 0, 0, 0, 0, 0);
		long[] dceClz = ImpScmCompiler.eliminateDeadCode(pbClz.toWordArray());
		assertEquals(0, countOpcode(dceClz, OP_LOAD_CONST), "Unary CLZ does not read s2; dead R[1] should be dropped");

		// 5. OP_SCALAR_FP_ALU.SAFE_DIV (15) reads s3 (R[2])
		ProgramBuilder pbFpSafe = new ProgramBuilder();
		pbFpSafe.emitLoadConstF64(0, 10.0);
		pbFpSafe.emitLoadConstF64(1, 0.0);
		pbFpSafe.emitLoadConstF64(2, -1.0);
		pbFpSafe.emit(OP_SCALAR_FP_ALU, SUBOP_SCALAR_FP_ALU_SAFE_DIV, 0, 3, 0, 1, 2, 0);
		pbFpSafe.emitU16(OP_COLLECT, SUBOP_COLLECT_SCALAR, 0, 0, 3, 0, 0, 0, 0);
		pbFpSafe.emit(OP_HALT, SUBOP_HALT_OK, 0, 0, 0, 0, 0, 0);
		long[] dceFpSafe = ImpScmCompiler.eliminateDeadCode(pbFpSafe.toWordArray());
		assertEquals(3, countOpcode(dceFpSafe, OP_LOAD_CONST),
				"DCE must NOT drop live s3 fallback of SCALAR_FP_ALU.SAFE_DIV");
	}

	@Test
	void crit15AndNewMultiLaneAndGatherVecForms() {
		byte[] snapBytes = buildEndoSnapshotBytes();
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(snapBytes, arena).graph();
			ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(snap);
			ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{5}, view);

			// 1. lane-prune-mask with scalar mask vs LANE_FRONTIER, lane-keep-mask,
			// lane-extract-lane
			String qLanes = """
					(query (param $laneIdx i64)
					  (let ([lf0 (lane-init-seeds "User" 0 1)]
					        [lfW (lane-walk :fwd "LINK" lf0)]
					        [prunedScalar (lane-prune-mask lfW 1)]
					        [prunedLane (lane-prune-mask lfW (lane-init-seeds "User" 1 3))]
					        [keptLane0 (lane-keep-mask lfW 1)]
					        [fScalarL0 (lane-extract-lane prunedScalar 0)]
					        [fScalarL1 (lane-extract-lane prunedScalar $laneIdx)]
					        [fLaneL0 (lane-extract-lane prunedLane 0)]
					        [fLaneL1 (lane-extract-lane prunedLane 1)]
					        [fKept0 (lane-extract-lane keptLane0 0)]
					        [fKept1 (lane-extract-lane keptLane0 1)])
					    (collect :frontier-ids "ps0" fScalarL0)
					    (collect :frontier-ids "ps1" fScalarL1)
					    (collect :frontier-ids "pl0" fLaneL0)
					    (collect :frontier-ids "pl1" fLaneL1)
					    (collect :frontier-ids "k0" fKept0)
					    (collect :frontier-ids "k1" fKept1)))
					""";
			var crLanes = ImpScmCompiler.compile(qLanes, snap, true);
			assertTrue(containsOpSubop(crLanes.codeWords(), OP_LANE_BITWISE, SUBOP_LANE_BITWISE_PRUNE_MASK));
			assertTrue(containsOpSubop(crLanes.codeWords(), OP_LANE_BITWISE, SUBOP_LANE_BITWISE_AND_NOT_LANES));
			assertTrue(containsOpSubop(crLanes.codeWords(), OP_LANE_BITWISE, SUBOP_LANE_BITWISE_KEEP_MASK));
			assertTrue(containsOpSubop(crLanes.codeWords(), OP_LANE_BITWISE, SUBOP_LANE_BITWISE_EXTRACT_LANE));

			ImpulseWorkspace ws = new ImpulseWorkspace(32);
			ws.params.put(0, new ImpulseWorkspace.ParamScalar(SCALAR_I64, true, 1L));
			assertEquals(IMPULSE_VM_OK, execute(crLanes, bind, ws));
			// lfW: lane0(seed 0) -> {1, 2}; lane1(seed 1) -> {3}
			assertEquals(0, ws.outputs.get(0).length); // prunedScalar lane0 pruned
			assertArrayEquals(new long[]{3L}, Arrays.copyOf(ws.outputs.get(1).i64Data, ws.outputs.get(1).length));
			// prunedLane removes node 1 from lane0 and node 3 from lane1
			assertArrayEquals(new long[]{2L}, Arrays.copyOf(ws.outputs.get(2).i64Data, ws.outputs.get(2).length));
			assertEquals(0, ws.outputs.get(3).length);
			// keptLane0 keeps lane0 {1, 2}, drops lane1
			assertArrayEquals(new long[]{1L, 2L}, Arrays.copyOf(ws.outputs.get(4).i64Data, ws.outputs.get(4).length));
			assertEquals(0, ws.outputs.get(5).length);

			// 2. lane-init-groups + lane-walk-edge-masked + set-union on LANE_FRONTIER +
			// gather-vec
			String qExtra = """
					(query
					  (let ([lg (lane-init-groups "User" (const-vec-u64 0 1 2) (const-vec-u64 0 1 1))]
					        [em (const-vec-u64 0 1 2 2)]
					        [wm (lane-walk-edge-masked "LINK" lg em)]
					        [merged (set-union lg wm)]
					        [g (gather-vec (load-node-attr "User" "score") (const-vec-u64 3 1))])
					    (collect :frontier-ids "wm0" (lane-extract-lane wm 0))
					    (collect :frontier-ids "wm1" (lane-extract-lane wm 1))
					    (collect :frontier-ids "m0" (lane-extract-lane merged 0))
					    (collect :vec "g" g)))
					""";
			var crExtra = ImpScmCompiler.compile(qExtra, snap, true);
			assertTrue(containsOpSubop(crExtra.codeWords(), OP_LANE_INIT_GROUPS, SUBOP_LANE_INIT_GROUPS_GROUPS));
			assertTrue(containsOpSubop(crExtra.codeWords(), OP_LANE_WALK, SUBOP_LANE_WALK_FWD_EDGE_MASKED));
			assertTrue(containsOpSubop(crExtra.codeWords(), OP_GATHER_VEC, SUBOP_GATHER_VEC_GATHER));

			ImpulseWorkspace wsExtra = new ImpulseWorkspace(32);
			assertEquals(IMPULSE_VM_OK, execute(crExtra, bind, wsExtra));
			// Edge 0 (0->1) masked out (0); edge 1 (0->2) allows lane 0 (bit 0 = 1) -> wm
			// lane0 = {2}
			assertArrayEquals(new long[]{2L},
					Arrays.copyOf(wsExtra.outputs.get(0).i64Data, wsExtra.outputs.get(0).length));
			// Edges 2 (1->3) and 3 (2->3) allow lane 1 (bit 1 = 2) -> wm lane1 = {3}
			assertArrayEquals(new long[]{3L},
					Arrays.copyOf(wsExtra.outputs.get(1).i64Data, wsExtra.outputs.get(1).length));
			// merged lane0 = {0} U {2} = {0, 2}
			assertArrayEquals(new long[]{0L, 2L},
					Arrays.copyOf(wsExtra.outputs.get(2).i64Data, wsExtra.outputs.get(2).length));
			// gather-vec scores[3]=40.0, scores[1]=20.0
			assertEquals(2, wsExtra.outputs.get(3).length);
			assertEquals(40.0, wsExtra.outputs.get(3).f64Data[0], 1e-9);
			assertEquals(20.0, wsExtra.outputs.get(3).f64Data[1], 1e-9);

			// 3. Reject mixing 1-bit FRONTIER and LANE_FRONTIER
			assertThrows(IllegalArgumentException.class, () -> ImpScmCompiler
					.compile("(query (set-union (seed \"User\" 0) (lane-init-seeds \"User\" 0)))", snap, true));
			assertThrows(IllegalArgumentException.class, () -> ImpScmCompiler
					.compile("(query (walk :fwd \"LINK\" (lane-init-seeds \"User\" 0)))", snap, true));
			assertThrows(IllegalArgumentException.class, () -> ImpScmCompiler
					.compile("(query (collect :frontier-ids \"x\" (lane-init-seeds \"User\" 0)))", snap, true));
		}
	}

	@Test
	void crit16VectorParamEncodingAndExecution() {
		byte[] snapBytes = buildEndoSnapshotBytes();
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(snapBytes, arena).graph();
			ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(snap);
			ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{5}, view);

			String q = """
					(query
					  (param $vi (vec i64))
					  (param $vu (vec u64))
					  (param $vf (vec f64))
					  (param $vb (vec bool))
					  (param $vs (vec str))
					  (param $vd (vec (decimal 10 2)))
					  (param $vdDom (vec "User" (decimal 10 2)))
					  (collect :vec "oi" (+ $vi 1))
					  (collect :vec "ou" $vu)
					  (collect :vec "of" (+ $vf 0.5))
					  (collect :vec "ob" (not $vb))
					  (collect :vec "os" $vs)
					  (collect :vec "od" (+ $vd (dec "1.25" 10 2)))
					  (collect :vec "odd" (+ $vdDom (load-node-attr "User" "price"))))
					""";
			var cr = ImpScmCompiler.compile(q, snap, true);

			// Verify OP_LOAD_PARAM.vec encodes SCALAR_* tags (1..5), never domain ID 0
			int[] expectedTags = {SCALAR_I64, SCALAR_U64, SCALAR_F64, SCALAR_BOOL_3VL, SCALAR_STR_HANDLE, SCALAR_I64,
					SCALAR_I64};
			int seen = 0;
			for (int i = 0; i < cr.codeWords().length; i++) {
				long w = cr.codeWords()[i];
				int op = (int) (w & 0xFFL);
				int sub = (int) ((w >>> 8) & 0xFL);
				if (op == OP_LOAD_PARAM && sub == SUBOP_LOAD_PARAM_VEC) {
					int immHi = (int) ((w >>> 48) & 0xFFFFL);
					assertEquals(expectedTags[seen], immHi, "Param " + seen + " imm16Hi tag mismatch");
					seen++;
				}
				if (((w >>> 12) & FLAG_EXTENDED) != 0L) {
					i++;
				}
			}
			assertEquals(expectedTags.length, seen);

			ImpulseWorkspace ws = new ImpulseWorkspace(32);
			ws.params.put(0, new ImpulseWorkspace.ParamVec(ImpulseVector.ofI64(new long[]{10L, 20L}, null)));
			ws.params.put(1, new ImpulseWorkspace.ParamVec(ImpulseVector.ofU64(new long[]{3L, 4L}, null)));
			ws.params.put(2, new ImpulseWorkspace.ParamVec(ImpulseVector.ofF64(new double[]{1.0, 2.0}, null)));
			ws.params.put(3,
					new ImpulseWorkspace.ParamVec(ImpulseVector.ofBool3vl(2, new long[]{0b11L}, new long[]{0b01L})));
			ws.params.put(4, new ImpulseWorkspace.ParamVec(ImpulseVector.ofStr(new String[]{"a", "b"})));
			ws.params.put(5, new ImpulseWorkspace.ParamVec(ImpulseVector.ofI64(new long[]{100L, 200L}, null)));
			ws.params.put(6,
					new ImpulseWorkspace.ParamVec(ImpulseVector.ofI64(new long[]{100L, 200L, 300L, 400L, 500L}, null)));

			assertEquals(IMPULSE_VM_OK, execute(cr, bind, ws));
			assertArrayEquals(new long[]{11L, 21L}, Arrays.copyOf(ws.outputs.get(0).i64Data, 2));
			assertEquals(ImpulseVector.TAG_U64, ws.outputs.get(1).elemTag);
			assertEquals(1.5, ws.outputs.get(2).f64Data[0], 1e-9);
			assertArrayEquals(new long[]{225L, 325L}, Arrays.copyOf(ws.outputs.get(5).i64Data, 2));
			assertEquals(1_150L, ws.outputs.get(6).i64Data[0]); // 1.00 + 10.50 = 11.50
		}
	}

	@Test
	void crit17ScalarSafeDivSignedUnsignedAndFloat() {
		String q = """
				(query
				  (param $ia i64)
				  (param $ib i64)
				  (param $ua u64)
				  (param $ub u64)
				  (param $fa f64)
				  (param $fb f64)
				  (collect :scalar "id_ok" (safe-div $ia $ib))
				  (collect :scalar "id_zero" (safe-div $ia 0))
				  (collect :scalar "ud_ok" (safe-div $ua $ub))
				  (collect :scalar "ud_zero" (safe-div $ua (cast 0 u64)))
				  (collect :scalar "fd_ok" (safe-div $fa $fb))
				  (collect :scalar "fd_zero" (safe-div $fa 0.0)))
				""";
		var cr = ImpScmCompiler.compile(q, null, true);
		assertEquals(0, countOpcode(cr.codeWords(), OP_JCC), "Scalar int safe-div must not emit JCC");
		assertEquals(0, countOpcode(cr.codeWords(), OP_JMP), "Scalar int safe-div must not emit JMP");
		assertTrue(containsOpSubop(cr.codeWords(), OP_SCALAR_INT_ALU, SUBOP_SCALAR_INT_ALU_DIV_S));
		assertTrue(containsOpSubop(cr.codeWords(), OP_SCALAR_INT_ALU, SUBOP_SCALAR_INT_ALU_DIV_U));
		assertFalse(containsOpSubop(cr.codeWords(), OP_SCALAR_FP_ALU, SUBOP_SCALAR_FP_ALU_SAFE_DIV),
				"2-arg scalar f64 safe-div must use DIV (null on /0), not 3-arg SAFE_DIV");

		ImpulseWorkspace ws = new ImpulseWorkspace(16);
		ws.params.put(0, new ImpulseWorkspace.ParamScalar(SCALAR_I64, true, -20L));
		ws.params.put(1, new ImpulseWorkspace.ParamScalar(SCALAR_I64, true, 4L));
		ws.params.put(2, new ImpulseWorkspace.ParamScalar(SCALAR_U64, true, -2L)); // 2^64 - 2
		ws.params.put(3, new ImpulseWorkspace.ParamScalar(SCALAR_U64, true, 2L));
		ws.params.put(4, new ImpulseWorkspace.ParamScalar(SCALAR_F64, true, Double.doubleToRawLongBits(9.0)));
		ws.params.put(5, new ImpulseWorkspace.ParamScalar(SCALAR_F64, true, Double.doubleToRawLongBits(2.0)));
		assertEquals(IMPULSE_VM_OK, execute(cr, null, ws));

		assertEquals(-5L, ws.outputs.get(0).i64Data[0]);
		assertFalse(ws.outputs.get(1).isValidAt(0), "i64 safe-div by 0 must produce NULL");
		assertEquals(0x7FFFFFFFFFFFFFFFL, ws.outputs.get(2).i64Data[0]);
		assertFalse(ws.outputs.get(3).isValidAt(0), "u64 safe-div by 0 must produce NULL");
		assertEquals(4.5, ws.outputs.get(4).f64Data[0], 1e-9);
		assertFalse(ws.outputs.get(5).isValidAt(0), "f64 safe-div by 0.0 must produce NULL");
	}

	@Test
	void high27OperandPinningBeforeDstAlloc() {
		byte[] snapBytes = buildEndoSnapshotBytes();
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(snapBytes, arena).graph();
			ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(snap);
			ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{5}, view);

			String q = """
					(query (param $k i64) (param $req i64)
					  (let ([vScore (load-node-attr "User" "score")]
					        [topIds (top-k :desc (+ $k 0) vScore)]
					        [lf (lane-walk :fwd "LINK" (lane-init-seeds "User" 1 2))]
					        [fq (lane-filter-quorum lf (+ $k 0))]
					        [fr (lane-reduce-and lf (+ $req 0))]
					        [fVecRhs (node-filter (seed "User" 0 1 2) (lambda (u) (> (attr u "score") (vec-fill "User" f64 15.0))))])
					    (collect :vec "top" topIds)
					    (collect :frontier-ids "fq" fq)
					    (collect :frontier-ids "fr" fr)
					    (collect :frontier-ids "fv" fVecRhs)))
					""";
			var cr = ImpScmCompiler.compile(q, snap, true);
			ImpulseWorkspace ws = new ImpulseWorkspace(32);
			ws.params.put(0, new ImpulseWorkspace.ParamScalar(SCALAR_I64, true, 2L));
			ws.params.put(1, new ImpulseWorkspace.ParamScalar(SCALAR_I64, true, 3L)); // lanes 0 & 1
			assertEquals(IMPULSE_VM_OK, execute(cr, bind, ws));

			assertArrayEquals(new long[]{4L, 3L}, Arrays.copyOf(ws.outputs.get(0).i64Data, ws.outputs.get(0).length));
			assertArrayEquals(new long[]{3L}, Arrays.copyOf(ws.outputs.get(1).i64Data, ws.outputs.get(1).length));
			assertArrayEquals(new long[]{3L}, Arrays.copyOf(ws.outputs.get(2).i64Data, ws.outputs.get(2).length));
			assertArrayEquals(new long[]{1L, 2L}, Arrays.copyOf(ws.outputs.get(3).i64Data, ws.outputs.get(3).length));
		}
	}

	@Test
	void high28LaneWalkBothTransitivePlusExcludesZeroHopSeeds() {
		byte[] snapBytes = buildEndoSnapshotBytes();
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(snapBytes, arena).graph();
			ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(snap);
			ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{5}, view);

			// Seed lane 0 at node 0 (connected to {0,1,2,3}), lane 1 at isolated node 4
			// (degree 0)
			String q = """
					(query
					  (let ([lf0 (lane-init-seeds "User" 0 4)]
					        [lfPlus (lane-walk :both "LINK" lf0 :transitive+)]
					        [lfStar (lane-walk :both "LINK" lf0 :transitive*)])
					    (collect :frontier-ids "p0" (lane-extract-lane lfPlus 0))
					    (collect :frontier-ids "p1" (lane-extract-lane lfPlus 1))
					    (collect :frontier-ids "s1" (lane-extract-lane lfStar 1))))
					""";
			var cr = ImpScmCompiler.compile(q, snap, true);
			assertTrue(containsOpSubop(cr.codeWords(), OP_LANE_WALK, SUBOP_LANE_WALK_BOTH));
			assertTrue(containsOpSubop(cr.codeWords(), OP_LANE_WALK, SUBOP_LANE_WALK_BOTH_FIXPOINT_STAR));

			ImpulseWorkspace ws = new ImpulseWorkspace(32);
			assertEquals(IMPULSE_VM_OK, execute(cr, bind, ws));
			// Lane 0 (:transitive+): reaches all 4 connected nodes {0,1,2,3}
			assertArrayEquals(new long[]{0L, 1L, 2L, 3L},
					Arrays.copyOf(ws.outputs.get(0).i64Data, ws.outputs.get(0).length));
			// Lane 1 (:transitive+): isolated node 4 has NO 1+ hop path -> MUST be empty!
			assertEquals(0, ws.outputs.get(1).length,
					"lane-walk :both :transitive+ must NOT include 0-hop isolated seed");
			// Lane 1 (:transitive*): 0-hop includes {4}
			assertArrayEquals(new long[]{4L}, Arrays.copyOf(ws.outputs.get(2).i64Data, ws.outputs.get(2).length));

			// Validation: reject combining :transitive+ and :transitive*
			assertThrows(IllegalArgumentException.class,
					() -> ImpScmCompiler.compile(
							"(query (lane-walk :both \"LINK\" (lane-init-seeds \"User\" 0) :transitive+ :transitive*))",
							snap, true));
		}
	}

	@Test
	void high29LaneReduceAttrCountAndCompactVectorDomIds() {
		byte[] snapBytes = buildEndoSnapshotBytes();
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(snapBytes, arena).graph();
			ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(snap);
			ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{5}, view);

			String q = """
					(query
					  (let ([lf (lane-walk :fwd "LINK" (lane-init-seeds "User" 0 1))]
					        [vScore (load-node-attr "User" "score")]
					        [cnts (lane-reduce-attr lf vScore :count)]
					        [sums (lane-reduce-attr lf vScore :sum)])
					    (collect :vec "cnts" cnts)
					    (collect :vec "sums" sums)))
					""";
			var cr = ImpScmCompiler.compile(q, snap, true);
			assertEquals("U64", cr.outputSchema().get(0).logicalType(), "lane-reduce-attr :count must be U64");
			assertEquals("F64", cr.outputSchema().get(1).logicalType(), "lane-reduce-attr :sum must be F64");

			ImpulseWorkspace ws = new ImpulseWorkspace(32);
			assertEquals(IMPULSE_VM_OK, execute(cr, bind, ws));
			// lane0 -> {1, 2} (count=2, sum=50.0); lane1 -> {3} (count=1, sum=40.0)
			assertEquals(ImpulseVector.TAG_U64, ws.outputs.get(0).elemTag);
			assertArrayEquals(new long[]{2L, 1L}, Arrays.copyOf(ws.outputs.get(0).i64Data, 2));
			assertEquals(50.0, ws.outputs.get(1).f64Data[0], 1e-9);
			assertEquals(40.0, ws.outputs.get(1).f64Data[1], 1e-9);

			// Compact vectors (f2v-ids, top-k) have domId = 0xFFFF -> v2f-ids without
			// explicit domain fails
			assertThrows(IllegalArgumentException.class,
					() -> ImpScmCompiler.compile("(query (v2f-ids (f2v-ids (seed \"User\" 0))))", snap, true));
			// Explicit domain succeeds
			var crExplicit = ImpScmCompiler.compile(
					"(query (collect :frontier-ids \"ok\" (v2f-ids (f2v-ids (seed \"User\" 0 2)) \"User\")))", snap,
					true);
			assertEquals(IMPULSE_VM_OK, ImpulseValidator.validate(crExplicit.codeWords()).status());
		}
	}

	@Test
	void high30BipartiteEdgeStreamCrossCursorComparisons() {
		byte[] snapBytes = buildBipartiteSnapshotBytes();
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(snapBytes, arena).graph();
			ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(snap);
			ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{3, 4}, view);

			// Inside bipartite edge-stream, comparing User.budget >= Item.cost AND
			// User.limit >= Item.price must succeed (both morsel-edge-aligned).
			String q = """
					(query
					  (let ([out (empty-frontier "Item")])
					    (edge-stream :fwd "BUYS" (domain-all "User")
					      (lambda (u i e)
					        (where (>= (attr u "budget") (attr i "cost")))
					        (where (>= (attr u "limit") (attr i "price")))
					        (yield-frontier out i)))
					    (collect :frontier-ids "affordable" out)))
					""";
			var cr = ImpScmCompiler.compile(q, snap, true);
			ImpulseWorkspace ws = new ImpulseWorkspace(32);
			assertEquals(IMPULSE_VM_OK, execute(cr, bind, ws));
			// Edges: 0(50)->0(40) PASS, 0(50)->1(60) FAIL, 1(100)->2(90) PASS, 2(10)->3(20)
			// FAIL
			assertArrayEquals(new long[]{0L, 2L}, Arrays.copyOf(ws.outputs.get(0).i64Data, ws.outputs.get(0).length));

			// Outside morsel, cross-domain decimal comparison MUST throw DOMAIN_MISMATCH
			IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> ImpScmCompiler.compile(
					"(query (collect :vec \"bad\" (>= (load-node-attr \"User\" \"limit\") (load-node-attr \"Item\" \"price\"))))",
					snap, true));
			assertTrue(ex.getMessage().contains("DOMAIN_MISMATCH"), ex.getMessage());
		}
	}

	@Test
	void high31DecimalBoundaryFolderInt64HugeAndUint64() {
		// Unit tests for foldUint64Comparison
		var negGt = DecimalBoundaryFolder.foldUint64Comparison(DecimalBoundaryFolder.CmpOp.GT, new BigDecimal("-5"));
		assertEquals(DecimalBoundaryFolder.FoldKind.ALWAYS_TRUE, negGt.kind());
		var negLt = DecimalBoundaryFolder.foldUint64Comparison(DecimalBoundaryFolder.CmpOp.LT, new BigDecimal("-0.1"));
		assertEquals(DecimalBoundaryFolder.FoldKind.ALWAYS_FALSE, negLt.kind());
		var negEq = DecimalBoundaryFolder.foldUint64Comparison(DecimalBoundaryFolder.CmpOp.EQ, new BigDecimal("-1"));
		assertEquals(DecimalBoundaryFolder.FoldKind.ALWAYS_FALSE, negEq.kind());
		var aboveMaxGt = DecimalBoundaryFolder.foldUint64Comparison(DecimalBoundaryFolder.CmpOp.GT,
				new BigDecimal("18446744073709551616"));
		assertEquals(DecimalBoundaryFolder.FoldKind.ALWAYS_FALSE, aboveMaxGt.kind());
		var aboveMaxLt = DecimalBoundaryFolder.foldUint64Comparison(DecimalBoundaryFolder.CmpOp.LT,
				new BigDecimal("18446744073709551616"));
		assertEquals(DecimalBoundaryFolder.FoldKind.ALWAYS_TRUE, aboveMaxLt.kind());
		var fracGe = DecimalBoundaryFolder.foldUint64Comparison(DecimalBoundaryFolder.CmpOp.GT,
				new BigDecimal("18446744073709551614.5"));
		assertEquals(DecimalBoundaryFolder.FoldKind.COMPARE, fracGe.kind());
		assertEquals(DecimalBoundaryFolder.CmpOp.GE, fracGe.op());
		assertEquals(-1L, fracGe.thresholdUnscaled()); // 2^64 - 1
		var fracLe = DecimalBoundaryFolder.foldUint64Comparison(DecimalBoundaryFolder.CmpOp.LT,
				new BigDecimal("100.5"));
		assertEquals(DecimalBoundaryFolder.FoldKind.COMPARE, fracLe.kind());
		assertEquals(DecimalBoundaryFolder.CmpOp.LE, fracLe.op());
		assertEquals(100L, fracLe.thresholdUnscaled());
		var zeroGe = DecimalBoundaryFolder.foldUint64Comparison(DecimalBoundaryFolder.CmpOp.GE, BigDecimal.ZERO);
		assertEquals(DecimalBoundaryFolder.FoldKind.ALWAYS_TRUE, zeroGe.kind());
		var zeroLt = DecimalBoundaryFolder.foldUint64Comparison(DecimalBoundaryFolder.CmpOp.LT, BigDecimal.ZERO);
		assertEquals(DecimalBoundaryFolder.FoldKind.ALWAYS_FALSE, zeroLt.kind());

		// E2E tests on VEC_I64 >= 10^18 and UINT64 column (type 0x08)
		byte[] snapBytes = buildEndoSnapshotBytes();
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(snapBytes, arena).graph();
			ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(snap);
			ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{5}, view);

			// 1. VEC_I64 compared via emitFoldedVecCmp & index-scan against DECIMAL(18, 0)
			// max (10^18 - 1)
			// and fractional DECIMAL(18, 1) (5e16 + 0.5). Previously foldComparison(18, 0)
			// wrongly
			// folded > 999999999999999999 to ALWAYS_FALSE, missing VEC_I64 values >= 10^18.
			String qHugeI64 = """
					(query
					  (let ([fMax (node-filter (domain-all "User")
					                (lambda (u) (> (attr u "i64col") (dec "999999999999999999" 18 0))))]
					        [fFrac (node-filter (domain-all "User")
					                 (lambda (u) (> (attr u "i64col") (dec "50000000000000000.5" 18 1))))]
					        [bvec (> (load-node-attr "User" "i64col") (dec "999999999999999999" 18 0))])
					    (collect :frontier-ids "idxMax" fMax)
					    (collect :frontier-ids "idxFrac" fFrac)
					    (collect :vec "vec" bvec)))
					""";
			var crHuge = ImpScmCompiler.compile(qHugeI64, snap, true);
			ImpulseWorkspace wsHuge = new ImpulseWorkspace(32);
			assertEquals(IMPULSE_VM_OK, execute(crHuge, bind, wsHuge));
			// Rows 3 (2e18) and 4 (Long.MAX_VALUE - 1) are > 10^18 - 1 and > 5e16 + 0.5
			assertArrayEquals(new long[]{3L, 4L},
					Arrays.copyOf(wsHuge.outputs.get(0).i64Data, wsHuge.outputs.get(0).length));
			assertArrayEquals(new long[]{3L, 4L},
					Arrays.copyOf(wsHuge.outputs.get(1).i64Data, wsHuge.outputs.get(1).length));
			assertEquals(0b11000L, wsHuge.outputs.get(2).boolDataBits[0] & 0x1FL);

			// 2. UINT64 column [0, 50, 100, 200, 2^64-1] compared against negative and
			// fractional DECIMAL
			String qU64 = """
					(query
					  (let ([fAll (node-filter (domain-all "User") "u64col" > (dec "-5" 10 0))]
					        [fNone (node-filter (domain-all "User") "u64col" < (dec "-5" 10 0))]
					        [fHi (node-filter (domain-all "User") "u64col" >= (dec "100.5" 10 1))]
					        [vAll (> (load-node-attr "User" "u64col") (dec "-5" 10 0))]
					        [vNone (< (load-node-attr "User" "u64col") (dec "-5" 10 0))])
					    (collect :frontier-ids "all" fAll)
					    (collect :frontier-ids "none" fNone)
					    (collect :frontier-ids "hi" fHi)
					    (collect :vec "vall" vAll)
					    (collect :vec "vnone" vNone)))
					""";
			var crU64 = ImpScmCompiler.compile(qU64, snap, true);
			ImpulseWorkspace wsU64 = new ImpulseWorkspace(32);
			assertEquals(IMPULSE_VM_OK, execute(crU64, bind, wsU64));
			assertArrayEquals(new long[]{0L, 1L, 2L, 3L, 4L},
					Arrays.copyOf(wsU64.outputs.get(0).i64Data, wsU64.outputs.get(0).length));
			assertEquals(0, wsU64.outputs.get(1).length);
			assertArrayEquals(new long[]{3L, 4L},
					Arrays.copyOf(wsU64.outputs.get(2).i64Data, wsU64.outputs.get(2).length));
			assertEquals(0b11111L, wsU64.outputs.get(3).boolDataBits[0] & 0x1FL);
			assertEquals(0L, wsU64.outputs.get(4).boolDataBits[0] & 0x1FL);
		}
	}

	@Test
	void high32VecI64ArithCastToU64ScalarU64ToF64AndMorselScalarSubVec() {
		byte[] snapBytes = buildEndoSnapshotBytes();
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(snapBytes, arena).graph();
			ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(snap);
			ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{5}, view);

			// 1. VEC_I64 arithmetic preserves TAG_I64 and exact > 2^53 integer precision
			// 2. cast VEC_DECIMAL -> VEC_U64 emits TAG_U64
			// 3. cast SCALAR_U64 (>= 2^63) -> SCALAR_F64 produces positive unsigned double
			// 4. scalar - vec inside morsel uses NEG + ADD (no OP_VEC_INIT)
			String q = """
					(query (param $bigU u64)
					  (let ([vi (load-node-attr "User" "i64col")]
					        [vd (load-node-attr "User" "price")]
					        [viAdd (+ vi 1)]
					        [viNeg (neg (vec-fill "User" i64 7))]
					        [viAbs (abs viNeg)]
					        [vuCast (cast vd u64)]
					        [fBig (cast $bigU f64)]
					        [acc (vec-fill "User" f64 0.0)])
					    (edge-stream :fwd "LINK" (seed "User" 0)
					      (lambda (u v e)
					        (scatter-add acc v (- 100.0 (attr v "score")))))
					    (collect :vec "viAdd" viAdd)
					    (collect :vec "viAbs" viAbs)
					    (collect :vec "vuCast" vuCast)
					    (collect :scalar "fBig" fBig)
					    (collect :vec "acc" acc)))
					""";
			var cr = ImpScmCompiler.compile(q, snap, true);
			assertEquals("I64", cr.outputSchema().get(0).logicalType(), "VEC_I64 + 1 must remain I64");
			assertEquals("I64", cr.outputSchema().get(1).logicalType(), "abs(VEC_I64) must remain I64");
			assertEquals("U64", cr.outputSchema().get(2).logicalType(), "cast VEC_DECIMAL -> u64 must be U64");

			ImpulseWorkspace ws = new ImpulseWorkspace(32);
			long bigU = -256L; // 0xFFFFFFFFFFFFFF00 = 2^64 - 256
			ws.params.put(0, new ImpulseWorkspace.ParamScalar(SCALAR_U64, true, bigU));
			assertEquals(IMPULSE_VM_OK, execute(cr, bind, ws));

			assertEquals(ImpulseVector.TAG_I64, ws.outputs.get(0).elemTag);
			assertEquals((1L << 54) + 2L, ws.outputs.get(0).i64Data[2], "Must preserve > 2^53 precision in VEC_I64");
			assertEquals(ImpulseVector.TAG_I64, ws.outputs.get(1).elemTag);
			assertEquals(7L, ws.outputs.get(1).i64Data[0]);
			assertEquals(ImpulseVector.TAG_U64, ws.outputs.get(2).elemTag, "cast VEC_DECIMAL -> u64 must tag TAG_U64");
			assertEquals(10L, ws.outputs.get(2).i64Data[0]); // trunc(10.50) = 10
			assertEquals(ImpulseMath.u64ToF64(bigU), ws.outputs.get(3).f64Data[0], 1e-3);
			assertTrue(ws.outputs.get(3).f64Data[0] > 0.0, "SCALAR_U64 -> F64 must be positive for >= 2^63");
			// Edges from 0: 0->1 (score 20 -> 80.0), 0->2 (score 30 -> 70.0)
			assertEquals(80.0, ws.outputs.get(4).f64Data[1], 1e-9);
			assertEquals(70.0, ws.outputs.get(4).f64Data[2], 1e-9);

			// scalar / vec inside morsel must throw PARSE_ERROR (never emit
			// MORSEL_FORBIDDEN OP_VEC_INIT)
			IllegalArgumentException divEx = assertThrows(IllegalArgumentException.class, () -> ImpScmCompiler.compile(
					"(query (let ([acc (vec-fill \"User\" f64 0.0)]) (edge-stream :fwd \"LINK\" (seed \"User\" 0) (lambda (u v e) (scatter-add acc v (/ 100.0 (attr v \"score\")))))))",
					snap, true));
			assertTrue(divEx.getMessage().startsWith("PARSE_ERROR"), divEx.getMessage());
		}
	}

	@Test
	void high33ValidationFinalFRegMed13Low06AndDisasm() {
		byte[] snapBytes = buildEndoSnapshotBytes();
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(snapBytes, arena).graph();
			ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(snap);
			ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{5}, view);

			// 1. HIGH-33: u16 range validation + arity/kind checks
			assertThrows(IllegalArgumentException.class, () -> ImpScmCompiler
					.compile("(query (top-k :desc 70000 (load-node-attr \"User\" \"score\")))", snap, true));
			assertThrows(IllegalArgumentException.class, () -> ImpScmCompiler
					.compile("(query (lane-filter-quorum (lane-init-seeds \"User\" 0) 70000))", snap, true));
			assertThrows(IllegalArgumentException.class,
					() -> ImpScmCompiler.compile("(query (graph-kernel :kcore-frontier \"LINK\" 70000))", snap, true));
			assertThrows(IllegalArgumentException.class,
					() -> ImpScmCompiler.compile("(query (set-complement))", snap, true));

			// 2. HIGH-33: finalFReg propagation + DCE liveness for multi-lane query without
			// OP_COLLECT
			String qFinalMl = "(query (lane-walk :fwd \"LINK\" (lane-init-seeds \"User\" 0 1)))";
			var crMl = ImpScmCompiler.compile(qFinalMl, snap, true);
			assertTrue(crMl.finalFReg() >= 0 && crMl.finalFReg() < 16, "Expected valid finalFReg");
			assertEquals(1, countOpcode(crMl.codeWords(), OP_LANE_WALK),
					"DCE must keep finalFReg producer live when no OP_COLLECT is emitted");

			DefaultImpulseQueryCompiler spi = new DefaultImpulseQueryCompiler();
			ImpulseQueryCompiler.CompiledPlanSpec spec = spi.compile(QueryLanguage.IMPSCHEME, qFinalMl, snap, Map.of());
			assertEquals(crMl.finalFReg(), spec.finalFReg(), "DefaultImpulseQueryCompiler must propagate finalFReg");

			ImpulseWorkspace wsMl = new ImpulseWorkspace(32);
			assertEquals(IMPULSE_VM_OK, execute(crMl, bind, wsMl));
			assertTrue(wsMl.isFInitialized(crMl.finalFReg()));
			assertTrue(wsMl.fRegs[crMl.finalFReg()].multiLane);
			assertEquals(3, wsMl.fRegs[crMl.finalFReg()].mlCount); // nodes 1, 2 (lane0), 3 (lane1)

			// 3. MED-13: v0.11 opcodes participate in CSE/DCE (dead top-k / graph-kernel
			// stripped; live kept)
			String qDceV11 = """
					(query
					  (let ([deadCc (graph-kernel :cc "LINK")]
					        [deadTk (top-k :desc 2 (load-node-attr "User" "score"))]
					        [liveTk (top-k :desc 2 (load-node-attr "User" "score"))])
					    (collect :vec "out" liveTk)))
					""";
			var crDceV11 = ImpScmCompiler.compile(qDceV11, snap, true);
			assertEquals(0, countOpcode(crDceV11.codeWords(), OP_GRAPH_KERNEL),
					"Dead OP_GRAPH_KERNEL must be stripped");
			assertEquals(1, countOpcode(crDceV11.codeWords(), OP_TOP_K), "Dead OP_TOP_K must be stripped; live kept");

			// 4. MED-13: OP_LOAD_PARAM preserved by DCE so missing param fails at runtime
			String qUnusedParam = "(query (param $mustExist i64) (collect :scalar \"c\" 42))";
			var crUnusedParam = ImpScmCompiler.compile(qUnusedParam, snap, true);
			assertEquals(1, countOpcode(crUnusedParam.codeWords(), OP_LOAD_PARAM),
					"OP_LOAD_PARAM must be retained by DCE as a trapping op");
			ImpulseWorkspace wsMissing = new ImpulseWorkspace(16);
			int stMissing = execute(crUnusedParam, bind, wsMissing);
			assertNotEquals(IMPULSE_VM_OK, stMissing, "Missing declared param must trap at runtime");

			// 5. LOW-06: DefaultImpulseQueryCompiler validates explicitParamTypes for
			// IMPSCHEME
			String qParamDec = """
					(query
					  (param $min (decimal 10 2))
					  (param $v (vec i64))
					  (collect :scalar "m" $min)
					  (collect :vec "v" $v))
					""";
			Map<String, String> okTypes = new LinkedHashMap<>();
			okTypes.put("min", "DECIMAL(10, 2)");
			okTypes.put("$v", "VEC<I64>");
			assertNotNull(spi.compile(QueryLanguage.IMPSCHEME, qParamDec, snap, okTypes));

			// Conflicting explicit type throws TYPE_MISMATCH
			IllegalArgumentException conflictEx = assertThrows(IllegalArgumentException.class,
					() -> spi.compile(QueryLanguage.IMPSCHEME, qParamDec, snap, Map.of("$min", "F64")));
			assertTrue(conflictEx.getMessage().contains("TYPE_MISMATCH"), conflictEx.getMessage());

			// Malformed param name or type throws PARSE_ERROR
			assertThrows(IllegalArgumentException.class,
					() -> spi.compile(QueryLanguage.IMPSCHEME, qParamDec, snap, Map.of("$bad name", "I64")));
			assertThrows(IllegalArgumentException.class,
					() -> spi.compile(QueryLanguage.IMPSCHEME, qParamDec, snap, Map.of("$min", "BOGUS_TYPE")));

			// 6. ImpAsmDisassembler.disassemble(byte[]) matches disassemble(long[])
			assertEquals(ImpAsmDisassembler.disassemble(crMl.codeWords()),
					ImpAsmDisassembler.disassemble(crMl.impbBytes()));
		}
	}
}
