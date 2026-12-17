package org.impulsegraph.api.sidecar;

import org.impulsegraph.api.memory.OffHeapArena;
import org.impulsegraph.api.memory.OffHeapSlice;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Objects;

/**
 * Immutable handle to an external Domain-sized vector or frontier sidecar file
 * (raw flat little-endian binary or NumPy {@code .npy} v1.0/v2.0/v3.0).
 *
 * <p>
 * Defaults to read-only OS {@code mmap} via {@link OffHeapArena#mapReadOnly} (0
 * B JVM heap payload copy even on 100M+ node domains). Pure {@code 65.0}
 * bytecode with zero {@code java.lang.foreign.*} references.
 */
public final class DomainSidecar implements AutoCloseable {

	public enum Dtype {
		F32(4), F64(8), I64(8), U64(8), FRONTIER_BITSET(8), FRONTIER_U32(4), FRONTIER_U64(8),
		I8(1), I16(2), I32(4), U8(1), U16(2), U32(4);

		private final int elemBytes;

		Dtype(int elemBytes) {
			this.elemBytes = elemBytes;
		}

		public int elemBytes() {
			return elemBytes;
		}
	}

	public enum IoMode {
		/** Read-only OS mmap (default; 0 JVM heap copy). */
		MMAP,
		/** Sequential 256 KB bulk read into off-heap arena, closing channel on open. */
		READ
	}

	public enum NanPolicy {
		/** Treat IEEE-754 NaN as Kleene NULL (default). */
		AS_NULL,
		/** Fail fast with IllegalArgumentException on any NaN. */
		REJECT
	}

	public record OpenOptions(IoMode ioMode, NanPolicy nanPolicy, Path validBitsPath) {
		public static final OpenOptions DEFAULT = new OpenOptions(IoMode.MMAP, NanPolicy.AS_NULL, null);

		public OpenOptions {
			Objects.requireNonNull(ioMode, "ioMode");
			Objects.requireNonNull(nanPolicy, "nanPolicy");
		}

		public static OpenOptions of(IoMode ioMode) {
			return new OpenOptions(ioMode, NanPolicy.AS_NULL, null);
		}

		public static OpenOptions of(IoMode ioMode, NanPolicy nanPolicy) {
			return new OpenOptions(ioMode, nanPolicy, null);
		}
	}

	private static final int CHUNK_BYTES = 256 * 1024;
	private static final byte[] NPY_MAGIC = new byte[]{(byte) 0x93, 'N', 'U', 'M', 'P', 'Y'};

	private final Dtype dtype;
	private final long count;
	private final String domainName;
	private final NanPolicy nanPolicy;
	private final OffHeapArena ownedArena;
	private final OffHeapSlice dataSlice;
	private final OffHeapSlice validBitsSlice;

	private DomainSidecar(Dtype dtype, long count, String domainName, NanPolicy nanPolicy, OffHeapArena ownedArena,
			OffHeapSlice dataSlice, OffHeapSlice validBitsSlice) {
		this.dtype = dtype;
		this.count = count;
		this.domainName = domainName;
		this.nanPolicy = nanPolicy;
		this.ownedArena = ownedArena;
		this.dataSlice = dataSlice;
		this.validBitsSlice = validBitsSlice;
	}

	/**
	 * Opens a raw flat little-endian binary sidecar. Pass {@code expectedCount < 0}
	 * to infer count from file size.
	 */
	public static DomainSidecar openRaw(Path path, Dtype dtype, String domainName, long expectedCount, OpenOptions opts)
			throws IOException {
		Objects.requireNonNull(path, "path");
		Objects.requireNonNull(dtype, "dtype");
		OpenOptions eff = (opts != null) ? opts : OpenOptions.DEFAULT;

		OffHeapArena arena = OffHeapArena.ofShared();
		try {
			OffHeapSlice raw = loadRegion(path, eff.ioMode(), arena);
			return finalizeSidecar(dtype, raw, 0L, raw.byteSize(), domainName, expectedCount, eff, arena);
		} catch (Throwable t) {
			arena.close();
			throw t;
		}
	}

