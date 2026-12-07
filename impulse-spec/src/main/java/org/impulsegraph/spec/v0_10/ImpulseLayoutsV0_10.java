// Pure constant layout specification for impulse-graph-spec v0.10.0 (zero FFM dependencies).
package org.impulsegraph.spec.v0_10;

public final class ImpulseLayoutsV0_10 {
	private ImpulseLayoutsV0_10() {
	}

	public static final short VERSION_MAJOR = 0;
	public static final short VERSION_MINOR = 10;
	public static final int MAGIC = 0x494D5053;
	public static final int SPEC_MAGIC = 0x494D5053;
	public static final short SPEC_VERSION_PACKED = 10;
	public static final int HEADER_BASELINE_OFFSET = 4096;

	// Struct byte sizes
	public static final int HEADER_BYTES = 4096;
	public static final int DOMAIN_ENTRY_BYTES = 32;
	public static final int RELATION_ENTRY_BYTES = 128;
	public static final int ATTR_DESCRIPTOR_BYTES = 44;
	public static final int INDEX_ENTRY_BYTES = 64;
	public static final int FOOTER_TRAILER_BYTES = 16;

	// Section 1 Fixed 4KB Baseline Snapshot Header (v0.10.0) offsets
	public static final int HDR_OFF_MAGIC = 0;
	public static final int HDR_OFF_VERSION = 4;
	public static final int HDR_OFF_DATA_OFFSET = 6;
	public static final int HDR_OFF_DOMAIN_COUNT = 10;
	public static final int HDR_OFF_RELATION_COUNT = 12;
	public static final int HDR_OFF_TIMESTAMP_MS = 14;
	public static final int HDR_OFF_REQUIRED_FEATURES = 22;
	public static final int HDR_OFF_FOOTER_DIR_OFFSET = 30;
	public static final int HDR_OFF_FOOTER_DIR_BYTES = 38;
	public static final int HDR_OFF_SNAPSHOT_UUID = 46;
	public static final int HDR_OFF_HEADER_CHECKSUM = 62;
	public static final int HDR_OFF_INDEX_COUNT = 64;
	public static final int HDR_OFF_HEADER_PADDING = 66;

	// Section 2.2 Domain Catalog Entry (32B) offsets
	public static final int DOM_OFF_DOMAIN_ID = 0;
	public static final int DOM_OFF_KEY_TYPE = 2;
	public static final int DOM_OFF_RESERVED1 = 3;
	public static final int DOM_OFF_NAME_OFFSET = 4;
	public static final int DOM_OFF_NODE_COUNT = 8;
	public static final int DOM_OFF_ATTR_COUNT = 16;
	public static final int DOM_OFF_KEY_ATTR_INDEX = 18;
	public static final int DOM_OFF_RESERVED2 = 20;

	// Section 2.3 Relation Directory Entry (128B) offsets
	public static final int REL_OFF_RELATION_ID = 0;
	public static final int REL_OFF_SRC_DOMAIN_ID = 2;
	public static final int REL_OFF_TGT_DOMAIN_ID = 4;
	public static final int REL_OFF_ENCODING_ID = 6;
	public static final int REL_OFF_NODE_ID_WIDTH = 7;
	public static final int REL_OFF_EDGE_INDEX_WIDTH = 8;
	public static final int REL_OFF_RESERVED1 = 9;
	public static final int REL_OFF_NAME_OFFSET = 12;
	public static final int REL_OFF_NODE_COUNT = 16;
	public static final int REL_OFF_EDGE_COUNT = 24;
	public static final int REL_OFF_SECTION_FEATURES = 32;
	public static final int REL_OFF_CSR_ROW_OFF_OFFSET = 40;
	public static final int REL_OFF_CSR_ROW_OFF_BYTES = 48;
	public static final int REL_OFF_CSR_COL_IDX_OFFSET = 56;
	public static final int REL_OFF_CSR_COL_IDX_BYTES = 64;
	public static final int REL_OFF_CSC_ROW_OFF_OFFSET = 72;
	public static final int REL_OFF_CSC_ROW_OFF_BYTES = 80;
	public static final int REL_OFF_CSC_COL_IDX_OFFSET = 88;
	public static final int REL_OFF_CSC_COL_IDX_BYTES = 96;
	public static final int REL_OFF_ATTR_COUNT = 104;
	public static final int REL_OFF_RESERVED2 = 106;

	// Section 2.4 Attribute Descriptor Entry (44B) offsets
	public static final int ATTR_OFF_NAME_OFFSET = 0;
	public static final int ATTR_OFF_TYPE_CODE = 4;
	public static final int ATTR_OFF_RESERVED1 = 5;
	public static final int ATTR_OFF_RESERVED2 = 6;
	public static final int ATTR_OFF_DIMENSION = 8;
	public static final int ATTR_OFF_DATA_OFFSET = 12;
	public static final int ATTR_OFF_DATA_BYTES = 20;
	public static final int ATTR_OFF_OFFSETS_OFFSET = 28;
	public static final int ATTR_OFF_OFFSETS_BYTES = 36;

	// Section 2.6 Index Directory Entry (64B) offsets
	public static final int IDX_OFF_INDEX_ID = 0;
	public static final int IDX_OFF_DOMAIN_ID = 4;
	public static final int IDX_OFF_RELATION_ID = 6;
	public static final int IDX_OFF_ATTRIBUTE_INDEX = 8;
	public static final int IDX_OFF_INDEX_TYPE = 10;
	public static final int IDX_OFF_RESERVED1 = 11;
	public static final int IDX_OFF_NAME_OFFSET = 12;
	public static final int IDX_OFF_DATA_OFFSET = 16;
	public static final int IDX_OFF_DATA_BYTES = 24;
	public static final int IDX_OFF_PAYLOAD_FEATURE_MASK = 32;
	public static final int IDX_OFF_RESERVED_PADDING = 40;

	// 16-Byte Footer Trailer at EOF offsets
	public static final int FTR_OFF_FOOTER_LENGTH = 0;
	public static final int FTR_OFF_SPEC_VERSION = 8;
	public static final int FTR_OFF_FOOTER_MAGIC = 12;
}
