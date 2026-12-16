package org.impulsegraph.vm;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.impulsegraph.api.ImpulseGraphSnapshot;
import org.impulsegraph.api.RelationSnapshot;
import org.impulsegraph.api.memory.OffHeapSlice;
import org.impulsegraph.storage.csr.BinarySnapshotLoader;
import org.impulsegraph.storage.csr.GraphSnapshot;

/**
 * Zero-copy mmap-and-go adapter from {@link ImpulseGraphSnapshot}
 * ({@code .imps}) to immutable {@link ImpulseSnapshotView}.
 *
 * <p>
 * Lifecycle 1 contract (AGENTS.md §3.20):
 * <ul>
 * <li>Runs in {@code O(#domains + #relations + #attributes)} time and
 * heap.</li>
 * <li>Validates all domain cardinalities, relation IDs, integer widths, and
 * off-heap {@link OffHeapSlice} byte bounds upfront.</li>
 * <li>NEVER copies CSR, CSC, attribute payload bytes, or key catalogs onto the
 * Java heap.</li>
 * <li>NEVER synthesizes missing CSC/COO/CST or fabricates missing
 * IDs/cardinalities.</li>
 * </ul>
 */
public final class ImpulseSnapshotAdapter {

	private ImpulseSnapshotAdapter() {
	}