	public static DomainSidecar openRaw(Path path, Dtype dtype, String domainName, long expectedCount)
			throws IOException {
		return openRaw(path, dtype, domainName, expectedCount, OpenOptions.DEFAULT);
	}

	/**
	 * Opens a byte-range sub-slice {@code [byteOffset, byteOffset + byteLen)} inside
	 * a packed raw binary slab file (e.g. multi-corner {@code corners.bin}) without
	 * per-vector file-descriptor sprawl. Pass {@code byteLen == 0} to map to EOF.
	 */
	public static DomainSidecar openRawRange(Path path, long byteOffset, long byteLen, Dtype dtype, String scopeName,
			long expectedCount, OpenOptions opts) throws IOException {
		Objects.requireNonNull(path, "path");
		Objects.requireNonNull(dtype, "dtype");
		if (byteOffset < 0L || byteLen < 0L) {
			throw new IllegalArgumentException("byteOffset and byteLen must be >= 0");
		}
		OpenOptions eff = (opts != null) ? opts : OpenOptions.DEFAULT;

		OffHeapArena arena = OffHeapArena.ofShared();
		try {
			OffHeapSlice raw = loadRegion(path, eff.ioMode(), arena);
			if (byteOffset > raw.byteSize()) {
				throw new IllegalArgumentException("byteOffset " + byteOffset + " exceeds file size " + raw.byteSize());
			}
			long avail = raw.byteSize() - byteOffset;
			long want = (byteLen == 0L) ? avail : byteLen;
			if (want > avail) {
				throw new IllegalArgumentException("byteLen " + byteLen + " exceeds remaining bytes " + avail);
			}
			return finalizeSidecar(dtype, raw, byteOffset, want, scopeName, expectedCount, eff, arena);
		} catch (Throwable t) {
			arena.close();
			throw t;
		}
	}

	public static DomainSidecar openRawRange(Path path, long byteOffset, long byteLen, Dtype dtype, String scopeName,
			long expectedCount) throws IOException {
		return openRawRange(path, byteOffset, byteLen, dtype, scopeName, expectedCount, OpenOptions.DEFAULT);
	}

	/**
	 * Opens a NumPy {@code .npy} (v1.0/v2.0/v3.0) 1-D little-endian sidecar.
	 */
	public static DomainSidecar openNpy(Path path, String domainName, long expectedCount, OpenOptions opts)
			throws IOException {
		Objects.requireNonNull(path, "path");
		OpenOptions eff = (opts != null) ? opts : OpenOptions.DEFAULT;

		OffHeapArena arena = OffHeapArena.ofShared();
		try {
			OffHeapSlice raw = loadRegion(path, eff.ioMode(), arena);
			NpyHeader hdr = parseNpyHeader(raw);
			long payloadBytes = raw.byteSize() - hdr.dataOffset;
			return finalizeSidecar(hdr.dtype, raw, hdr.dataOffset, payloadBytes, domainName, expectedCount, eff, arena);
		} catch (Throwable t) {
			arena.close();
			throw t;
		}
	}

	public static DomainSidecar openNpy(Path path, String domainName, long expectedCount) throws IOException {
		return openNpy(path, domainName, expectedCount, OpenOptions.DEFAULT);
	}

	/**
	 * Wraps a caller-owned read-only {@link OffHeapSlice} with zero copy.
	 */
	public static DomainSidecar ofSlice(OffHeapSlice data, Dtype dtype, long count, String domainName) {
		Objects.requireNonNull(data, "data");
		Objects.requireNonNull(dtype, "dtype");
		if (count < 0) {
			throw new IllegalArgumentException("count must be >= 0");
		}
		long requiredBytes;
		if (dtype == Dtype.FRONTIER_BITSET) {
			requiredBytes = (count > 0L) ? (((count + 63L) >>> 6) * 8L) : 0L;
		} else {
			if (count > Long.MAX_VALUE / dtype.elemBytes()) {
				throw new IllegalArgumentException("count overflows byte size: " + count);
			}
			requiredBytes = count * dtype.elemBytes();
		}
		if (data.byteSize() < requiredBytes) {
			throw new IllegalArgumentException(
					"OffHeapSlice too small for " + dtype + "[" + count + "]: need " + requiredBytes
							+ " bytes, got " + data.byteSize());
		}
		return new DomainSidecar(dtype, count, domainName, NanPolicy.AS_NULL, null, data, null);
	}

