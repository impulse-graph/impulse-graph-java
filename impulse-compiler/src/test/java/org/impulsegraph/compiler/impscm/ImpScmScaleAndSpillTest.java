package org.impulsegraph.compiler.impscm;

import org.impulsegraph.storage.csr.BinarySnapshotLoader;
import org.impulsegraph.storage.csr.DefaultSnapshotBuilder;
import org.impulsegraph.storage.csr.GraphSnapshot;
import org.impulsegraph.storage.csr.RelationSnapshot;
import org.impulsegraph.vm.ImpulseInterpreter;
import org.impulsegraph.vm.ImpulseMemoryPlanner;
import org.impulsegraph.vm.ImpulseSnapshotAdapter;
import org.impulsegraph.vm.ImpulseSnapshotView;
import org.impulsegraph.vm.ImpulseValidator;
import org.impulsegraph.vm.ImpulseWorkspace;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import org.impulsegraph.api.memory.OffHeapArena;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.impulsegraph.vm.ImpulseIsaTables.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * TDD scale and register-spilling suite mirroring the C++ 10..1000 stress
 * harness: - N=1000 flat walk chains, vector chains, scalar constant chains -
 * N=1000 tail-position nested-let shadowing depth - Up to 30 simultaneously
 * live frontiers (F0..F15 + 16 spill slots) - Up to 30 simultaneously live
 * vectors (V0..V15 + 16 spill slots) - Exact ImpulseMemoryPlanner accounting
 * for OP_SPILL slots and code bytes
 */
class ImpScmScaleAndSpillTest {

