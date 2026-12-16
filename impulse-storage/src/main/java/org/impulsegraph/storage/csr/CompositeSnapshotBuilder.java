package org.impulsegraph.storage.csr;

import org.impulsegraph.api.memory.OffHeapSlice;
import org.impulsegraph.api.sidecar.DomainSidecar;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Lifecycle-1 CompositeSnapshot builder (P2 Attribute Overlays + P3 Virtual CSR/CSC Relations).
 *
 * <p>Produces a new immutable {@link GraphSnapshot} sharing the base snapshot's off-heap
 * segments with zero data copies, while adding/shadowing domain or edge attributes (including
 * narrow {@code I8..I32} / {@code U8..U32} storage types) and attaching validated virtual CSR/CSC
 * relations. Shadowing an indexed attribute automatically hides stale secondary indexes.
 */
public final class CompositeSnapshotBuilder {

	private final GraphSnapshot base;
	private final Map<String, BinarySnapshotLoader.LoadedDomain> domains;
	private final Map<String, RelationSnapshot> relations;
	private final List<BinarySnapshotLoader.LoadedIndex> indexes;
	private int nextRelId;

	private CompositeSnapshotBuilder(GraphSnapshot base) {
		this.base = Objects.requireNonNull(base, "base snapshot must not be null");
		this.domains = new LinkedHashMap<>(base.domainMapInternal());
		this.relations = new LinkedHashMap<>(base.relationMapInternal());
		this.indexes = new ArrayList<>(base.secondaryIndicesInternal());
		int maxId = -1;
		for (RelationSnapshot r : this.relations.values()) {
			if (r.getRelationId() > maxId) {
				maxId = r.getRelationId();
			}
		}
		this.nextRelId = maxId + 1;
	}

	public static CompositeSnapshotBuilder from(GraphSnapshot base) {
		return new CompositeSnapshotBuilder(base);
	}

	private static byte dtypeToImpsTypeCode(DomainSidecar.Dtype dt, boolean nullable) {
		byte baseCode = switch (dt) {
			case I8 -> 0x01;
			case I16 -> 0x02;
			case I32 -> 0x03;
			case I64 -> 0x04;
			case F32 -> 0x06;
			case F64 -> 0x07;
			case U8 -> 0x11;
			case U16 -> 0x12;
			case U32 -> 0x13;
			case U64 -> 0x14;
			default -> throw new IllegalArgumentException("Unsupported attribute overlay dtype: " + dt);
		};
		return nullable ? (byte) (baseCode | 0x80) : baseCode;
	}

