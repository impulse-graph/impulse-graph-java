package org.impulsegraph.spec.v0_9;

import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.constraints.IntRange;
import net.jqwik.api.constraints.LongRange;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.impulsegraph.spec.v0_9.ImpulseLayoutsV0_9.*;

class SpecPropertyTest {

	@Property
	void arbitraryOffsetAlign128PreservesAlignmentAndMinimalExpansion(
			@ForAll @LongRange(min = 0, max = Long.MAX_VALUE - 128) long offset) {
		long aligned = (offset + 127L) & ~127L;

		assertThat(aligned % 128L).isZero();
		assertThat(aligned & 0x7FL).isZero();
		assertThat(aligned).isGreaterThanOrEqualTo(offset);
		assertThat(aligned - offset).isLessThan(128L);

		if ((offset & 0x7FL) == 0) {
			assertThat(aligned).isEqualTo(offset);
		} else {
			assertThat(aligned).isGreaterThan(offset);
		}
	}

	@Property
	void arbitraryOffsetAlign4KbPreservesPageAlignment(
			@ForAll @LongRange(min = 0, max = Long.MAX_VALUE - 4096) long offset) {
		long aligned = (offset + 4095L) & ~4095L;

		assertThat(aligned % 4096L).isZero();
		assertThat(aligned & 0xFFFL).isZero();
		assertThat(aligned % 128L).isZero();
		assertThat(aligned & 0x7FL).isZero();
		assertThat(aligned).isGreaterThanOrEqualTo(offset);
		assertThat(aligned - offset).isLessThan(4096L);

		if ((offset & 0xFFFL) == 0) {
			assertThat(aligned).isEqualTo(offset);
		} else {
			assertThat(aligned).isGreaterThan(offset);
		}
	}

	@Property
	void arbitraryHeaderBufferRoundTrip(@ForAll("headerBuffers") byte[] buffer, @ForAll int magic,
			@ForAll short version, @ForAll int dataOffset, @ForAll short domainCount, @ForAll short relationCount,
			@ForAll long timestampMs, @ForAll long requiredFeatures, @ForAll long footerDirOffset,
			@ForAll long footerDirBytes, @ForAll("uuidBytes") byte[] uuid, @ForAll short checksum) {
		ByteBuffer bb = ByteBuffer.wrap(buffer).order(ByteOrder.LITTLE_ENDIAN);

		bb.putInt(HDR_OFF_MAGIC, magic);
		bb.putShort(HDR_OFF_VERSION, version);
		bb.putInt(HDR_OFF_DATA_OFFSET, dataOffset);
		bb.putShort(HDR_OFF_DOMAIN_COUNT, domainCount);
		bb.putShort(HDR_OFF_RELATION_COUNT, relationCount);
		bb.putLong(HDR_OFF_TIMESTAMP_MS, timestampMs);
		bb.putLong(HDR_OFF_REQUIRED_FEATURES, requiredFeatures);
		bb.putLong(HDR_OFF_FOOTER_DIR_OFFSET, footerDirOffset);
		bb.putLong(HDR_OFF_FOOTER_DIR_BYTES, footerDirBytes);
		bb.position(HDR_OFF_SNAPSHOT_UUID);
		bb.put(uuid);
		bb.putShort(HDR_OFF_HEADER_CHECKSUM, checksum);

		assertThat(bb.getInt(HDR_OFF_MAGIC)).isEqualTo(magic);
		assertThat(bb.getShort(HDR_OFF_VERSION)).isEqualTo(version);
		assertThat(bb.getInt(HDR_OFF_DATA_OFFSET)).isEqualTo(dataOffset);
		assertThat(bb.getShort(HDR_OFF_DOMAIN_COUNT)).isEqualTo(domainCount);
		assertThat(bb.getShort(HDR_OFF_RELATION_COUNT)).isEqualTo(relationCount);
		assertThat(bb.getLong(HDR_OFF_TIMESTAMP_MS)).isEqualTo(timestampMs);
		assertThat(bb.getLong(HDR_OFF_REQUIRED_FEATURES)).isEqualTo(requiredFeatures);
		assertThat(bb.getLong(HDR_OFF_FOOTER_DIR_OFFSET)).isEqualTo(footerDirOffset);
		assertThat(bb.getLong(HDR_OFF_FOOTER_DIR_BYTES)).isEqualTo(footerDirBytes);

		byte[] readUuid = new byte[16];
		bb.position(HDR_OFF_SNAPSHOT_UUID);
		bb.get(readUuid);
		assertThat(readUuid).containsExactly(uuid);

		assertThat(bb.getShort(HDR_OFF_HEADER_CHECKSUM)).isEqualTo(checksum);
	}

