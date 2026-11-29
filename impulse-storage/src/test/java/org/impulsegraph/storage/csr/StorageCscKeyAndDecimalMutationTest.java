package org.impulsegraph.storage.csr;

import org.impulsegraph.api.Decimal64;
import org.impulsegraph.api.bitset.OffHeapBitSet;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("Storage CSC, LoadedDomain Key Resolution, and GraphSnapshot Decimal64 Mutation Tests")
class StorageCscKeyAndDecimalMutationTest {

	private static final ValueLayout.OfInt LE_INT = ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
	private static final ValueLayout.OfLong LE_LONG = ValueLayout.JAVA_LONG_UNALIGNED
			.withOrder(ByteOrder.LITTLE_ENDIAN);
	private static final ValueLayout.OfLong BE_LONG = ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.BIG_ENDIAN);
	private static final ValueLayout.OfShort LE_SHORT = ValueLayout.JAVA_SHORT_UNALIGNED
			.withOrder(ByteOrder.LITTLE_ENDIAN);

	private static MemorySegment allocInts(Arena arena, int... vals) {
		MemorySegment seg = arena.allocate((long) vals.length * 4L, 4);
		for (int i = 0; i < vals.length; i++) {
			seg.set(LE_INT, i * 4L, vals[i]);
		}
		return seg;
	}

	private static MemorySegment allocShorts(Arena arena, int... vals) {
		MemorySegment seg = arena.allocate((long) vals.length * 2L, 2);
		for (int i = 0; i < vals.length; i++) {
			seg.set(LE_SHORT, i * 2L, (short) vals[i]);
		}
		return seg;
	}

	private static MemorySegment allocLongs(Arena arena, long... vals) {
		MemorySegment seg = arena.allocate((long) vals.length * 8L, 8);
		for (int i = 0; i < vals.length; i++) {
			seg.set(LE_LONG, i * 8L, vals[i]);
		}
		return seg;
	}

	private static MemorySegment allocBytes(Arena arena, byte... vals) {
		MemorySegment seg = arena.allocate(vals.length, 1);
		for (int i = 0; i < vals.length; i++) {
			seg.set(ValueLayout.JAVA_BYTE, i, vals[i]);
		}
		return seg;
	}

	// =========================================================================
	// 1. RelationSnapshot: CSC-to-CSR edge map, findCsrEdgeIndex, getTargetAt,
	// getInTargets, copyInTargetsSimd
	// =========================================================================

	@Nested
	@DisplayName("RelationSnapshot CSC-to-CSR map, lookup, and traversal")
	class RelationSnapshotTests {

		@Test
		@DisplayName("getOrBuildCscToCsrEdgeMap handles parallel edges, unsorted CSC, empty-degree nodes, and caching")
		void testCscToCsrMapParallelAndUnsorted() {
			try (Arena arena = Arena.ofConfined()) {
				// 4 source nodes (0..3), 3 target nodes (0..2), 6 edges:
				// u=0 -> [1, 1, 2] (CSR e=0,1,2)
				// u=1 -> [] (empty degree)
				// u=2 -> [0, 1] (CSR e=3,4)
				// u=3 -> [1] (CSR e=5)
				// CSC (unsorted source order for target 1: [3, 0, 2, 0]):
				// v=0 <- [2] (k=0)
				// v=1 <- [3, 0, 2, 0] (k=1,2,3,4)
				// v=2 <- [0] (k=5)
				MemorySegment csrOff = allocInts(arena, 0, 3, 3, 5, 6);
				MemorySegment csrCol = allocInts(arena, 1, 1, 2, 0, 1, 1);
				MemorySegment cscOff = allocInts(arena, 0, 1, 5, 6);
				MemorySegment cscCol = allocInts(arena, 2, 3, 0, 2, 0, 0);

				RelationSnapshot rel = new RelationSnapshot(arena, 4, 6, csrOff, csrCol, cscOff, cscCol);
				rel.setTargetNodeCount(3);

				int[] map = rel.getOrBuildCscToCsrEdgeMap();
				assertThat(map).hasSize(6);
				// Exact bijection:
				// k=0 (v=0, u=2) -> e=3
				// k=1 (v=1, u=3) -> e=5
				// k=2 (v=1, u=0) -> e=0 (first parallel edge (0,1))
				// k=3 (v=1, u=2) -> e=4
				// k=4 (v=1, u=0) -> e=1 (second parallel edge (0,1))
				// k=5 (v=2, u=0) -> e=2
				assertThat(map).containsExactly(3, 5, 0, 4, 1, 2);

				// Verify cached array reference identity on second call
				assertThat(rel.getOrBuildCscToCsrEdgeMap()).isSameAs(map);

				// Verify round-trip (u, v) identity between CSR and CSC for every edge slot
				for (int v = 0; v < 3; v++) {
					int cscStart = (int) rel.readEdgeIndex(cscOff, v);
					int cscEnd = (int) rel.readEdgeIndex(cscOff, v + 1);
					for (int k = cscStart; k < cscEnd; k++) {
						int u = rel.readSrcNodeId(cscCol, k);
						int e = map[k];
						assertThat(e).isBetween(0, 5);
						assertThat(rel.readNodeId(csrCol, e)).isEqualTo(v);
						long uStart = rel.readEdgeIndex(csrOff, u);
						long uEnd = rel.readEdgeIndex(csrOff, u + 1);
						assertThat((long) e).isGreaterThanOrEqualTo(uStart).isLessThan(uEnd);
					}
				}
			}
		}

		@Test
		@DisplayName("getOrBuildCscToCsrEdgeMap handles 16-bit widths and out-of-range targets gracefully")
		void testCscToCsrMap16BitAndOutOfRangeTarget() {
			try (Arena arena = Arena.ofConfined()) {
				// 2 src nodes, 2 tgt nodes, 3 edges (one target=5 is >= cscN=2)
				MemorySegment csrOff = allocShorts(arena, 0, 2, 3);
				MemorySegment csrCol = allocShorts(arena, 1, 5, 0);
				MemorySegment cscOff = allocShorts(arena, 0, 1, 2);
				MemorySegment cscCol = allocShorts(arena, 1, 0);

				RelationSnapshot rel = new RelationSnapshot(arena, 2, 3, csrOff, csrCol, cscOff, cscCol, List.of(),
						List.of(), (byte) 2, (byte) 2, (byte) 2);
				rel.setTargetNodeCount(2);

				int[] map = rel.getOrBuildCscToCsrEdgeMap();
				assertThat(map).containsExactly(2, 0, -1);
			}
		}

		@Test
		@DisplayName("getOrBuildCscToCsrEdgeMap works for FlatForward relations with sentinels and unsorted CSC")
		void testCscToCsrMapFlatForward() {
			try (Arena arena = Arena.ofConfined()) {
				// 4 src nodes, 3 tgt nodes, 3 active edges (u=1 is sentinel -1):
				// u=0 -> v=2 (rank 0)
				// u=1 -> -1 (unbound)
				// u=2 -> v=0 (rank 1)
				// u=3 -> v=2 (rank 2)
				// CSC: v=0 <- [2], v=1 <- [], v=2 <- [3, 0] (unsorted)
				MemorySegment csrCol = allocInts(arena, 2, -1, 0, 2);
				MemorySegment cscOff = allocInts(arena, 0, 1, 1, 3);
				MemorySegment cscCol = allocInts(arena, 2, 3, 0);

				RelationSnapshot rel = new RelationSnapshot(arena, 4, 3, MemorySegment.NULL, csrCol, cscOff, cscCol);
				rel.setTargetNodeCount(3);
				assertThat(rel.isFlatForward()).isTrue();

				int[] fwdMap = rel.getOrBuildFlatForwardEdgeMap();
				assertThat(fwdMap).containsExactly(0, -1, 1, 2);
				assertThat(rel.getOrBuildFlatForwardEdgeMap()).isSameAs(fwdMap);

				int[] cscMap = rel.getOrBuildCscToCsrEdgeMap();
				// k=0 (v=0, u=2) -> e=1; k=1 (v=2, u=3) -> e=2; k=2 (v=2, u=0) -> e=0
				assertThat(cscMap).containsExactly(1, 2, 0);
			}
		}

		@Test
		@DisplayName("getOrBuildCscToCsrEdgeMap handles empty, missing CSC, truncated CSC, and missing CSR")
		void testCscToCsrMapGuardPaths() {
			try (Arena arena = Arena.ofConfined()) {
				MemorySegment csrOff = allocInts(arena, 0, 1, 1);
				MemorySegment csrCol = allocInts(arena, 0);
				MemorySegment cscOff = allocInts(arena, 0, 1);
				MemorySegment cscCol = allocInts(arena, 0);

				// edgeCount == 0
				RelationSnapshot emptyEdges = new RelationSnapshot(arena, 2, 0, allocInts(arena, 0, 0, 0),
						MemorySegment.NULL, cscOff, MemorySegment.NULL);
				assertThat(emptyEdges.getOrBuildCscToCsrEdgeMap()).isEmpty();

				// Missing CSC segments
				RelationSnapshot noCsc = new RelationSnapshot(arena, 2, 1, csrOff, csrCol, MemorySegment.NULL,
						MemorySegment.NULL);
				assertThat(noCsc.getOrBuildCscToCsrEdgeMap()).isEmpty();

				// CSC offsets present, CSC column targets NULL
				RelationSnapshot nullCscCol = new RelationSnapshot(arena, 2, 1, csrOff, csrCol, cscOff,
						MemorySegment.NULL);
				assertThat(nullCscCol.getOrBuildCscToCsrEdgeMap()).isEmpty();

				// Zero-byte CSC offsets segment
				RelationSnapshot zeroCscOff = new RelationSnapshot(arena, 2, 1, csrOff, csrCol, arena.allocate(0),
						cscCol);
				assertThat(zeroCscOff.getOrBuildCscToCsrEdgeMap()).isEmpty();

				// Truncated CSC offsets (only 1 int, so getCscNodeCount() == 0)
				RelationSnapshot truncCscOff = new RelationSnapshot(arena, 2, 1, csrOff, csrCol, allocInts(arena, 0),
						cscCol);
				assertThat(truncCscOff.getOrBuildCscToCsrEdgeMap()).isEmpty();

				// Truncated CSR offsets (only 2 ints for nodeCount=2, needs 3) -> map filled
				// with -1
				RelationSnapshot truncCsrOff = new RelationSnapshot(arena, 2, 1, allocInts(arena, 0, 1), csrCol, cscOff,
						cscCol);
				assertThat(truncCsrOff.getOrBuildCscToCsrEdgeMap()).containsExactly(-1);

				// Truncated cscColumnTargetsSegment (maxCscSlots < edgeCount)
				RelationSnapshot truncCscCol = new RelationSnapshot(arena, 2, 2, allocInts(arena, 0, 1, 2),
						allocInts(arena, 0, 0), allocInts(arena, 0, 2), allocInts(arena, 0));
				assertThat(truncCscCol.getOrBuildCscToCsrEdgeMap()).containsExactly(0, -1);

				// Truncated FlatForward columnTargetsSegment (maxFwdSlots < nodeCount)
				RelationSnapshot truncFlatFwd = new RelationSnapshot(arena, 3, 1, MemorySegment.NULL,
						allocInts(arena, 0), allocInts(arena, 0, 1), allocInts(arena, 0));
				assertThat(truncFlatFwd.getOrBuildCscToCsrEdgeMap()).containsExactly(0);

				// CSR row with endL > maxFwdSlots is skipped while earlier valid row maps
				RelationSnapshot badCsrSpan = new RelationSnapshot(arena, 2, 2, allocInts(arena, 0, 1, 9),
						allocInts(arena, 0, 0), allocInts(arena, 0, 2), allocInts(arena, 0, 1));
				assertThat(badCsrSpan.getOrBuildCscToCsrEdgeMap()).containsExactly(0, -1);
			}
		}

		@Test
		@DisplayName("findCsrEdgeIndex covers CSR hits, misses, empty degree, boundaries, and FlatForward")
		void testFindCsrEdgeIndex() {
			try (Arena arena = Arena.ofConfined()) {
				// u=0 -> [10, 20, 30] (e=0,1,2), u=1 -> [], u=2 -> [40] (e=3)
				MemorySegment csrOff = allocInts(arena, 0, 3, 3, 4);
				MemorySegment csrCol = allocInts(arena, 10, 20, 30, 40);
				RelationSnapshot rel = new RelationSnapshot(arena, 3, 4, csrOff, csrCol);

				// Hits: first, middle, last, last node
				assertThat(rel.findCsrEdgeIndex(0, 10)).isEqualTo(0);
				assertThat(rel.findCsrEdgeIndex(0, 20)).isEqualTo(1);
				assertThat(rel.findCsrEdgeIndex(0, 30)).isEqualTo(2);
				assertThat(rel.findCsrEdgeIndex(2, 40)).isEqualTo(3);

				// Misses and empty degree
				assertThat(rel.findCsrEdgeIndex(0, 99)).isEqualTo(-1);
				assertThat(rel.findCsrEdgeIndex(1, 10)).isEqualTo(-1);
				assertThat(rel.findCsrEdgeIndex(2, 10)).isEqualTo(-1);

				// Out-of-bounds srcU
				assertThat(rel.findCsrEdgeIndex(-1, 10)).isEqualTo(-1);
				assertThat(rel.findCsrEdgeIndex(3, 40)).isEqualTo(-1);

				// Truncated csrCol (end > columnTargetsSegment.byteSize() / tgtW)
				RelationSnapshot truncCol = new RelationSnapshot(arena, 3, 4, csrOff, allocInts(arena, 10, 20));
				assertThat(truncCol.findCsrEdgeIndex(0, 10)).isEqualTo(-1);

				// Truncated csrOff
				RelationSnapshot truncOff = new RelationSnapshot(arena, 3, 4, allocInts(arena, 0, 1), csrCol);
				assertThat(truncOff.findCsrEdgeIndex(1, 10)).isEqualTo(-1);

				// FlatForward (edgeCount == nodeCount -> e == u)
				MemorySegment flatCols = allocInts(arena, 5, -1, 7);
				RelationSnapshot flatRel = new RelationSnapshot(arena, 3, 3, MemorySegment.NULL, flatCols);
				assertThat(flatRel.findCsrEdgeIndex(0, 5)).isEqualTo(0);
				assertThat(flatRel.findCsrEdgeIndex(0, 6)).isEqualTo(-1);
				assertThat(flatRel.findCsrEdgeIndex(1, -1)).isEqualTo(-1); // sentinel -> e=-1
				assertThat(flatRel.findCsrEdgeIndex(2, 7)).isEqualTo(2);
				assertThat(flatRel.findCsrEdgeIndex(-1, 5)).isEqualTo(-1);
				assertThat(flatRel.findCsrEdgeIndex(3, 7)).isEqualTo(-1);
			}
		}

		@Test
		@DisplayName("getTargetAt covers CSR, FlatForward, Virtual union, boundaries, and truncated segments")
		void testGetTargetAt() {
			try (Arena arena = Arena.ofConfined()) {
				// Standard CSR: u=0 -> [10, 20], u=1 -> [], u=2 -> [30]
				MemorySegment csrOff = allocInts(arena, 0, 2, 2, 3);
				MemorySegment csrCol = allocInts(arena, 10, 20, 30);
				RelationSnapshot rel = new RelationSnapshot(arena, 3, 3, csrOff, csrCol);

				assertThat(rel.getTargetAt(0, 0)).isEqualTo(10);
				assertThat(rel.getTargetAt(0, 1)).isEqualTo(20);
				assertThat(rel.getTargetAt(0, 2)).isEqualTo(-1); // pos == end
				assertThat(rel.getTargetAt(0, -1)).isEqualTo(-1);
				assertThat(rel.getTargetAt(1, 0)).isEqualTo(-1); // empty degree
				assertThat(rel.getTargetAt(2, 0)).isEqualTo(30);
				assertThat(rel.getTargetAt(2, 1)).isEqualTo(-1);
				assertThat(rel.getTargetAt(-1, 0)).isEqualTo(-1);
				assertThat(rel.getTargetAt(3, 0)).isEqualTo(-1);

				// Truncated csrOff & csrCol
				RelationSnapshot truncOff = new RelationSnapshot(arena, 3, 3, allocInts(arena, 0, 2), csrCol);
				assertThat(truncOff.getTargetAt(1, 0)).isEqualTo(-1);
				RelationSnapshot truncCol = new RelationSnapshot(arena, 3, 3, csrOff, allocInts(arena, 10));
				assertThat(truncCol.getTargetAt(0, 0)).isEqualTo(10);
				assertThat(truncCol.getTargetAt(0, 1)).isEqualTo(-1); // pos >= colBytes/tgtW

				// FlatForward
				RelationSnapshot flatRel = new RelationSnapshot(arena, 3, 2, MemorySegment.NULL,
						allocInts(arena, 9, -1, 4));
				assertThat(flatRel.getTargetAt(0, 0)).isEqualTo(9);
				assertThat(flatRel.getTargetAt(0, 1)).isEqualTo(-1);
				assertThat(flatRel.getTargetAt(1, 0)).isEqualTo(-1);
				assertThat(flatRel.getTargetAt(2, 0)).isEqualTo(4);

				// Virtual relation combining two children (+ null entry)
				RelationSnapshot childA = new RelationSnapshot(arena, 3, 2, allocInts(arena, 0, 2, 2, 2),
						allocInts(arena, 100, 101));
				RelationSnapshot childB = new RelationSnapshot(arena, 3, 1, allocInts(arena, 0, 1, 1, 1),
						allocInts(arena, 200));
				RelationSnapshot virtualRel = new RelationSnapshot(arena, 3, 0, MemorySegment.NULL, MemorySegment.NULL);
				virtualRel.setCatalogMetadata(99, 0, 0, (byte) 0, 0x04L, new int[]{1, 2});
				virtualRel.setComponentRelations(new RelationSnapshot[]{childA, null, childB});
				assertThat(virtualRel.isVirtual()).isTrue();
				assertThat(virtualRel.getTargetAt(0, 0)).isEqualTo(100);
				assertThat(virtualRel.getTargetAt(0, 1)).isEqualTo(101);
				assertThat(virtualRel.getTargetAt(0, 2)).isEqualTo(200);
				assertThat(virtualRel.getTargetAt(0, 3)).isEqualTo(-1);
				assertThat(virtualRel.getTargetAt(1, 0)).isEqualTo(-1);
			}
		}

		@Test
		@DisplayName("getInTargets and copyInTargetsSimd cover CSC 32-bit/16-bit, FlatReverse, Virtual, and bounds")
		void testGetInTargetsAndCopyInTargetsSimd() {
			try (Arena arena = Arena.ofConfined()) {
				// 32-bit CSC: v=0 <- [1, 3], v=1 <- [], v=2 <- [0]
				MemorySegment cscOff = allocInts(arena, 0, 2, 2, 3);
				MemorySegment cscCol = allocInts(arena, 1, 3, 0);
				RelationSnapshot rel32 = new RelationSnapshot(arena, 4, 3, allocInts(arena, 0, 1, 2, 2, 3),
						allocInts(arena, 2, 0, 0), cscOff, cscCol);
				rel32.setTargetNodeCount(3);

				assertThat(rel32.getInTargets(0)).containsExactly(1, 3);
				assertThat(rel32.getInTargets(1)).isEmpty();
				assertThat(rel32.getInTargets(2)).containsExactly(0);
				assertThat(rel32.getInTargets(-1)).isEmpty();
				assertThat(rel32.getInTargets(3)).isEmpty();

				OffHeapBitSet bs = new OffHeapBitSet(arena, 8);
				rel32.copyInTargetsSimd(0, bs);
				assertThat(bs.get(1)).isTrue();
				assertThat(bs.get(3)).isTrue();
				assertThat(bs.get(0)).isFalse();
				assertThat(bs.get(2)).isFalse();
				// Boundary & null bitset no-ops
				rel32.copyInTargetsSimd(-1, bs);
				rel32.copyInTargetsSimd(3, bs);
				rel32.copyInTargetsSimd(0, null);
				rel32.copyInTargetsSimd(1, bs); // empty in-degree

				// 16-bit srcNodeIdWidth CSC (exercises non-4-byte loop in getInTargets)
				RelationSnapshot rel16 = new RelationSnapshot(arena, 4, 3, allocShorts(arena, 0, 1, 2, 2, 3),
						allocShorts(arena, 2, 0, 0), allocShorts(arena, 0, 2, 2, 3), allocShorts(arena, 1, 3, 0),
						List.of(), List.of(), (byte) 2, (byte) 2, (byte) 2);
				rel16.setTargetNodeCount(3);
				assertThat(rel16.getInTargets(0)).containsExactly(1, 3);
				assertThat(rel16.getInTargets(2)).containsExactly(0);

				// FlatReverse (cscRowOffsets == NULL, cscCol has [2, -1, 0])
				RelationSnapshot flatRev = new RelationSnapshot(arena, 4, 2, MemorySegment.NULL, MemorySegment.NULL,
						MemorySegment.NULL, allocInts(arena, 2, -1, 0));
				assertThat(flatRev.isFlatReverse()).isTrue();
				assertThat(flatRev.getInTargets(0)).containsExactly(2);
				assertThat(flatRev.getInTargets(1)).isEmpty(); // sentinel -1
				assertThat(flatRev.getInTargets(2)).containsExactly(0);
				assertThat(flatRev.getInTargets(3)).isEmpty();

				// FlatReverse where targetNodeCount > cscCol slots (exercises byteSize guard)
				RelationSnapshot flatRevShort = new RelationSnapshot(arena, 4, 1, MemorySegment.NULL,
						MemorySegment.NULL, MemorySegment.NULL, allocInts(arena, 2));
				flatRevShort.setTargetNodeCount(3);
				assertThat(flatRevShort.getInTargets(0)).containsExactly(2);
				assertThat(flatRevShort.getInTargets(1)).isEmpty();
				OffHeapBitSet flatShortBs = new OffHeapBitSet(arena, 8);
				flatRevShort.copyInTargetsSimd(1, flatShortBs);
				assertThat(flatShortBs.get(2)).isFalse();

				OffHeapBitSet flatBs = new OffHeapBitSet(arena, 8);
				flatRev.copyInTargetsSimd(0, flatBs);
				flatRev.copyInTargetsSimd(1, flatBs); // sentinel ignored
				flatRev.copyInTargetsSimd(2, flatBs);
				assertThat(flatBs.get(2)).isTrue();
				assertThat(flatBs.get(0)).isTrue();
				assertThat(flatBs.get(1)).isFalse();

				// Truncated CSC segments & NULL CSC
				RelationSnapshot truncCsc = new RelationSnapshot(arena, 4, 3, MemorySegment.NULL, MemorySegment.NULL,
						allocInts(arena, 0, 5, 5), allocInts(arena, 1));
				assertThat(truncCsc.getInTargets(0)).isEmpty();
				assertThat(truncCsc.getInTargets(1)).isEmpty();
				OffHeapBitSet truncBs = new OffHeapBitSet(arena, 8);
				truncCsc.copyInTargetsSimd(0, truncBs);
				truncCsc.copyInTargetsSimd(1, truncBs);
				assertThat(truncBs.get(1)).isFalse();

				RelationSnapshot noCscRel = new RelationSnapshot(arena, 4, 0, allocInts(arena, 0, 0, 0, 0, 0),
						MemorySegment.NULL);
				assertThat(noCscRel.getInTargets(0)).isEmpty();
				noCscRel.copyInTargetsSimd(0, truncBs);

				// Virtual relation combining two CSC children (+ null entry)
				RelationSnapshot child1 = new RelationSnapshot(arena, 4, 1, MemorySegment.NULL, MemorySegment.NULL,
						allocInts(arena, 0, 1, 1), allocInts(arena, 2));
				child1.setTargetNodeCount(2);
				RelationSnapshot child2 = new RelationSnapshot(arena, 4, 1, MemorySegment.NULL, MemorySegment.NULL,
						allocInts(arena, 0, 1, 1), allocInts(arena, 3));
				child2.setTargetNodeCount(2);
				RelationSnapshot virt = new RelationSnapshot(arena, 4, 0, MemorySegment.NULL, MemorySegment.NULL);
				virt.setTargetNodeCount(2);
				virt.setCatalogMetadata(7, 0, 0, (byte) 0, 0x04L, new int[]{1, 2});
				virt.setComponentRelations(new RelationSnapshot[]{child1, null, child2});

				assertThat(virt.getInTargets(0)).containsExactly(2, 3);
				assertThat(virt.getInTargets(1)).isEmpty();
				OffHeapBitSet virtBs = new OffHeapBitSet(arena, 8);
				virt.copyInTargetsSimd(0, virtBs);
				assertThat(virtBs.get(2)).isTrue();
				assertThat(virtBs.get(3)).isTrue();
				assertThat(virtBs.get(0)).isFalse();
			}
		}
	}

	// =========================================================================
	// 2. BinarySnapshotLoader.LoadedDomain.resolveKey & resolveDenseId
	// =========================================================================

	@Nested
	@DisplayName("LoadedDomain.resolveKey and resolveDenseId")
	class LoadedDomainResolveKeyTests {

		private BinarySnapshotLoader.LoadedDomain singleKeyDomain(byte typeCode, int dimension, long nodeCount,
				MemorySegment dataSeg, MemorySegment validitySeg, MemorySegment offsetsSeg) {
			BinarySnapshotLoader.LoadedAttribute attr = new BinarySnapshotLoader.LoadedAttribute("id", typeCode,
					dimension, 0, validitySeg != null ? validitySeg.byteSize() : 0, 0,
					dataSeg != null ? dataSeg.byteSize() : 0, 0, offsetsSeg != null ? offsetsSeg.byteSize() : 0);
			return new BinarySnapshotLoader.LoadedDomain(0, "Entity", (byte) (typeCode & 0x7F), (byte) 4, nodeCount, 0,
					List.of(attr), List.of(dataSeg != null ? dataSeg : MemorySegment.NULL),
					List.of(validitySeg != null ? validitySeg : MemorySegment.NULL),
					List.of(offsetsSeg != null ? offsetsSeg : MemorySegment.NULL));
		}

		@Test
		@DisplayName("resolveKey handles VAR_STRING (0x0B & 0x09), UTF-8, empty string, corrupt offsets, and bounds")
		void testVarStringKeys() {
			try (Arena arena = Arena.ofConfined()) {
				// Keys: 0="alpha", 1="", 2="café"
				byte[] s0 = "alpha".getBytes(StandardCharsets.UTF_8);
				byte[] s2 = "café".getBytes(StandardCharsets.UTF_8);
				byte[] combined = new byte[s0.length + s2.length];
				System.arraycopy(s0, 0, combined, 0, s0.length);
				System.arraycopy(s2, 0, combined, s0.length, s2.length);

				MemorySegment dataSeg = allocBytes(arena, combined);
				MemorySegment offsSeg = allocInts(arena, 0, s0.length, s0.length, combined.length);

				// Type 0x0B (VAR_STRING)
				BinarySnapshotLoader.LoadedDomain dom0B = singleKeyDomain((byte) 0x0B, 1, 3L, dataSeg,
						MemorySegment.NULL, offsSeg);
				assertThat(dom0B.resolveKey(0)).isEqualTo("alpha");
				assertThat(dom0B.resolveKey(1)).isEqualTo("");
				assertThat(dom0B.resolveKey(2)).isEqualTo("café");
				// Out-of-bounds denseId
				assertThat(dom0B.resolveKey(-1)).isNull();
				assertThat(dom0B.resolveKey(3)).isNull();
				assertThat(dom0B.resolveKey((long) Integer.MAX_VALUE + 1L)).isNull();

				// Reverse lookup resolveDenseId (hit, miss, null, cached)
				assertThat(dom0B.resolveDenseId("alpha")).isEqualTo(0L);
				assertThat(dom0B.resolveDenseId("")).isEqualTo(1L);
				assertThat(dom0B.resolveDenseId("café")).isEqualTo(2L);
				assertThat(dom0B.resolveDenseId("missing")).isEqualTo(-1L);
				assertThat(dom0B.resolveDenseId(null)).isEqualTo(-1L);

				// Type 0x09 with offsets (also VAR_STRING)
				BinarySnapshotLoader.LoadedDomain dom09 = singleKeyDomain((byte) 0x09, 1, 3L, dataSeg,
						MemorySegment.NULL, offsSeg);
				assertThat(dom09.resolveKey(0)).isEqualTo("alpha");
				assertThat(dom09.resolveKey(2)).isEqualTo("café");

				// Corrupt offsets: end < start
				MemorySegment badOrderOffs = allocInts(arena, 5, 2, 2, 5);
				BinarySnapshotLoader.LoadedDomain badOrderDom = singleKeyDomain((byte) 0x0B, 1, 3L, dataSeg,
						MemorySegment.NULL, badOrderOffs);
				assertThatThrownBy(() -> badOrderDom.resolveKey(0)).isInstanceOf(IllegalArgumentException.class)
						.hasMessageContaining("Corrupt VAR_STRING key offsets");

				// Exact offsets boundary: 8 bytes -> denseId=0 uses VAR_STRING, denseId=1 falls
				// back to INT32
				MemorySegment exactOffs = allocInts(arena, 0, 4);
				MemorySegment eightBytes = allocInts(arena, 0x64636261, 777); // "abcd" in LE, then 777
				BinarySnapshotLoader.LoadedDomain boundaryOffsDom = singleKeyDomain((byte) 0x0B, 1, 2L, eightBytes,
						MemorySegment.NULL, exactOffs);
				assertThat(boundaryOffsDom.resolveKey(0)).isEqualTo("abcd");
				assertThat(boundaryOffsDom.resolveKey(1)).isEqualTo("777");

				// Corrupt offsets: end > dataSeg.byteSize()
				MemorySegment overflowOffs = allocInts(arena, 0, combined.length + 1);
				BinarySnapshotLoader.LoadedDomain overflowDom = singleKeyDomain((byte) 0x0B, 1, 1L, dataSeg,
						MemorySegment.NULL, overflowOffs);
				assertThatThrownBy(() -> overflowDom.resolveKey(0)).isInstanceOf(IllegalArgumentException.class)
						.hasMessageContaining("Corrupt VAR_STRING key offsets");
			}
		}

		@Test
		@DisplayName("resolveKey handles nullable key validity bitmaps across byte boundaries")
		void testNullableKeyValidity() {
			try (Arena arena = Arena.ofConfined()) {
				// 10 int32 keys: values 100..109; valid bits: 0, 7, 9 -> byte0 = 0b10000001
				// (0x81), byte1 = 0b00000010 (0x02)
				int[] vals = {100, 101, 102, 103, 104, 105, 106, 107, 108, 109};
				MemorySegment dataSeg = allocInts(arena, vals);
				MemorySegment valSeg = allocBytes(arena, (byte) 0x81, (byte) 0x02);

				BinarySnapshotLoader.LoadedDomain dom = singleKeyDomain((byte) (0x03 | 0x80), 1, 10L, dataSeg, valSeg,
						MemorySegment.NULL);

				assertThat(dom.resolveKey(0)).isEqualTo("100");
				assertThat(dom.resolveKey(1)).isNull();
				assertThat(dom.resolveKey(7)).isEqualTo("107");
				assertThat(dom.resolveKey(8)).isNull();
				assertThat(dom.resolveKey(9)).isEqualTo("109");

				// Reverse lookup skips null keys
				assertThat(dom.resolveDenseId("100")).isEqualTo(0L);
				assertThat(dom.resolveDenseId("101")).isEqualTo(-1L);
				assertThat(dom.resolveDenseId("109")).isEqualTo(9L);
			}
		}

		@Test
		@DisplayName("resolveKey covers all integer/unsigned/UUID/fallback type codes and truncated buffers")
		void testNumericAndUuidKeyTypes() {
			try (Arena arena = Arena.ofConfined()) {
				// INT64 (0x04), TS64 (0x08), 0x09 without offsets, 0x0C with byteSize ==
				// nodeCount * 8
				MemorySegment i64Seg = allocLongs(arena, Long.MIN_VALUE, 0L, 42L);
				for (byte tc : new byte[]{0x04, 0x08, 0x09, 0x0C}) {
					BinarySnapshotLoader.LoadedDomain dom = singleKeyDomain(tc, 1, 3L, i64Seg, MemorySegment.NULL,
							MemorySegment.NULL);
					assertThat(dom.resolveKey(0)).isEqualTo(String.valueOf(Long.MIN_VALUE));
					assertThat(dom.resolveKey(1)).isEqualTo("0");
					assertThat(dom.resolveKey(2)).isEqualTo("42");
				}
				// Truncated INT64
				BinarySnapshotLoader.LoadedDomain truncI64 = singleKeyDomain((byte) 0x04, 1, 3L, allocLongs(arena, 1L),
						MemorySegment.NULL, MemorySegment.NULL);
				assertThat(truncI64.resolveKey(0)).isEqualTo("1");
				assertThat(truncI64.resolveKey(1)).isNull();

				// UINT64 (0x14)
				MemorySegment u64Seg = allocLongs(arena, -1L, 7L);
				BinarySnapshotLoader.LoadedDomain u64Dom = singleKeyDomain((byte) 0x14, 1, 2L, u64Seg,
						MemorySegment.NULL, MemorySegment.NULL);
				assertThat(u64Dom.resolveKey(0)).isEqualTo("18446744073709551615");
				assertThat(u64Dom.resolveKey(1)).isEqualTo("7");
				BinarySnapshotLoader.LoadedDomain truncU64 = singleKeyDomain((byte) 0x14, 1, 2L, allocLongs(arena, 1L),
						MemorySegment.NULL, MemorySegment.NULL);
				assertThat(truncU64.resolveKey(1)).isNull();

				// INT32 (0x03) and 0x0B without offsets
				MemorySegment i32Seg = allocInts(arena, Integer.MIN_VALUE, 123);
				for (byte tc : new byte[]{0x03, 0x0B}) {
					BinarySnapshotLoader.LoadedDomain dom = singleKeyDomain(tc, 1, 2L, i32Seg, MemorySegment.NULL,
							MemorySegment.NULL);
					assertThat(dom.resolveKey(0)).isEqualTo(String.valueOf(Integer.MIN_VALUE));
					assertThat(dom.resolveKey(1)).isEqualTo("123");
				}
				BinarySnapshotLoader.LoadedDomain truncI32 = singleKeyDomain((byte) 0x03, 1, 2L, allocInts(arena, 5),
						MemorySegment.NULL, MemorySegment.NULL);
				assertThat(truncI32.resolveKey(1)).isNull();

				// UINT32 (0x13)
				BinarySnapshotLoader.LoadedDomain u32Dom = singleKeyDomain((byte) 0x13, 1, 2L, allocInts(arena, -1, 9),
						MemorySegment.NULL, MemorySegment.NULL);
				assertThat(u32Dom.resolveKey(0)).isEqualTo("4294967295");
				assertThat(u32Dom.resolveKey(1)).isEqualTo("9");
				BinarySnapshotLoader.LoadedDomain truncU32 = singleKeyDomain((byte) 0x13, 1, 2L, allocInts(arena, 1),
						MemorySegment.NULL, MemorySegment.NULL);
				assertThat(truncU32.resolveKey(1)).isNull();

				// INT16 (0x02)
				BinarySnapshotLoader.LoadedDomain i16Dom = singleKeyDomain((byte) 0x02, 1, 2L,
						allocShorts(arena, Short.MIN_VALUE, 321), MemorySegment.NULL, MemorySegment.NULL);
				assertThat(i16Dom.resolveKey(0)).isEqualTo(String.valueOf(Short.MIN_VALUE));
				assertThat(i16Dom.resolveKey(1)).isEqualTo("321");
				BinarySnapshotLoader.LoadedDomain truncI16 = singleKeyDomain((byte) 0x02, 1, 2L, allocShorts(arena, 1),
						MemorySegment.NULL, MemorySegment.NULL);
				assertThat(truncI16.resolveKey(1)).isNull();

				// UINT16 (0x12)
				BinarySnapshotLoader.LoadedDomain u16Dom = singleKeyDomain((byte) 0x12, 1, 2L,
						allocShorts(arena, 0xFFFF, 12), MemorySegment.NULL, MemorySegment.NULL);
				assertThat(u16Dom.resolveKey(0)).isEqualTo("65535");
				assertThat(u16Dom.resolveKey(1)).isEqualTo("12");
				BinarySnapshotLoader.LoadedDomain truncU16 = singleKeyDomain((byte) 0x12, 1, 2L, allocShorts(arena, 1),
						MemorySegment.NULL, MemorySegment.NULL);
				assertThat(truncU16.resolveKey(1)).isNull();

				// INT8 (0x01)
				BinarySnapshotLoader.LoadedDomain i8Dom = singleKeyDomain((byte) 0x01, 1, 2L,
						allocBytes(arena, Byte.MIN_VALUE, (byte) 42), MemorySegment.NULL, MemorySegment.NULL);
				assertThat(i8Dom.resolveKey(0)).isEqualTo(String.valueOf(Byte.MIN_VALUE));
				assertThat(i8Dom.resolveKey(1)).isEqualTo("42");
				BinarySnapshotLoader.LoadedDomain truncI8 = singleKeyDomain((byte) 0x01, 1, 2L,
						allocBytes(arena, (byte) 1), MemorySegment.NULL, MemorySegment.NULL);
				assertThat(truncI8.resolveKey(1)).isNull();

				// UINT8 (0x11)
				BinarySnapshotLoader.LoadedDomain u8Dom = singleKeyDomain((byte) 0x11, 1, 2L,
						allocBytes(arena, (byte) 0xFF, (byte) 5), MemorySegment.NULL, MemorySegment.NULL);
				assertThat(u8Dom.resolveKey(0)).isEqualTo("255");
				assertThat(u8Dom.resolveKey(1)).isEqualTo("5");
				BinarySnapshotLoader.LoadedDomain truncU8 = singleKeyDomain((byte) 0x11, 1, 2L,
						allocBytes(arena, (byte) 1), MemorySegment.NULL, MemorySegment.NULL);
				assertThat(truncU8.resolveKey(1)).isNull();

				// UUID128 (0x0C with 16B per node, and 0x0A with dimension=16)
				UUID u0 = UUID.fromString("12345678-9abc-def0-1234-56789abcdef0");
				UUID u1 = UUID.fromString("fedcba98-7654-3210-fedc-ba9876543210");
				MemorySegment uuidSeg = arena.allocate(32L, 8);
				uuidSeg.set(BE_LONG, 0L, u0.getMostSignificantBits());
				uuidSeg.set(BE_LONG, 8L, u0.getLeastSignificantBits());
				uuidSeg.set(BE_LONG, 16L, u1.getMostSignificantBits());
				uuidSeg.set(BE_LONG, 24L, u1.getLeastSignificantBits());

				BinarySnapshotLoader.LoadedDomain uuidDom0C = singleKeyDomain((byte) 0x0C, 1, 2L, uuidSeg,
						MemorySegment.NULL, MemorySegment.NULL);
				assertThat(uuidDom0C.resolveKey(0)).isEqualTo(u0.toString());
				assertThat(uuidDom0C.resolveKey(1)).isEqualTo(u1.toString());

				BinarySnapshotLoader.LoadedDomain uuidDom0A = singleKeyDomain((byte) 0x0A, 16, 2L, uuidSeg,
						MemorySegment.NULL, MemorySegment.NULL);
				assertThat(uuidDom0A.resolveKey(0)).isEqualTo(u0.toString());
				assertThat(uuidDom0A.resolveKey(1)).isEqualTo(u1.toString());

				// 0x0A with dimension != 16 returns null
				BinarySnapshotLoader.LoadedDomain badDim0A = singleKeyDomain((byte) 0x0A, 8, 2L, uuidSeg,
						MemorySegment.NULL, MemorySegment.NULL);
				assertThat(badDim0A.resolveKey(0)).isNull();

				// Truncated UUID segment
				BinarySnapshotLoader.LoadedDomain truncUuid = singleKeyDomain((byte) 0x0A, 16, 2L,
						uuidSeg.asSlice(0, 16), MemorySegment.NULL, MemorySegment.NULL);
				assertThat(truncUuid.resolveKey(0)).isEqualTo(u0.toString());
				assertThat(truncUuid.resolveKey(1)).isNull();

				// Unknown typeCode returns null
				BinarySnapshotLoader.LoadedDomain unknownDom = singleKeyDomain((byte) 0x7E, 1, 1L, i64Seg,
						MemorySegment.NULL, MemorySegment.NULL);
				assertThat(unknownDom.resolveKey(0)).isNull();
			}
		}

		@Test
		@DisplayName("resolveKey and resolveDenseId guard missing keyAttrIndex, NULL data segment, and invalid nodeCount")
		void testResolveKeyGuardPaths() {
			BinarySnapshotLoader.LoadedDomain noKeyAttr = new BinarySnapshotLoader.LoadedDomain(0, "Empty", (byte) 0x03,
					5L);
			assertThat(noKeyAttr.resolveKey(0)).isNull();
			assertThat(noKeyAttr.resolveDenseId("0")).isEqualTo(-1L);

			BinarySnapshotLoader.LoadedAttribute attr = new BinarySnapshotLoader.LoadedAttribute("id", (byte) 0x03, 1,
					0, 0, 0, 0, 0, 0);
			BinarySnapshotLoader.LoadedDomain negKeyIdx = new BinarySnapshotLoader.LoadedDomain(0, "Neg", (byte) 0x03,
					(byte) 4, 2L, -1, List.of(attr), List.of(MemorySegment.NULL), List.of(MemorySegment.NULL),
					List.of(MemorySegment.NULL));
			assertThat(negKeyIdx.resolveKey(0)).isNull();
			assertThat(negKeyIdx.resolveDenseId("0")).isEqualTo(-1L);

			BinarySnapshotLoader.LoadedDomain nullData = new BinarySnapshotLoader.LoadedDomain(0, "NullData",
					(byte) 0x03, (byte) 4, 2L, 0, List.of(attr), List.of(MemorySegment.NULL),
					List.of(MemorySegment.NULL), List.of(MemorySegment.NULL));
			assertThat(nullData.resolveKey(0)).isNull();

			BinarySnapshotLoader.LoadedDomain badCount = new BinarySnapshotLoader.LoadedDomain(0, "BadCount",
					(byte) 0x03, (byte) 4, -1L, 0, List.of(attr), List.of(MemorySegment.NULL),
					List.of(MemorySegment.NULL), List.of(MemorySegment.NULL));
			assertThatThrownBy(() -> badCount.resolveDenseId("1")).isInstanceOf(IllegalArgumentException.class)
					.hasMessageContaining("Invalid domain nodeCount");
		}
	}

	// =========================================================================
	// 3. GraphSnapshot.readDomainDecimal64Internal (via
	// getDomainAttributeDecimal64)
	// =========================================================================

	@Nested
	@DisplayName("GraphSnapshot.getDomainAttributeDecimal64 / readDomainDecimal64Internal")
	class GraphSnapshotDecimal64Tests {

		private static final byte TYPE_DECIMAL64 = (byte) 0x15;
		private static final byte TYPE_DECIMAL64_NULLABLE = (byte) (0x15 | 0x80);

		@Test
		@DisplayName("Reads positive, negative, zero, and nullable DECIMAL64 values across validity byte boundaries")
		void testReadDecimal64ValidAndNullable() {
			try (Arena arena = Arena.ofConfined()) {
				// 10 nodes
				long[] nonNullVals = {12345L, -99999L, 0L, 1L, -1L, 500L, 600L, 700L, 800L, 9999999999L};
				MemorySegment nonNullSeg = allocLongs(arena, nonNullVals);

				// Nullable: valid bits 0, 7, 9 -> byte0=0x81, byte1=0x02
				MemorySegment nullableSeg = allocLongs(arena, 10050L, 111L, 222L, 333L, 444L, 555L, 666L, -250L, 888L,
						0L);
				MemorySegment validitySeg = allocBytes(arena, (byte) 0x81, (byte) 0x02);

				MemorySegment int64Seg = allocLongs(arena, 1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L, 9L, 10L);

				BinarySnapshotLoader.LoadedAttribute balAttr = new BinarySnapshotLoader.LoadedAttribute("balance",
						TYPE_DECIMAL64, 1, 10, 2, 0, 0, 0, nonNullSeg.byteSize(), 0, 0);
				BinarySnapshotLoader.LoadedAttribute amtAttr = new BinarySnapshotLoader.LoadedAttribute("amount",
						TYPE_DECIMAL64_NULLABLE, 1, 12, 4, 0, validitySeg.byteSize(), 0, nullableSeg.byteSize(), 0, 0);
				BinarySnapshotLoader.LoadedAttribute intAttr = new BinarySnapshotLoader.LoadedAttribute("count",
						(byte) 0x04, 1, 0, 0, 0, 0, 0, int64Seg.byteSize(), 0, 0);
				BinarySnapshotLoader.LoadedAttribute missingValAttr = new BinarySnapshotLoader.LoadedAttribute("no_val",
						TYPE_DECIMAL64_NULLABLE, 1, 10, 2, 0, 0, 0, nullableSeg.byteSize(), 0, 0);
				BinarySnapshotLoader.LoadedAttribute truncValAttr = new BinarySnapshotLoader.LoadedAttribute(
						"short_val", TYPE_DECIMAL64_NULLABLE, 1, 10, 2, 0, 1, 0, nullableSeg.byteSize(), 0, 0);
				BinarySnapshotLoader.LoadedAttribute missingDataAttr = new BinarySnapshotLoader.LoadedAttribute(
						"no_data", TYPE_DECIMAL64, 1, 10, 2, 0, 0, 0, 0, 0, 0);
				BinarySnapshotLoader.LoadedAttribute truncDataAttr = new BinarySnapshotLoader.LoadedAttribute(
						"short_data", TYPE_DECIMAL64, 1, 10, 2, 0, 0, 0, 8, 0, 0);

				BinarySnapshotLoader.LoadedDomain accountDom = new BinarySnapshotLoader.LoadedDomain(0, "Account",
						(byte) 0x03, (byte) 4, 10L, 0xFFFF,
						List.of(balAttr, amtAttr, intAttr, missingValAttr, truncValAttr, missingDataAttr,
								truncDataAttr),
						List.of(nonNullSeg, nullableSeg, int64Seg, nullableSeg, nullableSeg, MemorySegment.NULL,
								allocLongs(arena, 42L)),
						List.of(MemorySegment.NULL, validitySeg, MemorySegment.NULL, MemorySegment.NULL,
								allocBytes(arena, (byte) 0xFF), MemorySegment.NULL, MemorySegment.NULL),
						List.of(MemorySegment.NULL, MemorySegment.NULL, MemorySegment.NULL, MemorySegment.NULL,
								MemorySegment.NULL, MemorySegment.NULL, MemorySegment.NULL));

				GraphSnapshot snap = new GraphSnapshot(arena, Map.of(), Map.of(), Map.of(),
						Map.of("Account", accountDom));

				// Non-nullable: positive, negative, zero, boundary last node
				Decimal64 d0 = snap.getDomainAttributeDecimal64("Account", "balance", 0L);
				assertThat(d0).isEqualTo(new Decimal64(12345L, 10, 2));
				assertThat(snap.getDomainAttributeDecimal64("Account", "balance", 1L))
						.isEqualTo(new Decimal64(-99999L, 10, 2));
				assertThat(snap.getDomainAttributeDecimal64("Account", "balance", 2L))
						.isEqualTo(new Decimal64(0L, 10, 2));
				assertThat(snap.getDomainAttributeDecimal64("Account", "balance", 9L))
						.isEqualTo(new Decimal64(9999999999L, 10, 2));

				// Exact precision/scale overload & invalid expected precision/scale validation
				assertThat(snap.getDomainAttributeDecimal64("Account", "balance", 0L, 10, 2))
						.isEqualTo(new Decimal64(12345L, 10, 2));
				assertThatThrownBy(() -> snap.getDomainAttributeDecimal64("Account", "balance", 0L, 0, 0))
						.isInstanceOf(IllegalArgumentException.class);
				assertThatThrownBy(() -> snap.getDomainAttributeDecimal64("Account", "balance", 0L, 11, 2))
						.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("expected DECIMAL(11, 2)");
				assertThatThrownBy(() -> snap.getDomainAttributeDecimal64("Account", "balance", 0L, 10, 3))
						.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("expected DECIMAL(10, 3)");

				// Nullable across byte boundaries
				assertThat(snap.getDomainAttributeDecimal64("Account", "amount", 0L, 12, 4))
						.isEqualTo(new Decimal64(10050L, 12, 4));
				assertThat(snap.getDomainAttributeDecimal64("Account", "amount", 1L)).isNull();
				assertThat(snap.getDomainAttributeDecimal64("Account", "amount", 7L))
						.isEqualTo(new Decimal64(-250L, 12, 4));
				assertThat(snap.getDomainAttributeDecimal64("Account", "amount", 8L)).isNull();
				assertThat(snap.getDomainAttributeDecimal64("Account", "amount", 9L))
						.isEqualTo(new Decimal64(0L, 12, 4));

				// Guard checks: null args, missing domain/attr, bounds, wrong typeCode
				assertThatThrownBy(() -> snap.getDomainAttributeDecimal64(null, "balance", 0L))
						.isInstanceOf(NullPointerException.class);
				assertThatThrownBy(() -> snap.getDomainAttributeDecimal64("Account", null, 0L))
						.isInstanceOf(NullPointerException.class);
				assertThatThrownBy(() -> snap.getDomainAttributeDecimal64("Unknown", "balance", 0L))
						.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Domain not found");
				assertThatThrownBy(() -> snap.getDomainAttributeDecimal64("Account", "balance", -1L))
						.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("out of bounds");
				assertThatThrownBy(() -> snap.getDomainAttributeDecimal64("Account", "balance", 10L))
						.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("out of bounds");
				assertThatThrownBy(() -> snap.getDomainAttributeDecimal64("Account", "missing_attr", 0L))
						.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("not found");
				assertThatThrownBy(() -> snap.getDomainAttributeDecimal64("Account", "count", 0L))
						.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("is not DECIMAL64");

				// Missing / truncated validity segment on nullable DECIMAL64
				assertThatThrownBy(() -> snap.getDomainAttributeDecimal64("Account", "no_val", 0L))
						.isInstanceOf(IllegalStateException.class).hasMessageContaining("Validity bitmap unavailable");
				assertThatThrownBy(() -> snap.getDomainAttributeDecimal64("Account", "short_val", 8L))
						.isInstanceOf(IllegalStateException.class).hasMessageContaining("Validity bitmap unavailable");

				// Missing / truncated data segment on DECIMAL64
				assertThatThrownBy(() -> snap.getDomainAttributeDecimal64("Account", "no_data", 0L))
						.isInstanceOf(IllegalStateException.class)
						.hasMessageContaining("Attribute segment unavailable");
				assertThat(snap.getDomainAttributeDecimal64("Account", "short_data", 0L))
						.isEqualTo(new Decimal64(42L, 10, 2));
				assertThatThrownBy(() -> snap.getDomainAttributeDecimal64("Account", "short_data", 1L))
						.isInstanceOf(IllegalStateException.class)
						.hasMessageContaining("Attribute segment unavailable");
			}
		}
	}
}