	public static ImpulseSnapshotView from(ImpulseGraphSnapshot snapshot) {
		if (snapshot == null) {
			return new ImpulseSnapshotView(new long[0], new ImpulseSnapshotView.RelView[0], Map.of(), Map.of(),
					Map.of());
		}

		Map<Long, ImpulseVector> nodeEmbAttrs = new HashMap<>();
		Map<Long, ImpulseSnapshotView.OffHeapAttrColumn> offHeapNodeAttrs = new HashMap<>();
		Map<Integer, ImpulseSnapshotView.KeyResolver> offHeapKeyResolvers = new HashMap<>();
		Map<Long, String> indexes = new HashMap<>();
		Map<Long, ImpulseSnapshotView.OffHeapSecondaryIndex> zoneMapIndexes = new HashMap<>();
		Map<Long, ImpulseSnapshotView.OffHeapSecondaryIndex> permutationIndexes = new HashMap<>();

		int maxDomId = -1;
		Map<Integer, Long> domCardMap = new HashMap<>();
		boolean authoritativeDomainTable = false;

		// 1. Validate and bind domains, off-heap node attributes, and off-heap key
		// resolvers
		if (snapshot instanceof GraphSnapshot gs) {
			for (String domName : gs.getDomainNames()) {
				BinarySnapshotLoader.LoadedDomain ld = gs.getDomain(domName);
				if (ld == null)
					continue;
				int did = ld.domainId();
				if (did < 0) {
					throw new IllegalArgumentException("Invalid negative domainId for domain " + domName);
				}
				long nodeCount = ld.nodeCount();
				if (nodeCount < 0 || nodeCount > Integer.MAX_VALUE) {
					throw new IllegalArgumentException("Invalid nodeCount=" + nodeCount + " for domain " + domName);
				}
				if (nodeCount > 0) {
					authoritativeDomainTable = true;
				}
				maxDomId = Math.max(maxDomId, did);
				domCardMap.put(did, nodeCount);

				List<BinarySnapshotLoader.LoadedAttribute> attrs = ld.attributes();
				for (int a = 0; a < attrs.size(); a++) {
					BinarySnapshotLoader.LoadedAttribute attr = attrs.get(a);
					OffHeapSlice dataSeg = ld.getAttributeSegment(a);
					OffHeapSlice validSeg = (a < ld.validitySegments().size()) ? ld.validitySegments().get(a) : null;
					OffHeapSlice offSeg = (a < ld.offsetsSegments().size()) ? ld.offsetsSegments().get(a) : null;
					int baseType = attr.typeCode() & 0x7F;
					boolean hasData = dataSeg != null && !dataSeg.isNull();
					boolean hasVarOffsets = (baseType == 10 || baseType == 11) && offSeg != null && !offSeg.isNull();
					if (hasData || hasVarOffsets) {
						OffHeapSlice effData = hasData ? dataSeg : OffHeapSlice.NULL;
						validateAttrBounds(attr.typeCode(), (int) nodeCount, effData, offSeg,
								domName + "." + attr.name());
						boolean legacyEmb = (baseType == 9) && "emb".equalsIgnoreCase(attr.name());
						offHeapNodeAttrs.put(ImpulseSnapshotView.domAttrKey(did, a),
								new ImpulseSnapshotView.OffHeapAttrColumn(attr.typeCode(), (int) nodeCount,
										attr.isNullable(), effData, validSeg, offSeg, legacyEmb));
					}
				}

				// HIGH-22: bind KeyResolver even for empty keyed domains (nodeCount == 0)
				if (ld.keyAttrIndex() != 0xFFFF) {
					final int n = (int) nodeCount;
					offHeapKeyResolvers.put(did, new ImpulseSnapshotView.KeyResolver() {
						@Override
						public int nodeCount() {
							return n;
						}
						@Override
						public String resolveKey(int denseId) {
							return ld.resolveKey(denseId);
						}
						@Override
						public int resolveDenseId(String key) {
							return (int) ld.resolveDenseId(key);
						}
					});
				}
			}

			// Bind node-domain secondary indexes (0x01 Permutation, 0x02 ZoneMap) zero-copy
			for (BinarySnapshotLoader.LoadedIndex idx : gs.getSecondaryIndices()) {
				if (idx.relationId() != 0xFFFF) {
					continue;
				}
				long key = ImpulseSnapshotView.domAttrKey(idx.domainId(), idx.attributeIndex());
				indexes.putIfAbsent(key, idx.name());
				OffHeapSlice seg = idx.dataSegment();
				if (seg == null || seg.isNull() || seg.byteSize() == 0) {
					continue;
				}
				long domCard = domCardMap.getOrDefault(idx.domainId(), 0L);
				ImpulseSnapshotView.OffHeapSecondaryIndex offIdx = new ImpulseSnapshotView.OffHeapSecondaryIndex(
						idx.indexId(), idx.domainId(), idx.attributeIndex(), idx.indexType(), idx.name(), seg,
						idx.payloadFeatureMask());
				if (idx.indexType() == ImpulseSnapshotView.INDEX_TYPE_PERMUTATION) {
					validatePermutationBounds(offIdx, domCard);
					permutationIndexes.put(key, offIdx);
				} else if (idx.indexType() == ImpulseSnapshotView.INDEX_TYPE_ZONE_MAP) {
					validateZoneMapBounds(offIdx, domCard);
					zoneMapIndexes.put(key, offIdx);
				}
			}
		}

		// 2. Validate and bind relations strictly off-heap (zero topology copies, zero
		// ID fabrication)
		Map<String, RelationSnapshot> allRels = snapshot.getAllRelationSnapshots();
		int maxRelId = -1;
		Map<Integer, RelationSnapshot> relById = new HashMap<>();
		if (allRels != null) {
			for (Map.Entry<String, RelationSnapshot> e : allRels.entrySet()) {
				RelationSnapshot rel = e.getValue();
				if (rel == null)
					continue;
				int rid = rel.getRelationId();
				if (rid < 0) {
					if (e.getKey().startsWith("__dom_"))
						continue;
					throw new IllegalArgumentException("Missing/negative relationId for relation " + e.getKey());
				}
				maxRelId = Math.max(maxRelId, rid);
				relById.put(rid, rel);
				if (domCardMap.isEmpty()) {
					maxDomId = Math.max(maxDomId, Math.max(rel.getSrcDomainId(), rel.getTgtDomainId()));
				}
			}
		}

		java.util.Set<Integer> declaredDomains = authoritativeDomainTable
				? new java.util.HashSet<>(domCardMap.keySet())
				: java.util.Set.of();
		if (!relById.isEmpty()) {
			for (RelationSnapshot rel : relById.values()) {
				int sDom = rel.getSrcDomainId();
				int tDom = rel.getTgtDomainId();
				maxDomId = Math.max(maxDomId, Math.max(sDom, tDom));
				if (!declaredDomains.contains(sDom) && rel.getNodeCount() > 0) {
					domCardMap.merge(sDom, (long) rel.getNodeCount(), Math::max);
				}
				if (!declaredDomains.contains(tDom)) {
					if (rel.hasCsc() && rel.getCscNodeCount() > 0) {
						domCardMap.merge(tDom, (long) rel.getCscNodeCount(), Math::max);
					} else if (rel.getNodeCount() > 0 && domCardMap.getOrDefault(tDom, 0L) == 0L) {
						domCardMap.merge(tDom, (long) rel.getNodeCount(), Math::max);
					}
				}
			}
		}

		if (domCardMap.isEmpty() && relById.isEmpty()) {
			maxDomId = 0;
		}
		int numDoms = Math.max(0, maxDomId + 1);
		long[] domainCards = new long[numDoms];
		for (int d = 0; d < numDoms; d++) {
			domainCards[d] = domCardMap.getOrDefault(d, 0L);
		}

		int numRels = Math.max(0, maxRelId + 1);
		ImpulseSnapshotView.RelView[] relViews = new ImpulseSnapshotView.RelView[numRels];
		for (Map.Entry<Integer, RelationSnapshot> entry : relById.entrySet()) {
			int rid = entry.getKey();
			RelationSnapshot rel = entry.getValue();
			int nEdges = Math.toIntExact(rel.getEdgeCount());

			OffHeapSlice roSeg = rel.hasCsr() ? rel.getRowOffsetsSegment() : null;
			OffHeapSlice ctSeg = rel.hasCsr() ? rel.getColumnTargetsSegment() : null;
			OffHeapSlice cscRoSeg = rel.hasCsc() ? rel.getCscRowOffsetsSegment() : null;
			OffHeapSlice cscCtSeg = rel.hasCsc() ? rel.getCscColumnTargetsSegment() : null;
			OffHeapSlice cscEdgeIdsSeg = rel.hasCsc() ? rel.getCscEdgeIdsSegment() : null;
			OffHeapSlice cooSrcSeg = rel.hasCoo() ? rel.getCooSrcSegment() : null;
			OffHeapSlice cooTgtSeg = rel.hasCoo() ? rel.getCooTgtSegment() : null;
			OffHeapSlice cooEdgeIdsSeg = rel.hasCoo() ? rel.getCooEdgeIdsSegment() : null;
			if (roSeg != null && roSeg.isNull())
				roSeg = null;
			if (ctSeg != null && ctSeg.isNull())
				ctSeg = null;
			if (cscRoSeg != null && cscRoSeg.isNull())
				cscRoSeg = null;
			if (cscCtSeg != null && cscCtSeg.isNull())
				cscCtSeg = null;
			if (cscEdgeIdsSeg != null && cscEdgeIdsSeg.isNull())
				cscEdgeIdsSeg = null;
			if (cooSrcSeg != null && cooSrcSeg.isNull())
				cooSrcSeg = null;
			if (cooTgtSeg != null && cooTgtSeg.isNull())
				cooTgtSeg = null;
			if (cooEdgeIdsSeg != null && cooEdgeIdsSeg.isNull())
				cooEdgeIdsSeg = null;

			byte nodeIdWidth = rel.getNodeIdWidth();
			byte srcNodeIdWidth = rel.getSrcNodeIdWidth();
			byte edgeIdxWidth = rel.getEdgeIndexWidth();
			if (nodeIdWidth != 2 && nodeIdWidth != 4 && nodeIdWidth != 8) {
				throw new IllegalArgumentException("Invalid nodeIdWidth=" + nodeIdWidth + " for relId=" + rid);
			}
			if (srcNodeIdWidth != 2 && srcNodeIdWidth != 4 && srcNodeIdWidth != 8) {
				throw new IllegalArgumentException("Invalid srcNodeIdWidth=" + srcNodeIdWidth + " for relId=" + rid);
			}
			if (edgeIdxWidth != 4 && edgeIdxWidth != 8) {
				throw new IllegalArgumentException("Invalid edgeIdxWidth=" + edgeIdxWidth + " for relId=" + rid);
			}

			Map<Integer, ImpulseSnapshotView.OffHeapAttrColumn> offHeapEdgeAttrs = new HashMap<>();
			List<OffHeapSlice> attrSegs = rel.getAttributeSegments();
			if (attrSegs != null) {
				for (int a = 0; a < attrSegs.size(); a++) {
					OffHeapSlice seg = attrSegs.get(a);
					OffHeapSlice edgeValidSeg = (rel instanceof org.impulsegraph.storage.csr.RelationSnapshot crs
							&& a < crs.getValiditySegments().size()) ? crs.getValiditySegments().get(a) : null;
					OffHeapSlice edgeOffsetsSeg = (rel instanceof org.impulsegraph.storage.csr.RelationSnapshot crs
							&& a < crs.getOffsetsSegments().size()) ? crs.getOffsetsSegments().get(a) : null;
					byte actualType = (rel instanceof org.impulsegraph.storage.csr.RelationSnapshot crs)
							? crs.getAttributeTypeCode(a)
							: (byte) 0;
					boolean hasData = seg != null && !seg.isNull() && seg.byteSize() > 0;
					boolean hasVarOff = ((actualType & 0x7F) == 10 || (actualType & 0x7F) == 11)
							&& edgeOffsetsSeg != null && !edgeOffsetsSeg.isNull();
					if (!hasData && !hasVarOff)
						continue;
					if (actualType == 0) {
						throw new IllegalArgumentException(
								"Missing/unset typeCode for edge attribute relId=" + rid + " attr=" + a);
					}
					OffHeapSlice effData = hasData ? seg : OffHeapSlice.NULL;
					validateAttrBounds(actualType, nEdges, effData, edgeOffsetsSeg, "rel[" + rid + "].attr[" + a + "]");
					boolean edgeNullable = (actualType & 0x80) != 0 || (edgeValidSeg != null && !edgeValidSeg.isNull());
					offHeapEdgeAttrs.put(a, new ImpulseSnapshotView.OffHeapAttrColumn(actualType, nEdges, edgeNullable,
							effData, edgeValidSeg, edgeOffsetsSeg, false));
				}
			}

			boolean hasCsr = rel.hasCsr() && roSeg != null && roSeg.byteSize() > 0;
			boolean hasCsc = rel.hasCsc() && cscRoSeg != null && cscRoSeg.byteSize() > 0;
			boolean hasCoo = rel.hasCoo() && cooSrcSeg != null && cooSrcSeg.byteSize() > 0;
			relViews[rid] = new ImpulseSnapshotView.RelView(rid, rel.getSrcDomainId(), rel.getTgtDomainId(),
					hasCsr ? roSeg : null, hasCsr ? ctSeg : null, hasCsc ? cscRoSeg : null, hasCsc ? cscCtSeg : null,
					hasCsc ? cscEdgeIdsSeg : null, hasCoo ? cooSrcSeg : null, hasCoo ? cooTgtSeg : null,
					hasCoo ? cooEdgeIdsSeg : null, nodeIdWidth, edgeIdxWidth, srcNodeIdWidth, nodeIdWidth,
					rel.getCooOrder(), hasCsr ? rel.getNodeCount() : 0, hasCsc ? rel.getCscNodeCount() : 0, nEdges,
					hasCoo ? nEdges : 0, null, offHeapEdgeAttrs, hasCsr, hasCsc, hasCoo, false,
					rel.getSectionFeatures());
		}

		return new ImpulseSnapshotView(domainCards, relViews, nodeEmbAttrs, offHeapNodeAttrs, Map.of(),
				offHeapKeyResolvers, indexes, zoneMapIndexes, permutationIndexes);
	}

