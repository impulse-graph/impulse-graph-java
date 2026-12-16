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
import java.util.Map;

import static org.impulsegraph.vm.ImpulseIsaTables.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies scope-aware register liveness and free-list reuse across all three
 * register banks ({@code R0..R15}, {@code F0..F15}, {@code V0..V7} + morsel
 * {@code V12..V15}) in {@link ImpScmCompiler}.
 */
class ImpScmRegisterReuseTest {

	private static final byte TYPE_I64 = (byte) 0x04;
	private static final byte TYPE_F64 = (byte) 0x07;
	private static final byte TYPE_DECIMAL64 = (byte) 0x15;

	private static byte[] packLongs(long[] vals) {
		ByteBuffer bb = ByteBuffer.allocate(vals.length * 8).order(ByteOrder.LITTLE_ENDIAN);
		for (long v : vals) {
			bb.putLong(v);
		}
		return bb.array();
	}

	private static byte[] packDoubles(double[] vals) {
		ByteBuffer bb = ByteBuffer.allocate(vals.length * 8).order(ByteOrder.LITTLE_ENDIAN);
		for (double v : vals) {
			bb.putDouble(v);
		}
		return bb.array();
	}

	/**
	 * Builds a 5-node cycle graph {@code 0 -> 1 -> 2 -> 3 -> 4 -> 0} on domain
	 * {@code "Node"} with relation {@code "NEXT"}, node attributes {@code "val"}
	 * (I64: 10..50), {@code "fval"} (F64: 10.0..50.0), and {@code "price"}
	 * (DECIMAL(10, 2): 1.00..5.00).
	 */
	private static Path buildCycleSnapshot(Path dir) throws Exception {
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			long[] vals = {10L, 20L, 30L, 40L, 50L};
			double[] fvals = {10.0, 20.0, 30.0, 40.0, 50.0};
			long[] prices = {100L, 200L, 300L, 400L, 500L}; // DECIMAL(10, 2)

			RelationSnapshot rel = new RelationSnapshot(arena, 5, 5, new int[]{0, 1, 2, 3, 4, 5},
					new int[]{1, 2, 3, 4, 0});
			GraphSnapshot raw = new GraphSnapshot(arena, Map.of("NEXT", rel));
			byte[] bytes = new DefaultSnapshotBuilder().withVersion((short) 11).withDomain(0, "Node", (byte) 0x03, 5L)
					.withDomainAttribute(0, "val", TYPE_I64, packLongs(vals))
					.withDomainAttribute(0, "fval", TYPE_F64, packDoubles(fvals))
					.withDomainAttribute(0, "price", TYPE_DECIMAL64, 1, 10, 2, packLongs(prices), null, null)
					.build(new BinarySnapshotLoader.DefaultLoadedSnapshot(0x494D5053, (short) 11, raw, Map.of(),
							Map.of(), Map.of(), Map.of()));
			Path path = dir.resolve("cycle5.imps");
			Files.write(path, bytes);
			return path;
		}
	}

	@Test
	void deepChainOfFrontierWalksAndNodeFiltersReusesFRegisters(@TempDir Path tempDir) throws Exception {
		Path path = buildCycleSnapshot(tempDir);
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(path, arena).graph();
			ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(snap);
			ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{5}, view);

			// 26 sequential walk + node-filter steps (52 F-allocations total, > 16 F regs)
			// Cycle of 5 nodes: starting at 0, 26 steps => 26 % 5 = 1.
			StringBuilder q = new StringBuilder();
			q.append("(query (param $seed (id \"Node\"))\n");
			q.append("  (let ([f (seed \"Node\" $seed)]\n");
			for (int i = 0; i < 26; i++) {
				q.append("        [f (walk :fwd \"NEXT\" f)]\n");
				q.append("        [f (node-filter f \"val\" >= 10)]\n");
			}
			q.append("       )\n");
			q.append("    (collect :frontier-ids \"out\" f)))\n");

			var cr = ImpScmCompiler.compile(q.toString(), snap, true);
			assertEquals(IMPULSE_VM_OK, ImpulseValidator.validate(cr.codeWords()).status());

			ImpulseWorkspace ws = new ImpulseWorkspace(16);
			ws.params.put(0, new ImpulseWorkspace.ParamScalar(SCALAR_U64, true, 0L));
			assertEquals(IMPULSE_VM_OK, ImpulseInterpreter.executeValidated(cr.codeWords(), bind, ws, 10000L));
			assertEquals(1, ws.outputs.get(0).length);
			assertEquals(1L, ws.outputs.get(0).i64Data[0]);
		}
	}

	@Test
	void deepChainOfScalarArithmeticAndDecimalReusesRRegisters(@TempDir Path tempDir) throws Exception {
		Path path = buildCycleSnapshot(tempDir);
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(path, arena).graph();
			ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(snap);
			ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{5}, view);

			// 28 sequential dynamic scalar i64 additions + 28 decimal additions (>16 R
			// regs)
			StringBuilder q = new StringBuilder();
			q.append("(query (param $x i64) (param $d (decimal 10 2))\n");
			q.append("  (let ([acc $x]\n");
			for (int i = 1; i <= 28; i++) {
				q.append("        [acc (+ acc ").append(i).append(")]\n");
			}
			q.append("        [dacc $d]\n");
			for (int i = 1; i <= 28; i++) {
				q.append("        [dacc (+ dacc (dec \"0.25\" 10 2))]\n");
			}
			q.append("       )\n");
			q.append("    (collect :scalar \"sum_i64\" acc)\n");
			q.append("    (collect :scalar \"sum_dec\" dacc)))\n");

			var cr = ImpScmCompiler.compile(q.toString(), snap, true);
			assertEquals(IMPULSE_VM_OK, ImpulseValidator.validate(cr.codeWords()).status());

			ImpulseWorkspace ws = new ImpulseWorkspace(16);
			ws.params.put(0, new ImpulseWorkspace.ParamScalar(SCALAR_I64, true, 100L));
			ws.params.put(1, new ImpulseWorkspace.ParamScalar(SCALAR_I64, true, 1000L)); // 10.00
			assertEquals(IMPULSE_VM_OK, ImpulseInterpreter.executeValidated(cr.codeWords(), bind, ws, 10000L));
			// 100 + (1 + 2 + ... + 28) = 100 + 406 = 506
			assertEquals(506L, ws.outputs.get(0).i64Data[0]);
			// 10.00 + 28 * 0.25 = 17.00 => 1700
			assertEquals(1700L, ws.outputs.get(1).i64Data[0]);
		}
	}

	@Test
	void deepChainOfVectorOpsReusesVRegisters(@TempDir Path tempDir) throws Exception {
		Path path = buildCycleSnapshot(tempDir);
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(path, arena).graph();
			ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(snap);
			ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{5}, view);

			// 26 sequential vector ops (> 16 V-allocations; outer V bank is V0..V7)
			StringBuilder q = new StringBuilder();
			q.append("(query\n");
			q.append("  (let ([v (load-node-attr \"Node\" \"fval\")]\n");
			for (int i = 0; i < 26; i++) {
				q.append("        [v (+ v 1.0)]\n");
			}
			q.append("        [total (reduce :sum v)])\n");
			q.append("    (collect :vec \"v_out\" v)\n");
			q.append("    (collect :scalar \"v_sum\" total)))\n");

			var cr = ImpScmCompiler.compile(q.toString(), snap, true);
			assertEquals(IMPULSE_VM_OK, ImpulseValidator.validate(cr.codeWords()).status());

			ImpulseWorkspace ws = new ImpulseWorkspace(16);
			assertEquals(IMPULSE_VM_OK, ImpulseInterpreter.executeValidated(cr.codeWords(), bind, ws, 10000L));
			// Original fvals: [10, 20, 30, 40, 50] + 26 = [36, 46, 56, 66, 76], sum = 280.0
			assertEquals(5, ws.outputs.get(0).length);
			assertEquals(36.0, ws.outputs.get(0).f64Data[0], 1e-9);
			assertEquals(76.0, ws.outputs.get(0).f64Data[4], 1e-9);
			assertEquals(280.0, ws.outputs.get(1).f64Data[0], 1e-9);
		}
	}

	@Test
	void outerScopeBindingsSurviveShadowingAndInnerTempStormAcrossAllBanks(@TempDir Path tempDir) throws Exception {
		Path path = buildCycleSnapshot(tempDir);
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(path, arena).graph();
			ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(snap);
			ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{5}, view);

			// Outer xR (R), xF (F), xV (V) are used BEFORE and AFTER an inner let that
			// shadows all three names and allocates 20+ temps in every bank.
			StringBuilder q = new StringBuilder();
			q.append("(query (param $seed (id \"Node\")) (param $base i64)\n");
			q.append("  (let ([xR (+ $base 7)]\n");
			q.append("        [xF (seed \"Node\" $seed)]\n");
			q.append("        [xV (load-node-attr \"Node\" \"fval\")])\n");
			q.append("    (collect :scalar \"r_before\" xR)\n");
			q.append("    (collect :frontier-ids \"f_before\" xF)\n");
			q.append("    (collect :scalar \"v_before\" (reduce :sum xV))\n");
			q.append("    (let ([xR (+ $base 999)]\n");
			for (int i = 0; i < 20; i++) {
				q.append("          [xR (+ xR 1)]\n");
			}
			q.append("          [xF (walk :fwd \"NEXT\" xF)]\n");
			for (int i = 0; i < 20; i++) {
				q.append("          [xF (walk :fwd \"NEXT\" xF)]\n");
			}
			q.append("          [xV (+ xV 100.0)]\n");
			for (int i = 0; i < 20; i++) {
				q.append("          [xV (+ xV 1.0)]\n");
			}
			q.append("         )\n");
			q.append("      (collect :scalar \"r_inner\" xR)\n");
			q.append("      (collect :frontier-ids \"f_inner\" xF)\n");
			q.append("      (collect :scalar \"v_inner\" (reduce :sum xV)))\n");
			q.append("    (collect :scalar \"r_after\" xR)\n");
			q.append("    (collect :frontier-ids \"f_after\" xF)\n");
			q.append("    (collect :scalar \"v_after\" (reduce :sum xV))))\n");

			var cr = ImpScmCompiler.compile(q.toString(), snap, true);
			assertEquals(IMPULSE_VM_OK, ImpulseValidator.validate(cr.codeWords()).status());

			ImpulseWorkspace ws = new ImpulseWorkspace(16);
			ws.params.put(0, new ImpulseWorkspace.ParamScalar(SCALAR_U64, true, 2L));
			ws.params.put(1, new ImpulseWorkspace.ParamScalar(SCALAR_I64, true, 35L));
			assertEquals(IMPULSE_VM_OK, ImpulseInterpreter.executeValidated(cr.codeWords(), bind, ws, 10000L));

			// Before inner scope: xR=42, xF={2}, sum(xV)=150.0
			assertEquals(42L, ws.outputs.get(0).i64Data[0]);
			assertEquals(1, ws.outputs.get(1).length);
			assertEquals(2L, ws.outputs.get(1).i64Data[0]);
			assertEquals(150.0, ws.outputs.get(2).f64Data[0], 1e-9);

			// Inner shadowed scope: xR=35+999+20=1054, xF=(2+21)%5=3, sum(xV)=150+5*120=750
			assertEquals(1054L, ws.outputs.get(3).i64Data[0]);
			assertEquals(1, ws.outputs.get(4).length);
			assertEquals(3L, ws.outputs.get(4).i64Data[0]);
			assertEquals(750.0, ws.outputs.get(5).f64Data[0], 1e-9);

			// After inner scope: outer bindings MUST be untouched!
			assertEquals(42L, ws.outputs.get(6).i64Data[0]);
			assertEquals(1, ws.outputs.get(7).length);
			assertEquals(2L, ws.outputs.get(7).i64Data[0]);
			assertEquals(150.0, ws.outputs.get(8).f64Data[0], 1e-9);
		}
	}

	@Test
	void morselEdgeStreamWithPreAndPostTempChainsPreservesCapturedValuesAndValidates(@TempDir Path tempDir)
			throws Exception {
		Path path = buildCycleSnapshot(tempDir);
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(path, arena).graph();
			ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(snap);
			ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{5}, view);

			// 20 pre-morsel temps across R/F -> edge-stream with outer captured threshold
			// and outer vector/frontier sinks -> 20 post-morsel temps across R/F.
			StringBuilder q = new StringBuilder();
			q.append("(query (param $minVal i64)\n");
			q.append("  (let ([thresh (+ $minVal 0)]\n");
			q.append("        [preR 1]\n");
			for (int i = 0; i < 20; i++) {
				q.append("        [preR (+ preR 1)]\n");
			}
			q.append("        [preF (domain-all \"Node\")]\n");
			for (int i = 0; i < 20; i++) {
				q.append("        [preF (walk :fwd \"NEXT\" preF)]\n");
			}
			q.append("        [acc (vec-fill \"Node\" (decimal 10 2) (dec \"0.00\" 10 2))]\n");
			q.append("        [outF (empty-frontier \"Node\")]\n");
			q.append("        [done (edge-stream :fwd \"NEXT\" preF\n");
			q.append("                (lambda (src tgt e)\n");
			q.append("                  (where (>= (attr src \"val\") thresh))\n");
			q.append("                  (scatter-add acc tgt (attr src \"price\"))\n");
			q.append("                  (yield-frontier outF tgt)))]\n");
			q.append("        [postF outF]\n");
			for (int i = 0; i < 20; i++) {
				q.append("        [postF (walk :fwd \"NEXT\" postF)]\n");
			}
			q.append("        [postR preR]\n");
			for (int i = 0; i < 20; i++) {
				q.append("        [postR (+ postR 1)]\n");
			}
			q.append("       )\n");
			q.append("    (collect :vec \"acc\" acc)\n");
			q.append("    (collect :frontier-ids \"yielded\" outF)\n");
			q.append("    (collect :frontier-ids \"post_walk\" postF)\n");
			q.append("    (collect :scalar \"post_r\" postR)))\n");

			var cr = ImpScmCompiler.compile(q.toString(), snap, true);
			assertEquals(IMPULSE_VM_OK, ImpulseValidator.validate(cr.codeWords()).status());

			ImpulseWorkspace ws = new ImpulseWorkspace(16);
			// src nodes with val >= 30: node 2 (price=300 -> tgt 3), node 3 (price=400 ->
			// tgt 4), node 4 (price=500 -> tgt 0)
			ws.params.put(0, new ImpulseWorkspace.ParamScalar(SCALAR_I64, true, 30L));
			assertEquals(IMPULSE_VM_OK, ImpulseInterpreter.executeValidated(cr.codeWords(), bind, ws, 10000L));

			// acc[0]=500, acc[1]=0, acc[2]=0, acc[3]=300, acc[4]=400
			assertEquals(500L, ws.outputs.get(0).i64Data[0]);
			assertEquals(0L, ws.outputs.get(0).i64Data[1]);
			assertEquals(0L, ws.outputs.get(0).i64Data[2]);
			assertEquals(300L, ws.outputs.get(0).i64Data[3]);
			assertEquals(400L, ws.outputs.get(0).i64Data[4]);

			// yielded frontier: {0, 3, 4}
			assertEquals(3, ws.outputs.get(1).length);
			assertEquals(0L, ws.outputs.get(1).i64Data[0]);
			assertEquals(3L, ws.outputs.get(1).i64Data[1]);
			assertEquals(4L, ws.outputs.get(1).i64Data[2]);

			// post_walk: 20 steps on a 5-cycle returns to the same set {0, 3, 4}
			assertEquals(3, ws.outputs.get(2).length);
			assertEquals(0L, ws.outputs.get(2).i64Data[0]);
			assertEquals(3L, ws.outputs.get(2).i64Data[1]);
			assertEquals(4L, ws.outputs.get(2).i64Data[2]);

			// post_r = 1 + 20 + 20 = 41
			assertEquals(41L, ws.outputs.get(3).i64Data[0]);
		}
	}

	@Test
	void trueSimultaneousExhaustionStillThrowsCleanlyAcrossAllBanks(@TempDir Path tempDir) throws Exception {
		Path path = buildCycleSnapshot(tempDir);
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(path, arena).graph();

			// 33 simultaneously live R bindings (> 16 R-regs + 16 spill slots) ->
			// REGISTER_EXHAUSTION: R0..R15
			StringBuilder qR = new StringBuilder("(query (let (");
			for (int i = 0; i < 33; i++) {
				qR.append("[r").append(i).append(" ").append(i + 1).append("] ");
			}
			qR.append(") ");
			for (int i = 0; i < 33; i++) {
				qR.append("(collect :scalar \"o").append(i).append("\" r").append(i).append(") ");
			}
			qR.append("))");
			IllegalStateException exR = assertThrows(IllegalStateException.class,
					() -> ImpScmCompiler.compile(qR.toString(), snap, true));
			assertTrue(exR.getMessage().startsWith("REGISTER_EXHAUSTION"), exR.getMessage());

			// 33 simultaneously live F bindings (> 16 F-regs + 16 spill slots) ->
			// REGISTER_EXHAUSTION: F0..F15
			StringBuilder qF = new StringBuilder("(query (let (");
			for (int i = 0; i < 33; i++) {
				qF.append("[f").append(i).append(" (domain-all \"Node\")] ");
			}
			qF.append(") ");
			for (int i = 0; i < 33; i++) {
				qF.append("(collect :frontier-ids \"o").append(i).append("\" f").append(i).append(") ");
			}
			qF.append("))");
			IllegalStateException exF = assertThrows(IllegalStateException.class,
					() -> ImpScmCompiler.compile(qF.toString(), snap, true));
			assertTrue(exF.getMessage().startsWith("REGISTER_EXHAUSTION"), exF.getMessage());

			// 33 simultaneously live V bindings (> 16 V-regs + 16 spill slots) ->
			// REGISTER_EXHAUSTION: V0..V15
			StringBuilder qV = new StringBuilder("(query (let (");
			for (int i = 0; i < 33; i++) {
				qV.append("[v").append(i).append(" (load-node-attr \"Node\" \"val\")] ");
			}
			qV.append(") ");
			for (int i = 0; i < 33; i++) {
				qV.append("(collect :vec \"o").append(i).append("\" v").append(i).append(") ");
			}
			qV.append("))");
			IllegalStateException exV = assertThrows(IllegalStateException.class,
					() -> ImpScmCompiler.compile(qV.toString(), snap, true));
			assertTrue(exV.getMessage().startsWith("REGISTER_EXHAUSTION"), exV.getMessage());
		}
	}

	@Test
	void edgeStreamWithMultipleWhereClausesPreservesOuterF0ToF15ViaSpillReload(@TempDir Path tempDir) throws Exception {
		Path path = buildCycleSnapshot(tempDir);
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(path, arena).graph();
			ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(snap);
			ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{5}, view);

			// 1. All 8 outer F0..F7 occupied across an edge-stream with two where clauses
			// and yield-frontier into F0: dynamically allocates morsel-private F9/F10 and
			// preserves every outer F0..F7 untouched.
			StringBuilder qOk = new StringBuilder();
			qOk.append("(query (param $lo i64) (param $hi i64)\n");
			qOk.append("  (let ([outF (empty-frontier \"Node\")]\n"); // F0
			qOk.append("        [srcF (domain-all \"Node\")]\n"); // F1
			for (int i = 2; i <= 7; i++) {
				qOk.append("        [f").append(i).append(" (seed \"Node\" ").append(i % 5).append(")]\n");
			}
			qOk.append("        [done (edge-stream :fwd \"NEXT\" srcF\n");
			qOk.append("                (lambda (src tgt e)\n");
			qOk.append("                  (where (>= (attr src \"val\") $lo))\n");
			qOk.append("                  (where (<= (attr src \"val\") $hi))\n");
			qOk.append("                  (yield-frontier outF tgt)))])\n");
			qOk.append("    (collect :frontier-ids \"yielded\" outF)\n");
			for (int i = 2; i <= 7; i++) {
				qOk.append("    (collect :frontier-ids \"f").append(i).append("\" f").append(i).append(")\n");
			}
			qOk.append("    (collect :frontier-ids \"src\" srcF)))\n");

			var cr = ImpScmCompiler.compile(qOk.toString(), snap, true);
			assertEquals(IMPULSE_VM_OK, ImpulseValidator.validate(cr.codeWords()).status());

			ImpulseWorkspace ws = new ImpulseWorkspace(16);
			// src nodes with 20 <= val <= 40: nodes 1, 2, 3 -> targets 2, 3, 4
			ws.params.put(0, new ImpulseWorkspace.ParamScalar(SCALAR_I64, true, 20L));
			ws.params.put(1, new ImpulseWorkspace.ParamScalar(SCALAR_I64, true, 40L));
			assertEquals(IMPULSE_VM_OK, ImpulseInterpreter.executeValidated(cr.codeWords(), bind, ws, 10000L));

			assertEquals(3, ws.outputs.get(0).length);
			assertEquals(2L, ws.outputs.get(0).i64Data[0]);
			assertEquals(3L, ws.outputs.get(0).i64Data[1]);
			assertEquals(4L, ws.outputs.get(0).i64Data[2]);
			// F7 = {2} (7 % 5) survives untouched
			assertEquals(1, ws.outputs.get(6).length);
			assertEquals(2L, ws.outputs.get(6).i64Data[0]);

			// 2. Live outer frontiers in F8..F15 across edge-stream with multiple where
			// clauses MUST be preserved via OP_SPILL before OP_WALK_MORSEL and OP_RELOAD
			// after OP_MORSEL_END.
			StringBuilder qSpill = new StringBuilder();
			qSpill.append("(query (param $lo i64) (param $hi i64)\n");
			qSpill.append("  (let ([outF (empty-frontier \"Node\")]\n");
			qSpill.append("        [srcF (domain-all \"Node\")]\n");
			for (int i = 2; i <= 15; i++) {
				qSpill.append("        [f").append(i).append(" (seed \"Node\" ").append(i % 5).append(")]\n");
			}
			qSpill.append("        [done (edge-stream :fwd \"NEXT\" srcF\n");
			qSpill.append("                (lambda (src tgt e)\n");
			qSpill.append("                  (where (>= (attr src \"val\") $lo))\n");
			qSpill.append("                  (where (<= (attr src \"val\") $hi))\n");
			qSpill.append("                  (yield-frontier outF tgt)))])\n");
			qSpill.append("    (collect :frontier-ids \"yielded\" outF)\n");
			for (int i = 2; i <= 15; i++) {
				qSpill.append("    (collect :frontier-ids \"f").append(i).append("\" f").append(i).append(")\n");
			}
			qSpill.append("    (collect :frontier-ids \"src\" srcF)))\n");

			var crSpill = ImpScmCompiler.compile(qSpill.toString(), snap, true);
			assertEquals(IMPULSE_VM_OK, ImpulseValidator.validate(crSpill.codeWords()).status());

			ImpulseWorkspace wsSpill = new ImpulseWorkspace(16);
			wsSpill.params.put(0, new ImpulseWorkspace.ParamScalar(SCALAR_I64, true, 20L));
			wsSpill.params.put(1, new ImpulseWorkspace.ParamScalar(SCALAR_I64, true, 40L));
			assertEquals(IMPULSE_VM_OK,
					ImpulseInterpreter.executeValidated(crSpill.codeWords(), bind, wsSpill, 10000L));

			assertEquals(3, wsSpill.outputs.get(0).length);
			assertEquals(2L, wsSpill.outputs.get(0).i64Data[0]);
			assertEquals(3L, wsSpill.outputs.get(0).i64Data[1]);
			assertEquals(4L, wsSpill.outputs.get(0).i64Data[2]);
			for (int i = 2; i <= 15; i++) {
				int outIdx = i - 1;
				assertEquals(1, wsSpill.outputs.get(outIdx).length, "f" + i);
				assertEquals((long) (i % 5), wsSpill.outputs.get(outIdx).i64Data[0], "f" + i);
			}
			assertEquals(5, wsSpill.outputs.get(15).length);
		}
	}

	@Test
	void eagerDeadLocalPruningAllowsDistinctLetBindingsBeyondBankSize(@TempDir Path tempDir) throws Exception {
		Path path = buildCycleSnapshot(tempDir);
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(path, arena).graph();
			ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(snap);
			ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{5}, view);

			// 22 distinct (non-rebound) let frontier bindings in one let block.
			// Without eager dead-local pruning, F0..F15 would exhaust at step 17.
			StringBuilder q = new StringBuilder();
			q.append("(query (param $seed (id \"Node\"))\n");
			q.append("  (let ([f0 (seed \"Node\" $seed)]\n");
			for (int i = 1; i <= 22; i++) {
				q.append("        [f").append(i).append(" (walk :fwd \"NEXT\" f").append(i - 1).append(")]\n");
			}
			q.append("       )\n");
			q.append("    (collect :frontier-ids \"out\" f22)))\n");

			var cr = ImpScmCompiler.compile(q.toString(), snap, true);
			assertEquals(IMPULSE_VM_OK, ImpulseValidator.validate(cr.codeWords()).status());

			ImpulseWorkspace ws = new ImpulseWorkspace(16);
			ws.params.put(0, new ImpulseWorkspace.ParamScalar(SCALAR_U64, true, 0L));
			assertEquals(IMPULSE_VM_OK, ImpulseInterpreter.executeValidated(cr.codeWords(), bind, ws, 10000L));
			// 22 % 5 = 2
			assertEquals(1, ws.outputs.get(0).length);
			assertEquals(2L, ws.outputs.get(0).i64Data[0]);
		}
	}

	@Test
	void yieldFrontierAboveF7ThrowsRegisterExhaustionCleanly(@TempDir Path tempDir) throws Exception {
		Path path = buildCycleSnapshot(tempDir);
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(path, arena).graph();

			// Occupy F0..F7 so outF lands in F8 -> OP_MORSEL_COMMIT requires dst < 8
			StringBuilder q = new StringBuilder();
			q.append("(query\n");
			q.append("  (let ([srcF (domain-all \"Node\")]\n"); // F0
			for (int i = 1; i <= 7; i++) {
				q.append("        [k").append(i).append(" (seed \"Node\" ").append(i % 5).append(")]\n");
			}
			q.append("        [outF (empty-frontier \"Node\")]\n"); // F8
			q.append("        [done (edge-stream :fwd \"NEXT\" srcF\n");
			q.append("                (lambda (src tgt e)\n");
			q.append("                  (yield-frontier outF tgt)))])\n");
			for (int i = 1; i <= 7; i++) {
				q.append("    (collect :frontier-ids \"k").append(i).append("\" k").append(i).append(")\n");
			}
			q.append("    (collect :frontier-ids \"out\" outF)))\n");

			IllegalStateException ex = assertThrows(IllegalStateException.class,
					() -> ImpScmCompiler.compile(q.toString(), snap, true));
			assertTrue(ex.getMessage().startsWith("REGISTER_EXHAUSTION"), ex.getMessage());
		}
	}

	@Test
	void lazyLoadParamSupports256VectorParams(@TempDir Path tempDir) throws Exception {
		Path path = buildCycleSnapshot(tempDir);
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(path, arena).graph();
			ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(snap);
			ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{5}, view);

			final int kNumParams = 256;
			StringBuilder q = new StringBuilder();
			q.append("(query\n");
			for (int i = 0; i < kNumParams; i++) {
				q.append("  (param $p").append(i).append(" (vec \"Node\" f64))\n");
			}
			q.append("  (let ([acc $p0]\n");
			for (int i = 1; i < kNumParams; i++) {
				q.append("        [acc (+ acc $p").append(i).append(")]\n");
			}
			q.append("       )\n");
			q.append("    (collect :vec \"sum256\" acc)))\n");

			var cr = ImpScmCompiler.compile(q.toString(), snap, true);
			assertEquals(IMPULSE_VM_OK, ImpulseValidator.validate(cr.codeWords()).status());

			ImpulseWorkspace ws = new ImpulseWorkspace(16);
			double[] expected = new double[5];
			for (int i = 0; i < kNumParams; i++) {
				double[] vals = new double[5];
				for (int u = 0; u < 5; u++) {
					vals[u] = (i + 1) * 100.0 + u;
					expected[u] += vals[u];
				}
				ws.params.put(i, new ImpulseWorkspace.ParamVec(
						org.impulsegraph.vm.ImpulseVector.ofF64(vals, null)));
			}
			assertEquals(IMPULSE_VM_OK, ImpulseInterpreter.executeValidated(cr.codeWords(), bind, ws, 100000L));
			assertEquals(5, ws.outputs.get(0).length);
			for (int u = 0; u < 5; u++) {
				assertEquals(expected[u], ws.outputs.get(0).f64Data[u], 1e-6);
			}

			// Unoptimized (register reuse off) >16 vector params still fails cleanly with REGISTER_EXHAUSTION
			StringBuilder qNoOpt = new StringBuilder("(query ");
			for (int i = 0; i < 20; i++) {
				qNoOpt.append("(param $p").append(i).append(" (vec \"Node\" f64)) ");
			}
			qNoOpt.append("(collect :vec \"o\" $p0))");
			IllegalStateException ex = assertThrows(IllegalStateException.class,
					() -> ImpScmCompiler.compile(qNoOpt.toString(), snap, false));
			assertTrue(ex.getMessage().startsWith("REGISTER_EXHAUSTION"), ex.getMessage());
		}
	}
}