	/**
	 * Adds a new domain attribute or shadows an existing one by name.
	 * Validates {@code sidecar.count() == domain.nodeCount()}.
	 */
	public CompositeSnapshotBuilder attachDomainAttr(String domainName, String attrName, DomainSidecar sidecar) {
		Objects.requireNonNull(domainName, "domainName");
		Objects.requireNonNull(attrName, "attrName");
		Objects.requireNonNull(sidecar, "sidecar");
		BinarySnapshotLoader.LoadedDomain dom = domains.get(domainName);
		if (dom == null) {
			throw new IllegalArgumentException("Unknown domain: " + domainName);
		}
		if (sidecar.count() != dom.nodeCount()) {
			throw new IllegalArgumentException(
					"Domain attribute count mismatch for '" + domainName + "." + attrName + "': expected "
							+ dom.nodeCount() + ", got " + sidecar.count());
		}

		OffHeapSlice dataSlice = sidecar.dataSlice() != null ? sidecar.dataSlice() : OffHeapSlice.NULL;
		OffHeapSlice validSlice = sidecar.validBitsSlice() != null ? sidecar.validBitsSlice() : OffHeapSlice.NULL;
		boolean hasValid = !validSlice.isNull() && validSlice.byteSize() > 0L;
		byte tc = dtypeToImpsTypeCode(sidecar.dtype(), hasValid);
		BinarySnapshotLoader.LoadedAttribute newAttr = new BinarySnapshotLoader.LoadedAttribute(
				attrName, tc, 1, 0L, hasValid ? validSlice.byteSize() : 0L,
				0L, dataSlice.byteSize(), 0L, 0L);

		List<BinarySnapshotLoader.LoadedAttribute> attrs = new ArrayList<>(dom.attributes());
		List<OffHeapSlice> dataSegs = new ArrayList<>(dom.attributeSegments());
		List<OffHeapSlice> validSegs = new ArrayList<>(dom.validitySegments());
		List<OffHeapSlice> offSegs = new ArrayList<>(dom.offsetsSegments());
		while (dataSegs.size() < attrs.size()) dataSegs.add(OffHeapSlice.NULL);
		while (validSegs.size() < attrs.size()) validSegs.add(OffHeapSlice.NULL);
		while (offSegs.size() < attrs.size()) offSegs.add(OffHeapSlice.NULL);

		int idx = -1;
		for (int i = 0; i < attrs.size(); i++) {
			if (attrName.equals(attrs.get(i).name())) {
				idx = i;
				break;
			}
		}
		if (idx >= 0) {
			attrs.set(idx, newAttr);
			dataSegs.set(idx, dataSlice);
			validSegs.set(idx, validSlice);
			offSegs.set(idx, OffHeapSlice.NULL);
			final int shadowedIdx = idx;
			final int domId = dom.domainId();
			indexes.removeIf(ix -> ix.domainId() == domId && ix.relationId() == 0xFFFF && ix.attributeIndex() == shadowedIdx);
		} else {
			attrs.add(newAttr);
			dataSegs.add(dataSlice);
			validSegs.add(validSlice);
			offSegs.add(OffHeapSlice.NULL);
		}

		BinarySnapshotLoader.LoadedDomain updated = new BinarySnapshotLoader.LoadedDomain(
				dom.domainId(), dom.name(), dom.keyType(), dom.denseIdWidth(),
				dom.nodeCount(), dom.keyAttrIndex(), attrs, dataSegs, validSegs, offSegs);
		domains.put(domainName, updated);
		return this;
	}

