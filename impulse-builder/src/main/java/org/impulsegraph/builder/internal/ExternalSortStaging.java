package org.impulsegraph.builder.internal;

import org.impulsegraph.api.memory.OffHeapArena;
import org.impulsegraph.api.memory.OffHeapSlice;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Objects;

/**
 * Manages off-heap and on-disk staging for CSR validation/serialization and
 * topology inversion (CSR -&gt; CSC).
 */
public final class ExternalSortStaging {

	private static final int MIN_IO_BUFFER_BYTES = 4 * 1024;
	private static final int MAX_IO_BUFFER_BYTES = 256 * 1024;

	private final Path stagingDir;
	private final int ioBufferBytes;

	public ExternalSortStaging(Path stagingDir, long memoryLimitBytes) {
		this.stagingDir = Objects.requireNonNull(stagingDir, "stagingDir cannot be null");
		long effectiveLimit = memoryLimitBytes > 0 ? memoryLimitBytes : 64 * 1024 * 1024L;
		this.ioBufferBytes = (int) Math.max(MIN_IO_BUFFER_BYTES, Math.min(MAX_IO_BUFFER_BYTES, effectiveLimit));
	}

	public record TopologyFiles(Path rowOffsetsFile, Path columnTargetsFile, long rowOffsetsBytes,
			long columnTargetsBytes) implements AutoCloseable {
		@Override
		public void close() {
			System.Logger log = System.getLogger(ExternalSortStaging.class.getName());
			try {
				Files.deleteIfExists(rowOffsetsFile);
			} catch (IOException e) {
				log.log(System.Logger.Level.DEBUG, "Failed to delete staged rowOffsetsFile " + rowOffsetsFile, e);
			}
			try {
				Files.deleteIfExists(columnTargetsFile);
			} catch (IOException e) {
				log.log(System.Logger.Level.DEBUG, "Failed to delete staged columnTargetsFile " + columnTargetsFile, e);
			}
		}
	}

