package org.impulsegraph.spec.v0_11;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Constructor;
import java.lang.reflect.Modifier;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.impulsegraph.spec.v0_11.ImpulseLayoutsV0_11.*;

@DisplayName("Impulse Layouts v0.11 Specification Test Suite")
class ImpulseLayoutsV0_11Test {

	@Test
	@DisplayName("Test private constructor accessibility and pure-constant isolation")
	void testPrivateConstructorAndPureConstants() throws Exception {
		Constructor<ImpulseLayoutsV0_11> constructor = ImpulseLayoutsV0_11.class.getDeclaredConstructor();
		assertThat(Modifier.isPrivate(constructor.getModifiers())).isTrue();
		constructor.setAccessible(true);
		ImpulseLayoutsV0_11 instance = constructor.newInstance();
		assertThat(instance).isNotNull();

		for (var f : ImpulseLayoutsV0_11.class.getDeclaredFields()) {
			assertThat(f.getType().isPrimitive()).isTrue();
		}
	}

	@Test
	@DisplayName("Test v0.11 header constants and struct sizes")
	void testHeaderConstantsAndStructSizes() {
		assertThat(MAGIC).isEqualTo(0x494D5053);
		assertThat(SPEC_MAGIC).isEqualTo(0x494D5053);
		assertThat(VERSION_MAJOR).isEqualTo((short) 0);
		assertThat(VERSION_MINOR).isEqualTo((short) 11);
		assertThat(SPEC_VERSION_PACKED).isEqualTo((short) 11);
		assertThat(HEADER_BASELINE_OFFSET).isEqualTo(4096);

		byte[] magicBytes = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(MAGIC).array();
		assertThat(new String(magicBytes, StandardCharsets.US_ASCII)).isEqualTo("IMPS");

		assertThat(HEADER_BYTES).isEqualTo(4096);
		assertThat(DOMAIN_ENTRY_BYTES).isEqualTo(32);
		assertThat(RELATION_ENTRY_BYTES).isEqualTo(192);
		assertThat(ATTR_DESCRIPTOR_BYTES).isEqualTo(44);
		assertThat(INDEX_ENTRY_BYTES).isEqualTo(64);
		assertThat(FOOTER_TRAILER_BYTES).isEqualTo(16);
	}

	@Test
	@DisplayName("Test v0.11 section feature flags and COO ordering enums")
	void testFeatureFlagsAndCooOrders() {
		assertThat(SECTION_FEAT_RAW_UINT32).isEqualTo(0x01L);
		assertThat(SECTION_FEAT_DELTA_VBYTE).isEqualTo(0x02L);
		assertThat(SECTION_FEAT_RAW_UINT16).isEqualTo(0x04L);
		assertThat(SECTION_FEAT_SIMDCOMP).isEqualTo(0x10L);
		assertThat(SECTION_FEAT_HAS_COO).isEqualTo(0x100L);
		assertThat(SECTION_FEAT_COO_EXPLICIT_EDGE_IDS).isEqualTo(0x200L);
		assertThat(SECTION_FEAT_CSC_EDGE_IDS).isEqualTo(0x400L);

		assertThat(COO_ORDER_UNSORTED).isEqualTo((byte) 0);
		assertThat(COO_ORDER_SRC).isEqualTo((byte) 1);
		assertThat(COO_ORDER_SRC_TGT).isEqualTo((byte) 2);
		assertThat(COO_ORDER_TGT).isEqualTo((byte) 3);
		assertThat(COO_ORDER_TGT_SRC).isEqualTo((byte) 4);
	}