	private static Path buildCycleSnapshot(Path dir, int n) throws Exception {
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			int[] rowOff = new int[n + 1];
			int[] colTgt = new int[n];
			for (int i = 0; i < n; i++) {
				rowOff[i] = i;
				colTgt[i] = (i + 1) % n;
			}
			rowOff[n] = n;
			RelationSnapshot rel = new RelationSnapshot(arena, n, n, rowOff, colTgt);
			GraphSnapshot raw = new GraphSnapshot(arena, Map.of("NEXT", rel));
			byte[] bytes = new DefaultSnapshotBuilder().withVersion((short) 11).withDomain(0, "Node", (byte) 0x03, n)
					.build(new BinarySnapshotLoader.DefaultLoadedSnapshot(0x494D5053, (short) 11, raw, Map.of(),
							Map.of(), Map.of(), Map.of()));
			Path path = dir.resolve("cycle_" + n + ".imps");
			Files.write(path, bytes);
			return path;
		}
	}

	@Test
	void flatLetWalks_N1000(@TempDir Path tempDir) throws Exception {
		Path path = buildCycleSnapshot(tempDir, 5);
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(path, arena).graph();
			ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(snap);
			ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{5}, view);

			int n = 1000;
			StringBuilder q = new StringBuilder();
			q.append("(query (let ([f0 (seed \"Node\" 0)]\n");
			for (int i = 1; i < n; i++) {
				q.append("             [f").append(i).append(" (walk :fwd \"NEXT\" f").append(i - 1).append(")]\n");
			}
			q.append("            ) (collect :frontier-ids \"out\" f").append(n - 1).append(")))\n");

			var cr = ImpScmCompiler.compile(q.toString(), snap, true);
			assertEquals(IMPULSE_VM_OK, ImpulseValidator.validate(cr.codeWords()).status());

			ImpulseWorkspace ws = new ImpulseWorkspace(16);
			assertEquals(IMPULSE_VM_OK, ImpulseInterpreter.executeValidated(cr.codeWords(), bind, ws, 100_000L));
			assertEquals(1, ws.outputs.get(0).length);
			// 999 steps on 5-cycle starting at 0 => 999 % 5 = 4
			assertEquals(4L, ws.outputs.get(0).i64Data[0]);
		}
	}

	@Test
	void flatVecChain_N1000(@TempDir Path tempDir) throws Exception {
		Path path = buildCycleSnapshot(tempDir, 5);
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(path, arena).graph();
			ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(snap);
			ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{5}, view);

			int n = 1000;
			StringBuilder q = new StringBuilder();
			q.append("(query (param $x f64)\n  (let ([v0 (vec-fill \"Node\" f64 $x)]\n");
			for (int i = 1; i <= n; i++) {
				q.append("        [v").append(i).append(" (+ v").append(i - 1).append(" 1.0)]\n");
			}
			q.append("       ) (collect :scalar \"sum\" (reduce :sum v").append(n).append("))))\n");

			var cr = ImpScmCompiler.compile(q.toString(), snap, true);
			assertEquals(IMPULSE_VM_OK, ImpulseValidator.validate(cr.codeWords()).status());

			ImpulseWorkspace ws = new ImpulseWorkspace(16);
			ws.params.put(0, new ImpulseWorkspace.ParamScalar(SCALAR_F64, true, Double.doubleToRawLongBits(1.5)));
			assertEquals(IMPULSE_VM_OK, ImpulseInterpreter.executeValidated(cr.codeWords(), bind, ws, 100_000L));
			// 5 nodes * (1.5 + 1000.0) = 5007.5
			assertEquals(5007.5, ws.outputs.get(0).f64Data[0], 1e-6);
		}
	}

	@Test
	void flatScalarConsts_N1000(@TempDir Path tempDir) throws Exception {
		Path path = buildCycleSnapshot(tempDir, 5);
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(path, arena).graph();
			ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(snap);
			ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{5}, view);

			int n = 1000;
			StringBuilder q = new StringBuilder();
			q.append("(query (param $x f64)\n  (let ([s0 $x]\n");
			double expected = 1.5;
			for (int i = 1; i <= n; i++) {
				double val = 1.0 + i * 0.001;
				expected += val;
				q.append("        [s").append(i).append(" (+ s").append(i - 1).append(" ").append(val).append(")]\n");
			}
			q.append("       ) (collect :scalar \"sum\" s").append(n).append(")))\n");

			var cr = ImpScmCompiler.compile(q.toString(), snap, true);
			assertEquals(IMPULSE_VM_OK, ImpulseValidator.validate(cr.codeWords()).status());

			ImpulseWorkspace ws = new ImpulseWorkspace(16);
			ws.params.put(0, new ImpulseWorkspace.ParamScalar(SCALAR_F64, true, Double.doubleToRawLongBits(1.5)));
			assertEquals(IMPULSE_VM_OK, ImpulseInterpreter.executeValidated(cr.codeWords(), bind, ws, 100_000L));
			assertEquals(expected, ws.outputs.get(0).f64Data[0], 1e-6);
		}
	}

	@Test
	void nestedLetDepth_N1000(@TempDir Path tempDir) throws Exception {
		Path path = buildCycleSnapshot(tempDir, 5);
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(path, arena).graph();
			ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(snap);
			ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{5}, view);

			int n = 1000;
			StringBuilder q = new StringBuilder();
			q.append("(query\n  (let ([acc (seed \"Node\" 0)])\n");
			for (int i = 0; i < n; i++) {
				q.append("    (let ([acc (walk :fwd \"NEXT\" acc)])\n");
			}
			q.append("      (collect :frontier-ids \"out\" acc)\n");
			q.append(")".repeat(n + 2)).append("\n");

			var cr = ImpScmCompiler.compile(q.toString(), snap, true);
			assertEquals(IMPULSE_VM_OK, ImpulseValidator.validate(cr.codeWords()).status());

			ImpulseWorkspace ws = new ImpulseWorkspace(16);
			assertEquals(IMPULSE_VM_OK, ImpulseInterpreter.executeValidated(cr.codeWords(), bind, ws, 100_000L));
			assertEquals(1, ws.outputs.get(0).length);
			// 1000 steps on 5-cycle starting at 0 => 1000 % 5 = 0
			assertEquals(0L, ws.outputs.get(0).i64Data[0]);
		}
	}

	@Test
	void liveFrontiers_N30_spillsAndExecutes(@TempDir Path tempDir) throws Exception {
		Path path = buildCycleSnapshot(tempDir, 64);
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(path, arena).graph();
			ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(snap);
			ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{64}, view);

			int n = 30;
			StringBuilder q = new StringBuilder();
			q.append("(query\n  (let (");
			for (int i = 0; i < n; i++) {
				q.append("[f").append(i).append(" (seed \"Node\" ").append(i).append(")]\n        ");
			}
			q.append(")\n    (collect :scalar \"card\" (cardinality ");
			String expr = "f0";
			for (int i = 1; i < n; i++) {
				expr = "(set-union " + expr + " f" + i + ")";
			}
			q.append(expr).append("))))\n");

			var cr = ImpScmCompiler.compile(q.toString(), snap, true);
			assertEquals(IMPULSE_VM_OK, ImpulseValidator.validate(cr.codeWords()).status());

			ImpulseWorkspace ws = new ImpulseWorkspace(16);
			assertEquals(IMPULSE_VM_OK, ImpulseInterpreter.executeValidated(cr.codeWords(), bind, ws, 100_000L));
			assertEquals(30L, ws.outputs.get(0).i64Data[0]);
		}
	}

	@Test
	void liveVectors_N30_unlocksV8ToV15AndSpills(@TempDir Path tempDir) throws Exception {
		Path path = buildCycleSnapshot(tempDir, 5);
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(path, arena).graph();
			ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(snap);
			ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{5}, view);

			int n = 30;
			StringBuilder q = new StringBuilder();
			q.append("(query (param $x f64)\n  (let (");
			double perNode = 0.0;
			for (int i = 0; i < n; i++) {
				double c = (double) i;
				perNode += (1.5 + c);
				q.append("[v").append(i).append(" (vec-fill \"Node\" f64 (+ $x ").append(c).append("))]\n        ");
			}
			q.append(")\n    (collect :scalar \"sum\" (reduce :sum ");
			String expr = "v0";
			for (int i = 1; i < n; i++) {
				expr = "(+ " + expr + " v" + i + ")";
			}
			q.append(expr).append("))))\n");

			var cr = ImpScmCompiler.compile(q.toString(), snap, true);
			assertEquals(IMPULSE_VM_OK, ImpulseValidator.validate(cr.codeWords()).status());

			ImpulseWorkspace ws = new ImpulseWorkspace(16);
			ws.params.put(0, new ImpulseWorkspace.ParamScalar(SCALAR_F64, true, Double.doubleToRawLongBits(1.5)));
			assertEquals(IMPULSE_VM_OK, ImpulseInterpreter.executeValidated(cr.codeWords(), bind, ws, 100_000L));
			assertEquals(5.0 * perNode, ws.outputs.get(0).f64Data[0], 1e-6);
		}
	}

	@Test
	void memoryPlanner_accountsForSpillSlotsAndCodeBytes(@TempDir Path tempDir) throws Exception {
		Path path = buildCycleSnapshot(tempDir, 64);
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(path, arena).graph();
			ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(snap);

			long[] smallNoSpill = new long[]{0L}; // OP_HALT
			long[] withSpill = new long[]{(long) OP_SPILL | (2L << 8) | (15L << 32), // OP_SPILL.v slot=15
					0L};
			long[] largeCode = new long[10_000]; // 80 KB of code words

			var pSmall = ImpulseMemoryPlanner.plan(smallNoSpill, view);
			var pSpill = ImpulseMemoryPlanner.plan(withSpill, view);
			var pLarge = ImpulseMemoryPlanner.plan(largeCode, view);

			assertTrue(pSpill.scratchBytes() > pSmall.scratchBytes(),
					"Expected spill slots to increase planned scratchBytes");
			assertTrue(pLarge.scratchBytes() - pSmall.scratchBytes() >= 10_000L * 8L - 128L,
					"Expected large program code bytes to be reflected in planned scratchBytes");
		}
	}

	@Test
	void nestedNonTailLet_spillsAndReloadsOuterVarsCorrectly(@TempDir Path tempDir) throws Exception {
		Path path = buildCycleSnapshot(tempDir, 5);
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(path, arena).graph();
			ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(snap);
			ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{5}, view);

			// Outer let binds 10 live scalars (o0..o9) that are ALL used AFTER a nested
			// non-tail let that binds 12 inner scalars (i0..i11), forcing spilling of outer
			// vars inside the nested non-tail let AND reloading an outer var (o0) inside
			// the nested non-tail let, then summing all outer vars + inner result after
			// exiting the nested let.
			StringBuilder q = new StringBuilder();
			q.append("(query (param $x f64)\n  (let (");
			double expected = 0.0;
			for (int i = 0; i < 10; i++) {
				double c = 10.0 + i;
				q.append("[o").append(i).append(" (+ $x ").append(c).append(")]\n        ");
				expected += (1.5 + c);
			}
			// Nested non-tail let binding innerRes:
			q.append("[innerRes (let (");
			double innerSum = 0.0;
			for (int j = 0; j < 12; j++) {
				double c = 100.0 + j;
				q.append("[i").append(j).append(" (+ $x ").append(c).append(")]\n                        ");
				innerSum += (1.5 + c);
			}
			// Reload outer o0 inside the nested non-tail let and combine with all i0..i11
			String innerExpr = "o0";
			innerSum += (1.5 + 10.0);
			for (int j = 0; j < 12; j++) {
				innerExpr = "(+ " + innerExpr + " i" + j + ")";
			}
			q.append(")\n                    ").append(innerExpr).append(")]\n       )\n");
			expected += innerSum;
			// After exiting nested non-tail let, use ALL outer vars o0..o9 + innerRes
			String outerExpr = "innerRes";
			for (int i = 0; i < 10; i++) {
				outerExpr = "(+ " + outerExpr + " o" + i + ")";
			}
			q.append("    (collect :scalar \"total\" ").append(outerExpr).append(")))\n");

			var cr = ImpScmCompiler.compile(q.toString(), snap, true);
			assertEquals(IMPULSE_VM_OK, ImpulseValidator.validate(cr.codeWords()).status());

			ImpulseWorkspace ws = new ImpulseWorkspace(16);
			ws.params.put(0, new ImpulseWorkspace.ParamScalar(SCALAR_F64, true, Double.doubleToRawLongBits(1.5)));
			assertEquals(IMPULSE_VM_OK, ImpulseInterpreter.executeValidated(cr.codeWords(), bind, ws, 100_000L));
			assertEquals(expected, ws.outputs.get(0).f64Data[0], 1e-6);
		}
	}
}
