package org.impulsegraph.vm.context;

import org.impulsegraph.api.OutputColumnMeta;
import org.impulsegraph.api.memory.OffHeapArena;
import org.impulsegraph.api.memory.OffHeapSlice;
import org.impulsegraph.api.statement.RowReader;
import org.impulsegraph.api.context.QueryLanguage;
import org.impulsegraph.vm.ImpulseInterpreter;
import org.impulsegraph.vm.ImpulseMemoryPlanner;
import org.impulsegraph.vm.ImpulseOffHeapFixtureBuilder;
import org.impulsegraph.vm.ImpulseResultBuffer;
import org.impulsegraph.vm.ImpulseSnapshotView;
import org.impulsegraph.vm.ImpulseVector;
import org.impulsegraph.vm.ImpulseWorkspace;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.impulsegraph.vm.ImpulseIsaTables.*;
import static org.junit.jupiter.api.Assertions.*;

@DisplayName("Wave 6.3 VM Runtime & Context Hardening Tests")
class Wave6VmHardeningTest {

	private static long enc(int op, int flags, int subop, int dst, int s1, int s2, int s3, int imm32) {
		return ImpulseInterpreter.encode(op, flags, subop, dst, s1, s2, s3, imm32);
	}

	private static int pack(int lo, int hi) {
		return ImpulseInterpreter.packImm16(lo, hi);
	}

