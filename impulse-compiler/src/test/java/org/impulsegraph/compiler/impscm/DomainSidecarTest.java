package org.impulsegraph.compiler.impscm;

import org.impulsegraph.api.context.GraphContext;
import org.impulsegraph.api.context.GraphContextConfig;
import org.impulsegraph.api.context.QueryLanguage;
import org.impulsegraph.api.context.QueryParams;
import org.impulsegraph.api.context.QueryResult;
import org.impulsegraph.api.memory.OffHeapArena;
import org.impulsegraph.api.memory.OffHeapSlice;
import org.impulsegraph.api.sidecar.DomainSidecar;
import org.impulsegraph.api.sidecar.SidecarExporter;
import org.impulsegraph.storage.csr.BinarySnapshotLoader;
import org.impulsegraph.storage.csr.GraphSnapshot;
import org.impulsegraph.storage.csr.RelationSnapshot;
import org.impulsegraph.vm.context.GraphContextImpl;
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
 * End-to-end tests for Option B mmap-default {@link DomainSidecar} (F32/F64/I64
 * &amp; Frontier bitset/ids), {@link SidecarExporter}, and ImpScheme
 * {@code (vec f32 "Domain")} parameter wiring.
 */
final class DomainSidecarTest {

	private static OffHeapSlice allocInts(OffHeapArena arena, int... vals) {
		OffHeapSlice seg = arena.allocate((long) vals.length * Integer.BYTES, Integer.BYTES);
		for (int i = 0; i < vals.length; i++) {
			seg.setIntAtIndexLE(i, vals[i]);
		}
		return seg;
	}

	private static GraphSnapshot buildChainSnapshot(OffHeapArena arena, int nCells) {
		int[] csrOff = new int[nCells + 1];
		int[] csrCol = new int[nCells - 1];
		for (int i = 0; i < nCells; i++) {
			csrOff[i] = i < nCells - 1 ? i : nCells - 1;
			if (i + 1 < nCells) {
				csrCol[i] = i + 1;
			}
		}
		csrOff[nCells] = nCells - 1;

		RelationSnapshot rel = new RelationSnapshot(arena, nCells, csrCol.length, allocInts(arena, csrOff),
				allocInts(arena, csrCol));
		rel.setCatalogMetadata(0, 0, 0, (byte) 1, 0L, null);
		Map<String, BinarySnapshotLoader.LoadedDomain> doms = Map.of("Cell",
				new BinarySnapshotLoader.LoadedDomain(0, "Cell", (byte) 0, nCells));
		return new GraphSnapshot(arena, Map.of("NEXT", rel), Map.of(), Map.of(), doms);
	}

