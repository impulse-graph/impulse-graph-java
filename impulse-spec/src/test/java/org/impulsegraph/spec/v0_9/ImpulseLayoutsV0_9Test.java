package org.impulsegraph.spec.v0_9;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.reflect.Constructor;
import java.lang.reflect.Modifier;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.impulsegraph.spec.v0_9.ImpulseLayoutsV0_9.*;

@DisplayName("Impulse Layouts v0.9 Specification Test Suite")
class ImpulseLayoutsV0_9Test {

	@Test
	@DisplayName("Test private constructor accessibility and instantiation for coverage")
	void testPrivateConstructor() throws Exception {
		Constructor<ImpulseLayoutsV0_9> constructor = ImpulseLayoutsV0_9.class.getDeclaredConstructor();
		assertThat(Modifier.isPrivate(constructor.getModifiers())).isTrue();
		constructor.setAccessible(true);
		ImpulseLayoutsV0_9 instance = constructor.newInstance();
		assertThat(instance).isNotNull();
	}

	@Test
	@DisplayName("Test header specification constants")
	void testHeaderConstants() {
		assertThat(MAGIC).isEqualTo(0x494D5053);
		assertThat(SPEC_MAGIC).isEqualTo(0x494D5053);
		assertThat(VERSION_MAJOR).isEqualTo((short) 0);
		assertThat(VERSION_MINOR).isEqualTo((short) 9);
		assertThat(SPEC_VERSION_PACKED).isEqualTo((short) 9);
		assertThat(HEADER_BASELINE_OFFSET).isEqualTo(4096);

		byte[] magicBytes = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(MAGIC).array();
		assertThat(new String(magicBytes, StandardCharsets.US_ASCII)).isEqualTo("IMPS");
	}

	@Test
	@DisplayName("Test struct layout byte sizes")
	void testLayoutByteSizes() {
		assertThat(HEADER_BYTES).isEqualTo(4096);
		assertThat(DOMAIN_ENTRY_BYTES).isEqualTo(16);
		assertThat(RELATION_ENTRY_BYTES).isEqualTo(128);
		assertThat(ATTR_DESCRIPTOR_BYTES).isEqualTo(44);
		assertThat(INDEX_ENTRY_BYTES).isEqualTo(64);
		assertThat(FOOTER_TRAILER_BYTES).isEqualTo(16);
	}

	@Test
	@DisplayName("Test Section 1 Baseline Snapshot Header field byte offsets")
	void testSnapshotHeaderFieldOffsets() {
		assertThat(HDR_OFF_MAGIC).isEqualTo(0);
		assertThat(HDR_OFF_VERSION).isEqualTo(4);
		assertThat(HDR_OFF_DATA_OFFSET).isEqualTo(6);
		assertThat(HDR_OFF_DOMAIN_COUNT).isEqualTo(10);
		assertThat(HDR_OFF_RELATION_COUNT).isEqualTo(12);
		assertThat(HDR_OFF_TIMESTAMP_MS).isEqualTo(14);
		assertThat(HDR_OFF_REQUIRED_FEATURES).isEqualTo(22);
		assertThat(HDR_OFF_FOOTER_DIR_OFFSET).isEqualTo(30);
		assertThat(HDR_OFF_FOOTER_DIR_BYTES).isEqualTo(38);
		assertThat(HDR_OFF_SNAPSHOT_UUID).isEqualTo(46);
		assertThat(HDR_OFF_HEADER_CHECKSUM).isEqualTo(62);
		assertThat(HDR_OFF_HEADER_PADDING).isEqualTo(64);
	}

	@Test
	@DisplayName("Test Section 2 Domain Catalog Entry field byte offsets")
	void testDomainCatalogEntryFieldOffsets() {
		assertThat(DOM_OFF_DOMAIN_ID).isEqualTo(0);
		assertThat(DOM_OFF_KEY_TYPE).isEqualTo(2);
		assertThat(DOM_OFF_RESERVED).isEqualTo(3);
		assertThat(DOM_OFF_NAME_OFFSET).isEqualTo(4);
		assertThat(DOM_OFF_NODE_COUNT).isEqualTo(8);
	}

