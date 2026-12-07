// Pure constant layout specification for impulse-graph-spec v0.11.0 (zero FFM dependencies).
package org.impulsegraph.spec.v0_11;

public final class ImpulseLayoutsV0_11 {
	private ImpulseLayoutsV0_11() {
	}

	public static final short VERSION_MAJOR = 0;
	public static final short VERSION_MINOR = 11;
	public static final int MAGIC = 0x494D5053;
	public static final int SPEC_MAGIC = 0x494D5053;
	public static final short SPEC_VERSION_PACKED = 11;
	public static final int HEADER_BASELINE_OFFSET = 4096;

	// Struct byte sizes (Spec v0.11.0)
	public static final int HEADER_BYTES = 4096;
	public static final int DOMAIN_ENTRY_BYTES = 32;
	public static final int RELATION_ENTRY_BYTES = 192;
	public static final int ATTR_DESCRIPTOR_BYTES = 44;
	public static final int INDEX_ENTRY_BYTES = 64;
	public static final int FOOTER_TRAILER_BYTES = 16;

	// v0.11.0 Section Feature Flags (RelationDirectoryEntry.section_features —
	// matches v0.11.0.yaml)
	public static final long SECTION_FEAT_RAW_UINT32 = 0x0000000000000001L;
	public static final long SECTION_FEAT_DELTA_VBYTE = 0x0000000000000002L;
	public static final long SECTION_FEAT_RAW_UINT16 = 0x0000000000000004L;
	public static final long SECTION_FEAT_SIMDCOMP = 0x0000000000000010L;
	public static final long SECTION_FEAT_HAS_COO = 0x0000000000000100L;
	public static final long SECTION_FEAT_COO_EXPLICIT_EDGE_IDS = 0x0000000000000200L;
	public static final long SECTION_FEAT_CSC_EDGE_IDS = 0x0000000000000400L;

	// COO Physical Edge Ordering Enum (Spec v0.11.0)
	public static final byte COO_ORDER_UNSORTED = 0;
	public static final byte COO_ORDER_SRC = 1;
	public static final byte COO_ORDER_SRC_TGT = 2;
	public static final byte COO_ORDER_TGT = 3;
	public static final byte COO_ORDER_TGT_SRC = 4;

	// Section 1 Fixed 4KB Baseline Snapshot Header (v0.11.0) offsets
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

	// Section 2.2 Domain Catalog Entry (32B, v0.11.0) offsets
	public static final int DOM_OFF_DOMAIN_ID = 0;
	public static final int DOM_OFF_KEY_TYPE = 2;
	public static final int DOM_OFF_DENSE_ID_WIDTH = 3;
	public static final int DOM_OFF_NAME_OFFSET = 4;
	public static final int DOM_OFF_NODE_COUNT = 8;
	public static final int DOM_OFF_ATTR_COUNT = 16;
	public static final int DOM_OFF_KEY_ATTR_INDEX = 18;
	public static final int DOM_OFF_RESERVED2 = 20;

	// Section 2.3 Relation Directory Entry (192B, v0.11.0) offsets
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
	public static final int REL_OFF_COO_SRC_OFFSET = 128;
	public static final int REL_OFF_COO_SRC_BYTES = 136;
	public static final int REL_OFF_COO_TGT_OFFSET = 144;
	public static final int REL_OFF_COO_TGT_BYTES = 152;
	public static final int REL_OFF_COO_EDGE_ID_OFFSET = 160;
	public static final int REL_OFF_COO_EDGE_ID_BYTES = 168;
	public static final int REL_OFF_COO_ORDER = 176;
	public static final int REL_OFF_RESERVED3 = 177;
	public static final int REL_OFF_CSC_EDGE_ID_OFFSET = 184;

	// Section 2.4 Attribute Descriptor Entry (44B, v0.11.0) offsets
	public static final int ATTR_OFF_NAME_OFFSET = 0;
	public static final int ATTR_OFF_TYPE_CODE = 4;
	public static final int ATTR_OFF_RESERVED1 = 5;
	public static final int ATTR_OFF_RESERVED2 = 6;
	public static final int ATTR_OFF_DIMENSION = 8;
	public static final int ATTR_OFF_DATA_OFFSET = 12;
	public static final int ATTR_OFF_DATA_BYTES = 20;
	public static final int ATTR_OFF_OFFSETS_OFFSET = 28;
	public static final int ATTR_OFF_OFFSETS_BYTES = 36;

	// Section 2.6 Secondary Index Directory Entry (64B, v0.11.0) offsets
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