	/**
	 * Validates and computes CSR topology from a source-sorted edge stream. Writes
	 * little-endian rowOffsets and columnTargets to staged files and returns their
	 * paths.
	 */
	public TopologyFiles buildCsr(int srcNodeCount, int tgtNodeCount, long edgeCount, int tgtIdWidth,
			int edgeIndexWidth, Path outputPrefix, EdgeStreamReader reader) throws IOException {
		validateNodeCount(srcNodeCount, "srcNodeCount");
		validateNodeCount(tgtNodeCount, "tgtNodeCount");
		if (edgeCount < 0) {
			throw new IllegalArgumentException("edgeCount cannot be negative: " + edgeCount);
		}
		validateIdWidth(tgtIdWidth, "tgtIdWidth");
		validateEdgeIndexWidth(edgeIndexWidth);
		Objects.requireNonNull(outputPrefix, "outputPrefix cannot be null");
		Objects.requireNonNull(reader, "reader cannot be null");

		if (edgeIndexWidth == 4 && edgeCount > 0xFFFF_FFFFL) {
			throw new IllegalArgumentException("edgeCount exceeds uint32 range for edgeIndexWidth=4: " + edgeCount);
		}
		long maxTgtId = maxRepresentableId(tgtIdWidth);

		Path rowOffPath = Files.createTempFile(stagingDir, outputPrefix.getFileName().toString() + "_csr_row_", ".bin");
		Path colIdxPath = Files.createTempFile(stagingDir, outputPrefix.getFileName().toString() + "_csr_col_", ".bin");

		try {
			long[] rowOffsets = new long[srcNodeCount + 1];
			long prevSrc = -1L;

			try (FileChannel colChannel = FileChannel.open(colIdxPath, StandardOpenOption.WRITE)) {
				ByteBuffer colBuf = ByteBuffer.allocateDirect(ioBufferBytes).order(ByteOrder.LITTLE_ENDIAN);
				long edgesRead = 0L;

				while (reader.hasNext()) {
					int count = reader.readNextChunk();
					if (count < 0) {
						throw new IllegalArgumentException("EdgeStreamReader returned negative chunk count: " + count);
					}
					if (count == 0) {
						break;
					}
					for (int i = 0; i < count; i++) {
						long u = reader.currentSrc(i);
						if (u < 0 || u >= srcNodeCount) {
							throw new IllegalArgumentException(
									"Edge source ID out of domain bounds [0, " + srcNodeCount + "): " + u);
						}
						if (u < prevSrc) {
							throw new IllegalArgumentException(
									"Edges must be sorted by source ID (saw " + u + " after " + prevSrc + ")");
						}
						long v = reader.currentTgt(i);
						if (v < 0 || v >= tgtNodeCount || v > maxTgtId) {
							throw new IllegalArgumentException("Edge target ID out of domain bounds [0, " + tgtNodeCount
									+ ") or width " + tgtIdWidth + "B: " + v);
						}
						prevSrc = u;
						rowOffsets[(int) u + 1]++;
					}

					ByteBuffer tgtBuf = reader.currentTgtBuffer(count, tgtIdWidth);
					if (tgtBuf != null) {
						long expectedChunkBytes = (long) count * tgtIdWidth;
						if (tgtBuf.remaining() != expectedChunkBytes) {
							throw new IllegalArgumentException("Direct target buffer byte length mismatch: expected="
									+ expectedChunkBytes + ", actual=" + tgtBuf.remaining());
						}
						if (colBuf.position() > 0) {
							colBuf.flip();
							writeFully(colChannel, colBuf);
							colBuf.clear();
						}
						writeFully(colChannel, tgtBuf);
					} else {
						for (int i = 0; i < count; i++) {
							long v = reader.currentTgt(i);
							if (colBuf.remaining() < tgtIdWidth) {
								colBuf.flip();
								writeFully(colChannel, colBuf);
								colBuf.clear();
							}
							writeUnsignedWidthLE(colBuf, tgtIdWidth, v);
						}
					}
					edgesRead += count;
				}

				if (edgesRead != edgeCount) {
					throw new IllegalArgumentException(
							"Edge stream count mismatch: declared=" + edgeCount + ", actual=" + edgesRead);
				}

				if (colBuf.position() > 0) {
					colBuf.flip();
					writeFully(colChannel, colBuf);
				}
			}

			// Prefix sum for CSR row offsets
			for (int i = 0; i < srcNodeCount; i++) {
				rowOffsets[i + 1] += rowOffsets[i];
			}

			long rowOffBytes = ((long) srcNodeCount + 1L) * edgeIndexWidth;
			try (FileChannel rowChannel = FileChannel.open(rowOffPath, StandardOpenOption.WRITE)) {
				ByteBuffer rowBuf = ByteBuffer.allocateDirect(ioBufferBytes).order(ByteOrder.LITTLE_ENDIAN);
				for (long offset : rowOffsets) {
					if (rowBuf.remaining() < edgeIndexWidth) {
						rowBuf.flip();
						writeFully(rowChannel, rowBuf);
						rowBuf.clear();
					}
					writeEdgeIndexOffset(rowBuf, edgeIndexWidth, offset);
				}
				if (rowBuf.position() > 0) {
					rowBuf.flip();
					writeFully(rowChannel, rowBuf);
				}
			}

			long colIdxBytes = Math.multiplyExact(edgeCount, (long) tgtIdWidth);
			return new TopologyFiles(rowOffPath, colIdxPath, rowOffBytes, colIdxBytes);
		} catch (IOException | RuntimeException e) {
			deleteQuietly(rowOffPath);
			deleteQuietly(colIdxPath);
			throw e;
		}
	}