	@Test
	@DisplayName("Test Section 2 Relation Directory Entry field byte offsets")
	void testRelationDirectoryEntryFieldOffsets() {
		assertThat(REL_OFF_RELATION_ID).isEqualTo(0);
		assertThat(REL_OFF_SRC_DOMAIN_ID).isEqualTo(2);
		assertThat(REL_OFF_TGT_DOMAIN_ID).isEqualTo(4);
		assertThat(REL_OFF_ENCODING_ID).isEqualTo(6);
		assertThat(REL_OFF_NODE_ID_WIDTH).isEqualTo(7);
		assertThat(REL_OFF_EDGE_INDEX_WIDTH).isEqualTo(8);
		assertThat(REL_OFF_RESERVED1).isEqualTo(9);
		assertThat(REL_OFF_NAME_OFFSET).isEqualTo(12);
		assertThat(REL_OFF_NODE_COUNT).isEqualTo(16);
		assertThat(REL_OFF_EDGE_COUNT).isEqualTo(24);
		assertThat(REL_OFF_SECTION_FEATURES).isEqualTo(32);
		assertThat(REL_OFF_CSR_ROW_OFF_OFFSET).isEqualTo(40);
		assertThat(REL_OFF_CSR_ROW_OFF_BYTES).isEqualTo(48);
		assertThat(REL_OFF_CSR_COL_IDX_OFFSET).isEqualTo(56);
		assertThat(REL_OFF_CSR_COL_IDX_BYTES).isEqualTo(64);
		assertThat(REL_OFF_CSC_ROW_OFF_OFFSET).isEqualTo(72);
		assertThat(REL_OFF_CSC_ROW_OFF_BYTES).isEqualTo(80);
		assertThat(REL_OFF_CSC_COL_IDX_OFFSET).isEqualTo(88);
		assertThat(REL_OFF_CSC_COL_IDX_BYTES).isEqualTo(96);
		assertThat(REL_OFF_ATTR_COUNT).isEqualTo(104);
		assertThat(REL_OFF_RESERVED2).isEqualTo(106);
	}

	@Test
	@DisplayName("Test Section 2 Edge Attribute Descriptor field byte offsets")
	void testAttributeDescriptorFieldOffsets() {
		assertThat(ATTR_OFF_NAME_OFFSET).isEqualTo(0);
		assertThat(ATTR_OFF_TYPE_CODE).isEqualTo(4);
		assertThat(ATTR_OFF_RESERVED1).isEqualTo(5);
		assertThat(ATTR_OFF_RESERVED2).isEqualTo(6);
		assertThat(ATTR_OFF_DIMENSION).isEqualTo(8);
		assertThat(ATTR_OFF_DATA_OFFSET).isEqualTo(12);
		assertThat(ATTR_OFF_DATA_BYTES).isEqualTo(20);
		assertThat(ATTR_OFF_OFFSETS_OFFSET).isEqualTo(28);
		assertThat(ATTR_OFF_OFFSETS_BYTES).isEqualTo(36);
	}

	@Test
	@DisplayName("Test Section 2.6 Secondary Index Directory Entry field byte offsets")
	void testIndexDirectoryEntryFieldOffsets() {
		assertThat(IDX_OFF_INDEX_ID).isEqualTo(0);
		assertThat(IDX_OFF_DOMAIN_ID).isEqualTo(4);
		assertThat(IDX_OFF_RELATION_ID).isEqualTo(6);
		assertThat(IDX_OFF_ATTRIBUTE_INDEX).isEqualTo(8);
		assertThat(IDX_OFF_INDEX_TYPE).isEqualTo(10);
		assertThat(IDX_OFF_RESERVED1).isEqualTo(11);
		assertThat(IDX_OFF_NAME_OFFSET).isEqualTo(12);
		assertThat(IDX_OFF_DATA_OFFSET).isEqualTo(16);
		assertThat(IDX_OFF_DATA_BYTES).isEqualTo(24);
		assertThat(IDX_OFF_PAYLOAD_FEATURE_MASK).isEqualTo(32);
		assertThat(IDX_OFF_RESERVED_PADDING).isEqualTo(40);
	}

