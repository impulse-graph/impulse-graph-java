package org.impulsegraph.builder.internal;

import org.impulsegraph.api.memory.OffHeapArena;
import org.impulsegraph.api.memory.OffHeapSlice;
import org.impulsegraph.builder.SimpleEdgeSource;
import org.impulsegraph.builder.api.*;
import org.impulsegraph.builder.spi.AttributeChunkIterator;
import org.impulsegraph.builder.spi.AttributeDataSource;
import org.impulsegraph.spec.v0_11.ImpulseLayoutsV0_11;
import org.impulsegraph.storage.csr.BinarySnapshotLoader;
import org.impulsegraph.storage.csr.RelationSnapshot;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("Wave 6 Builder Hardening Regression Tests (CRIT-08, HIGH-05..07, MED-04)")
class Wave6BuilderHardeningTest {

	// =========================================================================
	// CRIT-08: Canonical Footer SHA-256 over [0, footer_start)
	// =========================================================================

	@Test
	@DisplayName("CRIT-08: Writes canonical 'impulse.sha256' KV over [0, footer_start) with zero trailing raw digest blob")
	void testCanonicalFooterSha256LayoutAndVerification() throws Exception {
		DomainDefinition userDom = DomainDefinition.builder(4L).idWidth(PrimitiveWidth.UINT32).build();
		RelationDefinition knows = RelationDefinition.builder("User", "User")
				.addTopology(Topology.CSR, CompressionScheme.RAW).addTopology(Topology.CSC, CompressionScheme.RAW)
				.dataSource(
						new SimpleEdgeSource(List.of(new SimpleEdgeSource.Edge(0, 1), new SimpleEdgeSource.Edge(2, 3))))
				.build();

		byte[] bytes = SnapshotBuilder.create().addDomain("User", userDom).addRelation("KNOWS", knows)
				.addFooterMetadata("env", "test")
				// Caller attempt to forge impulse.sha256 must be overwritten with true digest
				.addFooterMetadata("impulse.sha256", "0000000000000000000000000000000000000000000000000000000000000000")
				.toByteArray();

		assertThat(bytes.length % 128).isZero();

		ByteBuffer bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
		int trailerPos = bytes.length - 16;
		long footerLen = bb.getLong(trailerPos);
		int trailerVer = bb.getInt(trailerPos + 8);
		int trailerMagic = bb.getInt(trailerPos + 12);

		assertThat(trailerMagic).isEqualTo(ImpulseLayoutsV0_11.SPEC_MAGIC);
		assertThat(trailerVer).isEqualTo(11);
		assertThat(footerLen % 128L).isZero();

		int footerStart = Math.toIntExact(bytes.length - footerLen);
		assertThat(footerStart % 4096).isZero();

		// Compute independent SHA-256 over exact range [0, footerStart)
		MessageDigest md = MessageDigest.getInstance("SHA-256");
		md.update(bytes, 0, footerStart);
		String expectedHex = HexFormat.of().formatHex(md.digest());

		// Parse KV stream directly and verify no unindexed 32B digest follows the KVs
		bb.position(footerStart);
		int kvCount = bb.getInt();
		assertThat(kvCount).isEqualTo(2); // "env" and "impulse.sha256"

		Map<String, String> parsedKvs = new LinkedHashMap<>();
		for (int i = 0; i < kvCount; i++) {
			int kLen = Short.toUnsignedInt(bb.getShort());
			byte[] kb = new byte[kLen];
			bb.get(kb);
			int vLen = bb.getInt();
			byte[] vb = new byte[vLen];
			bb.get(vb);
			parsedKvs.put(new String(kb, StandardCharsets.UTF_8), new String(vb, StandardCharsets.UTF_8));
		}

		assertThat(parsedKvs).containsEntry("env", "test");
		assertThat(parsedKvs).containsEntry("impulse.sha256", expectedHex);
		assertThat(parsedKvs.get("impulse.sha256")).matches("^[0-9a-f]{64}$");

		// Remaining bytes before 16B trailer must be strictly 128B zero alignment pad
		int padBytes = trailerPos - bb.position();
		assertThat(padBytes).isBetween(0, 127);
		for (int p = bb.position(); p < trailerPos; p++) {
			assertThat(bytes[p]).as("Footer alignment padding byte at offset %d", p).isZero();
		}

		// Verify round-trip checksum check via BinarySnapshotLoader
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			BinarySnapshotLoader.LoadedSnapshot loaded = BinarySnapshotLoader.loadSnapshot(bytes, arena, true);
			assertThat(loaded.getMetadata("impulse.sha256")).isEqualTo(expectedHex);

			// Flipping a payload byte before footerStart must fail checksum verification
			byte[] corrupted = Arrays.copyOf(bytes, bytes.length);
			corrupted[footerStart - 1] ^= 0x01;
			assertThatThrownBy(() -> BinarySnapshotLoader.loadSnapshot(corrupted, arena, true))
					.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("SHA-256");
		}
	}

	// =========================================================================
	// HIGH-05: edgeIndexWidth 2.14B (Integer.MAX_VALUE) boundary & 64-bit offsets
	// =========================================================================

	@Test
	@DisplayName("HIGH-05: selectEdgeIndexWidth switches to 8 bytes immediately above Integer.MAX_VALUE")
	void testEdgeIndexWidthBoundarySelection() {
		assertThat(StreamingSnapshotWriter.selectEdgeIndexWidth(100L, 100L, 0L)).isEqualTo(4);
		assertThat(StreamingSnapshotWriter.selectEdgeIndexWidth(100L, 100L, Integer.MAX_VALUE)).isEqualTo(4);
		assertThat(StreamingSnapshotWriter.selectEdgeIndexWidth(100L, 100L, (long) Integer.MAX_VALUE + 1L))
				.isEqualTo(8);
		assertThat(StreamingSnapshotWriter.selectEdgeIndexWidth((long) Integer.MAX_VALUE + 1L, 100L, 0L)).isEqualTo(8);
		assertThat(StreamingSnapshotWriter.selectEdgeIndexWidth(100L, (long) Integer.MAX_VALUE + 1L, 0L)).isEqualTo(8);
		assertThat(
				StreamingSnapshotWriter.selectEdgeIndexWidth(Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE))
				.isEqualTo(4);
	}

	@Test
	@DisplayName("HIGH-05: Snapshot with 2.2B cardinality (> Integer.MAX_VALUE, < 4B) emits edgeIndexWidth = 8")
	void testCardinalityAboveIntMaxUses64BitEdgeIndexWidth() throws Exception {
		DomainDefinition huge = DomainDefinition.builder(2_200_000_000L).idWidth(PrimitiveWidth.UINT64).build();
		RelationDefinition rel = RelationDefinition.builder("Huge", "Huge").dataSource(new SimpleEdgeSource(List.of()))
				.build();

		byte[] bytes = SnapshotBuilder.create().addDomain("Huge", huge).addRelation("LINK", rel).toByteArray();

		int relEntryOff = findFirstRelationEntryOffset(bytes);
		byte writtenEdgeIndexWidth = bytes[relEntryOff + 8];
		assertThat(writtenEdgeIndexWidth).isEqualTo((byte) 8);
	}

	@Test
	@DisplayName("HIGH-05: ExternalSortStaging rejects edgeIndexWidth=4 above uint32 range and supports 8-byte offsets")
	void testExternalSortStagingEdgeIndexWidthGuards(@TempDir Path tempDir) throws IOException {
		ExternalSortStaging staging = new ExternalSortStaging(tempDir, 64 * 1024L);
		ExternalSortStaging.EdgeStreamReader emptyReader = new ExternalSortStaging.EdgeStreamReader() {
			@Override
			public boolean hasNext() {
				return false;
			}
			@Override
			public int readNextChunk() {
				return 0;
			}
			@Override
			public long currentSrc(int index) {
				return 0;
			}
			@Override
			public long currentTgt(int index) {
				return 0;
			}
		};

		assertThatThrownBy(
				() -> staging.buildCsr(10, 10, 0x1_0000_0000L, 4, 4, tempDir.resolve("too_many"), emptyReader))
				.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("uint32");

		assertThatThrownBy(() -> staging.buildCsr(10, 10, 0L, 4, 2, tempDir.resolve("bad_width"), emptyReader))
				.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("edgeIndexWidth");
	}

	// =========================================================================
	// HIGH-06: ExternalSortStaging target ID validation, CSC OOB & int+1 overflow
	// =========================================================================

	@Test
	@DisplayName("HIGH-06: buildCsr rejects OOB target IDs on both fallback and direct-buffer paths")
	void testBuildCsrRejectsOutOfBoundsTargetIds(@TempDir Path tempDir) {
		ExternalSortStaging staging = new ExternalSortStaging(tempDir, 64 * 1024L);

		// Case 1: target == tgtNodeCount (fallback path, currentTgtBuffer == null)
		assertThatThrownBy(
				() -> staging.buildCsr(5, 3, 1, 4, 4, tempDir.resolve("oob_hi"), singleEdgeReader(0L, 3L, false)))
				.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("target ID out of domain bounds");

		// Case 2: negative target ID (fallback path)
		assertThatThrownBy(
				() -> staging.buildCsr(5, 3, 1, 4, 4, tempDir.resolve("oob_neg"), singleEdgeReader(0L, -1L, false)))
				.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("target ID out of domain bounds");

		// Case 3: OOB target ID via direct-buffer fast path (must NOT bypass check!)
		assertThatThrownBy(
				() -> staging.buildCsr(5, 3, 1, 4, 4, tempDir.resolve("oob_buf"), singleEdgeReader(0L, 4L, true)))
				.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("target ID out of domain bounds");

		// Case 4: target ID exceeds tgtIdWidth=2 capacity (65536 > 0xFFFF)
		assertThatThrownBy(() -> staging.buildCsr(5, 70_000, 1, 2, 4, tempDir.resolve("oob_w2"),
				singleEdgeReader(0L, 65_536L, false))).isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("target ID out of domain bounds");

		// Case 5: nodeCount == Integer.MAX_VALUE overflow guard (nodeCount + 1)
		assertThatThrownBy(() -> staging.buildCsr(Integer.MAX_VALUE, 10, 0, 4, 4, tempDir.resolve("ovf_src"),
				singleEdgeReader(0L, 0L, false))).isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("srcNodeCount");

		assertThatThrownBy(() -> staging.buildCsr(10, Integer.MAX_VALUE, 0, 4, 4, tempDir.resolve("ovf_tgt"),
				singleEdgeReader(0L, 0L, false))).isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("tgtNodeCount");
	}

	@Test
	@DisplayName("HIGH-06: StreamingSnapshotWriter fails fast on OOB target ID (via direct OffHeapSlice buffer)")
	void testStreamingWriterRejectsOutOfBoundsTargetId() {
		DomainDefinition src = DomainDefinition.builder(4L).idWidth(PrimitiveWidth.UINT32).build();
		DomainDefinition tgt = DomainDefinition.builder(2L).idWidth(PrimitiveWidth.UINT32).build();
		RelationDefinition rel = RelationDefinition.builder("Src", "Tgt")
				.dataSource(new SimpleEdgeSource(List.of(new SimpleEdgeSource.Edge(0, 2)))).build();

		assertThatThrownBy(() -> SnapshotBuilder.create().addDomain("Src", src).addDomain("Tgt", tgt)
				.addRelation("R", rel).toByteArray()).isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("target ID out of domain bounds");
	}

	@Test
	@DisplayName("HIGH-06: buildCscFromCsr fails fast on OOB target, corrupt CSR row offsets, and Integer.MAX_VALUE")
	void testBuildCscFromCsrFailFastGuards(@TempDir Path tempDir) throws IOException {
		ExternalSortStaging staging = new ExternalSortStaging(tempDir, 64 * 1024L);

		// Create staged CSR files with 1 edge pointing to target 99 (>= tgtNodeCount=5)
		Path rowFile = tempDir.resolve("corrupt_row.bin");
		Path colFile = tempDir.resolve("corrupt_col.bin");
		ByteBuffer rowBuf = ByteBuffer.allocate(3 * 4).order(ByteOrder.LITTLE_ENDIAN);
		rowBuf.putInt(0).putInt(1).putInt(1); // srcNodeCount = 2, edgeCount = 1
		Files.write(rowFile, rowBuf.array());

		ByteBuffer colBuf = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN);
		colBuf.putInt(99); // OOB for tgtNodeCount = 5
		Files.write(colFile, colBuf.array());

		assertThatThrownBy(
				() -> staging.buildCscFromCsr(5, 1, 4, 4, 4, tempDir.resolve("csc_oob"), rowFile, colFile, 2))
				.isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("target ID out of target domain bounds");

		// Create CSR row offsets whose final offset disagrees with edgeCount
		Path badRowFile = tempDir.resolve("bad_row_end.bin");
		Path okColFile = tempDir.resolve("ok_col.bin");
		ByteBuffer badRowBuf = ByteBuffer.allocate(3 * 4).order(ByteOrder.LITTLE_ENDIAN);
		badRowBuf.putInt(0).putInt(0).putInt(0); // last = 0 != edgeCount = 1
		Files.write(badRowFile, badRowBuf.array());

		ByteBuffer okColBuf = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN);
		okColBuf.putInt(1);
		Files.write(okColFile, okColBuf.array());

		assertThatThrownBy(
				() -> staging.buildCscFromCsr(5, 1, 4, 4, 4, tempDir.resolve("csc_bad_row"), badRowFile, okColFile, 2))
				.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Invalid CSR row offsets bounds");

		// Guard tgtNodeCount / srcNodeCount == Integer.MAX_VALUE
		assertThatThrownBy(() -> staging.buildCscFromCsr(Integer.MAX_VALUE, 0, 4, 4, 4, tempDir.resolve("csc_ovf_t"),
				badRowFile, okColFile, 2)).isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("tgtNodeCount");

		assertThatThrownBy(() -> staging.buildCscFromCsr(5, 0, 4, 4, 4, tempDir.resolve("csc_ovf_s"), badRowFile,
				okColFile, Integer.MAX_VALUE)).isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("srcNodeCount");
	}

	// =========================================================================
	// HIGH-07: Default v0.11 + mixed-width bipartite CSR/CSC
	// =========================================================================

	@Test
	@DisplayName("HIGH-07: Default version is v0.11 and supports mixed-width bipartite CSR+CSC round-trip")
	void testDefaultV11MixedWidthBipartiteCscRoundtrip() throws Exception {
		DomainDefinition userDom = DomainDefinition.builder(10L).idWidth(PrimitiveWidth.UINT16).build();
		DomainDefinition itemDom = DomainDefinition.builder(100_000L).idWidth(PrimitiveWidth.UINT32).build();

		List<SimpleEdgeSource.Edge> edges = List.of(new SimpleEdgeSource.Edge(0, 70_000),
				new SimpleEdgeSource.Edge(0, 99_999), new SimpleEdgeSource.Edge(9, 70_000));

		RelationDefinition bought = RelationDefinition.builder("User", "Item")
				.addTopology(Topology.CSR, CompressionScheme.RAW).addTopology(Topology.CSC, CompressionScheme.RAW)
				.dataSource(new SimpleEdgeSource(edges)).build();

		byte[] bytes = SnapshotBuilder.create().addDomain("User", userDom).addDomain("Item", itemDom)
				.addRelation("BOUGHT", bought).toByteArray();

		// Header version must default to 11 (0x000B)
		ByteBuffer bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
		assertThat(bb.getShort(4)).isEqualTo((short) 11);

		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			BinarySnapshotLoader.LoadedSnapshot loaded = BinarySnapshotLoader.loadSnapshot(bytes, arena, true);
			assertThat(loaded.version()).isEqualTo((short) 11);
			assertThat(loaded.getDomain("User").denseIdWidth()).isEqualTo((byte) 2);
			assertThat(loaded.getDomain("Item").denseIdWidth()).isEqualTo((byte) 4);

			RelationSnapshot rel = loaded.graph().getRelationSnapshot("BOUGHT");
			assertThat(rel).isNotNull();
			assertThat(rel.getSrcNodeIdWidth()).isEqualTo((byte) 2);
			assertThat(rel.getNodeIdWidth()).isEqualTo((byte) 4);
			assertThat(rel.hasCsr()).isTrue();
			assertThat(rel.hasCsc()).isTrue();
			assertThat(rel.getTargets(0)).containsExactly(70_000, 99_999);
			assertThat(rel.getTargets(9)).containsExactly(70_000);
			assertThat(rel.getInTargets(70_000)).containsExactly(0, 9);
			assertThat(rel.getInTargets(99_999)).containsExactly(0);
		}
	}

	@Test
	@DisplayName("HIGH-07: Mixed-width bipartite relation fails fast in v0.10 and v0.9 modes")
	void testMixedWidthBipartiteRejectedInV10AndV09() {
		DomainDefinition userDom = DomainDefinition.builder(10L).idWidth(PrimitiveWidth.UINT16).build();
		DomainDefinition itemDom = DomainDefinition.builder(100_000L).idWidth(PrimitiveWidth.UINT32).build();
		RelationDefinition bought = RelationDefinition.builder("User", "Item")
				.addTopology(Topology.CSR, CompressionScheme.RAW).addTopology(Topology.CSC, CompressionScheme.RAW)
				.dataSource(new SimpleEdgeSource(List.of(new SimpleEdgeSource.Edge(0, 70_000)))).build();

		assertThatThrownBy(() -> SnapshotBuilder.create().withVersion((short) 10).addDomain("User", userDom)
				.addDomain("Item", itemDom).addRelation("BOUGHT", bought).toByteArray())
				.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("version 11");

		assertThatThrownBy(() -> SnapshotBuilder.create().withVersion((short) 9).addDomain("User", userDom)
				.addDomain("Item", itemDom).addRelation("BOUGHT", bought).toByteArray())
				.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("version 11");
	}

	// =========================================================================
	// MED-04: vector(BOOL, N), NULLABLE validity contract, section_features bit 0
	// =========================================================================

	@Test
	@DisplayName("MED-04: Both scalar BOOL and vector(BOOL, N) fail fast with UnsupportedOperationException")
	void testBoolAndVectorBoolRejected() {
		AttributeDataSource scalarBool = dummyAttrSource(DataType.BOOL, Nullability.NON_NULL);
		AttributeDataSource vecBool = dummyAttrSource(DataType.vector(DataType.BOOL, 8), Nullability.NON_NULL);

		DomainDefinition domScalar = DomainDefinition.builder(4L).addAttribute("flag", scalarBool).build();
		DomainDefinition domVec = DomainDefinition.builder(4L).addAttribute("flags", vecBool).build();

		assertThatThrownBy(() -> SnapshotBuilder.create().addDomain("D", domScalar).toByteArray())
				.isInstanceOf(UnsupportedOperationException.class).hasMessageContaining("BOOL");

		assertThatThrownBy(() -> SnapshotBuilder.create().addDomain("D", domVec).toByteArray())
				.isInstanceOf(UnsupportedOperationException.class).hasMessageContaining("BOOL[8]");
	}

	@Test
	@DisplayName("MED-04: NULLABLE attribute fails fast when iterator does not supply validity bits, and preserves exact nulls across chunks when it does")
	void testNullableAttributeFailFastAndMultiChunkExactValidity() throws Exception {
		// 1. Iterator without 3-arg nextChunk override must fail fast (no fabricated
		// all-1 bitmap)
		AttributeDataSource missingValidity = new AttributeDataSource() {
			@Override
			public DataType dataType() {
				return DataType.I32;
			}
			@Override
			public Nullability nullability() {
				return Nullability.NULLABLE;
			}
			@Override
			public AttributeChunkIterator iterator() {
				return new AttributeChunkIterator() {
					private boolean done = false;
					@Override
					public boolean hasNext() {
						return !done;
					}
					@Override
					public int nextChunk(OffHeapSlice destination, int limit) {
						done = true;
						destination.setIntAtIndexLE(0, 42);
						return 1;
					}
				};
			}
		};

		DomainDefinition badDom = DomainDefinition.builder(1L).addAttribute("x", missingValidity).build();
		assertThatThrownBy(() -> SnapshotBuilder.create().addDomain("D", badDom).toByteArray())
				.isInstanceOf(UnsupportedOperationException.class).hasMessageContaining("NULLABLE");

		// 2. Multi-chunk nullable attribute (chunks of 3, 4, 3 -> 10 elements across
		// byte boundary)
		int[] vals = {10, 0, 30, 0, 50, 60, 0, 80, 90, 0};
		boolean[] valid = {true, false, true, false, true, true, false, true, true, false};
		int[] chunkSizes = {3, 4, 3};

		AttributeDataSource chunkedNullable = new AttributeDataSource() {
			@Override
			public DataType dataType() {
				return DataType.I32;
			}
			@Override
			public Nullability nullability() {
				return Nullability.NULLABLE;
			}
			@Override
			public AttributeChunkIterator iterator() {
				return new AttributeChunkIterator() {
					private int pos = 0;
					private int chunkIdx = 0;

					@Override
					public boolean hasNext() {
						return pos < vals.length;
					}

					@Override
					public int nextChunk(OffHeapSlice destination, int limit) {
						throw new AssertionError("Writer must invoke 3-arg nextChunk for NULLABLE attributes");
					}

					@Override
					public int nextChunk(OffHeapSlice destination, boolean[] validityBits, int limit) {
						int n = Math.min(limit, chunkSizes[chunkIdx++]);
						for (int i = 0; i < n; i++) {
							validityBits[i] = valid[pos];
							destination.setIntAtIndexLE(i, vals[pos]);
							pos++;
						}
						return n;
					}
				};
			}
		};

		DomainDefinition okDom = DomainDefinition.builder(10L).addAttribute("score", chunkedNullable).build();
		byte[] bytes = SnapshotBuilder.create().addDomain("D", okDom).toByteArray();

		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			BinarySnapshotLoader.LoadedSnapshot loaded = BinarySnapshotLoader.loadSnapshot(bytes, arena, true);
			BinarySnapshotLoader.LoadedDomain dom = loaded.getDomain("D");
			OffHeapSlice dataSlice = dom.getAttributeSegment("score");
			OffHeapSlice valSlice = dom.getValiditySegment("score");

			assertThat(valSlice.byteSize()).isEqualTo(128L);
			for (int i = 0; i < vals.length; i++) {
				boolean bit = ((valSlice.getByte(i / 8) >>> (i % 8)) & 1) != 0;
				assertThat(bit).as("validity bit at index %d", i).isEqualTo(valid[i]);
				assertThat(dataSlice.getIntAtIndexLE(i)).isEqualTo(vals[i]);
			}
			// Bits beyond cardinality (10..1023) must be zero
			assertThat(valSlice.getByte(1) & 0xFC).isZero();
			for (int b = 2; b < 128; b++) {
				assertThat(valSlice.getByte(b)).isZero();
			}
		}
	}

	@Test
	@DisplayName("MED-04: section_features bit 0 encodes RAW_UINT32 (0x01), NOT hasCsc, and never sets bit 2 on v0.10/v0.11")
	void testSectionFeaturesBit0MatchesSpec() throws Exception {
		// 1. UINT32 relation WITHOUT CSC -> bit 0 MUST be 1 (RAW_UINT32)
		DomainDefinition d32 = DomainDefinition.builder(4L).idWidth(PrimitiveWidth.UINT32).build();
		RelationDefinition r32NoCsc = RelationDefinition.builder("D", "D")
				.addTopology(Topology.CSR, CompressionScheme.RAW)
				.dataSource(new SimpleEdgeSource(List.of(new SimpleEdgeSource.Edge(0, 1)))).build();
		byte[] b32NoCsc = SnapshotBuilder.create().addDomain("D", d32).addRelation("R", r32NoCsc).toByteArray();
		assertThat(readFirstRelationSectionFeatures(b32NoCsc)).isEqualTo(ImpulseLayoutsV0_11.SECTION_FEAT_RAW_UINT32);

		// 2. UINT16 relation WITH CSC on v0.11 -> bit 0 MUST be 0 (not RAW_UINT32), bit
		// 2 MUST be 0 (not VIRTUAL)
		DomainDefinition d16 = DomainDefinition.builder(4L).idWidth(PrimitiveWidth.UINT16).build();
		RelationDefinition r16WithCsc = RelationDefinition.builder("D", "D")
				.addTopology(Topology.CSR, CompressionScheme.RAW).addTopology(Topology.CSC, CompressionScheme.RAW)
				.dataSource(new SimpleEdgeSource(List.of(new SimpleEdgeSource.Edge(0, 1)))).build();
		byte[] b16V11 = SnapshotBuilder.create().withVersion((short) 11).addDomain("D", d16)
				.addRelation("R", r16WithCsc).toByteArray();
		assertThat(readFirstRelationSectionFeatures(b16V11)).isZero();

		// 3. UINT64 relation WITH CSC on v0.11 -> 0L
		DomainDefinition d64 = DomainDefinition.builder(4L).idWidth(PrimitiveWidth.UINT64).build();
		RelationDefinition r64WithCsc = RelationDefinition.builder("D", "D")
				.addTopology(Topology.CSR, CompressionScheme.RAW).addTopology(Topology.CSC, CompressionScheme.RAW)
				.dataSource(new SimpleEdgeSource(List.of(new SimpleEdgeSource.Edge(0, 1)))).build();
		byte[] b64V11 = SnapshotBuilder.create().withVersion((short) 11).addDomain("D", d64)
				.addRelation("R", r64WithCsc).toByteArray();
		assertThat(readFirstRelationSectionFeatures(b64V11)).isZero();

		// 4. UINT16 relation on v0.9 -> SECTION_FEAT_RAW_UINT16 (0x04L)
		byte[] b16V09 = SnapshotBuilder.create().withVersion((short) 9).addDomain("D", d16).addRelation("R", r16WithCsc)
				.toByteArray();
		assertThat(readFirstRelationSectionFeatures(b16V09)).isEqualTo(ImpulseLayoutsV0_11.SECTION_FEAT_RAW_UINT16);
	}

	// =========================================================================
	// Helpers
	// =========================================================================

	private static ExternalSortStaging.EdgeStreamReader singleEdgeReader(long src, long tgt, boolean directTgtBuf) {
		return new ExternalSortStaging.EdgeStreamReader() {
			private boolean done = false;

			@Override
			public boolean hasNext() {
				return !done;
			}

			@Override
			public int readNextChunk() {
				done = true;
				return 1;
			}

			@Override
			public long currentSrc(int index) {
				return src;
			}

			@Override
			public long currentTgt(int index) {
				return tgt;
			}

			@Override
			public ByteBuffer currentTgtBuffer(int count, int tgtIdWidth) {
				if (!directTgtBuf) {
					return null;
				}
				ByteBuffer b = ByteBuffer.allocateDirect(tgtIdWidth).order(ByteOrder.LITTLE_ENDIAN);
				if (tgtIdWidth == 2) {
					b.putShort((short) tgt);
				} else if (tgtIdWidth == 8) {
					b.putLong(tgt);
				} else {
					b.putInt((int) tgt);
				}
				b.flip();
				return b;
			}
		};
	}

	private static AttributeDataSource dummyAttrSource(DataType dt, Nullability nullability) {
		return new AttributeDataSource() {
			@Override
			public DataType dataType() {
				return dt;
			}
			@Override
			public Nullability nullability() {
				return nullability;
			}
			@Override
			public AttributeChunkIterator iterator() {
				return new AttributeChunkIterator() {
					@Override
					public boolean hasNext() {
						return false;
					}
					@Override
					public int nextChunk(OffHeapSlice destination, int limit) {
						return 0;
					}
				};
			}
		};
	}

	private static int findFirstRelationEntryOffset(byte[] snapshotBytes) {
		ByteBuffer bb = ByteBuffer.wrap(snapshotBytes).order(ByteOrder.LITTLE_ENDIAN);
		short version = bb.getShort(4);
		int dataOffset = bb.getInt(6);
		int domainCount = Short.toUnsignedInt(bb.getShort(10));

		int pos = dataOffset;
		int strPoolBytes = bb.getInt(pos);
		pos += 4 + strPoolBytes;
		pos = (pos + 127) & ~127;

		for (int i = 0; i < domainCount; i++) {
			if (version >= 10) {
				int attrCount = Short.toUnsignedInt(bb.getShort(pos + 16));
				pos += 32 + attrCount * 44;
			} else {
				pos += 16;
			}
		}
		pos = (pos + 127) & ~127;
		return pos;
	}

	private static long readFirstRelationSectionFeatures(byte[] snapshotBytes) {
		int relEntryOff = findFirstRelationEntryOffset(snapshotBytes);
		return ByteBuffer.wrap(snapshotBytes).order(ByteOrder.LITTLE_ENDIAN).getLong(relEntryOff + 32);
	}
}