	private static void validatePermutationBounds(ImpulseSnapshotView.OffHeapSecondaryIndex idx, long domCard) {
		long bytes = idx.dataSeg().byteSize();
		if (bytes < 16L) {
			throw new IllegalArgumentException("Truncated Permutation index header for " + idx.name() + ": " + bytes);
		}
		long count = idx.dataSeg().getLongLE(0L);
		if (count < 0 || count > Integer.MAX_VALUE || 16L + count * 4L > bytes) {
			throw new IllegalArgumentException(
					"Truncated Permutation index payload for " + idx.name() + ": count=" + count + ", bytes=" + bytes);
		}
		if (count < domCard) {
			throw new IllegalArgumentException("Truncated Permutation index coverage for " + idx.name() + ": count="
					+ count + " < domainCard=" + domCard);
		}
	}

	private static void validateZoneMapBounds(ImpulseSnapshotView.OffHeapSecondaryIndex idx, long domCard) {
		long bytes = idx.dataSeg().byteSize();
		if (bytes < 24L) {
			throw new IllegalArgumentException("Truncated ZoneMap index header for " + idx.name() + ": " + bytes);
		}
		int pageSize = idx.zmPageSize();
		int pageCount = idx.zmPageCount();
		if (pageSize <= 0 || pageCount < 0 || 24L + (long) pageCount * 16L > bytes) {
			throw new IllegalArgumentException("Truncated ZoneMap index payload for " + idx.name() + ": pageSize="
					+ pageSize + ", pageCount=" + pageCount + ", bytes=" + bytes);
		}
		if (domCard > 0L && (long) pageCount * (long) pageSize < domCard) {
			throw new IllegalArgumentException("Truncated ZoneMap index coverage for " + idx.name() + ": pageCount="
					+ pageCount + " * pageSize=" + pageSize + " < domainCard=" + domCard);
		}
	}