	@Test
	@DisplayName("Test Section Footer Trailer field byte offsets")
	void testFooterTrailerFieldOffsets() {
		assertThat(FTR_OFF_FOOTER_LENGTH).isEqualTo(0);
		assertThat(FTR_OFF_SPEC_VERSION).isEqualTo(8);
		assertThat(FTR_OFF_FOOTER_MAGIC).isEqualTo(12);
	}

	@Test
	@DisplayName("Test 128-byte hardware alignment rules for vector traversal offsets")
	void test128ByteHardwareAlignmentRules() {
		assertThat(is128ByteAligned(HEADER_BASELINE_OFFSET)).isTrue();
		assertThat(is4KbPageAligned(HEADER_BASELINE_OFFSET)).isTrue();
		assertThat(is128ByteAligned(HEADER_BYTES)).isTrue();
		assertThat(is4KbPageAligned(HEADER_BYTES)).isTrue();
		assertThat(RELATION_ENTRY_BYTES % 128).isZero();
		assertThat(is128ByteAligned(RELATION_ENTRY_BYTES)).isTrue();

		assertThat(align128(0L)).isEqualTo(0L);
		assertThat(align128(1L)).isEqualTo(128L);
		assertThat(align128(127L)).isEqualTo(128L);
		assertThat(align128(128L)).isEqualTo(128L);
		assertThat(align128(129L)).isEqualTo(256L);
		assertThat(align128(4096L)).isEqualTo(4096L);

		assertThat(align4Kb(0L)).isEqualTo(0L);
		assertThat(align4Kb(1L)).isEqualTo(4096L);
		assertThat(align4Kb(4095L)).isEqualTo(4096L);
		assertThat(align4Kb(4096L)).isEqualTo(4096L);
		assertThat(align4Kb(4097L)).isEqualTo(8192L);
	}

	@ParameterizedTest
	@ValueSource(longs = {0L, 128L, 256L, 512L, 1024L, 2048L, 4096L, 8192L, 65536L, 1048576L})
	@DisplayName("Test valid 128-byte aligned offsets")
	void testValid128ByteAlignedOffsets(long offset) {
		assertThat(is128ByteAligned(offset)).isTrue();
		assertThat(align128(offset)).isEqualTo(offset);
	}

	@ParameterizedTest
	@ValueSource(longs = {1L, 2L, 15L, 63L, 64L, 127L, 129L, 255L, 257L, 4095L, 4097L})
	@DisplayName("Test non-128-byte aligned offsets")
	void testNon128ByteAlignedOffsets(long offset) {
		assertThat(is128ByteAligned(offset)).isFalse();
		long aligned = align128(offset);
		assertThat(is128ByteAligned(aligned)).isTrue();
		assertThat(aligned).isGreaterThan(offset);
		assertThat(aligned - offset).isLessThan(128L);
	}

