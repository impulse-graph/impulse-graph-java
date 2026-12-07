package org.impulsegraph.compiler.harness;

import org.impulsegraph.api.memory.OffHeapArena;
import org.impulsegraph.api.memory.OffHeapSlice;
import org.impulsegraph.compiler.impscm.ImpScmCompiler;
import org.impulsegraph.compiler.spi.DefaultImpulseQueryCompiler;
import org.impulsegraph.storage.csr.BinarySnapshotLoader;
import org.impulsegraph.storage.csr.DefaultSnapshotBuilder;
import org.impulsegraph.storage.csr.GraphSnapshot;
import org.impulsegraph.storage.csr.RelationSnapshot;
import org.impulsegraph.vm.*;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end Power Grid Stability and Transmission Analysis queries lowering
 * CEL expressions with {@code @param} references via
 * {@link DefaultImpulseQueryCompiler#lowerCelExpr} into v0.11 ImpScheme
 * bytecode and executing on {@link ImpulseInterpreter}.
 */
public class PowergridCelQueryShowcaseTest {

	private static final byte TYPE_I64 = (byte) 0x04;
	private static final byte TYPE_F64 = (byte) 0x07;

	private static byte[] packDoubles(double... vals) {
		ByteBuffer bb = ByteBuffer.allocate(vals.length * Double.BYTES).order(ByteOrder.LITTLE_ENDIAN);
		for (double v : vals) {
			bb.putDouble(v);
		}
		return bb.array();
	}

	private static GraphSnapshot buildPowergridSnapshot(OffHeapArena arena, Path tempDir) throws Exception {
		// 4 buses: vm = [0.92, 1.00, 1.08, 1.02]
		// 3 branches: 0->1 (status=1, mva=300.0, x_pu=0.10),
		// 1->2 (status=0, mva=400.0, x_pu=0.05),
		// 2->3 (status=1, mva=150.0, x_pu=0.20)
		int n = 4;
		int e = 3;
		int[] rowOff = {0, 1, 2, 3, 3};
		int[] colTgt = {1, 2, 3};
		long[] statuses = {1L, 0L, 1L};
		double[] mvaFlows = {300.0, 400.0, 150.0};
		double[] xPus = {0.10, 0.05, 0.20};

		OffHeapSlice rowSeg = arena.allocate((long) rowOff.length * Integer.BYTES, Integer.BYTES);
		for (int i = 0; i < rowOff.length; i++) {
			rowSeg.setIntAtIndexLE(i, rowOff[i]);
		}
		OffHeapSlice colSeg = arena.allocate((long) colTgt.length * Integer.BYTES, Integer.BYTES);
		for (int i = 0; i < colTgt.length; i++) {
			colSeg.setIntAtIndexLE(i, colTgt[i]);
		}
		OffHeapSlice statusSeg = arena.allocate((long) e * Long.BYTES, Long.BYTES);
		OffHeapSlice mvaSeg = arena.allocate((long) e * Double.BYTES, Double.BYTES);
		OffHeapSlice xPuSeg = arena.allocate((long) e * Double.BYTES, Double.BYTES);
		for (int i = 0; i < e; i++) {
			statusSeg.setLongAtIndexLE(i, statuses[i]);
			mvaSeg.setDoubleAtIndexLE(i, mvaFlows[i]);
			xPuSeg.setDoubleAtIndexLE(i, xPus[i]);
		}

		RelationSnapshot branch = new RelationSnapshot(arena, n, e, rowSeg, colSeg, OffHeapSlice.NULL,
				OffHeapSlice.NULL, List.of(statusSeg, mvaSeg, xPuSeg),
				List.of(OffHeapSlice.NULL, OffHeapSlice.NULL, OffHeapSlice.NULL), (byte) 4, (byte) 4, (byte) 4);
		branch.setAttributeNames(List.of("status", "mva_flow", "x_pu"));
		branch.setAttributeTypeCodes(List.of(TYPE_I64, TYPE_F64, TYPE_F64));
		branch.setLoadedAttributes(
				List.of(new BinarySnapshotLoader.LoadedAttribute("status", TYPE_I64, 1, 0, 0, 0, 0, 0, e * 8L, 0, 0),
						new BinarySnapshotLoader.LoadedAttribute("mva_flow", TYPE_F64, 1, 0, 0, 0, 0, 0, e * 8L, 0, 0),
						new BinarySnapshotLoader.LoadedAttribute("x_pu", TYPE_F64, 1, 0, 0, 0, 0, 0, e * 8L, 0, 0)),
				List.of(OffHeapSlice.NULL, OffHeapSlice.NULL, OffHeapSlice.NULL));

		GraphSnapshot raw = new GraphSnapshot(arena, Map.of("Branch", branch));
		byte[] bytes = new DefaultSnapshotBuilder().withVersion((short) 11).withDomain(0, "Bus", (byte) 0x03, n)
				.withDomainAttribute(0, "vm", TYPE_F64, packDoubles(0.92, 1.00, 1.08, 1.02))
				.build(new BinarySnapshotLoader.DefaultLoadedSnapshot(0x494D5053, (short) 11, raw, Map.of(), Map.of(),
						Map.of(), Map.of()));
		Path path = tempDir.resolve("powergrid.imps");
		Files.write(path, bytes);
		return BinarySnapshotLoader.loadSnapshot(path, arena).graph();
	}

	@Test
	@DisplayName("Query 1: Critical Bus Voltage Violation Detection (node.vm < @minVoltage || node.vm > @maxVoltage)")
	void testCriticalBusVoltageViolationQuery(@TempDir Path tempDir) throws Exception {
		DefaultImpulseQueryCompiler spi = new DefaultImpulseQueryCompiler();
		String loweredPred = spi.lowerCelExpr("node.vm < @minVoltage || node.vm > @maxVoltage", "node", "b");
		assertEquals("(or (< (attr b \"vm\") $minVoltage) (> (attr b \"vm\") $maxVoltage))", loweredPred);

		String scm = """
				(query
				  (param $minVoltage f64)
				  (param $maxVoltage f64)
				  (let ([f0 (domain-all "Bus")]
				        [f1 (node-filter f0 (lambda (b) %s))])
				    (collect :frontier-ids "violating" f1)))
				""".formatted(loweredPred);

		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot snap = buildPowergridSnapshot(arena, tempDir);
			ImpScmCompiler.CompileResult cr = ImpScmCompiler.compile(scm, snap, true);
			ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(snap);
			ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{4}, view);
			ImpulseWorkspace ws = new ImpulseWorkspace(16);
			ws.params.put(cr.paramNameToId().get("$minVoltage"), new ImpulseWorkspace.ParamScalar(
					ImpulseIsaTables.SCALAR_F64, true, Double.doubleToRawLongBits(0.95)));
			ws.params.put(cr.paramNameToId().get("$maxVoltage"), new ImpulseWorkspace.ParamScalar(
					ImpulseIsaTables.SCALAR_F64, true, Double.doubleToRawLongBits(1.05)));

			assertEquals(ImpulseIsaTables.IMPULSE_VM_OK,
					ImpulseInterpreter.executeValidated(cr.codeWords(), bind, ws, 100_000L));
			ImpulseVector out = ws.outputs.get(0);
			assertNotNull(out);
			// Bus 0 (0.92 < 0.95) and Bus 2 (1.08 > 1.05) violate bounds
			assertEquals(2, out.length);
			assertEquals(0L, out.i64Data[0]);
			assertEquals(2L, out.i64Data[1]);
		}
	}

	@Test
	@DisplayName("Query 2: Transmission Line Thermal MVA Overload Alert (edge.status == 1 && edge.mva_flow > @maxRating)")
	void testTransmissionLineThermalOverloadQuery(@TempDir Path tempDir) throws Exception {
		DefaultImpulseQueryCompiler spi = new DefaultImpulseQueryCompiler();
		String loweredPred = spi.lowerCelExpr("edge.status == 1 && edge.mva_flow > @maxRating", "edge", "");
		assertEquals("(and (= (edge-attr edge \"status\") 1) (> (edge-attr edge \"mva_flow\") $maxRating))",
				loweredPred);

		String scm = """
				(query
				  (param $maxRating f64)
				  (let ([f0 (domain-all "Bus")]
				        [outF (empty-frontier "Bus")]
				        [m (edge-stream :fwd "Branch" f0
				             (lambda (src tgt edge)
				               (where %s)
				               (yield-frontier outF tgt)))])
				    (collect :frontier-ids "overloaded" m)))
				""".formatted(loweredPred);

		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot snap = buildPowergridSnapshot(arena, tempDir);
			ImpScmCompiler.CompileResult cr = ImpScmCompiler.compile(scm, snap, true);
			ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(snap);
			ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{4}, view);
			ImpulseWorkspace ws = new ImpulseWorkspace(16);
			ws.params.put(cr.paramNameToId().get("$maxRating"), new ImpulseWorkspace.ParamScalar(
					ImpulseIsaTables.SCALAR_F64, true, Double.doubleToRawLongBits(250.0)));

			assertEquals(ImpulseIsaTables.IMPULSE_VM_OK,
					ImpulseInterpreter.executeValidated(cr.codeWords(), bind, ws, 100_000L));
			ImpulseVector out = ws.outputs.get(0);
			assertNotNull(out);
			// Only branch 0->1 has status==1 and mva_flow 300.0 > 250.0 -> tgt=1
			assertEquals(1, out.length);
			assertEquals(1L, out.i64Data[0]);
		}
	}

	@Test
	@DisplayName("Query 3: Low-Reactance Energized Branch Filter (edge.status == 1 && edge.x_pu < @maxReactance)")
	void testEnergizedLowReactanceBranchFilter(@TempDir Path tempDir) throws Exception {
		DefaultImpulseQueryCompiler spi = new DefaultImpulseQueryCompiler();
		String loweredPred = spi.lowerCelExpr("edge.status == 1 && edge.x_pu < @maxReactance", "edge", "");
		assertEquals("(and (= (edge-attr edge \"status\") 1) (< (edge-attr edge \"x_pu\") $maxReactance))",
				loweredPred);

		String scm = """
				(query
				  (param $maxReactance f64)
				  (let ([f0 (seed "Bus" 0)]
				        [outF (empty-frontier "Bus")]
				        [m (edge-stream :fwd "Branch" f0
				             (lambda (src tgt edge)
				               (where %s)
				               (yield-frontier outF tgt)))])
				    (collect :frontier-ids "reached" m)))
				""".formatted(loweredPred);

		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot snap = buildPowergridSnapshot(arena, tempDir);
			ImpScmCompiler.CompileResult cr = ImpScmCompiler.compile(scm, snap, true);
			ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(snap);
			ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{4}, view);
			ImpulseWorkspace ws = new ImpulseWorkspace(16);
			ws.params.put(cr.paramNameToId().get("$maxReactance"), new ImpulseWorkspace.ParamScalar(
					ImpulseIsaTables.SCALAR_F64, true, Double.doubleToRawLongBits(0.15)));

			assertEquals(ImpulseIsaTables.IMPULSE_VM_OK,
					ImpulseInterpreter.executeValidated(cr.codeWords(), bind, ws, 100_000L));
			ImpulseVector out = ws.outputs.get(0);
			assertNotNull(out);
			assertEquals(1, out.length);
			assertEquals(1L, out.i64Data[0]);
		}
	}
}