	@Property
	void arbitraryDomainCatalogEntryRoundTrip(@ForAll("domainBuffers") byte[] buffer, @ForAll short domainId,
			@ForAll byte keyType, @ForAll byte reserved, @ForAll int nameOffset, @ForAll long nodeCount) {
		ByteBuffer bb = ByteBuffer.wrap(buffer).order(ByteOrder.LITTLE_ENDIAN);

		bb.putShort(DOM_OFF_DOMAIN_ID, domainId);
		bb.put(DOM_OFF_KEY_TYPE, keyType);
		bb.put(DOM_OFF_RESERVED, reserved);
		bb.putInt(DOM_OFF_NAME_OFFSET, nameOffset);
		bb.putLong(DOM_OFF_NODE_COUNT, nodeCount);

		assertThat(bb.getShort(DOM_OFF_DOMAIN_ID)).isEqualTo(domainId);
		assertThat(bb.get(DOM_OFF_KEY_TYPE)).isEqualTo(keyType);
		assertThat(bb.get(DOM_OFF_RESERVED)).isEqualTo(reserved);
		assertThat(bb.getInt(DOM_OFF_NAME_OFFSET)).isEqualTo(nameOffset);
		assertThat(bb.getLong(DOM_OFF_NODE_COUNT)).isEqualTo(nodeCount);
	}

	@Property
	void arbitraryRelationDirectoryEntryRoundTrip(@ForAll("relationBuffers") byte[] buffer, @ForAll short relationId,
			@ForAll short srcDomainId, @ForAll short tgtDomainId, @ForAll byte encodingId, @ForAll byte nodeIdWidth,
			@ForAll byte edgeIndexWidth, @ForAll int nameOffset, @ForAll long nodeCount, @ForAll long edgeCount,
			@ForAll long sectionFeatures, @ForAll long csrRowOffOffset, @ForAll long csrRowOffBytes,
			@ForAll long csrColIdxOffset, @ForAll long csrColIdxBytes, @ForAll long cscRowOffOffset,
			@ForAll long cscRowOffBytes, @ForAll long cscColIdxOffset, @ForAll long cscColIdxBytes,
			@ForAll short attrCount) {
		ByteBuffer bb = ByteBuffer.wrap(buffer).order(ByteOrder.LITTLE_ENDIAN);

		bb.putShort(REL_OFF_RELATION_ID, relationId);
		bb.putShort(REL_OFF_SRC_DOMAIN_ID, srcDomainId);
		bb.putShort(REL_OFF_TGT_DOMAIN_ID, tgtDomainId);
		bb.put(REL_OFF_ENCODING_ID, encodingId);
		bb.put(REL_OFF_NODE_ID_WIDTH, nodeIdWidth);
		bb.put(REL_OFF_EDGE_INDEX_WIDTH, edgeIndexWidth);
		bb.putInt(REL_OFF_NAME_OFFSET, nameOffset);
		bb.putLong(REL_OFF_NODE_COUNT, nodeCount);
		bb.putLong(REL_OFF_EDGE_COUNT, edgeCount);
		bb.putLong(REL_OFF_SECTION_FEATURES, sectionFeatures);
		bb.putLong(REL_OFF_CSR_ROW_OFF_OFFSET, csrRowOffOffset);
		bb.putLong(REL_OFF_CSR_ROW_OFF_BYTES, csrRowOffBytes);
		bb.putLong(REL_OFF_CSR_COL_IDX_OFFSET, csrColIdxOffset);
		bb.putLong(REL_OFF_CSR_COL_IDX_BYTES, csrColIdxBytes);
		bb.putLong(REL_OFF_CSC_ROW_OFF_OFFSET, cscRowOffOffset);
		bb.putLong(REL_OFF_CSC_ROW_OFF_BYTES, cscRowOffBytes);
		bb.putLong(REL_OFF_CSC_COL_IDX_OFFSET, cscColIdxOffset);
		bb.putLong(REL_OFF_CSC_COL_IDX_BYTES, cscColIdxBytes);
		bb.putShort(REL_OFF_ATTR_COUNT, attrCount);

		assertThat(bb.getShort(REL_OFF_RELATION_ID)).isEqualTo(relationId);
		assertThat(bb.getShort(REL_OFF_SRC_DOMAIN_ID)).isEqualTo(srcDomainId);
		assertThat(bb.getShort(REL_OFF_TGT_DOMAIN_ID)).isEqualTo(tgtDomainId);
		assertThat(bb.get(REL_OFF_ENCODING_ID)).isEqualTo(encodingId);
		assertThat(bb.get(REL_OFF_NODE_ID_WIDTH)).isEqualTo(nodeIdWidth);
		assertThat(bb.get(REL_OFF_EDGE_INDEX_WIDTH)).isEqualTo(edgeIndexWidth);
		assertThat(bb.getInt(REL_OFF_NAME_OFFSET)).isEqualTo(nameOffset);
		assertThat(bb.getLong(REL_OFF_NODE_COUNT)).isEqualTo(nodeCount);
		assertThat(bb.getLong(REL_OFF_EDGE_COUNT)).isEqualTo(edgeCount);
		assertThat(bb.getLong(REL_OFF_SECTION_FEATURES)).isEqualTo(sectionFeatures);
		assertThat(bb.getLong(REL_OFF_CSR_ROW_OFF_OFFSET)).isEqualTo(csrRowOffOffset);
		assertThat(bb.getLong(REL_OFF_CSR_ROW_OFF_BYTES)).isEqualTo(csrRowOffBytes);
		assertThat(bb.getLong(REL_OFF_CSR_COL_IDX_OFFSET)).isEqualTo(csrColIdxOffset);
		assertThat(bb.getLong(REL_OFF_CSR_COL_IDX_BYTES)).isEqualTo(csrColIdxBytes);
		assertThat(bb.getLong(REL_OFF_CSC_ROW_OFF_OFFSET)).isEqualTo(cscRowOffOffset);
		assertThat(bb.getLong(REL_OFF_CSC_ROW_OFF_BYTES)).isEqualTo(cscRowOffBytes);
		assertThat(bb.getLong(REL_OFF_CSC_COL_IDX_OFFSET)).isEqualTo(cscColIdxOffset);
		assertThat(bb.getLong(REL_OFF_CSC_COL_IDX_BYTES)).isEqualTo(cscColIdxBytes);
		assertThat(bb.getShort(REL_OFF_ATTR_COUNT)).isEqualTo(attrCount);
	}

