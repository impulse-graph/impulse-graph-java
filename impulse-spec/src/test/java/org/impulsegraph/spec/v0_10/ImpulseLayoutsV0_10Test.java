package org.impulsegraph.spec.v0_10;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Constructor;
import java.lang.reflect.Modifier;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.impulsegraph.spec.v0_10.ImpulseLayoutsV0_10.*;

@DisplayName("Impulse Layouts v0.10 Specification Test Suite")
class ImpulseLayoutsV0_10Test {

	@Test
	@DisplayName("Test private constructor accessibility and instantiation for coverage")
	void testPrivateConstructor() throws Exception {
		Constructor<ImpulseLayoutsV0_10> constructor = ImpulseLayoutsV0_10.class.getDeclaredConstructor();
		assertThat(Modifier.isPrivate(constructor.getModifiers())).isTrue();
		constructor.setAccessible(true);
		ImpulseLayoutsV0_10 instance = constructor.newInstance();
		assertThat(instance).isNotNull();
	}

	@Test
	@DisplayName("Test header specification constants")
	void testHeaderConstants() {
		assertThat(MAGIC).isEqualTo(0x494D5053);
		assertThat(SPEC_MAGIC).isEqualTo(0x494D5053);
		assertThat(VERSION_MAJOR).isEqualTo((short) 0);
		assertThat(VERSION_MINOR).isEqualTo((short) 10);
		assertThat(SPEC_VERSION_PACKED).isEqualTo((short) 10);
		assertThat(HEADER_BASELINE_OFFSET).isEqualTo(4096);

		byte[] magicBytes = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(MAGIC).array();
		assertThat(new String(magicBytes, StandardCharsets.US_ASCII)).isEqualTo("IMPS");
	}

	@Test
	@DisplayName("Test struct layout byte sizes")
	void testLayoutByteSizes() {
		assertThat(HEADER_BYTES).isEqualTo(4096);
		assertThat(DOMAIN_ENTRY_BYTES).isEqualTo(32);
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
		assertThat(HDR_OFF_INDEX_COUNT).isEqualTo(64);
		assertThat(HDR_OFF_HEADER_PADDING).isEqualTo(66);
	}

	@Test
	@DisplayName("Test Section 2.2 Domain Catalog Entry (32B) field byte offsets")
	void testDomainCatalogEntryFieldOffsets() {
		assertThat(DOM_OFF_DOMAIN_ID).isEqualTo(0);
		assertThat(DOM_OFF_KEY_TYPE).isEqualTo(2);
		assertThat(DOM_OFF_RESERVED1).isEqualTo(3);
		assertThat(DOM_OFF_NAME_OFFSET).isEqualTo(4);
		assertThat(DOM_OFF_NODE_COUNT).isEqualTo(8);
		assertThat(DOM_OFF_ATTR_COUNT).isEqualTo(16);
		assertThat(DOM_OFF_KEY_ATTR_INDEX).isEqualTo(18);
		assertThat(DOM_OFF_RESERVED2).isEqualTo(20);
	}

	@Test
	@DisplayName("Test Section 2.4 Attribute Descriptor Entry (44B) field byte offsets")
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
	@DisplayName("Test Section 2.6 Index Directory Entry (64B) field byte offsets")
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
	@DisplayName("Test Section 2.3 Relation Directory Entry (128B) field byte offsets")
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
		assertThat(REL_OFF_RESERVED2 + 22).isEqualTo(RELATION_ENTRY_BYTES);
	}

	@Test
	@DisplayName("Test 16-Byte Footer Trailer field byte offsets")
	void testFooterTrailerFieldOffsets() {
		assertThat(FTR_OFF_FOOTER_LENGTH).isEqualTo(0);
		assertThat(FTR_OFF_SPEC_VERSION).isEqualTo(8);
		assertThat(FTR_OFF_FOOTER_MAGIC).isEqualTo(12);
		assertThat(FTR_OFF_FOOTER_MAGIC + 4).isEqualTo(FOOTER_TRAILER_BYTES);
	}
}