	@Test
	void mmapF32SidecarParityAndNpyExportRoundTrip(@TempDir Path dir) throws Exception {
		final int n = 65;

		float[] tempsF32 = new float[n];
		double[] tempsF64 = new double[n];
		for (int i = 0; i < n; i++) {
			if (i == 7) {
				tempsF32[i] = Float.NaN;
				tempsF64[i] = Double.NaN;
			} else {
				tempsF32[i] = 70.0f + i * 0.5f;
				tempsF64[i] = tempsF32[i];
			}
		}

		Path rawF32 = dir.resolve("cell_temp.f32");
		ByteBuffer bb = ByteBuffer.allocate(n * 4).order(ByteOrder.LITTLE_ENDIAN);
		for (float f : tempsF32)
			bb.putFloat(f);
		Files.write(rawF32, bb.array());

		String query = """
				(query
				  (param $temp (vec f32 "Cell"))
				  (param $seed (frontier "Cell"))
				  (let ([shifted (+ $temp 1.5)]
				        [prop    (spmv :fwd :plus-times "NEXT" $seed $temp)])
				    (collect :vec "shifted" shifted)))
				""";

		try (OffHeapArena arena = OffHeapArena.ofShared();
				GraphContext ctx = GraphContextImpl.wrap(buildChainSnapshot(arena, n), false,
						GraphContextConfig.defaults())) {

			// 1. Baseline double[] binding
			QueryResult resF64 = ctx.execute(QueryLanguage.IMPSCHEME, query, QueryParams.builder()
					.bindDoubleVector("$temp", tempsF64).bindNodes("$seed", new long[]{0, 1, 10, 63}).build());

			// 2. Option B mmap F32 sidecar (and IO_READ opt-in)
			Path npyOut = dir.resolve("shifted_out.npy");
			try (DomainSidecar scMmap = DomainSidecar.openRaw(rawF32, DomainSidecar.Dtype.F32, "Cell", n);
					DomainSidecar scRead = DomainSidecar.openRaw(rawF32, DomainSidecar.Dtype.F32, "Cell", n,
							DomainSidecar.OpenOptions.of(DomainSidecar.IoMode.READ))) {
				QueryResult resMmap = ctx.execute(QueryLanguage.IMPSCHEME, query, QueryParams.builder()
						.bindSidecar("$temp", scMmap).bindNodes("$seed", new long[]{0, 1, 10, 63}).build());
				QueryResult resRead = ctx.execute(QueryLanguage.IMPSCHEME, query, QueryParams.builder()
						.bindSidecar("$temp", scRead).bindNodes("$seed", new long[]{0, 1, 10, 63}).build());

				double[] a64 = resF64.toDoubleArray();
				double[] aMmap = resMmap.toDoubleArray();
				double[] aRead = resRead.toDoubleArray();
				assertEquals(n, aMmap.length);
				assertEquals(71.5, aMmap[0], 1e-12);
				assertTrue(Double.isNaN(aMmap[7]), "NaN in f32 sidecar must propagate as Kleene NULL");
				for (int i = 0; i < n; i++) {
					if (Double.isNaN(a64[i])) {
						assertTrue(Double.isNaN(aMmap[i]));
						assertTrue(Double.isNaN(aRead[i]));
					} else {
						assertEquals(a64[i], aMmap[i], 0.0);
						assertEquals(a64[i], aRead[i], 0.0);
					}
				}

				// Outbound .npy export (narrowing f64 -> f32) + re-open via openNpy
				resMmap.exportVectorNpy(npyOut, DomainSidecar.Dtype.F32);
			}

			try (DomainSidecar scNpy = DomainSidecar.openNpy(npyOut, "Cell", n)) {
				assertEquals(DomainSidecar.Dtype.F32, scNpy.dtype());
				assertEquals(n, scNpy.count());
				assertEquals(71.5f, scNpy.dataSlice().getFloatLE(0L), 1e-6f);
				assertTrue(Float.isNaN(scNpy.dataSlice().getFloatLE(7L * 4L)));
			}
		}
	}

	@Test
	void walkByWalkFrontierExportAndNegativeValidation(@TempDir Path dir) throws Exception {
		final int n = 65;
		String walkQuery = """
				(query
				  (param $seed (frontier "Cell"))
				  (let ([nxt (walk :fwd "NEXT" $seed)])
				    (collect :frontier-ids "nxt" nxt)))
				""";

		Path bitsPath = dir.resolve("walk1.bits");
		try (OffHeapArena arena = OffHeapArena.ofShared();
				GraphContext ctx = GraphContextImpl.wrap(buildChainSnapshot(arena, n), false,
						GraphContextConfig.defaults())) {
			QueryResult r1 = ctx.execute(QueryLanguage.IMPSCHEME, walkQuery,
					QueryParams.builder().bindNodes("$seed", new long[]{0, 10, 62}).build());
			r1.exportFrontierBitset(bitsPath, n);

			try (DomainSidecar scBits = DomainSidecar.openRaw(bitsPath, DomainSidecar.Dtype.FRONTIER_BITSET, "Cell",
					n)) {
				QueryResult r2 = ctx.execute(QueryLanguage.IMPSCHEME, walkQuery,
						QueryParams.builder().bindSidecar("$seed", scBits).build());
				assertArrayEquals(new long[]{2L, 12L, 64L}, r2.toNodeVector());
			}
		}

		// Negative checks: non-zero tail bit, NAN_REJECT, bad .npy magic
		Path badBits = dir.resolve("bad_tail.bits");
		ByteBuffer tb = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN);
		tb.putLong(1L).putLong(2L); // bit 65 set when n=65
		Files.write(badBits, tb.array());
		assertThrows(IllegalArgumentException.class,
				() -> DomainSidecar.openRaw(badBits, DomainSidecar.Dtype.FRONTIER_BITSET, "Cell", n));

		Path badNpy = dir.resolve("bad.npy");
		Files.writeString(badNpy, "NOT_A_NPY_FILE");
		assertThrows(IllegalArgumentException.class, () -> DomainSidecar.openNpy(badNpy, "Cell", n));

		Path nanFile = dir.resolve("nan.f32");
		SidecarExporter.writeDoubles(nanFile, new double[]{1.0, Double.NaN}, null, DomainSidecar.Dtype.F32, false,
				true);
		assertThrows(IllegalArgumentException.class, () -> DomainSidecar.openRaw(nanFile, DomainSidecar.Dtype.F32,
				"Cell", 2, DomainSidecar.OpenOptions.of(DomainSidecar.IoMode.MMAP, DomainSidecar.NanPolicy.REJECT)));
	}
}