	@Property
	void arbitraryAttributeDescriptorRoundTrip(@ForAll("attrBuffers") byte[] buffer, @ForAll int nameOffset,
			@ForAll byte typeCode, @ForAll byte reserved1, @ForAll short reserved2, @ForAll int dimension,
			@ForAll long dataOffset, @ForAll long dataBytes, @ForAll long offsetsOffset, @ForAll long offsetsBytes) {
		ByteBuffer bb = ByteBuffer.wrap(buffer).order(ByteOrder.LITTLE_ENDIAN);

		bb.putInt(ATTR_OFF_NAME_OFFSET, nameOffset);
		bb.put(ATTR_OFF_TYPE_CODE, typeCode);
		bb.put(ATTR_OFF_RESERVED1, reserved1);
		bb.putShort(ATTR_OFF_RESERVED2, reserved2);
		bb.putInt(ATTR_OFF_DIMENSION, dimension);
		bb.putLong(ATTR_OFF_DATA_OFFSET, dataOffset);
		bb.putLong(ATTR_OFF_DATA_BYTES, dataBytes);
		bb.putLong(ATTR_OFF_OFFSETS_OFFSET, offsetsOffset);
		bb.putLong(ATTR_OFF_OFFSETS_BYTES, offsetsBytes);

		assertThat(bb.getInt(ATTR_OFF_NAME_OFFSET)).isEqualTo(nameOffset);
		assertThat(bb.get(ATTR_OFF_TYPE_CODE)).isEqualTo(typeCode);
		assertThat(bb.get(ATTR_OFF_RESERVED1)).isEqualTo(reserved1);
		assertThat(bb.getShort(ATTR_OFF_RESERVED2)).isEqualTo(reserved2);
		assertThat(bb.getInt(ATTR_OFF_DIMENSION)).isEqualTo(dimension);
		assertThat(bb.getLong(ATTR_OFF_DATA_OFFSET)).isEqualTo(dataOffset);
		assertThat(bb.getLong(ATTR_OFF_DATA_BYTES)).isEqualTo(dataBytes);
		assertThat(bb.getLong(ATTR_OFF_OFFSETS_OFFSET)).isEqualTo(offsetsOffset);
		assertThat(bb.getLong(ATTR_OFF_OFFSETS_BYTES)).isEqualTo(offsetsBytes);
	}

