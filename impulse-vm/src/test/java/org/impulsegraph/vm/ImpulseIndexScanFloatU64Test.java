package org.impulsegraph.vm;

import org.impulsegraph.storage.csr.BinarySnapshotLoader;
import org.impulsegraph.storage.csr.DefaultSnapshotBuilder;
import org.impulsegraph.storage.csr.GraphSnapshot;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import org.impulsegraph.api.memory.OffHeapArena;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Map;

import static org.impulsegraph.vm.ImpulseIsaTables.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies off-heap {@code OP_INDEX_SCAN} fast paths in
 * {@link ImpulsePillar4Ops}:
 * <ul>
 * <li>{@code TAG_F64} ({@code 0x07}/{@code 0x87}) with {@code 0x01} Permutation
 * and {@code 0x02} ZoneMap, including {@code -0.0}/{@code +0.0}, {@code NaN},
 * {@code ±Infinity}, NULLs, and empty/inverted bounds.</li>
 * <li>{@code TAG_U64} ({@code 0x09}/{@code 0x89}) with {@code 0x01} Permutation
 * including high-bit unsigned values ({@code > Long.MAX_VALUE}) and NULLs.</li>
 * </ul>
 * Asserts bit-exact parity against the unindexed linear fallback on both
 * Interpreter and JIT.
 */
public final class ImpulseIndexScanFloatU64Test {

	private static final byte TYPE_F64_NULLABLE = (byte) (0x07 | 0x80);
	private static final byte TYPE_U64_NULLABLE = (byte) (0x09 | 0x80);
	private static final byte INDEX_TYPE_DUMMY_FALLBACK = (byte) 0x03;

	private static long enc(int op, int flags, int subop, int dst, int s1, int s2, int s3, int imm32) {
		return ImpulseInterpreter.encode(op, flags, subop, dst, s1, s2, s3, imm32);
	}

	private static int pack(int lo, int hi) {
		return ImpulseInterpreter.packImm16(lo, hi);
	}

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

	private static byte[] packValidity(boolean[] valid) {
		int bytes = (valid.length + 7) / 8;
		byte[] out = new byte[Math.max(1, bytes)];
		for (int i = 0; i < valid.length; i++) {
			if (valid[i]) {
				out[i >>> 3] |= (byte) (1 << (i & 7));
			}
		}
		return out;
	}

	private static int[] extractIds(ImpulseFrontier f) {
		int n = f.cardinality();
		int[] out = new int[n];
		int idx = 0;
		for (int u = 0; u < f.domainCard; u++) {
			if (f.contains(u)) {
				out[idx++] = u;
			}
		}
		return out;
	}

	private static long[] buildScanProgram(int subop, int domId, int attrId, long loBits, long hiBits,
			boolean isFloat) {
		int constSubop = isFloat ? SUBOP_LOAD_CONST_F64 : SUBOP_LOAD_CONST_U64;
		ArrayList<Long> words = new ArrayList<>();
		words.add(enc(OP_LOAD_CONST, FLAG_EXTENDED, constSubop, 1, 0, 0, 0, (int) loBits));
		words.add(enc(0xFF, 0, 0, 0, 0, 0, 0, (int) (loBits >>> 32)));
		words.add(enc(OP_LOAD_CONST, FLAG_EXTENDED, constSubop, 2, 0, 0, 0, (int) hiBits));
		words.add(enc(0xFF, 0, 0, 0, 0, 0, 0, (int) (hiBits >>> 32)));
		words.add(enc(OP_INDEX_SCAN, 0, subop, 0, 0, 1, 2, pack(domId, attrId)));
		words.add(enc(OP_HALT, 0, 0, 0, 0, 0, 0, 0));
		long[] prog = new long[words.size()];
		for (int i = 0; i < prog.length; i++) {
			prog[i] = words.get(i);
		}
		return prog;
	}

	private static int[] execBoth(long[] prog, ImpulseInterpreter.SnapshotBinding bind, int n) {
		ImpulseWorkspace wsInterp = new ImpulseWorkspace(n);
		assertEquals(IMPULSE_VM_OK, ImpulseInterpreter.executeValidated(prog, bind, wsInterp, 100_000L));
		int[] interpIds = extractIds(wsInterp.fRegs[0]);

		ImpulseWorkspace wsJit = new ImpulseWorkspace(n);
		ImpulseMethodHandleCompiler.CompiledProgram compiled = ImpulseMethodHandleCompiler.compileValidated(prog, bind);
		assertTrue(compiled.isValid());
		assertEquals(IMPULSE_VM_OK, compiled.execute(wsJit, 100_000L));
		int[] jitIds = extractIds(wsJit.fRegs[0]);

		assertArrayEquals(interpIds, jitIds, "Interpreter vs JIT parity");
		return interpIds;
	}