	/**
	 * Computes CSC topology by transposing a staged CSR representation. Fails fast
	 * on any out-of-bounds target ID, source ID, or truncated/inconsistent CSR
	 * staging file.
	 */
	public TopologyFiles buildCscFromCsr(int tgtNodeCount, long edgeCount, int srcIdWidth, int tgtIdWidth,
			int edgeIndexWidth, Path outputPrefix, Path csrRowOffPath, Path csrColIdxPath, int srcNodeCount)
			throws IOException {
		validateNodeCount(tgtNodeCount, "tgtNodeCount");
		validateNodeCount(srcNodeCount, "srcNodeCount");
		if (edgeCount < 0) {
			throw new IllegalArgumentException("edgeCount cannot be negative: " + edgeCount);
		}
		validateIdWidth(srcIdWidth, "srcIdWidth");
		validateIdWidth(tgtIdWidth, "tgtIdWidth");
		validateEdgeIndexWidth(edgeIndexWidth);
		Objects.requireNonNull(outputPrefix, "outputPrefix cannot be null");
		Objects.requireNonNull(csrRowOffPath, "csrRowOffPath cannot be null");
		Objects.requireNonNull(csrColIdxPath, "csrColIdxPath cannot be null");

		if (edgeIndexWidth == 4 && edgeCount > 0xFFFF_FFFFL) {
			throw new IllegalArgumentException("edgeCount exceeds uint32 range for edgeIndexWidth=4: " + edgeCount);
		}
		long maxSrcId = maxRepresentableId(srcIdWidth);
		long expectedCsrRowBytes = ((long) srcNodeCount + 1L) * edgeIndexWidth;
		long expectedCsrColBytes = Math.multiplyExact(edgeCount, (long) tgtIdWidth);
		long colBytesTotal = Math.multiplyExact(edgeCount, (long) srcIdWidth);

		Path cscRowOffPath = Files.createTempFile(stagingDir, outputPrefix.getFileName().toString() + "_csc_row_",
				".bin");
		Path cscColIdxPath = Files.createTempFile(stagingDir, outputPrefix.getFileName().toString() + "_csc_col_",
				".bin");

		try {
			long[] inDegrees = new long[tgtNodeCount];
			long[] cscRowOffsets = new long[tgtNodeCount + 1];

			// Pass 1: Count in-degrees with strict bounds validation
			long pass1Edges = 0L;
			try (FileChannel colCh = FileChannel.open(csrColIdxPath, StandardOpenOption.READ)) {
				long actualColBytes = colCh.size();
				if (actualColBytes != expectedCsrColBytes) {
					throw new IllegalArgumentException("CSR column targets byte size mismatch: expected="
							+ expectedCsrColBytes + ", actual=" + actualColBytes);
				}
				ByteBuffer buf = ByteBuffer.allocate(ioBufferBytes).order(ByteOrder.LITTLE_ENDIAN);
				while (colCh.read(buf) > 0) {
					buf.flip();
					while (buf.remaining() >= tgtIdWidth) {
						long target = readUnsignedWidthLE(buf, tgtIdWidth);
						if (target < 0 || target >= tgtNodeCount) {
							throw new IllegalArgumentException(
									"CSR target ID out of target domain bounds [0, " + tgtNodeCount + "): " + target);
						}
						inDegrees[(int) target]++;
						pass1Edges++;
					}
					buf.compact();
				}
				if (buf.position() != 0) {
					throw new IllegalArgumentException(
							"Truncated CSR column targets file: " + buf.position() + " trailing bytes");
				}
			}
			if (pass1Edges != edgeCount) {
				throw new IllegalArgumentException(
						"CSR column targets count mismatch: declared=" + edgeCount + ", actual=" + pass1Edges);
			}

			// Prefix sum
			long accum = 0L;
			for (int n = 0; n < tgtNodeCount; n++) {
				cscRowOffsets[n] = accum;
				accum += inDegrees[n];
			}
			cscRowOffsets[tgtNodeCount] = accum;

			long[] currentOffsets = inDegrees; // reuse array
			System.arraycopy(cscRowOffsets, 0, currentOffsets, 0, tgtNodeCount);

			// Pass 2: Invert edges into off-heap slice
			try (OffHeapArena arena = OffHeapArena.ofConfined()) {
				OffHeapSlice cscColSeg = arena.allocate(Math.max(1L, colBytesTotal), 128L);

				// Read and validate CSR row offsets
				long[] csrRowOff = new long[srcNodeCount + 1];
				int idx = 0;
				try (FileChannel rowCh = FileChannel.open(csrRowOffPath, StandardOpenOption.READ)) {
					long actualRowBytes = rowCh.size();
					if (actualRowBytes != expectedCsrRowBytes) {
						throw new IllegalArgumentException("CSR row offsets byte size mismatch: expected="
								+ expectedCsrRowBytes + ", actual=" + actualRowBytes);
					}
					ByteBuffer rBuf = ByteBuffer.allocate(ioBufferBytes).order(ByteOrder.LITTLE_ENDIAN);
					while (idx <= srcNodeCount && rowCh.read(rBuf) > 0) {
						rBuf.flip();
						while (rBuf.remaining() >= edgeIndexWidth && idx <= srcNodeCount) {
							csrRowOff[idx++] = (edgeIndexWidth == 8)
									? rBuf.getLong()
									: Integer.toUnsignedLong(rBuf.getInt());
						}
						rBuf.compact();
					}
				}
				if (idx != srcNodeCount + 1) {
					throw new IllegalArgumentException(
							"Truncated CSR row offsets file: expected " + (srcNodeCount + 1) + " entries, read " + idx);
				}
				if (csrRowOff[0] != 0L || csrRowOff[srcNodeCount] != edgeCount) {
					throw new IllegalArgumentException("Invalid CSR row offsets bounds: first=" + csrRowOff[0]
							+ ", last=" + csrRowOff[srcNodeCount] + ", edgeCount=" + edgeCount);
				}
				for (int i = 0; i < srcNodeCount; i++) {
					if (csrRowOff[i + 1] < csrRowOff[i]) {
						throw new IllegalArgumentException("Non-monotonic CSR row offsets at source " + i + ": "
								+ csrRowOff[i] + " -> " + csrRowOff[i + 1]);
					}
				}

				// Stream CSR columns and populate CSC
				long edgeCounter = 0L;
				try (FileChannel colCh = FileChannel.open(csrColIdxPath, StandardOpenOption.READ)) {
					ByteBuffer cBuf = ByteBuffer.allocate(ioBufferBytes).order(ByteOrder.LITTLE_ENDIAN);
					int currentSource = 0;

					while (colCh.read(cBuf) > 0) {
						cBuf.flip();
						while (cBuf.remaining() >= tgtIdWidth) {
							while (currentSource < srcNodeCount && edgeCounter >= csrRowOff[currentSource + 1]) {
								currentSource++;
							}
							if (currentSource >= srcNodeCount) {
								throw new IllegalArgumentException("CSR edge index " + edgeCounter
										+ " exceeds source domain bounds [0, " + srcNodeCount + ")");
							}
							if (currentSource > maxSrcId) {
								throw new IllegalArgumentException("Source node ID " + currentSource
										+ " exceeds capacity of srcIdWidth=" + srcIdWidth + "B");
							}

							long v = readUnsignedWidthLE(cBuf, tgtIdWidth);
							if (v < 0 || v >= tgtNodeCount) {
								throw new IllegalArgumentException(
										"CSR target ID out of target domain bounds [0, " + tgtNodeCount + "): " + v);
							}
							long insertPos = currentOffsets[(int) v]++;
							cscColSeg.writeUnsignedWidthLE(insertPos, srcIdWidth, currentSource);
							edgeCounter++;
						}
						cBuf.compact();
					}
				}
				if (edgeCounter != edgeCount) {
					throw new IllegalArgumentException(
							"CSR pass-2 edge count mismatch: declared=" + edgeCount + ", actual=" + edgeCounter);
				}

				// Write CSC col targets in <= 256MB slices (avoids 2GB ByteBuffer limit)
				try (FileChannel outCh = FileChannel.open(cscColIdxPath, StandardOpenOption.WRITE)) {
					long written = 0L;
					final long maxSlice = 256L * 1024L * 1024L;
					while (written < colBytesTotal) {
						long chunk = Math.min(maxSlice, colBytesTotal - written);
						ByteBuffer outBuf = cscColSeg.asByteBuffer(written, chunk);
						writeFully(outCh, outBuf);
						written += chunk;
					}
				}
			}

			// Write CSC row offsets to file
			long rowOffBytes = ((long) tgtNodeCount + 1L) * edgeIndexWidth;
			try (FileChannel outCh = FileChannel.open(cscRowOffPath, StandardOpenOption.WRITE)) {
				ByteBuffer rBuf = ByteBuffer.allocate(ioBufferBytes).order(ByteOrder.LITTLE_ENDIAN);
				for (long offset : cscRowOffsets) {
					if (rBuf.remaining() < edgeIndexWidth) {
						rBuf.flip();
						writeFully(outCh, rBuf);
						rBuf.clear();
					}
					writeEdgeIndexOffset(rBuf, edgeIndexWidth, offset);
				}
				if (rBuf.position() > 0) {
					rBuf.flip();
					writeFully(outCh, rBuf);
				}
			}

			return new TopologyFiles(cscRowOffPath, cscColIdxPath, rowOffBytes, colBytesTotal);
		} catch (IOException | RuntimeException e) {
			deleteQuietly(cscRowOffPath);
			deleteQuietly(cscColIdxPath);
			throw e;
		}
	}