	/**
	 * Adds a new relation (edge) attribute or shadows an existing one by name.
	 * Validates {@code sidecar.count() == relation.getEdgeCount()}.
	 */
	public CompositeSnapshotBuilder attachEdgeAttr(String relationName, String attrName, DomainSidecar sidecar) {
		Objects.requireNonNull(relationName, "relationName");
		Objects.requireNonNull(attrName, "attrName");
		Objects.requireNonNull(sidecar, "sidecar");
		RelationSnapshot rel = relations.get(relationName);
		if (rel == null) {
			throw new IllegalArgumentException("Unknown relation: " + relationName);
		}
		if (sidecar.count() != rel.getEdgeCount()) {
			throw new IllegalArgumentException(
					"Edge attribute count mismatch for '" + relationName + "." + attrName + "': expected "
							+ rel.getEdgeCount() + ", got " + sidecar.count());
		}

		OffHeapSlice dataSlice = sidecar.dataSlice() != null ? sidecar.dataSlice() : OffHeapSlice.NULL;
		OffHeapSlice validSlice = sidecar.validBitsSlice() != null ? sidecar.validBitsSlice() : OffHeapSlice.NULL;
		boolean hasValid = !validSlice.isNull() && validSlice.byteSize() > 0L;
		byte tc = dtypeToImpsTypeCode(sidecar.dtype(), hasValid);
		BinarySnapshotLoader.LoadedAttribute newAttr = new BinarySnapshotLoader.LoadedAttribute(
				attrName, tc, 1, 0L, hasValid ? validSlice.byteSize() : 0L,
				0L, dataSlice.byteSize(), 0L, 0L);

		List<BinarySnapshotLoader.LoadedAttribute> attrs = new ArrayList<>(rel.getLoadedAttributes());
		List<OffHeapSlice> dataSegs = new ArrayList<>(rel.getAttributeSegments());
		List<OffHeapSlice> validSegs = new ArrayList<>(rel.getValiditySegments());
		List<OffHeapSlice> offSegs = new ArrayList<>(rel.getOffsetsSegments());
		while (dataSegs.size() < attrs.size()) dataSegs.add(OffHeapSlice.NULL);
		while (validSegs.size() < attrs.size()) validSegs.add(OffHeapSlice.NULL);
		while (offSegs.size() < attrs.size()) offSegs.add(OffHeapSlice.NULL);

		int idx = -1;
		for (int i = 0; i < attrs.size(); i++) {
			if (attrName.equals(attrs.get(i).name())) {
				idx = i;
				break;
			}
		}
		if (idx >= 0) {
			attrs.set(idx, newAttr);
			dataSegs.set(idx, dataSlice);
			validSegs.set(idx, validSlice);
			offSegs.set(idx, OffHeapSlice.NULL);
			final int shadowedIdx = idx;
			final int relId = rel.getRelationId();
			indexes.removeIf(ix -> ix.relationId() == relId && ix.attributeIndex() == shadowedIdx);
		} else {
			attrs.add(newAttr);
			dataSegs.add(dataSlice);
			validSegs.add(validSlice);
			offSegs.add(OffHeapSlice.NULL);
		}

		RelationSnapshot cloned = new RelationSnapshot(
				base.arenaInternal(), rel.getNodeCount(), (int) rel.getEdgeCount(),
				rel.getRowOffsetsSegment(), rel.getColumnTargetsSegment(),
				rel.getCscRowOffsetsSegment(), rel.getCscColumnTargetsSegment(),
				dataSegs, validSegs,
				rel.getSrcNodeIdWidth(), rel.getNodeIdWidth(), rel.getEdgeIndexWidth());
		cloned.setCatalogMetadata(rel.getRelationId(), rel.getSrcDomainId(), rel.getTgtDomainId(),
				rel.getEncodingId(), rel.getSectionFeatures(), rel.getComponentIds());
		if (rel.getCscEdgeIdsSegment() != null && !rel.getCscEdgeIdsSegment().isNull()) {
			cloned.setCscEdgeIdsSegment(rel.getCscEdgeIdsSegment());
		}
		if (rel.hasCoo()) {
			cloned.setCooSegments(rel.getCooSrcSegment(), rel.getCooTgtSegment(), rel.getCooEdgeIdsSegment(),
					rel.getCooOrder());
		}
		cloned.setLoadedAttributes(attrs, offSegs);
		List<Byte> typeCodes = new ArrayList<>(attrs.size());
		for (BinarySnapshotLoader.LoadedAttribute a : attrs) {
			byte code = a.typeCode();
			if (a.isNullable()) {
				code = (byte) (code | 0x80);
			}
			typeCodes.add(code);
		}
		cloned.setAttributeTypeCodes(typeCodes);
		relations.put(relationName, cloned);
		return this;
	}

	private static long readUnsigned(OffHeapSlice s, int width, long idx) {
		return switch (width) {
			case 2 -> Short.toUnsignedLong(s.getShortLE(idx * 2L));
			case 4 -> Integer.toUnsignedLong(s.getIntLE(idx * 4L));
			case 8 -> s.getLongLE(idx * 8L);
			default -> throw new IllegalArgumentException("Unsupported width: " + width);
		};
	}