	@Test
	void f64PermutationAndZoneMapParityIncludingNegZeroNaNAndBounds(@TempDir Path tempDir) throws Exception {
		// 16 rows across 4 ZoneMap pages (pageSize = 4), including an all-NULL/NaN
		// page,
		// -0.0, +0.0, duplicates, ±Infinity, and finite values.
		double[] vals = {
				// Page 0: mixed finite + -0.0 + +0.0
				-10.5, -0.0, +0.0, 10.5,
				// Page 1: all NULL / NaN (should be pruned by ZoneMap!)
				Double.NaN, 99.0, Double.NaN, 100.0,
				// Page 2: duplicates + extremes
				Double.NEGATIVE_INFINITY, 10.5, 25.0, Double.POSITIVE_INFINITY,
				// Page 3: negative & small positive
				-100.0, -0.0, 0.25, Double.NaN};
		boolean[] valid = {true, true, true, true, true, false, true, false, true, true, true, true, true, true, true,
				true};
		int n = vals.length;

		Path path;
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot raw = new GraphSnapshot(arena, Map.of());
			byte[] data = packDoubles(vals);
			byte[] vbits = packValidity(valid);
			byte[] bytes = new DefaultSnapshotBuilder().withVersion((short) 11).withDomain(0, "Pt", (byte) 0x03, n)
					.withDomainAttribute(0, "x_perm", TYPE_F64_NULLABLE, 1, data, null, vbits)
					.withDomainAttribute(0, "x_zm", TYPE_F64_NULLABLE, 1, data, null, vbits)
					.withDomainAttribute(0, "x_raw", TYPE_F64_NULLABLE, 1, data, null, vbits)
					.withDomainPermutationIndex(0, "x_perm").withDomainZoneMapIndex(0, "x_zm", 4)
					.withDomainSecondaryIndex(0, 2, INDEX_TYPE_DUMMY_FALLBACK, "idx_raw", new byte[16], 0L)
					.build(new BinarySnapshotLoader.DefaultLoadedSnapshot(0x494D5053, (short) 11, raw, Map.of(),
							Map.of(), Map.of(), Map.of()));
			path = tempDir.resolve("f64_idx.imps");
			Files.write(path, bytes);
		}

		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(path, arena).graph();
			ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(snap);
			assertNotNull(view.getPermutationIndex(0, 0));
			assertNotNull(view.getZoneMapIndex(0, 1));
			assertNull(view.getPermutationIndex(0, 2));
			assertNull(view.getZoneMapIndex(0, 2));

			ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{n}, view);
			int[] allSubops = {SUBOP_INDEX_SCAN_EQ, SUBOP_INDEX_SCAN_BETWEEN_CC, SUBOP_INDEX_SCAN_BETWEEN_CO,
					SUBOP_INDEX_SCAN_LT, SUBOP_INDEX_SCAN_LE, SUBOP_INDEX_SCAN_GT, SUBOP_INDEX_SCAN_GE};
			double[][] probes = {{-0.0, +0.0}, {+0.0, 10.5}, {-0.0, 10.5}, {10.5, 25.0}, {25.0, 10.5}, // inverted
					{Double.NaN, 10.0}, {0.0, Double.NaN}, {Double.NEGATIVE_INFINITY, 0.0},
					{0.0, Double.POSITIVE_INFINITY}, {-1000.0, -500.0}};

			for (int subop : allSubops) {
				for (double[] p : probes) {
					long loBits = Double.doubleToRawLongBits(p[0]);
					long hiBits = Double.doubleToRawLongBits(p[1]);
					int[] expected = execBoth(buildScanProgram(subop, 0, 2, loBits, hiBits, true), bind, n);
					int[] permIds = execBoth(buildScanProgram(subop, 0, 0, loBits, hiBits, true), bind, n);
					int[] zmIds = execBoth(buildScanProgram(subop, 0, 1, loBits, hiBits, true), bind, n);
					assertArrayEquals(expected, permIds,
							"F64 Permutation parity failed for subop=" + subop + " lo=" + p[0] + " hi=" + p[1]);
					assertArrayEquals(expected, zmIds,
							"F64 ZoneMap parity failed for subop=" + subop + " lo=" + p[0] + " hi=" + p[1]);
				}
			}

			// Explicitly confirm EQ -0.0 and EQ +0.0 both match indices {1, 2, 13}
			int[] zeroHitsNeg = execBoth(
					buildScanProgram(SUBOP_INDEX_SCAN_EQ, 0, 0, Double.doubleToRawLongBits(-0.0), 0L, true), bind, n);
			int[] zeroHitsPos = execBoth(
					buildScanProgram(SUBOP_INDEX_SCAN_EQ, 0, 0, Double.doubleToRawLongBits(+0.0), 0L, true), bind, n);
			assertArrayEquals(new int[]{1, 2, 13}, zeroHitsNeg);
			assertArrayEquals(new int[]{1, 2, 13}, zeroHitsPos);
		}
	}

	@Test
	void u64PermutationParityWithHighBitValuesAndNulls(@TempDir Path tempDir) throws Exception {
		// Unsigned order: 0 < 1 < 42 < Long.MAX_VALUE < Long.MIN_VALUE (2^63) < -2L <
		// -1L (2^64-1)
		long[] vals = {-1L, 0L, Long.MIN_VALUE, 42L, Long.MAX_VALUE, -2L, 42L, 999L, 1L, -1L};
		boolean[] valid = {true, true, true, true, true, true, true, false, true, true};
		int n = vals.length;

		Path path;
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot raw = new GraphSnapshot(arena, Map.of());
			byte[] data = packLongs(vals);
			byte[] vbits = packValidity(valid);
			byte[] bytes = new DefaultSnapshotBuilder().withVersion((short) 11).withDomain(0, "U", (byte) 0x03, n)
					.withDomainAttribute(0, "u_perm", TYPE_U64_NULLABLE, 1, data, null, vbits)
					.withDomainAttribute(0, "u_raw", TYPE_U64_NULLABLE, 1, data, null, vbits)
					.withDomainPermutationIndex(0, "u_perm")
					.withDomainSecondaryIndex(0, 1, INDEX_TYPE_DUMMY_FALLBACK, "idx_raw", new byte[16], 0L)
					.build(new BinarySnapshotLoader.DefaultLoadedSnapshot(0x494D5053, (short) 11, raw, Map.of(),
							Map.of(), Map.of(), Map.of()));
			path = tempDir.resolve("u64_idx.imps");
			Files.write(path, bytes);
		}

		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			GraphSnapshot snap = BinarySnapshotLoader.loadSnapshot(path, arena).graph();
			ImpulseSnapshotView view = ImpulseSnapshotAdapter.from(snap);
			assertNotNull(view.getPermutationIndex(0, 0));
			assertNull(view.getPermutationIndex(0, 1));

			ImpulseInterpreter.SnapshotBinding bind = new ImpulseInterpreter.SnapshotBinding(new int[]{n}, view);
			int[] allSubops = {SUBOP_INDEX_SCAN_EQ, SUBOP_INDEX_SCAN_BETWEEN_CC, SUBOP_INDEX_SCAN_BETWEEN_CO,
					SUBOP_INDEX_SCAN_LT, SUBOP_INDEX_SCAN_LE, SUBOP_INDEX_SCAN_GT, SUBOP_INDEX_SCAN_GE};
			long[][] probes = {{0L, 42L}, {42L, Long.MIN_VALUE}, {Long.MAX_VALUE, -1L}, {Long.MIN_VALUE, -1L},
					{-1L, 0L}, // inverted unsigned
					{42L, 42L}};

			for (int subop : allSubops) {
				for (long[] p : probes) {
					int[] expected = execBoth(buildScanProgram(subop, 0, 1, p[0], p[1], false), bind, n);
					int[] permIds = execBoth(buildScanProgram(subop, 0, 0, p[0], p[1], false), bind, n);
					assertArrayEquals(expected, permIds, "U64 Permutation parity failed for subop=" + subop + " lo="
							+ Long.toUnsignedString(p[0]) + " hi=" + Long.toUnsignedString(p[1]));
				}
			}
		}
	}
}