	private static void validateNodeCount(int nodeCount, String label) {
		if (nodeCount < 0 || nodeCount >= Integer.MAX_VALUE) {
			throw new IllegalArgumentException(
					label + " must be in [0, Integer.MAX_VALUE - 1] (cannot allocate nodeCount + 1): " + nodeCount);
		}
	}

	private static void validateIdWidth(int width, String label) {
		if (width != 2 && width != 4 && width != 8) {
			throw new IllegalArgumentException("Unsupported " + label + " (must be 2, 4, or 8): " + width);
		}
	}

	private static void validateEdgeIndexWidth(int width) {
		if (width != 4 && width != 8) {
			throw new IllegalArgumentException("Unsupported edgeIndexWidth (must be 4 or 8): " + width);
		}
	}

	private static long maxRepresentableId(int width) {
		return switch (width) {
			case 2 -> 0xFFFFL;
			case 4 -> 0xFFFF_FFFFL;
			case 8 -> Long.MAX_VALUE;
			default -> throw new IllegalArgumentException("Unsupported ID width: " + width);
		};
	}

	private static long readUnsignedWidthLE(ByteBuffer buf, int width) {
		return switch (width) {
			case 2 -> Short.toUnsignedLong(buf.getShort());
			case 4 -> Integer.toUnsignedLong(buf.getInt());
			case 8 -> buf.getLong();
			default -> throw new IllegalArgumentException("Unsupported ID width: " + width);
		};
	}