	@Test
	@DisplayName("CRIT-09: OffHeapAttrColumn.embDim() never misclassifies UINT64 as 2D f32 embedding")
	void testEmbDimClassificationAndExactDivisibility() {
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			OffHeapSlice u64Slice = arena.allocate(4L * 8L, 8L);
			ImpulseSnapshotView.OffHeapAttrColumn u64Col = new ImpulseSnapshotView.OffHeapAttrColumn((byte) 9, 4, false,
					u64Slice, null, null, false);
			assertEquals(0, u64Col.embDim(), "Standard UINT64 column must NOT report embDim > 0");

			ImpulseSnapshotView.OffHeapAttrColumn legacyEmbCol = new ImpulseSnapshotView.OffHeapAttrColumn((byte) 9, 4,
					false, u64Slice, null, null, true);
			assertEquals(2, legacyEmbCol.embDim(), "Explicit legacy emb (typeCode=9, isLegacyEmb=true) reports dim=2");

			OffHeapSlice embSlice = arena.allocate(4L * 3L * 4L, 4L);
			ImpulseSnapshotView.OffHeapAttrColumn embCol = new ImpulseSnapshotView.OffHeapAttrColumn((byte) 12, 4,
					false, embSlice, null, null);
			assertEquals(3, embCol.embDim());

			OffHeapSlice nonDivSlice = arena.allocate(4L * 3L * 4L + 4L, 4L);
			ImpulseSnapshotView.OffHeapAttrColumn badEmbCol = new ImpulseSnapshotView.OffHeapAttrColumn((byte) 12, 4,
					false, nonDivSlice, null, null);
			assertEquals(0, badEmbCol.embDim(), "Non-divisible byteSize must return embDim == 0");
		}
	}

	@Test
	@DisplayName("CRIT-10: DefaultQueryResult materializes all slots (0..15 + overflow), preserves 3VL NULLs, and converts TAG_U64 unsigned")
	void testDefaultQueryResultMultiColumnNullsAndUnsignedU64() {
		ImpulseWorkspace ws = new ImpulseWorkspace(16);

		// Slot 0: TAG_U64 with high-bit unsigned value and NULL lane at idx 1
		long[] u64Data = {0xFFFF_FFFF_FFFF_FFFFL, 999L, 42L};
		long[] u64Valid = {0b101L};
		ImpulseVector v0 = ws.arena.allocU64(u64Data, 3, u64Valid);
		ws.putOutput(0, v0);

		// Slot 1: TAG_F64 with NULL lane at idx 2
		double[] f64Data = {1.5, 2.5, 99.9};
		long[] f64Valid = {0b011L};
		ws.putOutput(1, ws.arena.allocF64(f64Data, 3, f64Valid));

		// Overflow slot 17: TAG_STR with NULL lane at idx 0
		String[] strData = {"stale", "ok", "done"};
		ImpulseVector v17 = ws.arena.allocStr(strData, 3);
		v17.validBits = new long[]{0b110L};
		ws.putOutput(17, v17);

		List<OutputColumnMeta> schema = List.of(OutputColumnMeta.of("id", "U64"), OutputColumnMeta.of("score", "F64"),
				OutputColumnMeta.of("label", "STR"));
		DefaultQueryResult res = DefaultQueryResult.materialize(ws, 7L, 0, -1, false, schema, 16);

		// Mutate workspace arrays to prove full defensive copy
		u64Data[0] = 0L;
		f64Data[0] = -1.0;
		strData[1] = "mutated";

		// Unsigned TAG_U64 conversion & NULL -> NaN
		double[] doubles = res.toDoubleArray();
		assertEquals(3, doubles.length);
		assertEquals(18446744073709551616.0, doubles[0]);
		assertTrue(Double.isNaN(doubles[1]));
		assertEquals(42.0, doubles[2]);

		String[] strs = res.toStringArray();
		assertEquals("18446744073709551615", strs[0]);
		assertNull(strs[1]);
		assertEquals("42", strs[2]);

		try (RowReader rr = res.rows()) {
			assertEquals(3, rr.getColumnCount());
			assertEquals("id", rr.getColumnName(0));
			assertEquals("score", rr.getColumnName(1));
			assertEquals("label", rr.getColumnName(2));
			assertEquals(3L, rr.rowCount());

			assertTrue(rr.next());
			assertFalse(rr.isNull(0));
			assertEquals(-1L, rr.getLong("id"));
			assertEquals(18446744073709551616.0, rr.getDouble("id"));
			assertFalse(rr.isNull("score"));
			assertEquals(1.5, rr.getDouble("score"));
			assertTrue(rr.isNull("label"));
			assertNull(rr.getString("label"));

			assertTrue(rr.next());
			assertTrue(rr.isNull(0));
			assertEquals(0L, rr.getLong(0));
			assertTrue(Double.isNaN(rr.getDouble(0)));
			assertNull(rr.getString(0));
			assertFalse(rr.isNull(1));
			assertEquals(2.5, rr.getDouble(1));
			assertFalse(rr.isNull(2));
			assertEquals("ok", rr.getString(2));

			assertTrue(rr.next());
			assertFalse(rr.isNull(0));
			assertEquals(42L, rr.getLong(0));
			assertTrue(rr.isNull(1));
			assertTrue(Double.isNaN(rr.getDouble(1)));
			assertFalse(rr.isNull(2));
			assertEquals("done", rr.getString(2));

			assertFalse(rr.next());
		}

		// Explicit scalar NULL (never fabricated as Long.valueOf(0L))
		ws.reset();
		ImpulseVector nullScalar = ws.arena.allocI64(new long[]{12345L}, 1, new long[]{0L});
		ws.putOutput(0, nullScalar);
		DefaultQueryResult nullRes = DefaultQueryResult.materialize(ws, 1L, 0, -1, true,
				List.of(OutputColumnMeta.decimal("total", 10, 2)), 16);
		assertTrue(nullRes.isScalarNull());
		assertTrue(Double.isNaN(nullRes.toScalar()));
		assertNull(nullRes.toDecimal64());
		assertEquals(0L, nullRes.count());
		try (RowReader rr = nullRes.rows()) {
			assertTrue(rr.next());
			assertTrue(rr.isNull(0));
			assertNull(rr.getString(0));
			assertTrue(Double.isNaN(rr.getDouble(0)));
		}
	}

	@Test
	@DisplayName("CRIT-12 & HIGH-18: OP_WALK_MORSEL dst==s1 edge-attr gather aliasing and unmutated vs mutated MF0")
	void testMorselZeroAllocAliasingAndMf0FastPath() {
		// 3 nodes, 3 edges: 0->1 (e0), 0->2 (e1), 1->2 (e2)
		// Edge attr 0 (U64): [2, 1, 0] -> chaining gather(dst=12, s1=10) then
		// gather(dst=12, s1=12) reads edge[2]=0, edge[1]=1, edge[0]=2
		final int N = 3;
		final int E = 3;
		int[] roff = {0, 2, 3, 3};
		long[] ctgt = {1, 2, 2};
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			OffHeapSlice edgeIdxSeg = arena.allocate((long) E * 8L, 8L);
			edgeIdxSeg.setLongAtIndexLE(0, 2L);
			edgeIdxSeg.setLongAtIndexLE(1, 1L);
			edgeIdxSeg.setLongAtIndexLE(2, 0L);
			ImpulseSnapshotView.OffHeapAttrColumn edgeIdxCol = new ImpulseSnapshotView.OffHeapAttrColumn((byte) 9, E,
					false, edgeIdxSeg, null, null);

			ImpulseSnapshotView.RelView baseRel = ImpulseOffHeapFixtureBuilder.buildRel(arena, 0, 0, 0, N, roff, ctgt,
					Map.of(), true, true, false, false, true);
			ImpulseSnapshotView.RelView rel = new ImpulseSnapshotView.RelView(0, 0, 0, baseRel.csrRowOffsetsSeg,
					baseRel.csrColTargetsSeg, baseRel.cscRowOffsetsSeg, baseRel.cscColSourcesSeg, baseRel.cscEdgeIdsSeg,
					baseRel.nodeIdWidth, baseRel.edgeIdxWidth, baseRel.csrNodeCount, baseRel.cscNodeCount,
					baseRel.edgeCount, Map.of(), Map.of(0, edgeIdxCol), true, true, false, false);
			ImpulseSnapshotView view = new ImpulseSnapshotView(new long[]{N}, new ImpulseSnapshotView.RelView[]{rel},
					Map.of(), Map.of(), Map.of(), Map.of(), Map.of());
			ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{N}, view);

			// dst == s1 on second GATHER_EDGE_ATTR must NOT wipe validBits!
			long[] progAlias = {enc(OP_INIT_DOMAIN_SPAN, 0, 0, 0, 0, 0, 0, 0),
					enc(OP_WALK_MORSEL, 0, SUBOP_WALK_MORSEL_FWD, 0, 0, 0, 0, pack(0, 4)),
					enc(OP_GATHER_EDGE_ATTR, 0, 0, 12, 10, 0, 0, pack(0, 0)),
					enc(OP_GATHER_EDGE_ATTR, 0, 0, 12, 12, 0, 0, pack(0, 0)),
					enc(OP_MORSEL_COMMIT, 0, 0, 1, 12, 0, 0, pack(0, 0)),
					enc(OP_MORSEL_END, 0, 0, 0, 0, 0, 0, pack(0, 4)), enc(OP_HALT, 0, 0, 0, 0, 0, 0, 0)};
			ImpulseWorkspace ws = new ImpulseWorkspace(N);
			assertEquals(IMPULSE_VM_OK, ImpulseInterpreter.executeValidated(progAlias, bind, ws, 10_000L));
			assertArrayEquals(new int[]{0, 1, 2}, ws.fRegs[1].toSortedArray());

			// Unmutated MF0 fast-path count_add_r & yield_frontier vs mutated MF0
			// (OP_SET_CONVERT -> MF0=F8)
			long[] progUnmutated = {enc(OP_INIT_DOMAIN_SPAN, 0, 0, 0, 0, 0, 0, 0),
					enc(OP_WALK_MORSEL, 0, SUBOP_WALK_MORSEL_FWD, 0, 0, 0, 0, pack(0, 3)),
					enc(OP_MORSEL_COMMIT, 0, 0, 1, 9, 0, 0, pack(0, 0)), enc(OP_MORSEL_COMMIT, 0, 8, 2, 0, 0, 0, 0),
					enc(OP_MORSEL_END, 0, 0, 0, 0, 0, 0, pack(0, 3)), enc(OP_HALT, 0, 0, 0, 0, 0, 0, 0)};
			ws.reset();
			assertEquals(IMPULSE_VM_OK, ImpulseInterpreter.executeValidated(progUnmutated, bind, ws, 10_000L));
			assertArrayEquals(new int[]{1, 2}, ws.fRegs[1].toSortedArray());
			assertEquals(3L, ws.rRegs[2]);

			// Mutated MF0: filter edgeIdx > 0 (keeps e0=2, e1=1, drops e2=0) -> count = 2
			long[] progMutated = {enc(OP_INIT_DOMAIN_SPAN, 0, 0, 0, 0, 0, 0, 0),
					enc(OP_LOAD_CONST, 0, 1, 0, 0, 0, 0, 0), // R0 = 0 (U64)
					enc(OP_WALK_MORSEL, 0, SUBOP_WALK_MORSEL_FWD, 0, 0, 0, 0, pack(0, 5)),
					enc(OP_GATHER_EDGE_ATTR, 0, 0, 12, 10, 0, 0, pack(0, 0)),
					enc(OP_VEC_CMP, FLAG_SCALAR_RHS, 4, 13, 12, 0, 0, 0), // V13 = (V12 > R0)
					enc(OP_SET_CONVERT, 0, 2, 8, 13, 0, 0, 0), // MF0 = b2f(V13)
					enc(OP_MORSEL_COMMIT, 0, 8, 2, 0, 0, 0, 0), enc(OP_MORSEL_END, 0, 0, 0, 0, 0, 0, pack(0, 5)),
					enc(OP_HALT, 0, 0, 0, 0, 0, 0, 0)};
			ws.reset();
			assertEquals(IMPULSE_VM_OK, ImpulseInterpreter.executeValidated(progMutated, bind, ws, 10_000L));
			assertEquals(2L, ws.rRegs[2]);
		}
	}

	@Test
	@DisplayName("HIGH-19: Checked 64-bit n * k overflow returns IMPULSE_VM_ERR_BUFFER_OVERFLOW")
	void testChecked64BitNKOverflow() {
		// Domain card 100_000 with k = 40_000 -> n * k = 4_000_000_000 >
		// Integer.MAX_VALUE
		ImpulseSnapshotView view = new ImpulseSnapshotView(new long[]{100_000L}, new ImpulseSnapshotView.RelView[0],
				Map.of(), Map.of(), Map.of());
		ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{100_000}, view);
		ImpulseWorkspace ws = new ImpulseWorkspace(16);

		long[] prog = {enc(OP_LANE_STATE_INIT, 0, 0, 0, 0, 0, 0, pack(0, 40_000)), enc(OP_HALT, 0, 0, 0, 0, 0, 0, 0)};
		int status = ImpulseInterpreter.executeValidated(prog, bind, ws, 1_000L);
		assertEquals(IMPULSE_VM_ERR_BUFFER_OVERFLOW, status);
	}

	@Test
	@DisplayName("HIGH-20: QueryWorkspaceImpl enforces IDLE/IN_USE/CLOSED state machine")
	void testQueryWorkspaceStateMachine() {
		QueryWorkspaceImpl qwi = new QueryWorkspaceImpl(64);
		ImpulseWorkspace ws = qwi.acquireFor(128);
		assertEquals(128, qwi.maxDomainCard());
		assertNotNull(ws);

		// Concurrent acquire / reset / close while IN_USE must fail fast
		assertThrows(IllegalStateException.class, () -> qwi.acquireFor(64));
		assertThrows(IllegalStateException.class, qwi::reset);
		assertThrows(IllegalStateException.class, qwi::close);

		qwi.releaseUse();
		qwi.reset();
		qwi.close();
		assertThrows(IllegalStateException.class, () -> qwi.acquireFor(64));
	}

	@Test
	@DisplayName("HIGH-21 & MED-08: ImpulseResultBuffer deep-copies TAG_EMB/TAG_LANE_STATE & guards empty vectors; ImpulseArena clears pools")
	void testResultBufferDeepCopyAndArenaReset() {
		ImpulseWorkspace srcWs = new ImpulseWorkspace(8);
		ImpulseResultBuffer resultBuf = new ImpulseResultBuffer(
				ImpulseMemoryPlanner.plan(new long[]{enc(OP_HALT, 0, 0, 0, 0, 0, 0, 0)}, new ImpulseSnapshotView(
						new long[]{8L}, new ImpulseSnapshotView.RelView[0], Map.of(), Map.of(), Map.of())));

		// Empty vector with null backing arrays must not NPE
		ImpulseVector empty = new ImpulseVector();
		empty.elemTag = ImpulseVector.TAG_I64;
		empty.length = 0;
		srcWs.putOutput(0, empty);

		// TAG_EMB deep copy
		double[][] embRows = srcWs.arena.allocDouble2D(2);
		embRows[0] = srcWs.arena.allocDouble(2);
		embRows[0][0] = 1.0;
		embRows[0][1] = 2.0;
		embRows[1] = null;
		ImpulseVector emb = srcWs.arena.allocEmb(2, embRows, 2);
		srcWs.putOutput(1, emb);

		// TAG_LANE_STATE deep copy
		ImpulseVector ls = srcWs.arena.allocVec();
		ls.elemTag = ImpulseVector.TAG_LANE_STATE;
		ls.length = 2;
		ls.lsDom = 0;
		ls.lsK = 2;
		ls.lsValsFlat = srcWs.arena.allocDouble(4);
		ls.lsValsFlat[0] = 9.5;
		ls.lsValidFlat = srcWs.arena.allocByte(4);
		ls.lsValidFlat[0] = 1;
		srcWs.putOutput(2, ls);

		resultBuf.captureFrom(srcWs);
		ImpulseVector emptyCopy = resultBuf.getOutput(0);
		ImpulseVector embCopy = resultBuf.getOutput(1);
		ImpulseVector lsCopy = resultBuf.getOutput(2);
		assertEquals(0, emptyCopy.length);

		// Mutate and reset source workspace
		embRows[0][0] = -999.0;
		ls.lsValsFlat[0] = -999.0;
		srcWs.arena.reset();

		// Verify deep copies survived intact
		assertEquals(1.0, embCopy.embData[0][0]);
		assertEquals(2.0, embCopy.embData[0][1]);
		assertNull(embCopy.embData[1]);
		assertEquals(9.5, lsCopy.lsValsFlat[0]);
		assertEquals((byte) 1, lsCopy.lsValidFlat[0]);

		// Verify MED-08: srcWs.arena.reset() nulled pooled double2D rows and vector
		// refs
		assertNull(embRows[0]);
		assertNull(emb.embData);
		assertNull(ls.lsValsFlat);
	}

	@Test
	@DisplayName("HIGH-23: GraphContextImpl.containsParamReference skips string literals, backticks, and comments")
	void testContainsParamReferenceCommentAndStringAware() {
		assertFalse(GraphContextImpl.containsParamReference(QueryLanguage.IMP_CYPHER,
				"MATCH (a:User) WHERE a.name = \"$seed\" AND a.tag = '$seed' AND a.`$seed` = 1 // $seed\n /* $seed */ RETURN a",
				"$seed"));
		assertTrue(GraphContextImpl.containsParamReference(QueryLanguage.IMP_CYPHER,
				"MATCH (a:User) WHERE a.name = \"$other\" AND a.id = $seed RETURN a", "$seed"));
		assertFalse(GraphContextImpl.containsParamReference(QueryLanguage.IMPSCHEME,
				"; comment with $min\n(query (let ([s \"$min\"]) (collect :scalar \"x\" 1)))", "$min"));
		assertTrue(GraphContextImpl.containsParamReference(QueryLanguage.IMPSCHEME,
				"; comment\n(query (param $min i64) (collect :scalar \"x\" $min))", "$min"));
		assertFalse(GraphContextImpl.containsParamReference(QueryLanguage.IMPK,
				"# $k comment\n// $k comment\ns = \"$k\";", "$k"));
		assertFalse(GraphContextImpl.containsParamReference(QueryLanguage.IMPLOG,
				"% $seed comment\n# $seed comment\nreach(x, y) :- KNOWS(x, y).", "$seed"));
		assertFalse(GraphContextImpl.containsParamReference(QueryLanguage.IMP_CYPHER,
				"MATCH (a:User) WHERE a.id = $seed2 OR a.id = foo$seed RETURN a", "$seed"));
	}

	@Test
	@DisplayName("HIGH-25: Off-heap TAG_STR OP_INDEX_SCAN (zero-copy UTF-8) and TAG_EMB OP_LOAD_COLUMN / OP_GATHER_NODE_ATTR")
	void testOffHeapStrIndexScanAndEmbLoadGather() {
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			// 4 nodes with UTF-8 strings: 0="charlie", 1="alpha", 2=NULL, 3="bravo"
			byte[] utf8 = "charliealphabravo".getBytes(StandardCharsets.UTF_8);
			OffHeapSlice dataSeg = arena.allocate(utf8.length, 8L);
			dataSeg.copyFromByteArray(utf8, 0, 0L, utf8.length);
			OffHeapSlice offSeg = arena.allocate(5L * 4L, 4L);
			int[] offs = {0, 7, 12, 12, 17};
			for (int i = 0; i < offs.length; i++) {
				offSeg.setIntAtIndexLE(i, offs[i]);
			}
			OffHeapSlice validSeg = arena.allocate(8L, 8L);
			validSeg.setByte(0L, (byte) 0b1011); // node 2 is NULL
			ImpulseSnapshotView.OffHeapAttrColumn strCol = new ImpulseSnapshotView.OffHeapAttrColumn((byte) (11 | 0x80),
					4, true, dataSeg, validSeg, offSeg);

			// Permutation index sorted ascending with NULLS_LAST: [1("alpha"), 3("bravo"),
			// 0("charlie"), 2(NULL)]
			OffHeapSlice permSeg = arena.allocate(16L + 4L * 4L, 8L);
			permSeg.setLongLE(0L, 4L);
			permSeg.setByte(8L, (byte) 11);
			permSeg.setIntLE(16L, 1);
			permSeg.setIntLE(20L, 3);
			permSeg.setIntLE(24L, 0);
			permSeg.setIntLE(28L, 2);
			ImpulseSnapshotView.OffHeapSecondaryIndex permIdx = new ImpulseSnapshotView.OffHeapSecondaryIndex(0, 0, 0,
					ImpulseSnapshotView.INDEX_TYPE_PERMUTATION, "idx_name", permSeg,
					ImpulseSnapshotView.PERM_FEAT_NULLS_LAST);

			// Attr 1: TAG_EMB (typeCode=12, dim=2) for 4 nodes
			OffHeapSlice embSeg = arena.allocate(4L * 2L * 4L, 4L);
			float[] embVals = {1f, 2f, 3f, 4f, 5f, 6f, 7f, 8f};
			for (int i = 0; i < embVals.length; i++) {
				embSeg.setFloatAtIndexLE(i, embVals[i]);
			}
			ImpulseSnapshotView.OffHeapAttrColumn embCol = new ImpulseSnapshotView.OffHeapAttrColumn((byte) 12, 4,
					false, embSeg, null, null);

			ImpulseSnapshotView view = new ImpulseSnapshotView(new long[]{4L}, new ImpulseSnapshotView.RelView[0],
					Map.of(),
					Map.of(ImpulseSnapshotView.domAttrKey(0, 0), strCol, ImpulseSnapshotView.domAttrKey(0, 1), embCol),
					Map.of(), Map.of(), Map.of(ImpulseSnapshotView.domAttrKey(0, 0), "idx_name"), Map.of(),
					Map.of(ImpulseSnapshotView.domAttrKey(0, 0), permIdx));
			ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{4}, view);
			ImpulseWorkspace ws = new ImpulseWorkspace(4);

			// OP_INDEX_SCAN BETWEEN_CC ["alpha", "bravo"] via permutation index -> {1, 3}
			ws.constPool.put(0, new ImpulseWorkspace.PoolStr("alpha"));
			ws.constPool.put(1, new ImpulseWorkspace.PoolStr("bravo"));
			long[] progScan = {enc(OP_LOAD_CONST_POOL, 0, 2, 0, 0, 0, 0, 0), // R0 = "alpha"
					enc(OP_LOAD_CONST_POOL, 0, 2, 1, 0, 0, 0, 1), // R1 = "bravo"
					enc(OP_INDEX_SCAN, 0, SUBOP_INDEX_SCAN_BETWEEN_CC, 0, 0, 0, 1, pack(0, 0)),
					enc(OP_HALT, 0, 0, 0, 0, 0, 0, 0)};
			assertEquals(IMPULSE_VM_OK, ImpulseInterpreter.executeValidated(progScan, bind, ws, 10_000L));
			assertArrayEquals(new int[]{1, 3}, ws.fRegs[0].toSortedArray());

			// OP_LOAD_COLUMN and OP_GATHER_NODE_ATTR on TAG_EMB
			long[] progEmb = {enc(OP_LOAD_COLUMN, 0, SUBOP_LOAD_COLUMN_NODE_ATTR, 0, 0, 0, 0, pack(0, 1)),
					enc(OP_FSEED, 0, 1, 1, 0, 0, 0, pack(2, 0)), // F1 = {2}
					enc(OP_GATHER_NODE_ATTR, 0, SUBOP_GATHER_NODE_ATTR_FRONTIER_COMPACT, 1, 1, 0, 0, pack(0, 1)),
					enc(OP_HALT, 0, 0, 0, 0, 0, 0, 0)};
			assertEquals(IMPULSE_VM_OK, ImpulseInterpreter.executeValidated(progEmb, bind, ws, 10_000L));
			assertEquals(ImpulseVector.TAG_EMB, ws.vVectors[0].elemTag);
			assertEquals(2, ws.vVectors[0].embDim);
			assertEquals(7.0, ws.vVectors[0].embData[3][0]);
			assertEquals(8.0, ws.vVectors[0].embData[3][1]);
			assertEquals(ImpulseVector.TAG_EMB, ws.vVectors[1].elemTag);
			assertEquals(1, ws.vVectors[1].length);
			assertEquals(5.0, ws.vVectors[1].embData[0][0]);
			assertEquals(6.0, ws.vVectors[1].embData[0][1]);
		}
	}

	@Test
	@DisplayName("MED-12: Direct-CSR CC_AFFOREST computes exact component roots on directed, cyclic, disconnected, and masked graphs")
	void testDirectCsrCcAfforest() {
		// 6 nodes: 0->1, 2->1 (component {0,1,2} -> root 0), 3->4, 4->3 (component
		// {3,4} -> root 3), 5 isolated (-> root 5)
		final int N = 6;
		int[] roff = {0, 1, 1, 2, 3, 4, 4};
		long[] ctgt = {1, 1, 4, 3};
		ImpulseSnapshotView.RelView rel = ImpulseOffHeapFixtureBuilder.buildRel(0, 0, 0, N, roff, ctgt, Map.of(), true,
				false, false, false, false);
		ImpulseSnapshotView view = new ImpulseSnapshotView(new long[]{N}, new ImpulseSnapshotView.RelView[]{rel},
				Map.of(), Map.of(), Map.of());
		ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{N}, view);
		ImpulseWorkspace ws = new ImpulseWorkspace(N);

		long[] prog = {enc(OP_GRAPH_KERNEL, 0, 0, 0, 0, 0, 0, pack(0, 0)), enc(OP_HALT, 0, 0, 0, 0, 0, 0, 0)};
		assertEquals(IMPULSE_VM_OK, ImpulseInterpreter.executeValidated(prog, bind, ws, 10_000L));
		assertArrayEquals(new long[]{0, 0, 0, 3, 3, 5},
				java.util.Arrays.copyOf(ws.vVectors[0].i64Data, ws.vVectors[0].length));

		// Masked subgraph excluding node 1 disconnects 0 and 2!
		ws.reset();
		long[] progMasked = {enc(OP_FSEED, 0, 1, 1, 0, 0, 0, pack(0, 0)),
				enc(OP_FSEED, FLAG_ACCUM, 1, 1, 0, 0, 0, pack(2, 0)),
				enc(OP_FSEED, FLAG_ACCUM, 1, 1, 0, 0, 0, pack(3, 0)),
				enc(OP_FSEED, FLAG_ACCUM, 1, 1, 0, 0, 0, pack(4, 0)),
				enc(OP_GRAPH_KERNEL, FLAG_MASKED_S3, 0, 0, 0, 0, 1, pack(0, 0)), enc(OP_HALT, 0, 0, 0, 0, 0, 0, 0)};
		assertEquals(IMPULSE_VM_OK, ImpulseInterpreter.executeValidated(progMasked, bind, ws, 10_000L));
		assertTrue(ws.vVectors[0].isValidAt(0));
		assertEquals(0L, ws.vVectors[0].i64Data[0]);
		assertFalse(ws.vVectors[0].isValidAt(1));
		assertTrue(ws.vVectors[0].isValidAt(2));
		assertEquals(2L, ws.vVectors[0].i64Data[2]);
		assertEquals(3L, ws.vVectors[0].i64Data[3]);
		assertEquals(3L, ws.vVectors[0].i64Data[4]);
		assertFalse(ws.vVectors[0].isValidAt(5));
	}

	@Test
	@DisplayName("Wave 7.1A: GraphContextImpl.extractFrontierParamDomainIds resolves per-slot domain IDs across multi-domain queries")
	void testExtractFrontierParamDomainIds() {
		long[] code = {
				// pid=0 -> domain 0 (e.g. User)
				enc(OP_LOAD_PARAM, 0, SUBOP_LOAD_PARAM_FRONTIER, 0, 0, 0, 0, pack(0, 0)),
				// pid=1 -> scalar param (must be ignored)
				enc(OP_LOAD_PARAM, 0, SUBOP_LOAD_PARAM_SCALAR, 0, 0, 0, 0, pack(1, SCALAR_I64)),
				// extended instruction with payload (must be skipped cleanly)
				enc(OP_LOAD_CONST, FLAG_EXTENDED, 0, 1, 0, 0, 0, 0),
				enc(OP_LOAD_PARAM, 0, SUBOP_LOAD_PARAM_FRONTIER, 0, 0, 0, 0, pack(9, 9)),
				// pid=2 -> domain 3 (e.g. Role)
				enc(OP_LOAD_PARAM, 0, SUBOP_LOAD_PARAM_FRONTIER, 1, 0, 0, 0, pack(2, 3)),
				enc(OP_HALT, 0, 0, 0, 0, 0, 0, 0)};
		Map<Integer, Integer> doms = GraphContextImpl.extractFrontierParamDomainIds(code);
		assertEquals(Map.of(0, 0, 2, 3), doms);
	}
}