	public Dtype dtype() {
		return dtype;
	}

	public long count() {
		return count;
	}

	public String domainName() {
		return domainName;
	}

	public NanPolicy nanPolicy() {
		return nanPolicy;
	}

	public OffHeapSlice dataSlice() {
		return dataSlice;
	}

	public OffHeapSlice validBitsSlice() {
		return validBitsSlice;
	}

	@Override
	public void close() {
		if (ownedArena != null) {
			ownedArena.close();
		}
	}

	private static OffHeapSlice loadRegion(Path path, IoMode mode, OffHeapArena arena) throws IOException {
		try (FileChannel ch = FileChannel.open(path, StandardOpenOption.READ)) {
			long size = ch.size();
			if (size == 0L) {
				return OffHeapSlice.NULL;
			}
			if (mode == IoMode.MMAP) {
				return arena.mapReadOnly(ch, 0L, size);
			}
			OffHeapSlice dst = arena.allocate(size, 64L);
			ByteBuffer buf = ByteBuffer.allocateDirect((int) Math.min(CHUNK_BYTES, size));
			long pos = 0L;
			while (pos < size) {
				buf.clear();
				int want = (int) Math.min(buf.capacity(), size - pos);
				buf.limit(want);
				int n = ch.read(buf, pos);
				if (n <= 0) {
					throw new IOException("Unexpected EOF reading sidecar " + path);
				}
				buf.flip();
				OffHeapSlice src = OffHeapSlice.ofBuffer(buf);
				dst.copyFrom(src, 0L, pos, n);
				pos += n;
			}
			return dst;
		}
	}