	private static void validateAttrBounds(byte attrType, int count, OffHeapSlice dataSeg, OffHeapSlice offSeg,
			String label) {
		if (count == 0)
			return;
		int baseType = attrType & 0x7F;
		if (baseType == 12) {
			if (offSeg != null && !offSeg.isNull()) {
				if (offSeg.byteSize() < ((long) count + 1L) * 4L) {
					throw new IllegalArgumentException("Truncated VAR_BYTES offsets segment for " + label);
				}
				return;
			}
			long strideUnit = (long) count * 4L;
			if (dataSeg == null || dataSeg.isNull() || dataSeg.byteSize() < strideUnit
					|| (dataSeg.byteSize() % strideUnit) != 0L) {
				throw new IllegalArgumentException("Invalid/truncated f32 embedding segment for " + label + ": bytes="
						+ (dataSeg != null ? dataSeg.byteSize() : 0L) + ", count=" + count);
			}
			return;
		}
		long elemBytes = switch (baseType) {
			case 1 -> 1L;
			case 2, 5 -> 2L;
			case 3, 6 -> 4L;
			case 4, 7, 8, 9, 21 -> 8L;
			default -> 0L;
		};
		if (elemBytes > 0 && dataSeg.byteSize() < (long) count * elemBytes) {
			throw new IllegalArgumentException("Truncated attribute segment for " + label + ": need "
					+ ((long) count * elemBytes) + "B, got " + dataSeg.byteSize() + "B");
		}
		if (baseType == 11 && (offSeg == null || offSeg.isNull() || offSeg.byteSize() < ((long) count + 1L) * 4L)) {
			throw new IllegalArgumentException("Truncated UTF-8 offsets segment for " + label);
		}
	}
}