	/**
	 * P3: Attaches a virtual CSR (+ optional CSC) relation over existing base domains.
	 * Enforces mandatory upfront O(N_src + E) CSR monotonicity &amp; target-ID bounds validation
	 * (and O(N_tgt + E) CSC validation when provided). If {@code cscOff == null}, {@code hasCsc} is false.
	 */
	public CompositeSnapshotBuilder attachRelationCsr(
			String relationName,
			String srcDomainName,
			String tgtDomainName,
			DomainSidecar csrOff,
			DomainSidecar csrCol,
			DomainSidecar cscOff,
			DomainSidecar cscCol,
			DomainSidecar cscEdgeIds) {
		Objects.requireNonNull(relationName, "relationName");
		Objects.requireNonNull(csrOff, "csrOff");
		Objects.requireNonNull(csrCol, "csrCol");
		if (relationName.isEmpty()) {
			throw new IllegalArgumentException("relationName must not be empty");
		}
		if (relations.containsKey(relationName)) {
			throw new IllegalArgumentException("Duplicate relation name: " + relationName);
		}
		BinarySnapshotLoader.LoadedDomain srcDom = domains.get(srcDomainName);
		BinarySnapshotLoader.LoadedDomain tgtDom = domains.get(tgtDomainName);
		if (srcDom == null || tgtDom == null) {
			throw new IllegalArgumentException("Unknown domain(s): " + srcDomainName + " -> " + tgtDomainName);
		}
		byte eidxW = switch (csrOff.dtype()) {
			case U32, FRONTIER_U32 -> (byte) 4;
			case U64, FRONTIER_U64 -> (byte) 8;
			default -> throw new IllegalArgumentException("csrOff must be U32 or U64, got " + csrOff.dtype());
		};
		byte nidW = switch (csrCol.dtype()) {
			case U16 -> (byte) 2;
			case U32, FRONTIER_U32 -> (byte) 4;
			case U64, FRONTIER_U64 -> (byte) 8;
			default -> throw new IllegalArgumentException("csrCol must be U16, U32, or U64, got " + csrCol.dtype());
		};
		long srcCard = srcDom.nodeCount();
		long tgtCard = tgtDom.nodeCount();
		long edgeCnt = csrCol.count();
		if (edgeCnt > Integer.MAX_VALUE) {
			throw new IllegalArgumentException("Edge count exceeds Java VM limit: " + edgeCnt);
		}
		if (csrOff.count() != srcCard + 1L) {
			throw new IllegalArgumentException("csrOff count must equal N_src + 1 (" + (srcCard + 1L) + "), got " + csrOff.count());
		}

		// Mandatory upfront O(N_src + E) CSR validation
		OffHeapSlice ro = csrOff.dataSlice() != null ? csrOff.dataSlice() : OffHeapSlice.NULL;
		OffHeapSlice ct = csrCol.dataSlice() != null ? csrCol.dataSlice() : OffHeapSlice.NULL;
		long prev = readUnsigned(ro, eidxW, 0L);
		if (prev != 0L) {
			throw new IllegalArgumentException("csrOff[0] must be 0, got " + prev);
		}
		for (long u = 1L; u <= srcCard; u++) {
			long cur = readUnsigned(ro, eidxW, u);
			if (Long.compareUnsigned(cur, prev) < 0 || Long.compareUnsigned(cur, edgeCnt) > 0) {
				throw new IllegalArgumentException("Non-monotonic or OOB csrOff at " + u);
			}
			prev = cur;
		}
		if (prev != edgeCnt) {
			throw new IllegalArgumentException("csrOff[N_src] must equal edge count " + edgeCnt + ", got " + prev);
		}
		for (long e = 0L; e < edgeCnt; e++) {
			long tgt = readUnsigned(ct, nidW, e);
			if (Long.compareUnsigned(tgt, tgtCard) >= 0) {
				throw new IllegalArgumentException("csrCol[" + e + "] out of bounds: " + tgt + " >= " + tgtCard);
			}
		}

		boolean hasCsc = (cscOff != null || cscCol != null);
		if (!hasCsc && cscEdgeIds != null) {
			throw new IllegalArgumentException("cscEdgeIds requires both cscOff and cscCol");
		}
		OffHeapSlice cscRo = OffHeapSlice.NULL;
		OffHeapSlice cscCs = OffHeapSlice.NULL;
		if (hasCsc) {
			if (cscOff == null || cscCol == null) {
				throw new IllegalArgumentException("Both cscOff and cscCol must be provided for CSC");
			}
			if (cscOff.dtype() != csrOff.dtype() || cscCol.dtype() != csrCol.dtype()) {
				throw new IllegalArgumentException("CSC dtypes must match CSR dtypes");
			}
			if (cscOff.count() != tgtCard + 1L || cscCol.count() != edgeCnt) {
				throw new IllegalArgumentException("CSC length mismatch");
			}
			cscRo = cscOff.dataSlice() != null ? cscOff.dataSlice() : OffHeapSlice.NULL;
			cscCs = cscCol.dataSlice() != null ? cscCol.dataSlice() : OffHeapSlice.NULL;
			long cprev = readUnsigned(cscRo, eidxW, 0L);
			if (cprev != 0L) {
				throw new IllegalArgumentException("cscOff[0] must be 0");
			}
			for (long v = 1L; v <= tgtCard; v++) {
				long cur = readUnsigned(cscRo, eidxW, v);
				if (Long.compareUnsigned(cur, cprev) < 0 || Long.compareUnsigned(cur, edgeCnt) > 0) {
					throw new IllegalArgumentException("Non-monotonic or OOB cscOff at " + v);
				}
				cprev = cur;
			}
			if (cprev != edgeCnt) {
				throw new IllegalArgumentException("cscOff[N_tgt] must equal edge count");
			}
			for (long e = 0L; e < edgeCnt; e++) {
				long src = readUnsigned(cscCs, nidW, e);
				if (Long.compareUnsigned(src, srcCard) >= 0) {
					throw new IllegalArgumentException("cscCol[" + e + "] out of bounds: " + src);
				}
			}
		}

		RelationSnapshot vrel = new RelationSnapshot(
				base.arenaInternal(), srcCard, (int) edgeCnt,
				ro, ct, cscRo, cscCs,
				List.of(), List.of(), nidW, nidW, eidxW);
		vrel.setCatalogMetadata(nextRelId++, srcDom.domainId(), tgtDom.domainId(), (byte) 1, 0L, null);
		if (hasCsc && cscEdgeIds != null) {
			if (cscEdgeIds.dtype() != csrOff.dtype()) {
				throw new IllegalArgumentException("cscEdgeIds dtype must match csrOff dtype (" + csrOff.dtype()
						+ "), got " + cscEdgeIds.dtype());
			}
			if (cscEdgeIds.count() != edgeCnt) {
				throw new IllegalArgumentException("cscEdgeIds count must equal edgeCount");
			}
			OffHeapSlice cscEidSlice = cscEdgeIds.dataSlice() != null ? cscEdgeIds.dataSlice() : OffHeapSlice.NULL;
			for (long e = 0L; e < edgeCnt; e++) {
				if (Long.compareUnsigned(readUnsigned(cscEidSlice, eidxW, e), edgeCnt) >= 0) {
					throw new IllegalArgumentException("cscEdgeIds[" + e + "] out of bounds");
				}
			}
			vrel.setCscEdgeIdsSegment(cscEidSlice);
		}
		relations.put(relationName, vrel);
		return this;
	}

	public GraphSnapshot build() {
		org.impulsegraph.api.meta.SnapshotHeader baseHdr = base.headerInternal();
		org.impulsegraph.api.meta.SnapshotHeader derivedHdr = null;
		if (baseHdr != null) {
			derivedHdr = new org.impulsegraph.api.meta.SnapshotHeader(
					baseHdr.magic(),
					baseHdr.version(),
					baseHdr.dataOffset(),
					domains.size(),
					relations.size(),
					indexes.size(),
					baseHdr.timestampMs(),
					baseHdr.requiredFeatures() & ~0x40L, // Clear crypto_signed provenance bit
					baseHdr.footerDirectoryOffset(),
					baseHdr.footerDirectoryBytes(),
					baseHdr.fileSizeBytes(),
					baseHdr.headerChecksum(),
					baseHdr.snapshotUuid());
		}
		Map<String, BinarySnapshotLoader.LoadedDomain> domCopy = new LinkedHashMap<>(domains);
		return new GraphSnapshot(
				base.arenaInternal(), false, new LinkedHashMap<>(relations), base.getMetadataMap(),
				base.aliasMapInternal(), domCopy, domCopy.values(), new ArrayList<>(indexes),
				derivedHdr, base.rootSegmentInternal());
	}
}
