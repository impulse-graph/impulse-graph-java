package org.impulsegraph.api.sidecar;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;

/**
 * Chunked streaming sidecar writer for raw flat little-endian binaries and
 * 64-byte aligned NumPy {@code .npy} v1.0 files.
 */
public final class SidecarExporter {

	private static final int CHUNK_BYTES = 64 * 1024;
	private static final int QNAN_F32 = 0x7FC00000;
	private static final long QNAN_F64 = 0x7FF8000000000000L;

	private SidecarExporter() {
	}

	public static void writeDoubles(Path path, double[] data, long[] validBits, DomainSidecar.Dtype targetDtype,
			boolean npy, boolean atomic) throws IOException {
		int n = data.length;
		if (targetDtype != DomainSidecar.Dtype.F32 && targetDtype != DomainSidecar.Dtype.F64) {
			throw new IllegalArgumentException("targetDtype must be F32 or F64 for double output");
		}
		Path tmp = atomic ? tempPath(path) : path;
		try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
				StandardOpenOption.TRUNCATE_EXISTING)) {
			if (npy) {
				writeFully(ch, buildNpyV1Header(targetDtype == DomainSidecar.Dtype.F32 ? "<f4" : "<f8", n));
			}
			ByteBuffer buf = ByteBuffer.allocateDirect(CHUNK_BYTES).order(ByteOrder.LITTLE_ENDIAN);
			if (targetDtype == DomainSidecar.Dtype.F32) {
				for (int i = 0; i < n; i++) {
					if (buf.remaining() < 4) {
						buf.flip();
						writeFully(ch, buf);
						buf.clear();
					}
					boolean valid = (validBits == null) || (((validBits[i >>> 6] >>> (i & 63)) & 1L) != 0L);
					if (!valid || Double.isNaN(data[i])) {
						buf.putInt(QNAN_F32);
					} else {
						buf.putFloat((float) data[i]);
					}
				}
			} else {
				for (int i = 0; i < n; i++) {
					if (buf.remaining() < 8) {
						buf.flip();
						writeFully(ch, buf);
						buf.clear();
					}
					boolean valid = (validBits == null) || (((validBits[i >>> 6] >>> (i & 63)) & 1L) != 0L);
					if (!valid || Double.isNaN(data[i])) {
						buf.putLong(QNAN_F64);
					} else {
						buf.putDouble(data[i]);
					}
				}
			}
			if (buf.position() > 0) {
				buf.flip();
				writeFully(ch, buf);
			}
		} catch (Throwable t) {
			if (atomic)
				Files.deleteIfExists(tmp);
			throw t;
		}
		if (atomic) {
			Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
		}
	}

	public static void writeLongs(Path path, long[] data, long[] validBits, DomainSidecar.Dtype targetDtype,
			boolean npy, boolean atomic, long nullSentinel) throws IOException {
		int n = data.length;
		if (targetDtype != DomainSidecar.Dtype.I64 && targetDtype != DomainSidecar.Dtype.U64
				&& targetDtype != DomainSidecar.Dtype.FRONTIER_U32 && targetDtype != DomainSidecar.Dtype.FRONTIER_U64) {
			throw new IllegalArgumentException("Unsupported integer targetDtype: " + targetDtype);
		}
		Path tmp = atomic ? tempPath(path) : path;
		try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
				StandardOpenOption.TRUNCATE_EXISTING)) {
			if (npy) {
				String descr = switch (targetDtype) {
					case I64 -> "<i8";
					case U64, FRONTIER_U64 -> "<u8";
					case FRONTIER_U32 -> "<u4";
					default -> throw new IllegalStateException();
				};
				writeFully(ch, buildNpyV1Header(descr, n));
			}
			ByteBuffer buf = ByteBuffer.allocateDirect(CHUNK_BYTES).order(ByteOrder.LITTLE_ENDIAN);
			if (targetDtype == DomainSidecar.Dtype.FRONTIER_U32) {
				for (int i = 0; i < n; i++) {
					if (buf.remaining() < 4) {
						buf.flip();
						writeFully(ch, buf);
						buf.clear();
					}
					buf.putInt((int) data[i]);
				}
			} else {
				for (int i = 0; i < n; i++) {
					if (buf.remaining() < 8) {
						buf.flip();
						writeFully(ch, buf);
						buf.clear();
					}
					boolean valid = (validBits == null) || (((validBits[i >>> 6] >>> (i & 63)) & 1L) != 0L);
					buf.putLong(valid ? data[i] : nullSentinel);
				}
			}
			if (buf.position() > 0) {
				buf.flip();
				writeFully(ch, buf);
			}
		} catch (Throwable t) {
			if (atomic)
				Files.deleteIfExists(tmp);
			throw t;
		}
		if (atomic) {
			Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
		}
	}

	public static void writeBitset(Path path, long[] words, long domainCard, boolean atomic) throws IOException {
		int nw = (domainCard > 0L) ? (int) ((domainCard + 63L) >>> 6) : 0;
		long lastMask = ((domainCard & 63L) != 0L) ? ((1L << (domainCard & 63L)) - 1L) : -1L;
		Path tmp = atomic ? tempPath(path) : path;
		try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
				StandardOpenOption.TRUNCATE_EXISTING)) {
			ByteBuffer buf = ByteBuffer.allocateDirect(CHUNK_BYTES).order(ByteOrder.LITTLE_ENDIAN);
			for (int wi = 0; wi < nw; wi++) {
				if (buf.remaining() < 8) {
					buf.flip();
					writeFully(ch, buf);
					buf.clear();
				}
				long w = (words != null && wi < words.length) ? words[wi] : 0L;
				if (wi == nw - 1) {
					w &= lastMask;
				}
				buf.putLong(w);
			}
			if (buf.position() > 0) {
				buf.flip();
				writeFully(ch, buf);
			}
		} catch (Throwable t) {
			if (atomic)
				Files.deleteIfExists(tmp);
			throw t;
		}
		if (atomic) {
			Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
		}
	}

	private static ByteBuffer buildNpyV1Header(String descr, long count) {
		String dict = "{'descr': '" + descr + "', 'fortran_order': False, 'shape': (" + count + ",), }";
		int baseLen = 10 + dict.length() + 1;
		int padded = (baseLen + 63) & ~63;
		int spaces = padded - baseLen;
		StringBuilder sb = new StringBuilder(padded - 10);
		sb.append(dict);
		for (int i = 0; i < spaces; i++)
			sb.append(' ');
		sb.append('\n');
		byte[] dictBytes = sb.toString().getBytes(StandardCharsets.US_ASCII);
		ByteBuffer out = ByteBuffer.allocate(padded).order(ByteOrder.LITTLE_ENDIAN);
		out.put((byte) 0x93).put((byte) 'N').put((byte) 'U').put((byte) 'M').put((byte) 'P').put((byte) 'Y');
		out.put((byte) 1).put((byte) 0);
		out.putShort((short) dictBytes.length);
		out.put(dictBytes);
		out.flip();
		return out;
	}

	private static void writeFully(FileChannel ch, ByteBuffer buf) throws IOException {
		while (buf.hasRemaining()) {
			ch.write(buf);
		}
	}

	private static Path tempPath(Path path) {
		long pid = ProcessHandle.current().pid();
		return path.resolveSibling(path.getFileName().toString() + ".tmp." + pid);
	}
}