	@Test
	@DisplayName("Test Header serialization and layout offset reading round-trip")
	void testHeaderBinarySerializationRoundTrip() {
		byte[] buffer = new byte[HEADER_BYTES];
		ByteBuffer bb = ByteBuffer.wrap(buffer).order(ByteOrder.LITTLE_ENDIAN);

		bb.putInt(HDR_OFF_MAGIC, MAGIC);
		bb.putShort(HDR_OFF_VERSION, SPEC_VERSION_PACKED);
		bb.putInt(HDR_OFF_DATA_OFFSET, HEADER_BASELINE_OFFSET);
		bb.putShort(HDR_OFF_DOMAIN_COUNT, (short) 3);
		bb.putShort(HDR_OFF_RELATION_COUNT, (short) 5);
		bb.putLong(HDR_OFF_TIMESTAMP_MS, 1726444800000L);
		bb.putLong(HDR_OFF_REQUIRED_FEATURES, 0x01L);
		bb.putLong(HDR_OFF_FOOTER_DIR_OFFSET, 65536L);
		bb.putLong(HDR_OFF_FOOTER_DIR_BYTES, 1024L);

		byte[] uuid = new byte[]{1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16};
		bb.position(HDR_OFF_SNAPSHOT_UUID);
		bb.put(uuid);

		bb.putShort(HDR_OFF_HEADER_CHECKSUM, (short) 0xABCD);

		assertThat(bb.getInt(HDR_OFF_MAGIC)).isEqualTo(MAGIC);
		assertThat(bb.getShort(HDR_OFF_VERSION)).isEqualTo(SPEC_VERSION_PACKED);
		assertThat(bb.getInt(HDR_OFF_DATA_OFFSET)).isEqualTo(HEADER_BASELINE_OFFSET);
		assertThat(bb.getShort(HDR_OFF_DOMAIN_COUNT)).isEqualTo((short) 3);
		assertThat(bb.getShort(HDR_OFF_RELATION_COUNT)).isEqualTo((short) 5);
		assertThat(bb.getLong(HDR_OFF_TIMESTAMP_MS)).isEqualTo(1726444800000L);
		assertThat(bb.getLong(HDR_OFF_REQUIRED_FEATURES)).isEqualTo(0x01L);
		assertThat(bb.getLong(HDR_OFF_FOOTER_DIR_OFFSET)).isEqualTo(65536L);
		assertThat(bb.getLong(HDR_OFF_FOOTER_DIR_BYTES)).isEqualTo(1024L);

		byte[] readUuid = new byte[16];
		bb.position(HDR_OFF_SNAPSHOT_UUID);
		bb.get(readUuid);
		assertThat(readUuid).containsExactly(uuid);

		assertThat(bb.getShort(HDR_OFF_HEADER_CHECKSUM)).isEqualTo((short) 0xABCD);
	}

	@Test
	@DisplayName("Test struct layout terminal field boundaries and pure-constant isolation")
	void testStructLayoutBoundariesAndPureConstants() {
		assertThat(HDR_OFF_HEADER_PADDING + 4032).isEqualTo(HEADER_BYTES);
		assertThat(DOM_OFF_NODE_COUNT + 8).isEqualTo(DOMAIN_ENTRY_BYTES);
		assertThat(REL_OFF_RESERVED2 + 22).isEqualTo(RELATION_ENTRY_BYTES);
		assertThat(ATTR_OFF_OFFSETS_BYTES + 8).isEqualTo(ATTR_DESCRIPTOR_BYTES);
		assertThat(IDX_OFF_RESERVED_PADDING + 24).isEqualTo(INDEX_ENTRY_BYTES);
		assertThat(FTR_OFF_FOOTER_MAGIC + 4).isEqualTo(FOOTER_TRAILER_BYTES);
		for (var f : ImpulseLayoutsV0_9.class.getDeclaredFields()) {
			assertThat(f.getType().isPrimitive()).isTrue();
		}
	}