	private static DomainSidecar finalizeSidecar(Dtype dtype, OffHeapSlice raw, long payloadOffset, long payloadBytes,
			String domainName, long expectedCount, OpenOptions opts, OffHeapArena arena) throws IOException {
		long count;
		if (dtype == Dtype.FRONTIER_BITSET) {
			if (expectedCount >= 0L) {
				long expectedWords = (expectedCount > 0L) ? ((expectedCount + 63L) >>> 6) : 0L;
				if (payloadBytes != expectedWords * 8L) {
					throw new IllegalArgumentException("FRONTIER_BITSET byte length mismatch: expected "
							+ (expectedWords * 8L) + ", got " + payloadBytes);
				}
				count = expectedCount;
			} else {
				if ((payloadBytes % 8L) != 0L) {
					throw new IllegalArgumentException("FRONTIER_BITSET byte length must be a multiple of 8");
				}
				count = (payloadBytes / 8L) * 64L;
			}
		} else if (dtype == Dtype.FRONTIER_U32 || dtype == Dtype.FRONTIER_U64) {
			if ((payloadBytes % dtype.elemBytes()) != 0L) {
				throw new IllegalArgumentException("Frontier IDs file size not a multiple of element width");
			}
			count = payloadBytes / dtype.elemBytes();
		} else {
			if ((payloadBytes % dtype.elemBytes()) != 0L) {
				throw new IllegalArgumentException("Vector sidecar size not a multiple of element width");
			}
			count = payloadBytes / dtype.elemBytes();
			if (expectedCount >= 0L && count != expectedCount) {
				throw new IllegalArgumentException(
						"Vector sidecar length mismatch: expected " + expectedCount + ", got " + count);
			}
		}

		if (count > Integer.MAX_VALUE) {
			throw new IllegalArgumentException("Sidecar count exceeds Java VM limit: " + count);
		}

		OffHeapSlice payload = (payloadBytes == 0L)
				? OffHeapSlice.NULL
				: (payloadOffset == 0L ? raw : raw.slice(payloadOffset, payloadBytes));

		// Validate tail padding bits for FRONTIER_BITSET
		if (dtype == Dtype.FRONTIER_BITSET && expectedCount > 0L && (expectedCount & 63L) != 0L) {
			long nw = (expectedCount + 63L) >>> 6;
			long lastWord = payload.getLongLE((nw - 1L) * 8L);
			long tailMask = ~((1L << (expectedCount & 63L)) - 1L);
			if ((lastWord & tailMask) != 0L) {
				throw new IllegalArgumentException("FRONTIER_BITSET has non-zero tail padding bits");
			}
		}

		// Validate sparse IDs against expectedCount
		if (expectedCount >= 0L && count > 0L) {
			if (dtype == Dtype.FRONTIER_U32) {
				for (long i = 0; i < count; i++) {
					long id = Integer.toUnsignedLong(payload.getIntLE(i * 4L));
					if (id >= expectedCount) {
						throw new IllegalArgumentException("FRONTIER_U32 id out of bounds: " + id);
					}
				}
			} else if (dtype == Dtype.FRONTIER_U64) {
				for (long i = 0; i < count; i++) {
					long id = payload.getLongLE(i * 8L);
					if (Long.compareUnsigned(id, expectedCount) >= 0) {
						throw new IllegalArgumentException("FRONTIER_U64 id out of bounds: " + id);
					}
				}
			}
		}

		// Validate NAN_REJECT upfront
		if (opts.nanPolicy() == NanPolicy.REJECT && count > 0L) {
			if (dtype == Dtype.F32) {
				for (long i = 0; i < count; i++) {
					if (Float.isNaN(payload.getFloatLE(i * 4L))) {
						throw new IllegalArgumentException("NaN encountered under NanPolicy.REJECT at index " + i);
					}
				}
			} else if (dtype == Dtype.F64) {
				for (long i = 0; i < count; i++) {
					if (Double.isNaN(payload.getDoubleLE(i * 8L))) {
						throw new IllegalArgumentException("NaN encountered under NanPolicy.REJECT at index " + i);
					}
				}
			}
		}

		OffHeapSlice validBits = null;
		if (opts.validBitsPath() != null) {
			long expectedValidBytes = (count > 0L) ? (((count + 63L) >>> 6) * 8L) : 0L;
			validBits = loadRegion(opts.validBitsPath(), opts.ioMode(), arena);
			if (validBits.byteSize() != expectedValidBytes) {
				throw new IllegalArgumentException("validBits byte length mismatch: expected " + expectedValidBytes
						+ ", got " + validBits.byteSize());
			}
		}

		return new DomainSidecar(dtype, count, domainName, opts.nanPolicy(), arena, payload, validBits);
	}

	private record NpyHeader(Dtype dtype, long count, long dataOffset) {
	}