	@Property
	void arbitraryIndexDirectoryEntryRoundTrip(@ForAll("indexBuffers") byte[] buffer, @ForAll int indexId,
			@ForAll short domainId, @ForAll short relationId, @ForAll short attributeIndex, @ForAll byte indexType,
			@ForAll byte reserved1, @ForAll int nameOffset, @ForAll long dataOffset, @ForAll long dataBytes,
			@ForAll long payloadFeatureMask) {
		ByteBuffer bb = ByteBuffer.wrap(buffer).order(ByteOrder.LITTLE_ENDIAN);

		bb.putInt(IDX_OFF_INDEX_ID, indexId);
		bb.putShort(IDX_OFF_DOMAIN_ID, domainId);
		bb.putShort(IDX_OFF_RELATION_ID, relationId);
		bb.putShort(IDX_OFF_ATTRIBUTE_INDEX, attributeIndex);
		bb.put(IDX_OFF_INDEX_TYPE, indexType);
		bb.put(IDX_OFF_RESERVED1, reserved1);
		bb.putInt(IDX_OFF_NAME_OFFSET, nameOffset);
		bb.putLong(IDX_OFF_DATA_OFFSET, dataOffset);
		bb.putLong(IDX_OFF_DATA_BYTES, dataBytes);
		bb.putLong(IDX_OFF_PAYLOAD_FEATURE_MASK, payloadFeatureMask);

		assertThat(bb.getInt(IDX_OFF_INDEX_ID)).isEqualTo(indexId);
		assertThat(bb.getShort(IDX_OFF_DOMAIN_ID)).isEqualTo(domainId);
		assertThat(bb.getShort(IDX_OFF_RELATION_ID)).isEqualTo(relationId);
		assertThat(bb.getShort(IDX_OFF_ATTRIBUTE_INDEX)).isEqualTo(attributeIndex);
		assertThat(bb.get(IDX_OFF_INDEX_TYPE)).isEqualTo(indexType);
		assertThat(bb.get(IDX_OFF_RESERVED1)).isEqualTo(reserved1);
		assertThat(bb.getInt(IDX_OFF_NAME_OFFSET)).isEqualTo(nameOffset);
		assertThat(bb.getLong(IDX_OFF_DATA_OFFSET)).isEqualTo(dataOffset);
		assertThat(bb.getLong(IDX_OFF_DATA_BYTES)).isEqualTo(dataBytes);
		assertThat(bb.getLong(IDX_OFF_PAYLOAD_FEATURE_MASK)).isEqualTo(payloadFeatureMask);
	}

	@Property
	void arbitraryFooterTrailerRoundTrip(@ForAll("footerBuffers") byte[] buffer, @ForAll long footerLength,
			@ForAll int specVersion, @ForAll int footerMagic) {
		ByteBuffer bb = ByteBuffer.wrap(buffer).order(ByteOrder.LITTLE_ENDIAN);

		bb.putLong(FTR_OFF_FOOTER_LENGTH, footerLength);
		bb.putInt(FTR_OFF_SPEC_VERSION, specVersion);
		bb.putInt(FTR_OFF_FOOTER_MAGIC, footerMagic);

		assertThat(bb.getLong(FTR_OFF_FOOTER_LENGTH)).isEqualTo(footerLength);
		assertThat(bb.getInt(FTR_OFF_SPEC_VERSION)).isEqualTo(specVersion);
		assertThat(bb.getInt(FTR_OFF_FOOTER_MAGIC)).isEqualTo(footerMagic);
	}

	@Property
	void arbitraryMultiEntryTableSlicingInvariants(@ForAll @IntRange(min = 1, max = 32) int count) {
		byte[] table = new byte[count * RELATION_ENTRY_BYTES];
		ByteBuffer bb = ByteBuffer.wrap(table).order(ByteOrder.LITTLE_ENDIAN);

		for (int i = 0; i < count; i++) {
			long entryOffset = i * (long) RELATION_ENTRY_BYTES;
			assertThat(entryOffset % 128L).isZero();
			bb.putShort((int) (entryOffset + REL_OFF_RELATION_ID), (short) (i + 1));
		}

		for (int i = 0; i < count; i++) {
			long entryOffset = i * (long) RELATION_ENTRY_BYTES;
			assertThat(bb.getShort((int) (entryOffset + REL_OFF_RELATION_ID))).isEqualTo((short) (i + 1));
		}
	}

	@Provide
	Arbitrary<byte[]> headerBuffers() {
		return Arbitraries.bytes().array(byte[].class).ofSize(HEADER_BYTES);
	}

	@Provide
	Arbitrary<byte[]> relationBuffers() {
		return Arbitraries.bytes().array(byte[].class).ofSize(RELATION_ENTRY_BYTES);
	}

	@Provide
	Arbitrary<byte[]> domainBuffers() {
		return Arbitraries.bytes().array(byte[].class).ofSize(DOMAIN_ENTRY_BYTES);
	}

	@Provide
	Arbitrary<byte[]> attrBuffers() {
		return Arbitraries.bytes().array(byte[].class).ofSize(ATTR_DESCRIPTOR_BYTES);
	}

	@Provide
	Arbitrary<byte[]> indexBuffers() {
		return Arbitraries.bytes().array(byte[].class).ofSize(INDEX_ENTRY_BYTES);
	}

	@Provide
	Arbitrary<byte[]> footerBuffers() {
		return Arbitraries.bytes().array(byte[].class).ofSize(FOOTER_TRAILER_BYTES);
	}

	@Provide
	Arbitrary<byte[]> uuidBytes() {
		return Arbitraries.bytes().array(byte[].class).ofSize(16);
	}
}