	@Test
	@DisplayName("Test Relation Directory Entry binary serialization round-trip")
	void testRelationDirectoryBinarySerializationRoundTrip() {
		byte[] buffer = new byte[RELATION_ENTRY_BYTES];
		ByteBuffer bb = ByteBuffer.wrap(buffer).order(ByteOrder.LITTLE_ENDIAN);

		bb.putShort(REL_OFF_RELATION_ID, (short) 1);
		bb.putShort(REL_OFF_SRC_DOMAIN_ID, (short) 0);
		bb.putShort(REL_OFF_TGT_DOMAIN_ID, (short) 2);
		bb.put(REL_OFF_ENCODING_ID, (byte) 0);
		bb.put(REL_OFF_NODE_ID_WIDTH, (byte) 4);
		bb.put(REL_OFF_EDGE_INDEX_WIDTH, (byte) 4);
		bb.putInt(REL_OFF_NAME_OFFSET, 128);
		bb.putLong(REL_OFF_NODE_COUNT, 100_000L);
		bb.putLong(REL_OFF_EDGE_COUNT, 500_000L);
		bb.putLong(REL_OFF_SECTION_FEATURES, 0x01L);
		bb.putLong(REL_OFF_CSR_ROW_OFF_OFFSET, 8192L);
		bb.putLong(REL_OFF_CSR_ROW_OFF_BYTES, 400_004L);
		bb.putLong(REL_OFF_CSR_COL_IDX_OFFSET, 409600L);
		bb.putLong(REL_OFF_CSR_COL_IDX_BYTES, 2_000_000L);
		bb.putLong(REL_OFF_CSC_ROW_OFF_OFFSET, 2_409_600L);
		bb.putLong(REL_OFF_CSC_ROW_OFF_BYTES, 400_004L);
		bb.putLong(REL_OFF_CSC_COL_IDX_OFFSET, 2_809_728L);
		bb.putLong(REL_OFF_CSC_COL_IDX_BYTES, 2_000_000L);
		bb.putShort(REL_OFF_ATTR_COUNT, (short) 2);

		assertThat(bb.getShort(REL_OFF_RELATION_ID)).isEqualTo((short) 1);
		assertThat(bb.getShort(REL_OFF_SRC_DOMAIN_ID)).isEqualTo((short) 0);
		assertThat(bb.getShort(REL_OFF_TGT_DOMAIN_ID)).isEqualTo((short) 2);
		assertThat(bb.get(REL_OFF_ENCODING_ID)).isEqualTo((byte) 0);
		assertThat(bb.get(REL_OFF_NODE_ID_WIDTH)).isEqualTo((byte) 4);
		assertThat(bb.get(REL_OFF_EDGE_INDEX_WIDTH)).isEqualTo((byte) 4);
		assertThat(bb.getInt(REL_OFF_NAME_OFFSET)).isEqualTo(128);
		assertThat(bb.getLong(REL_OFF_NODE_COUNT)).isEqualTo(100_000L);
		assertThat(bb.getLong(REL_OFF_EDGE_COUNT)).isEqualTo(500_000L);
		assertThat(bb.getLong(REL_OFF_SECTION_FEATURES)).isEqualTo(0x01L);
		assertThat(is128ByteAligned(bb.getLong(REL_OFF_CSR_ROW_OFF_OFFSET))).isTrue();
		assertThat(bb.getLong(REL_OFF_CSR_ROW_OFF_BYTES)).isEqualTo(400_004L);
		assertThat(is128ByteAligned(bb.getLong(REL_OFF_CSR_COL_IDX_OFFSET))).isTrue();
		assertThat(bb.getLong(REL_OFF_CSR_COL_IDX_BYTES)).isEqualTo(2_000_000L);
		assertThat(is128ByteAligned(bb.getLong(REL_OFF_CSC_ROW_OFF_OFFSET))).isTrue();
		assertThat(bb.getLong(REL_OFF_CSC_ROW_OFF_BYTES)).isEqualTo(400_004L);
		assertThat(is128ByteAligned(bb.getLong(REL_OFF_CSC_COL_IDX_OFFSET))).isTrue();
		assertThat(bb.getLong(REL_OFF_CSC_COL_IDX_BYTES)).isEqualTo(2_000_000L);
		assertThat(bb.getShort(REL_OFF_ATTR_COUNT)).isEqualTo((short) 2);
	}

	public static boolean is128ByteAligned(long offset) {
		return (offset & 0x7FL) == 0;
	}

	public static long align128(long offset) {
		return (offset + 127L) & ~127L;
	}

	public static boolean is4KbPageAligned(long offset) {
		return (offset & 0xFFFL) == 0;
	}

	public static long align4Kb(long offset) {
		return (offset + 4095L) & ~4095L;
	}
}