	@Test
	@DisplayName("Test Section 1 Baseline Snapshot Header (v0.11) field byte offsets")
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
		assertThat(HDR_OFF_INDEX_COUNT).isEqualTo(64);
		assertThat(HDR_OFF_HEADER_PADDING).isEqualTo(66);
		assertThat(HDR_OFF_HEADER_PADDING + 4030).isEqualTo(HEADER_BYTES);
	}

	@Test
	@DisplayName("Test Section 2.2 Domain Catalog Entry (32B, v0.11) field byte offsets")
	void testDomainCatalogEntryFieldOffsets() {
		assertThat(DOM_OFF_DOMAIN_ID).isEqualTo(0);
		assertThat(DOM_OFF_KEY_TYPE).isEqualTo(2);
		assertThat(DOM_OFF_DENSE_ID_WIDTH).isEqualTo(3);
		assertThat(DOM_OFF_NAME_OFFSET).isEqualTo(4);
		assertThat(DOM_OFF_NODE_COUNT).isEqualTo(8);
		assertThat(DOM_OFF_ATTR_COUNT).isEqualTo(16);
		assertThat(DOM_OFF_KEY_ATTR_INDEX).isEqualTo(18);
		assertThat(DOM_OFF_RESERVED2).isEqualTo(20);
		assertThat(DOM_OFF_RESERVED2 + 12).isEqualTo(DOMAIN_ENTRY_BYTES);
	}

	@Test
	@DisplayName("Test Section 2.3 Relation Directory Entry (192B, v0.11) field byte offsets")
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
		assertThat(REL_OFF_COO_SRC_OFFSET).isEqualTo(128);
		assertThat(REL_OFF_COO_SRC_BYTES).isEqualTo(136);
		assertThat(REL_OFF_COO_TGT_OFFSET).isEqualTo(144);
		assertThat(REL_OFF_COO_TGT_BYTES).isEqualTo(152);
		assertThat(REL_OFF_COO_EDGE_ID_OFFSET).isEqualTo(160);
		assertThat(REL_OFF_COO_EDGE_ID_BYTES).isEqualTo(168);
		assertThat(REL_OFF_COO_ORDER).isEqualTo(176);
		assertThat(REL_OFF_RESERVED3).isEqualTo(177);
		assertThat(REL_OFF_CSC_EDGE_ID_OFFSET).isEqualTo(184);
		assertThat(REL_OFF_CSC_EDGE_ID_OFFSET + 8).isEqualTo(RELATION_ENTRY_BYTES);
	}

	@Test
	@DisplayName("Test Section 2.4 Attribute, Section 2.6 Index, and Footer Trailer field byte offsets")
	void testAttributeIndexAndFooterFieldOffsets() {
		assertThat(ATTR_OFF_NAME_OFFSET).isEqualTo(0);
		assertThat(ATTR_OFF_TYPE_CODE).isEqualTo(4);
		assertThat(ATTR_OFF_RESERVED1).isEqualTo(5);
		assertThat(ATTR_OFF_RESERVED2).isEqualTo(6);
		assertThat(ATTR_OFF_DIMENSION).isEqualTo(8);
		assertThat(ATTR_OFF_DATA_OFFSET).isEqualTo(12);
		assertThat(ATTR_OFF_DATA_BYTES).isEqualTo(20);
		assertThat(ATTR_OFF_OFFSETS_OFFSET).isEqualTo(28);
		assertThat(ATTR_OFF_OFFSETS_BYTES).isEqualTo(36);
		assertThat(ATTR_OFF_OFFSETS_BYTES + 8).isEqualTo(ATTR_DESCRIPTOR_BYTES);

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
		assertThat(IDX_OFF_RESERVED_PADDING + 24).isEqualTo(INDEX_ENTRY_BYTES);

		assertThat(FTR_OFF_FOOTER_LENGTH).isEqualTo(0);
		assertThat(FTR_OFF_SPEC_VERSION).isEqualTo(8);
		assertThat(FTR_OFF_FOOTER_MAGIC).isEqualTo(12);
		assertThat(FTR_OFF_FOOTER_MAGIC + 4).isEqualTo(FOOTER_TRAILER_BYTES);
	}

	@Test
	@DisplayName("Test v0.11 192B Relation Directory Entry binary serialization round-trip")
	void testRelationDirectoryV011BinaryRoundTrip() {
		byte[] buffer = new byte[RELATION_ENTRY_BYTES];
		ByteBuffer bb = ByteBuffer.wrap(buffer).order(ByteOrder.LITTLE_ENDIAN);

		bb.putShort(REL_OFF_RELATION_ID, (short) 3);
		bb.putShort(REL_OFF_SRC_DOMAIN_ID, (short) 0);
		bb.putShort(REL_OFF_TGT_DOMAIN_ID, (short) 1);
		bb.put(REL_OFF_ENCODING_ID, (byte) 0);
		bb.put(REL_OFF_NODE_ID_WIDTH, (byte) 4);
		bb.put(REL_OFF_EDGE_INDEX_WIDTH, (byte) 8);
		bb.putInt(REL_OFF_NAME_OFFSET, 64);
		bb.putLong(REL_OFF_NODE_COUNT, 1_000L);
		bb.putLong(REL_OFF_EDGE_COUNT, 5_000L);
		long feats = SECTION_FEAT_RAW_UINT32 | SECTION_FEAT_HAS_COO | SECTION_FEAT_COO_EXPLICIT_EDGE_IDS
				| SECTION_FEAT_CSC_EDGE_IDS;
		bb.putLong(REL_OFF_SECTION_FEATURES, feats);
		bb.putLong(REL_OFF_CSR_ROW_OFF_OFFSET, 8192L);
		bb.putLong(REL_OFF_CSR_ROW_OFF_BYTES, 8008L);
		bb.putLong(REL_OFF_CSR_COL_IDX_OFFSET, 16384L);
		bb.putLong(REL_OFF_CSR_COL_IDX_BYTES, 20000L);
		bb.putShort(REL_OFF_ATTR_COUNT, (short) 1);
		bb.putLong(REL_OFF_COO_SRC_OFFSET, 40960L);
		bb.putLong(REL_OFF_COO_SRC_BYTES, 10000L);
		bb.putLong(REL_OFF_COO_TGT_OFFSET, 51200L);
		bb.putLong(REL_OFF_COO_TGT_BYTES, 20000L);
		bb.putLong(REL_OFF_COO_EDGE_ID_OFFSET, 71296L);
		bb.putLong(REL_OFF_COO_EDGE_ID_BYTES, 40000L);
		bb.put(REL_OFF_COO_ORDER, COO_ORDER_SRC_TGT);
		bb.putLong(REL_OFF_CSC_EDGE_ID_OFFSET, 111360L);

		assertThat(bb.getShort(REL_OFF_RELATION_ID)).isEqualTo((short) 3);
		assertThat(bb.getShort(REL_OFF_SRC_DOMAIN_ID)).isEqualTo((short) 0);
		assertThat(bb.getShort(REL_OFF_TGT_DOMAIN_ID)).isEqualTo((short) 1);
		assertThat(bb.get(REL_OFF_NODE_ID_WIDTH)).isEqualTo((byte) 4);
		assertThat(bb.get(REL_OFF_EDGE_INDEX_WIDTH)).isEqualTo((byte) 8);
		assertThat(bb.getLong(REL_OFF_SECTION_FEATURES)).isEqualTo(feats);
		assertThat(bb.getLong(REL_OFF_COO_SRC_OFFSET)).isEqualTo(40960L);
		assertThat(bb.getLong(REL_OFF_COO_SRC_BYTES)).isEqualTo(10000L);
		assertThat(bb.getLong(REL_OFF_COO_TGT_OFFSET)).isEqualTo(51200L);
		assertThat(bb.getLong(REL_OFF_COO_TGT_BYTES)).isEqualTo(20000L);
		assertThat(bb.getLong(REL_OFF_COO_EDGE_ID_OFFSET)).isEqualTo(71296L);
		assertThat(bb.getLong(REL_OFF_COO_EDGE_ID_BYTES)).isEqualTo(40000L);
		assertThat(bb.get(REL_OFF_COO_ORDER)).isEqualTo(COO_ORDER_SRC_TGT);
		assertThat(bb.getLong(REL_OFF_CSC_EDGE_ID_OFFSET)).isEqualTo(111360L);
	}
}
