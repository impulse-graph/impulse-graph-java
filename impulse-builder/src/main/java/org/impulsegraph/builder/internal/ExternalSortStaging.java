package org.impulsegraph.builder.internal;

import java.io.*;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;

/**
 * Manages off-heap and on-disk staging for external sorting and topology
 * inversion (CSR -> CSC).
 */
public final class ExternalSortStaging {

	private final Path stagingDir;
	private final long memoryLimitBytes;

	public ExternalSortStaging(Path stagingDir, long memoryLimitBytes) {
		this.stagingDir = stagingDir;
		this.memoryLimitBytes = memoryLimitBytes > 0 ? memoryLimitBytes : 64 * 1024 * 1024L;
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
	 * Computes CSR topology from a source-sorted edge stream. Writes rowOffsets and
	 * columnTargets to staged files and returns their paths.
	 */
	public TopologyFiles buildCsr(int srcNodeCount, long edgeCount, int tgtIdWidth, int edgeIndexWidth,
			Path outputPrefix, EdgeStreamReader reader) throws IOException {
		Path rowOffPath = Files.createTempFile(stagingDir, outputPrefix.getFileName().toString() + "_csr_row_", ".bin");
		Path colIdxPath = Files.createTempFile(stagingDir, outputPrefix.getFileName().toString() + "_csr_col_", ".bin");

		try {
			long[] rowOffsets = new long[srcNodeCount + 1];
			long prevSrc = -1L;

			try (FileChannel colChannel = FileChannel.open(colIdxPath, StandardOpenOption.WRITE)) {
				ByteBuffer colBuf = ByteBuffer.allocateDirect(256 * 1024).order(ByteOrder.LITTLE_ENDIAN);
				long edgesRead = 0;

				while (reader.hasNext()) {
					int count = reader.readNextChunk();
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
						prevSrc = u;
						rowOffsets[(int) u + 1]++;
					}

					ByteBuffer tgtBuf = reader.currentTgtBuffer(count, tgtIdWidth);
					if (tgtBuf != null) {
						writeFully(colChannel, tgtBuf);
					} else {
						for (int i = 0; i < count; i++) {
							long v = reader.currentTgt(i);
							if (colBuf.remaining() < tgtIdWidth) {
								colBuf.flip();
								writeFully(colChannel, colBuf);
								colBuf.clear();
							}
							if (tgtIdWidth == 2) {
								colBuf.putShort((short) v);
							} else if (tgtIdWidth == 8) {
								colBuf.putLong(v);
							} else {
								colBuf.putInt((int) v);
							}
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

			long rowOffBytes;
			try (FileChannel rowChannel = FileChannel.open(rowOffPath, StandardOpenOption.WRITE)) {
				ByteBuffer rowBuf = ByteBuffer.allocateDirect(256 * 1024).order(ByteOrder.LITTLE_ENDIAN);
				for (long offset : rowOffsets) {
					if (rowBuf.remaining() < edgeIndexWidth) {
						rowBuf.flip();
						writeFully(rowChannel, rowBuf);
						rowBuf.clear();
					}
					if (edgeIndexWidth == 8) {
						rowBuf.putLong(offset);
					} else {
						rowBuf.putInt(Math.toIntExact(offset));
					}
				}
				if (rowBuf.position() > 0) {
					rowBuf.flip();
					writeFully(rowChannel, rowBuf);
				}
				rowOffBytes = (long) (srcNodeCount + 1) * edgeIndexWidth;
			}

			long colIdxBytes = edgeCount * tgtIdWidth;
			return new TopologyFiles(rowOffPath, colIdxPath, rowOffBytes, colIdxBytes);
		} catch (IOException | RuntimeException e) {
			deleteQuietly(rowOffPath);
			deleteQuietly(colIdxPath);
			throw e;
		}
	}

	/**
	 * Computes CSC topology from an in-memory or staged CSR representation.
	 */
	public TopologyFiles buildCscFromCsr(int tgtNodeCount, long edgeCount, int srcIdWidth, int tgtIdWidth,
			int edgeIndexWidth, Path outputPrefix, Path csrRowOffPath, Path csrColIdxPath, int srcNodeCount)
			throws IOException {
		Path cscRowOffPath = Files.createTempFile(stagingDir, outputPrefix.getFileName().toString() + "_csc_row_",
				".bin");
		Path cscColIdxPath = Files.createTempFile(stagingDir, outputPrefix.getFileName().toString() + "_csc_col_",
				".bin");

		try {
			long[] inDegrees = new long[tgtNodeCount];
			long[] cscRowOffsets = new long[tgtNodeCount + 1];

			// Pass 1: Count in-degrees (preserving partial unaligned bytes via compact())
			try (FileChannel colCh = FileChannel.open(csrColIdxPath, StandardOpenOption.READ)) {
				ByteBuffer buf = ByteBuffer.allocate(64 * 1024).order(ByteOrder.LITTLE_ENDIAN);
				while (colCh.read(buf) > 0) {
					buf.flip();
					while (buf.remaining() >= tgtIdWidth) {
						long target = (tgtIdWidth == 2)
								? Short.toUnsignedInt(buf.getShort())
								: (tgtIdWidth == 8) ? buf.getLong() : Integer.toUnsignedLong(buf.getInt());
						if (target >= 0 && target < tgtNodeCount) {
							inDegrees[(int) target]++;
						}
					}
					buf.compact();
				}
			}

			// Prefix sum
			long accum = 0;
			for (int n = 0; n < tgtNodeCount; n++) {
				cscRowOffsets[n] = accum;
				accum += inDegrees[n];
			}
			cscRowOffsets[tgtNodeCount] = accum;

			long[] currentOffsets = inDegrees; // reuse array
			System.arraycopy(cscRowOffsets, 0, currentOffsets, 0, tgtNodeCount);

			// Pass 2: Invert edges
			long colBytesTotal = edgeCount * srcIdWidth;
			try (Arena arena = Arena.ofConfined()) {
				MemorySegment cscColSeg = arena.allocate(Math.max(1L, colBytesTotal), 128);

				// Read CSR row offsets (preserving partial unaligned bytes via compact())
				long[] csrRowOff = new long[srcNodeCount + 1];
				try (FileChannel rowCh = FileChannel.open(csrRowOffPath, StandardOpenOption.READ)) {
					ByteBuffer rBuf = ByteBuffer.allocate(64 * 1024).order(ByteOrder.LITTLE_ENDIAN);
					int idx = 0;
					while (rowCh.read(rBuf) > 0) {
						rBuf.flip();
						while (rBuf.remaining() >= edgeIndexWidth && idx <= srcNodeCount) {
							csrRowOff[idx++] = (edgeIndexWidth == 8)
									? rBuf.getLong()
									: Integer.toUnsignedLong(rBuf.getInt());
						}
						rBuf.compact();
					}
				}

				// Stream CSR columns and populate CSC
				try (FileChannel colCh = FileChannel.open(csrColIdxPath, StandardOpenOption.READ)) {
					ByteBuffer cBuf = ByteBuffer.allocate(64 * 1024).order(ByteOrder.LITTLE_ENDIAN);
					int currentSource = 0;
					long edgeCounter = 0;

					while (colCh.read(cBuf) > 0) {
						cBuf.flip();
						while (cBuf.remaining() >= tgtIdWidth) {
							while (currentSource < srcNodeCount && edgeCounter >= csrRowOff[currentSource + 1]) {
								currentSource++;
							}

							long v = (tgtIdWidth == 2)
									? Short.toUnsignedInt(cBuf.getShort())
									: (tgtIdWidth == 8) ? cBuf.getLong() : Integer.toUnsignedLong(cBuf.getInt());

							if (v >= 0 && v < tgtNodeCount) {
								long insertPos = currentOffsets[(int) v]++;
								if (srcIdWidth == 2) {
									cscColSeg.setAtIndex(
											ValueLayout.JAVA_SHORT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN),
											insertPos, (short) currentSource);
								} else if (srcIdWidth == 8) {
									cscColSeg.setAtIndex(
											ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN),
											insertPos, currentSource);
								} else {
									cscColSeg.setAtIndex(
											ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN),
											insertPos, currentSource);
								}
							}
							edgeCounter++;
						}
						cBuf.compact();
					}
				}

				// Write CSC col targets in <= 256MB slices (avoids 2GB asByteBuffer() limit)
				try (FileChannel outCh = FileChannel.open(cscColIdxPath, StandardOpenOption.WRITE)) {
					long written = 0L;
					final long maxSlice = 256L * 1024L * 1024L;
					while (written < colBytesTotal) {
						long chunk = Math.min(maxSlice, colBytesTotal - written);
						ByteBuffer outBuf = cscColSeg.asSlice(written, chunk).asByteBuffer();
						writeFully(outCh, outBuf);
						written += chunk;
					}
				}
			}

			// Write CSC row offsets to file
			long rowOffBytes;
			try (FileChannel outCh = FileChannel.open(cscRowOffPath, StandardOpenOption.WRITE)) {
				ByteBuffer rBuf = ByteBuffer.allocate(64 * 1024).order(ByteOrder.LITTLE_ENDIAN);
				for (long offset : cscRowOffsets) {
					if (rBuf.remaining() < edgeIndexWidth) {
						rBuf.flip();
						writeFully(outCh, rBuf);
						rBuf.clear();
					}
					if (edgeIndexWidth == 8) {
						rBuf.putLong(offset);
					} else {
						rBuf.putInt(Math.toIntExact(offset));
					}
				}
				if (rBuf.position() > 0) {
					rBuf.flip();
					writeFully(outCh, rBuf);
				}
				rowOffBytes = (long) (tgtNodeCount + 1) * edgeIndexWidth;
			}

			return new TopologyFiles(cscRowOffPath, cscColIdxPath, rowOffBytes, colBytesTotal);
		} catch (IOException | RuntimeException e) {
			deleteQuietly(cscRowOffPath);
			deleteQuietly(cscColIdxPath);
			throw e;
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
