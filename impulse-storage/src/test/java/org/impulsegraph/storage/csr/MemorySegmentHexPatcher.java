package org.impulsegraph.storage.csr;

import org.impulsegraph.api.memory.OffHeapArena;
import org.impulsegraph.api.memory.OffHeapSlice;

import java.util.HexFormat;

/**
 * Off-heap {@link OffHeapSlice} hex-level inspection and mutation utility
 * modeled on SQLite's {@code src/test_hexio.c} ({@code hexio_read},
 * {@code hexio_write}).
 *
 * <p>
 * Operates strictly on in-memory {@link OffHeapArena} buffers without writing
 * corrupt {@code .imps} files to disk (AGENTS.md Rules 3.6 and 3.17).
 */
public final class MemorySegmentHexPatcher {

	private static final HexFormat HEX = HexFormat.of().withUpperCase();

	private MemorySegmentHexPatcher() {
	}

	/**
	 * Allocate a mutable off-heap copy of {@code srcBytes} inside {@code arena}.
	 */
	public static OffHeapSlice cloneBytes(OffHeapArena arena, byte[] srcBytes) {
		OffHeapSlice seg = arena.allocate(srcBytes.length, 128L);
		if (srcBytes.length > 0) {
			seg.copyFromByteArray(srcBytes, 0, 0L, srcBytes.length);
		}
		return seg;
	}

	/**
	 * Allocate a mutable off-heap copy of {@code srcSeg} inside {@code arena}.
	 */
	public static OffHeapSlice cloneSegment(OffHeapArena arena, OffHeapSlice srcSeg) {
		OffHeapSlice seg = arena.allocate(srcSeg.byteSize(), 128L);
		if (srcSeg.byteSize() > 0L) {
			seg.copyFrom(srcSeg);
		}
		return seg;
	}

	/**
	 * Read {@code length} bytes starting at {@code offset} as an uppercase hex
	 * string (equivalent to SQLite's {@code hexio_read}).
	 */
	public static String readHex(OffHeapSlice seg, long offset, int length) {
		byte[] bytes = seg.toByteArray(offset, length);
		return HEX.formatHex(bytes);
	}

	/**
	 * Overwrite bytes starting at {@code offset} with the decoded {@code hexBytes}
	 * (whitespace-insensitive, equivalent to SQLite's {@code hexio_write}).
	 */
	public static int writeHex(OffHeapSlice seg, long offset, String hexBytes) {
		String compact = hexBytes.replaceAll("\\s+", "");
		byte[] raw = HEX.parseHex(compact);
		seg.copyFromByteArray(raw, 0, offset, raw.length);
		return raw.length;
	}

	/**
	 * Patch a 16-bit little-endian integer at {@code offset}.
	 */
	public static void writeU16Le(OffHeapSlice seg, long offset, int value) {
		seg.setShortLE(offset, (short) value);
	}

	/**
	 * Patch a 32-bit little-endian integer at {@code offset}.
	 */
	public static void writeU32Le(OffHeapSlice seg, long offset, int value) {
		seg.setIntLE(offset, value);
	}

	/**
	 * Patch a 64-bit little-endian integer at {@code offset}.
	 */
	public static void writeU64Le(OffHeapSlice seg, long offset, long value) {
		seg.setLongLE(offset, value);
	}

	/**
	 * Flip bit {@code bitIndex} ({@code 0..7}) at {@code byteOffset}.
	 */
	public static void flipBit(OffHeapSlice seg, long byteOffset, int bitIndex) {
		byte b = seg.getByte(byteOffset);
		seg.setByte(byteOffset, (byte) (b ^ (1 << (bitIndex & 7))));
	}
}