	private static void writeUnsignedWidthLE(ByteBuffer buf, int width, long value) {
		switch (width) {
			case 2 -> buf.putShort((short) value);
			case 4 -> buf.putInt((int) value);
			case 8 -> buf.putLong(value);
			default -> throw new IllegalArgumentException("Unsupported ID width: " + width);
		}
	}

	private static void writeEdgeIndexOffset(ByteBuffer buf, int edgeIndexWidth, long offset) {
		if (edgeIndexWidth == 8) {
			buf.putLong(offset);
		} else {
			if (offset < 0 || offset > 0xFFFF_FFFFL) {
				throw new IllegalArgumentException("Offset exceeds uint32 range for edgeIndexWidth=4: " + offset);
			}
			buf.putInt((int) offset);
		}
	}

	private static void deleteQuietly(Path path) {
		try {
			Files.deleteIfExists(path);
		} catch (IOException ignored) {
		}
	}

	private static void writeFully(FileChannel ch, ByteBuffer buf) throws IOException {
		while (buf.hasRemaining()) {
			ch.write(buf);
		}
	}

	public interface EdgeStreamReader {
		boolean hasNext();
		int readNextChunk();
		long currentSrc(int index);
		long currentTgt(int index);

		default ByteBuffer currentTgtBuffer(int count, int tgtIdWidth) {
			return null;
		}

		default void accumulateRowOffsets(int[] rowOffsets, int count, int srcNodeCount) {
			for (int i = 0; i < count; i++) {
				long u = currentSrc(i);
				if (u >= 0 && u < srcNodeCount) {
					rowOffsets[(int) u + 1]++;
				}
			}
		}
	}
}