	private static NpyHeader parseNpyHeader(OffHeapSlice raw) {
		long fileSize = raw.byteSize();
		if (fileSize < 10L) {
			throw new IllegalArgumentException("Invalid .npy file: too short");
		}
		for (int i = 0; i < NPY_MAGIC.length; i++) {
			if (raw.getByte(i) != NPY_MAGIC[i]) {
				throw new IllegalArgumentException("Invalid .npy magic");
			}
		}
		int major = raw.getByte(6) & 0xFF;
		int minor = raw.getByte(7) & 0xFF;
		long preamble;
		long headerLen;
		if (major == 1 && minor == 0) {
			preamble = 10L;
			headerLen = Short.toUnsignedLong(raw.getShortLE(8));
		} else if ((major == 2 || major == 3) && minor == 0) {
			if (fileSize < 12L) {
				throw new IllegalArgumentException("Invalid .npy v2/v3 header");
			}
			preamble = 12L;
			headerLen = Integer.toUnsignedLong(raw.getIntLE(8));
		} else {
			throw new IllegalArgumentException("Unsupported .npy version " + major + "." + minor);
		}
		if (headerLen == 0L || headerLen > 65536L || preamble + headerLen > fileSize) {
			throw new IllegalArgumentException("Invalid .npy header length");
		}
		byte[] hdrBytes = new byte[(int) headerLen];
		for (int i = 0; i < hdrBytes.length; i++) {
			hdrBytes[i] = raw.getByte(preamble + i);
		}
		String hdr = new String(hdrBytes, StandardCharsets.US_ASCII);
		String descr = extractQuotedValue(hdr, "descr");
		String fortran = extractTokenValue(hdr, "fortran_order");
		String shape = extractTupleValue(hdr, "shape");
		if (descr == null || fortran == null || shape == null) {
			throw new IllegalArgumentException("Malformed .npy header dict: " + hdr.trim());
		}
		if (!"False".equals(fortran)) {
			throw new IllegalArgumentException("Unsupported .npy fortran_order=" + fortran);
		}
		String sTrim = shape.trim();
		if (!sTrim.endsWith(",") || sTrim.indexOf(',') != sTrim.length() - 1) {
			throw new IllegalArgumentException("Only 1-D .npy arrays are supported; got shape=(" + shape + ")");
		}
		long count = Long.parseLong(sTrim.substring(0, sTrim.length() - 1).trim());
		if (count < 0L) {
			throw new IllegalArgumentException("Negative .npy shape");
		}
		Dtype dtype = switch (descr) {
			case "<f4" -> Dtype.F32;
			case "<f8" -> Dtype.F64;
			case "<i8" -> Dtype.I64;
			case "<u8" -> Dtype.U64;
			case "<u4" -> Dtype.FRONTIER_U32;
			default -> throw new IllegalArgumentException("Unsupported .npy dtype: " + descr);
		};
		long dataOff = preamble + headerLen;
		if (dataOff + count * dtype.elemBytes() != fileSize) {
			throw new IllegalArgumentException("Truncated or oversized .npy payload");
		}
		return new NpyHeader(dtype, count, dataOff);
	}

	private static String extractQuotedValue(String hdr, String key) {
		int kIdx = hdr.indexOf("'" + key + "'");
		if (kIdx < 0)
			kIdx = hdr.indexOf("\"" + key + "\"");
		if (kIdx < 0)
			return null;
		int colon = hdr.indexOf(':', kIdx + key.length() + 2);
		if (colon < 0)
			return null;
		int i = colon + 1;
		while (i < hdr.length() && Character.isWhitespace(hdr.charAt(i)))
			i++;
		if (i >= hdr.length() || (hdr.charAt(i) != '\'' && hdr.charAt(i) != '"'))
			return null;
		char q = hdr.charAt(i++);
		int end = hdr.indexOf(q, i);
		return (end < 0) ? null : hdr.substring(i, end);
	}

	private static String extractTokenValue(String hdr, String key) {
		int kIdx = hdr.indexOf("'" + key + "'");
		if (kIdx < 0)
			kIdx = hdr.indexOf("\"" + key + "\"");
		if (kIdx < 0)
			return null;
		int colon = hdr.indexOf(':', kIdx + key.length() + 2);
		if (colon < 0)
			return null;
		int i = colon + 1;
		while (i < hdr.length() && Character.isWhitespace(hdr.charAt(i)))
			i++;
		int start = i;
		while (i < hdr.length() && Character.isLetter(hdr.charAt(i)))
			i++;
		return (i > start) ? hdr.substring(start, i) : null;
	}

	private static String extractTupleValue(String hdr, String key) {
		int kIdx = hdr.indexOf("'" + key + "'");
		if (kIdx < 0)
			kIdx = hdr.indexOf("\"" + key + "\"");
		if (kIdx < 0)
			return null;
		int colon = hdr.indexOf(':', kIdx + key.length() + 2);
		if (colon < 0)
			return null;
		int open = hdr.indexOf('(', colon + 1);
		int close = (open >= 0) ? hdr.indexOf(')', open + 1) : -1;
		return (open >= 0 && close > open) ? hdr.substring(open + 1, close) : null;
	}
}
