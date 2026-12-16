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

		GraphSnapshot snap = null;
		try (OffHeapArena arena = OffHeapArena.ofShared();
				GraphContext ctx = GraphContextImpl.wrap(snap = buildChainSnapshot(arena, n), false,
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
		GraphSnapshot snap = null;
		try (OffHeapArena arena = OffHeapArena.ofShared();
				GraphContext ctx = GraphContextImpl.wrap(snap = buildChainSnapshot(arena, n), false,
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

	private static byte[] makeNpy(String descr, int count, byte[] payload) {
		String dict = "{'descr': '" + descr + "', 'fortran_order': False, 'shape': (" + count + ",), }\n";
		int rawH = 10 + dict.length();
		int pad = (64 - (rawH % 64)) % 64;
		if (pad > 0) {
			dict = dict.substring(0, dict.length() - 1) + " ".repeat(pad) + "\n";
		}
		byte[] hb = dict.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
		byte[] out = new byte[10 + hb.length + payload.length];
		out[0] = (byte) 0x93;
		out[1] = 'N';
		out[2] = 'U';
		out[3] = 'M';
		out[4] = 'P';
		out[5] = 'Y';
		out[6] = 1;
		out[7] = 0;
		out[8] = (byte) (hb.length & 0xFF);
		out[9] = (byte) ((hb.length >> 8) & 0xFF);
		System.arraycopy(hb, 0, out, 10, hb.length);
		System.arraycopy(payload, 0, out, 10 + hb.length, payload.length);
		return out;
	}

	private static void writeValidBits(Path p, int n, int... nullIndices) throws Exception {
		int nw = (n + 63) >>> 6;
		long[] words = new long[nw];
		for (int i = 0; i < n; i++) {
			words[i >>> 6] |= (1L << (i & 63));
		}
		for (int idx : nullIndices) {
			words[idx >>> 6] &= ~(1L << (idx & 63));
		}
		ByteBuffer bb = ByteBuffer.allocate(nw * 8).order(ByteOrder.LITTLE_ENDIAN);
		for (long w : words)
			bb.putLong(w);
		Files.write(p, bb.array());
	}

	@Test
	void fullMatrixAllDtypesSizesNullabilityAndFluentApi(@TempDir Path dir) throws Exception {
		final int n = 65;
		final int[] sizes = new int[]{n - 1, n, n + 1};

		record Spec(DomainSidecar.Dtype dtype, String impscmType, String descr, String addLit, boolean isFloat) {
		}
		List<Spec> specs = List.of(
				new Spec(DomainSidecar.Dtype.F32, "f32", "<f4", "2.5", true),
				new Spec(DomainSidecar.Dtype.F64, "f64", "<f8", "2.5", true),
				new Spec(DomainSidecar.Dtype.I64, "i64", "<i8", "10", false),
				new Spec(DomainSidecar.Dtype.U64, "u64", "<u8", "10", false));

		Path vbZero = dir.resolve("vb_zero.bits");
		Path vbPart = dir.resolve("vb_part.bits");
		Path vbAll = dir.resolve("vb_all.bits");
		Path vbBad1 = dir.resolve("vb_bad1.bits");
		Path vbBad3 = dir.resolve("vb_bad3.bits");
		writeValidBits(vbZero, n);
		writeValidBits(vbPart, n, 0, 7, 63, 64);
		int[] allIdx = new int[n];
		for (int i = 0; i < n; i++)
			allIdx[i] = i;
		writeValidBits(vbAll, n, allIdx);
		Files.write(vbBad1, new byte[8]);
		Files.write(vbBad3, new byte[24]);

		GraphSnapshot snap = null;
		try (OffHeapArena arena = OffHeapArena.ofShared();
				GraphContext ctx = GraphContextImpl.wrap(snap = buildChainSnapshot(arena, n), false,
						GraphContextConfig.defaults())) {

			for (Spec sp : specs) {
				String q = "(query (param $v (vec " + sp.impscmType() + " \"Cell\")) "
						+ "(let ([out (+ $v " + sp.addLit() + ")] [mean (reduce :mean $v)]) "
						+ "(collect :vec \"out\" out) (collect :scalar \"mean\" mean)))";

				// 1. Size vs Domain (<, =, >) x Bound vs Unbound x MMAP/READ x Raw/Npy
				for (int sz : sizes) {
					int elemBytes = sp.dtype().elemBytes();
					ByteBuffer bb = ByteBuffer.allocate(sz * elemBytes).order(ByteOrder.LITTLE_ENDIAN);
					for (int i = 0; i < sz; i++) {
						switch (sp.dtype()) {
							case F32 -> bb.putFloat(10.0f + i);
							case F64 -> bb.putDouble(10.0 + i);
							case I64 -> bb.putLong(-50L + i * 3L);
							case U64 -> bb.putLong(100L + i * 3L);
							default -> throw new IllegalStateException();
						}
					}
					byte[] payload = bb.array();
					Path rawP = dir.resolve("mat_" + sp.impscmType() + "_" + sz + ".raw");
					Path npyP = dir.resolve("mat_" + sp.impscmType() + "_" + sz + ".npy");
					Files.write(rawP, payload);
					Files.write(npyP, makeNpy(sp.descr(), sz, payload));

					for (DomainSidecar.IoMode mode : DomainSidecar.IoMode.values()) {
						DomainSidecar.OpenOptions opts = DomainSidecar.OpenOptions.of(mode);
						if (sz == n) {
							try (DomainSidecar scR = DomainSidecar.openRaw(rawP, sp.dtype(), "Cell", n, opts);
									DomainSidecar scN = DomainSidecar.openNpy(npyP, "Cell", n, opts)) {
								assertEquals(sp.dtype(), scR.dtype());
								assertEquals(n, scN.count());
								QueryResult rR = ctx.execute(QueryLanguage.IMPSCHEME, q,
										QueryParams.builder().bindSidecar("$v", scR).build());
								QueryResult rN = ctx.execute(QueryLanguage.IMPSCHEME, q,
										QueryParams.builder().bindSidecar("$v", scN).build());
								assertArrayEquals(rR.toDoubleArray(), rN.toDoubleArray(), 0.0);
							}
						} else {
							assertThrows(IllegalArgumentException.class,
									() -> DomainSidecar.openRaw(rawP, sp.dtype(), "Cell", n, opts));
							assertThrows(IllegalArgumentException.class,
									() -> DomainSidecar.openNpy(npyP, "Cell", n, opts));
						}
					}

					// Unbound (expectedCount = -1): opens all 3 sizes
					try (DomainSidecar scU = DomainSidecar.openNpy(npyP, "Cell", -1L)) {
						assertEquals(sz, scU.count());
					}
				}

				// 2. Nullability: zero-null, partial-null, all-null, bad validBits size
				ByteBuffer baseBb = ByteBuffer.allocate(n * sp.dtype().elemBytes()).order(ByteOrder.LITTLE_ENDIAN);
				for (int i = 0; i < n; i++) {
					switch (sp.dtype()) {
						case F32 -> baseBb.putFloat(10.0f + i);
						case F64 -> baseBb.putDouble(10.0 + i);
						case I64, U64 -> baseBb.putLong(10L + i);
						default -> throw new IllegalStateException();
					}
				}
				Path baseNpy = dir.resolve("null_" + sp.impscmType() + ".npy");
				Files.write(baseNpy, makeNpy(sp.descr(), n, baseBb.array()));

				try (DomainSidecar scZ = DomainSidecar.openNpy(baseNpy, "Cell", n,
						new DomainSidecar.OpenOptions(DomainSidecar.IoMode.MMAP, DomainSidecar.NanPolicy.REJECT, vbZero))) {
					QueryResult rz = ctx.execute(QueryLanguage.IMPSCHEME, q,
							QueryParams.builder().bindSidecar("$v", scZ).build());
					for (double v : rz.toDoubleArray()) {
						assertFalse(Double.isNaN(v));
					}
				}

				try (DomainSidecar scP = DomainSidecar.openNpy(baseNpy, "Cell", n,
						new DomainSidecar.OpenOptions(DomainSidecar.IoMode.MMAP, DomainSidecar.NanPolicy.AS_NULL, vbPart))) {
					QueryResult rp = ctx.execute(QueryLanguage.IMPSCHEME, q,
							QueryParams.builder().bindSidecar("$v", scP).build());
					double[] arr = rp.toDoubleArray();
					assertTrue(Double.isNaN(arr[0]) && Double.isNaN(arr[7]) && Double.isNaN(arr[63]) && Double.isNaN(arr[64]));
					assertFalse(Double.isNaN(arr[1]));
				}

				try (DomainSidecar scA = DomainSidecar.openNpy(baseNpy, "Cell", n,
						new DomainSidecar.OpenOptions(DomainSidecar.IoMode.MMAP, DomainSidecar.NanPolicy.AS_NULL, vbAll))) {
					QueryResult ra = ctx.execute(QueryLanguage.IMPSCHEME, q,
							QueryParams.builder().bindSidecar("$v", scA).build());
					for (double v : ra.toDoubleArray()) {
						assertTrue(Double.isNaN(v));
					}
				}

				assertThrows(IllegalArgumentException.class, () -> DomainSidecar.openNpy(baseNpy, "Cell", n,
						new DomainSidecar.OpenOptions(DomainSidecar.IoMode.MMAP, DomainSidecar.NanPolicy.AS_NULL, vbBad1)));
				assertThrows(IllegalArgumentException.class, () -> DomainSidecar.openNpy(baseNpy, "Cell", n,
						new DomainSidecar.OpenOptions(DomainSidecar.IoMode.MMAP, DomainSidecar.NanPolicy.AS_NULL, vbBad3)));

				// 3. Fluent Traversal.withParam(String, DomainSidecar)
				try (DomainSidecar scFluent = DomainSidecar.openNpy(baseNpy, "Cell", n)) {
					List<Long> ids = new org.impulsegraph.vm.traversal.DefaultTraversal(snap, "Cell", new long[]{0L, 1L})
							.withParam("v", scFluent)
							.out("NEXT")
							.toList();
					assertEquals(List.of(1L, 2L), ids);
				}
			}

			// 4. Endianness (big-endian .npy rejected for all dtypes), IoMode.READ FD-close, and Coercion
			for (String beDescr : List.of(">f4", ">f8", ">i8", ">u8", ">u4")) {
				int eb = (beDescr.endsWith("4") ? 4 : 8);
				Path beP = dir.resolve("be_" + beDescr.substring(1) + ".npy");
				Files.write(beP, makeNpy(beDescr, n, new byte[n * eb]));
				assertThrows(IllegalArgumentException.class, () -> DomainSidecar.openNpy(beP, "Cell", n));
			}

			// IoMode.READ survives immediate file deletion
			ByteBuffer trBb = ByteBuffer.allocate(n * 8).order(ByteOrder.LITTLE_ENDIAN);
			for (int i = 0; i < n; i++)
				trBb.putDouble(1.5 + i);
			Path trP = dir.resolve("transient.npy");
			Files.write(trP, makeNpy("<f8", n, trBb.array()));
			try (DomainSidecar scRead = DomainSidecar.openNpy(trP, "Cell", n,
					DomainSidecar.OpenOptions.of(DomainSidecar.IoMode.READ))) {
				Files.delete(trP);
				QueryResult rTr = ctx.execute(QueryLanguage.IMPSCHEME,
						"(query (param $v (vec f64 \"Cell\")) (collect :vec \"o\" (+ $v 2.0)))",
						QueryParams.builder().bindSidecar("$v", scRead).build());
				assertEquals(3.5, rTr.toDoubleArray()[0], 1e-12);
				assertEquals(67.5, rTr.toDoubleArray()[64], 1e-12);
			}

			// Coercion: F32 -> (vec f64) OK, F64 -> (vec f32) OK, I64 -> (vec u64) rejected, (cast $v f64) OK
			try (DomainSidecar scF32 = DomainSidecar.openNpy(dir.resolve("mat_f32_" + n + ".npy"), "Cell", n);
					DomainSidecar scF64 = DomainSidecar.openNpy(dir.resolve("mat_f64_" + n + ".npy"), "Cell", n);
					DomainSidecar scI64 = DomainSidecar.openNpy(dir.resolve("mat_i64_" + n + ".npy"), "Cell", n)) {
				QueryResult rWiden = ctx.execute(QueryLanguage.IMPSCHEME,
						"(query (param $v (vec f64 \"Cell\")) (collect :vec \"o\" (+ $v 1.5)))",
						QueryParams.builder().bindSidecar("$v", scF32).build());
				assertEquals(11.5, rWiden.toDoubleArray()[0], 1e-12);

				QueryResult rNarrow = ctx.execute(QueryLanguage.IMPSCHEME,
						"(query (param $v (vec f32 \"Cell\")) (collect :vec \"o\" (+ $v 1.5)))",
						QueryParams.builder().bindSidecar("$v", scF64).build());
				assertEquals(11.5, rNarrow.toDoubleArray()[0], 1e-12);

				assertThrows(RuntimeException.class, () -> ctx.execute(QueryLanguage.IMPSCHEME,
						"(query (param $v (vec u64 \"Cell\")) (collect :vec \"o\" $v))",
						QueryParams.builder().bindSidecar("$v", scI64).build()));

				QueryResult rCast = ctx.execute(QueryLanguage.IMPSCHEME,
						"(query (param $v (vec i64 \"Cell\")) (collect :vec \"o\" (+ (cast $v f64) 1.5)))",
						QueryParams.builder().bindSidecar("$v", scI64).build());
				assertEquals(-48.5, rCast.toDoubleArray()[0], 1e-12);
			}
		}
	}

	@Test
	void p0p1SubSlabOpenRawRangeAndSpmvWeightVecDag(@TempDir Path dir) throws Exception {
		final int n = 65;
		final int e = n - 1; // 64 edges
		ByteBuffer slab = ByteBuffer.allocate(4 * e * 4).order(ByteOrder.LITTLE_ENDIAN);
		for (int c = 0; c < 4; c++) {
			for (int i = 0; i < e; i++) {
				slab.putFloat((float) c + 0.25f * i);
			}
		}
		Path slabPath = dir.resolve("corners_slab.bin");
		Files.write(slabPath, slab.array());

		long cornerBytes = (long) e * 4L;
		long c2Off = 2L * cornerBytes;

		// Out-of-bounds range rejected
		assertThrows(IllegalArgumentException.class, () -> DomainSidecar.openRawRange(slabPath, c2Off, cornerBytes - 4L,
				DomainSidecar.Dtype.F32, "NEXT", e));

		String dagQ = """
				(query
				  (param $seed (frontier "Cell"))
				  (param $arc_w (vec f32))
				  (let ([arr (spmv :fwd :max-plus "NEXT" $seed 0.0 :weight-vec $arc_w :dag)])
				    (collect :vec "arr" arr)))
				""";

		try (OffHeapArena arena = OffHeapArena.ofShared();
				GraphContext ctx = GraphContextImpl.wrap(buildChainSnapshot(arena, n), false,
						GraphContextConfig.defaults())) {
			for (DomainSidecar.IoMode mode : DomainSidecar.IoMode.values()) {
				try (DomainSidecar scW = DomainSidecar.openRawRange(slabPath, c2Off, cornerBytes,
						DomainSidecar.Dtype.F32, "NEXT", e,
						DomainSidecar.OpenOptions.of(mode, DomainSidecar.NanPolicy.REJECT))) {
					QueryResult res = ctx.execute(QueryLanguage.IMPSCHEME, dagQ, QueryParams.builder()
							.bindNodes("$seed", new long[]{0L}).bindSidecar("$arc_w", scW).build());
					double[] arr = res.toDoubleArray();
					assertEquals(n, arr.length);
					assertEquals(0.0, arr[0], 1e-12);
					assertEquals(2.0, arr[1], 1e-12);
					assertEquals(632.0, arr[64], 1e-12);
				}
			}
		}
	}

	@Test
	void p2p3CompositeSnapshotAttributesAndVirtualCsr(@TempDir Path dir) throws Exception {
		final int n = 65;
		final int e = n - 1;

		ByteBuffer tempBb = ByteBuffer.allocate(n * 4).order(ByteOrder.LITTLE_ENDIAN);
		ByteBuffer ctBb = ByteBuffer.allocate(n * 4).order(ByteOrder.LITTLE_ENDIAN);
		for (int i = 0; i < n; i++) {
			tempBb.putFloat(70.0f + 0.5f * i);
			ctBb.putInt(i % 4);
		}
		ByteBuffer delayBb = ByteBuffer.allocate(e * 4).order(ByteOrder.LITTLE_ENDIAN);
		ByteBuffer shadowBb = ByteBuffer.allocate(e * 4).order(ByteOrder.LITTLE_ENDIAN);
		for (int i = 0; i < e; i++) {
			delayBb.putFloat(2.0f + 0.25f * i);
			shadowBb.putFloat(1.0f);
		}
		int[] jOff = new int[n + 1];
		int[] jCol = new int[n - 2];
		for (int u = 0; u < n; u++) {
			jOff[u] = Math.min(u, n - 2);
			if (u + 2 < n)
				jCol[u] = u + 2;
		}
		jOff[n] = n - 2;
		ByteBuffer jOffBb = ByteBuffer.allocate((n + 1) * 4).order(ByteOrder.LITTLE_ENDIAN);
		for (int v : jOff)
			jOffBb.putInt(v);
		ByteBuffer jColBb = ByteBuffer.allocate((n - 2) * 4).order(ByteOrder.LITTLE_ENDIAN);
		for (int v : jCol)
			jColBb.putInt(v);

		Path tempP = dir.resolve("temp.f32");
		Path ctP = dir.resolve("ct.u32");
		Path delayP = dir.resolve("delay.f32");
		Path shadowP = dir.resolve("shadow.f32");
		Path jOffP = dir.resolve("joff.u32");
		Path jColP = dir.resolve("jcol.u32");
		Files.write(tempP, tempBb.array());
		Files.write(ctP, ctBb.array());
		Files.write(delayP, delayBb.array());
		Files.write(shadowP, shadowBb.array());
		Files.write(jOffP, jOffBb.array());
		Files.write(jColP, jColBb.array());

		String nativeQ = """
				(query
				  (param $seed (frontier "Cell"))
				  (let ([arr (spmv :fwd :max-plus "NEXT" $seed 0.0 :edge-attr "delay" :dag)]
				        [t   (load-node-attr "Cell" "live_temp")]
				        [ct  (load-node-attr "Cell" "cell_type")]
				        [j   (walk :fwd "JUMP2" $seed)])
				    (collect :vec "arr" arr)
				    (collect :vec "t" t)
				    (collect :vec "ct" ct)
				    (collect :frontier-ids "j" j)))
				""";

		try (OffHeapArena arena = OffHeapArena.ofShared();
				DomainSidecar scTemp = DomainSidecar.openRaw(tempP, DomainSidecar.Dtype.F32, "Cell", n);
				DomainSidecar scCt = DomainSidecar.openRaw(ctP, DomainSidecar.Dtype.U32, "Cell", n);
				DomainSidecar scDelay = DomainSidecar.openRaw(delayP, DomainSidecar.Dtype.F32, "NEXT", e);
				DomainSidecar scShadow = DomainSidecar.openRaw(shadowP, DomainSidecar.Dtype.F32, "NEXT", e);
				DomainSidecar scJOff = DomainSidecar.openRaw(jOffP, DomainSidecar.Dtype.U32, "JUMP2", n + 1);
				DomainSidecar scJCol = DomainSidecar.openRaw(jColP, DomainSidecar.Dtype.U32, "JUMP2", n - 2)) {
			GraphSnapshot baseSnap = buildChainSnapshot(arena, n);
			GraphSnapshot comp1 = org.impulsegraph.storage.csr.CompositeSnapshotBuilder.from(baseSnap)
					.attachDomainAttr("Cell", "live_temp", scTemp)
					.attachDomainAttr("Cell", "cell_type", scCt)
					.attachEdgeAttr("NEXT", "delay", scDelay)
					.attachRelationCsr("JUMP2", "Cell", "Cell", scJOff, scJCol, null, null, null)
					.build();

			try (GraphContext ctx1 = GraphContextImpl.wrap(comp1, false, GraphContextConfig.defaults())) {
				QueryResult r1 = ctx1.execute(QueryLanguage.IMPSCHEME, nativeQ,
						QueryParams.builder().bindNodes("$seed", new long[]{0L, 1L}).build());
				assertEquals(632.0, r1.toDoubleArray()[64], 1e-12);

				// Reverse walk on CSR-only virtual relation fails fast at bind time
				assertThrows(IllegalArgumentException.class, () -> ctx1.execute(QueryLanguage.IMPSCHEME,
						"(query (param $seed (frontier \"Cell\")) (collect :frontier-ids \"r\" (walk :rev \"JUMP2\" $seed)))",
						QueryParams.builder().bindNodes("$seed", new long[]{2L}).build()));
			}

			// Shadow "delay" -> all 1.0f -> arr[64] == 64.0
			GraphSnapshot comp2 = org.impulsegraph.storage.csr.CompositeSnapshotBuilder.from(comp1)
					.attachEdgeAttr("NEXT", "delay", scShadow)
					.build();

			// Closing comp1 must NOT close baseSnap's OffHeapArena (ownsArena == false)
			comp1.close();
			assertTrue(arena.isAlive(), "closing CompositeSnapshot must not close base arena");

			// Duplicate relation name and cscEdgeIds without CSC must fail fast
			assertThrows(IllegalArgumentException.class, () ->
					org.impulsegraph.storage.csr.CompositeSnapshotBuilder.from(comp2)
							.attachRelationCsr("JUMP2", "Cell", "Cell", scJOff, scJCol, null, null, null));
			assertThrows(IllegalArgumentException.class, () ->
					org.impulsegraph.storage.csr.CompositeSnapshotBuilder.from(comp2)
							.attachRelationCsr("JUMP3", "Cell", "Cell", scJOff, scJCol, null, null, scJCol));

			try (GraphContext ctx2 = GraphContextImpl.wrap(comp2, false, GraphContextConfig.defaults())) {
				QueryResult r2 = ctx2.execute(QueryLanguage.IMPSCHEME, nativeQ,
						QueryParams.builder().bindNodes("$seed", new long[]{0L, 1L}).build());
				assertEquals(64.0, r2.toDoubleArray()[64], 1e-12);
			}
			comp2.close();
			assertTrue(arena.isAlive(), "closing comp2 must not close base arena");
		}
	}

	@Test
	void mcdcBoundaryAndEdgeCases(@TempDir Path dir) throws Exception {
		int n = 65;
		int e2 = n - 2;

		// 1. All 6 narrow integer dtypes (I8/U8/I16/U16/I32/U32) boundary values + virtual CSC + E=0 empty relation
		ByteBuffer i8Bb = ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN);
		ByteBuffer u8Bb = ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN);
		ByteBuffer i16Bb = ByteBuffer.allocate(n * 2).order(ByteOrder.LITTLE_ENDIAN);
		ByteBuffer u16Bb = ByteBuffer.allocate(n * 2).order(ByteOrder.LITTLE_ENDIAN);
		ByteBuffer i32Bb = ByteBuffer.allocate(n * 4).order(ByteOrder.LITTLE_ENDIAN);
		ByteBuffer u32Bb = ByteBuffer.allocate(n * 4).order(ByteOrder.LITTLE_ENDIAN);
		i8Bb.put(0, (byte) -128); i8Bb.put(1, (byte) 127);
		u8Bb.put(0, (byte) 0xFF); u8Bb.put(1, (byte) 0x80);
		i16Bb.putShort(0, (short) -32768); i16Bb.putShort(2, (short) 32767);
		u16Bb.putShort(0, (short) 0xFFFF);
		i32Bb.putInt(0, Integer.MIN_VALUE); i32Bb.putInt(4, Integer.MAX_VALUE);
		u32Bb.putInt(0, 0xFFFFFFFF);

		ByteBuffer jOffBb = ByteBuffer.allocate((n + 1) * 8).order(ByteOrder.LITTLE_ENDIAN);
		ByteBuffer jColBb = ByteBuffer.allocate(e2 * 2).order(ByteOrder.LITTLE_ENDIAN);
		ByteBuffer cscOffBb = ByteBuffer.allocate((n + 1) * 8).order(ByteOrder.LITTLE_ENDIAN);
		ByteBuffer cscColBb = ByteBuffer.allocate(e2 * 2).order(ByteOrder.LITTLE_ENDIAN);
		ByteBuffer cscEidBb = ByteBuffer.allocate(e2 * 8).order(ByteOrder.LITTLE_ENDIAN);
		ByteBuffer vwBb = ByteBuffer.allocate(e2 * 4).order(ByteOrder.LITTLE_ENDIAN);
		for (int u = 0; u < n; u++) {
			jOffBb.putLong(Math.min(u, e2));
			if (u < e2) {
				jColBb.putShort((short) (u + 2));
				vwBb.putFloat(3.0f);
			}
		}
		jOffBb.putLong(e2);
		cscOffBb.putLong(0); cscOffBb.putLong(0);
		for (int v = 2; v < n; v++) {
			cscOffBb.putLong(v - 2);
			cscColBb.putShort((short) (v - 2));
			cscEidBb.putLong(v - 2);
		}
		cscOffBb.putLong(e2);

		ByteBuffer zeroOffBb = ByteBuffer.allocate((n + 1) * 4).order(ByteOrder.LITTLE_ENDIAN);

		Path pI8 = dir.resolve("i8.bin"), pU8 = dir.resolve("u8.bin");
		Path pI16 = dir.resolve("i16.bin"), pU16 = dir.resolve("u16.bin");
		Path pI32 = dir.resolve("i32.bin"), pU32 = dir.resolve("u32.bin");
		Path pJOff = dir.resolve("joff.u64"), pJCol = dir.resolve("jcol.u16");
		Path pCOff = dir.resolve("coff.u64"), pCCol = dir.resolve("ccol.u16"), pCEid = dir.resolve("ceid.u64");
		Path pVw = dir.resolve("vw.f32"), pZOff = dir.resolve("zoff.u32"), pZCol = dir.resolve("zcol.u32");
		Files.write(pI8, i8Bb.array()); Files.write(pU8, u8Bb.array());
		Files.write(pI16, i16Bb.array()); Files.write(pU16, u16Bb.array());
		Files.write(pI32, i32Bb.array()); Files.write(pU32, u32Bb.array());
		Files.write(pJOff, jOffBb.array()); Files.write(pJCol, jColBb.array());
		Files.write(pCOff, cscOffBb.array()); Files.write(pCCol, cscColBb.array()); Files.write(pCEid, cscEidBb.array());
		Files.write(pVw, vwBb.array()); Files.write(pZOff, zeroOffBb.array()); Files.write(pZCol, new byte[0]);

		try (OffHeapArena arena = OffHeapArena.ofShared();
				DomainSidecar scI8 = DomainSidecar.openRaw(pI8, DomainSidecar.Dtype.I8, "Cell", n);
				DomainSidecar scU8 = DomainSidecar.openRaw(pU8, DomainSidecar.Dtype.U8, "Cell", n);
				DomainSidecar scI16 = DomainSidecar.openRaw(pI16, DomainSidecar.Dtype.I16, "Cell", n);
				DomainSidecar scU16 = DomainSidecar.openRaw(pU16, DomainSidecar.Dtype.U16, "Cell", n);
				DomainSidecar scI32 = DomainSidecar.openRaw(pI32, DomainSidecar.Dtype.I32, "Cell", n);
				DomainSidecar scU32 = DomainSidecar.openRaw(pU32, DomainSidecar.Dtype.U32, "Cell", n);
				DomainSidecar scJOff = DomainSidecar.openRaw(pJOff, DomainSidecar.Dtype.U64, "JUMP2_CSC", n + 1);
				DomainSidecar scJCol = DomainSidecar.openRaw(pJCol, DomainSidecar.Dtype.U16, "JUMP2_CSC", e2);
				DomainSidecar scCOff = DomainSidecar.openRaw(pCOff, DomainSidecar.Dtype.U64, "JUMP2_CSC", n + 1);
				DomainSidecar scCCol = DomainSidecar.openRaw(pCCol, DomainSidecar.Dtype.U16, "JUMP2_CSC", e2);
				DomainSidecar scCEid = DomainSidecar.openRaw(pCEid, DomainSidecar.Dtype.U64, "JUMP2_CSC", e2);
				DomainSidecar scVw = DomainSidecar.openRaw(pVw, DomainSidecar.Dtype.F32, "JUMP2_CSC", e2);
				DomainSidecar scZOff = DomainSidecar.openRaw(pZOff, DomainSidecar.Dtype.U32, "EMPTY_REL", n + 1);
				DomainSidecar scZCol = DomainSidecar.openRaw(pZCol, DomainSidecar.Dtype.U32, "EMPTY_REL", 0)) {

			// ofSlice too-small slice rejected upfront
			assertThrows(IllegalArgumentException.class, () ->
					DomainSidecar.ofSlice(arena.allocate(8L, 8L), DomainSidecar.Dtype.F64, 2L, "Cell"));

			GraphSnapshot baseSnap = buildChainSnapshot(arena, n);

			// Negative MC/DC on attachRelationCsr: half-CSC, cscEdgeIds dtype mismatch
			assertThrows(IllegalArgumentException.class, () ->
					org.impulsegraph.storage.csr.CompositeSnapshotBuilder.from(baseSnap)
							.attachRelationCsr("BAD1", "Cell", "Cell", scJOff, scJCol, scCOff, null, null));
			assertThrows(IllegalArgumentException.class, () ->
					org.impulsegraph.storage.csr.CompositeSnapshotBuilder.from(baseSnap)
							.attachRelationCsr("BAD2", "Cell", "Cell", scJOff, scJCol, scCOff, scCCol, scVw));

			GraphSnapshot comp = org.impulsegraph.storage.csr.CompositeSnapshotBuilder.from(baseSnap)
					.attachDomainAttr("Cell", "a_i8", scI8)
					.attachDomainAttr("Cell", "a_u8", scU8)
					.attachDomainAttr("Cell", "a_i16", scI16)
					.attachDomainAttr("Cell", "a_u16", scU16)
					.attachDomainAttr("Cell", "a_i32", scI32)
					.attachDomainAttr("Cell", "a_u32", scU32)
					.attachRelationCsr("JUMP2_CSC", "Cell", "Cell", scJOff, scJCol, scCOff, scCCol, scCEid)
					.attachEdgeAttr("JUMP2_CSC", "vw", scVw)
					.attachRelationCsr("EMPTY_REL", "Cell", "Cell", scZOff, scZCol, null, null, null)
					.build();

			try (GraphContext ctx = GraphContextImpl.wrap(comp, false, GraphContextConfig.defaults())) {
				String revQ = """
						(query
						  (param $seed (frontier "Cell"))
						  (collect :vec "rev_s" (spmv :rev :max-plus "JUMP2_CSC" $seed 0.0 :edge-attr "vw" :fixpoint)))
						""";
				QueryResult revRes = ctx.execute(QueryLanguage.IMPSCHEME, revQ,
						QueryParams.builder().bindNodes("$seed", new long[]{64L}).build());
				assertEquals(96.0, revRes.toDoubleArray()[0], 1e-12);

				String[][] attrChecks = {
						{"a_i8", "-128"}, {"a_u8", "255"},
						{"a_i16", "-32768"}, {"a_u16", "65535"},
						{"a_i32", String.valueOf(Integer.MIN_VALUE)}, {"a_u32", String.valueOf(0xFFFFFFFFL)}
				};
				for (String[] ac : attrChecks) {
					QueryResult ar = ctx.execute(QueryLanguage.IMPSCHEME,
							"(query (collect :vec \"v\" (load-node-attr \"Cell\" \"" + ac[0] + "\")))",
							QueryParams.empty());
					assertEquals(Long.parseLong(ac[1]), ar.toLongArray()[0], "narrow boundary mismatch for " + ac[0]);
				}

				QueryResult emp = ctx.execute(QueryLanguage.IMPSCHEME,
						"(query (param $seed (frontier \"Cell\")) (collect :frontier-ids \"e\" (walk :fwd \"EMPTY_REL\" $seed)))",
						QueryParams.builder().bindNodes("$seed", new long[]{0L}).build());
				assertEquals(0, emp.toNodeVector().length);
			}
		}
	}
}
