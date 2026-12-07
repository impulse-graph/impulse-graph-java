package org.impulsegraph.compiler.e2e;

import org.impulsegraph.api.ImpulseGraphSnapshot;
import org.impulsegraph.api.bitset.ImpulseBitSet;
import org.impulsegraph.api.memory.OffHeapArena;
import org.impulsegraph.api.memory.OffHeapSlice;
import org.impulsegraph.storage.csr.BinarySnapshotLoader;
import org.impulsegraph.storage.csr.GraphSnapshot;
import org.impulsegraph.storage.csr.RelationSnapshot;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;

import static org.junit.jupiter.api.Assertions.*;

@DisplayName("Kleisli Frontier Domain Traversal Tests")
public class DomainTraversalTest {

	@Test
	@DisplayName("Single Seed, Batch Seeds, Set Ops, Edge Predicates, and Scalar Reductions")
	public void testDomainFrontierTraversal() {
		try (OffHeapArena arena = OffHeapArena.ofShared()) {
			// Relation "knows":
			// node 0 -> [1 (w=10), 2 (w=30)]
			// node 1 -> [2 (w=20), 3 (w=40)]
			// node 2 -> [3 (w=50)]
			// node 3 -> []
			OffHeapSlice offsets = E2eTestHelper.allocateInts(arena, 0, 2, 4, 5, 5);
			OffHeapSlice targets = E2eTestHelper.allocateInts(arena, 1, 2, 2, 3, 3);
			// CSC: 0<-[], 1<-[0], 2<-[0,1], 3<-[1,2]
			OffHeapSlice cscOffsets = E2eTestHelper.allocateInts(arena, 0, 0, 1, 3, 5);
			OffHeapSlice cscSources = E2eTestHelper.allocateInts(arena, 0, 0, 1, 1, 2);
			OffHeapSlice cscEdgeIds = E2eTestHelper.allocateInts(arena, 0, 1, 2, 3, 4);

			OffHeapSlice weightSeg = arena.allocate(5L * 8L, 8L);
			long[] weights = {10L, 30L, 20L, 40L, 50L};
			for (int i = 0; i < weights.length; i++) {
				weightSeg.setLongAtIndexLE(i, weights[i]);
			}
			RelationSnapshot rel = new RelationSnapshot(arena, 4, 5, offsets, targets, cscOffsets, cscSources,
					new java.util.ArrayList<>(List.of(weightSeg)), List.of(), (byte) 4, (byte) 4, (byte) 4);
			rel.setCscEdgeIdsSegment(cscEdgeIds);
			rel.setAttributeNames(List.of("weight"));
			rel.setAttributeTypeCodes(List.of((byte) 4)); // INT64

			OffHeapSlice ageSeg = arena.allocate(4L * 8L, 8L);
			long[] ages = {20L, 30L, 40L, 50L};
			for (int i = 0; i < ages.length; i++) {
				ageSeg.setLongAtIndexLE(i, ages[i]);
			}
			BinarySnapshotLoader.LoadedAttribute ageAttr = new BinarySnapshotLoader.LoadedAttribute("age", (byte) 4, 1,
					0L, 0L, 0L, 4L * 8L, 0L, 0L);
			BinarySnapshotLoader.LoadedDomain userDom = new BinarySnapshotLoader.LoadedDomain(0, "User", (byte) 0,
					(byte) 4, 4L, 0xFFFF, List.of(ageAttr), List.of(ageSeg), List.of(OffHeapSlice.NULL),
					List.of(OffHeapSlice.NULL));

			ImpulseGraphSnapshot snap = new GraphSnapshot(arena, Map.of("knows", rel), Map.of(), Map.of(),
					Map.of("User", userDom));

			// 1. Single seed traversal: node 0 -> knows -> [1, 2]
			List<Long> targets0 = snap.domain("User").from(0).out("knows").toList();
			assertEquals(List.of(1L, 2L), targets0);

			// 2. Batch seeds traversal: nodes [0, 1] -> knows -> [1, 2, 3]
			List<Long> batchTargets = snap.domain("User").from(0, 1).out("knows").toList();
			assertEquals(List.of(1L, 2L, 3L), batchTargets);

			// 3. Zero-hop cardinality
			assertEquals(2, snap.domain("User").from(0, 1).count());

			// 4. All nodes frontier: [0, 1, 2, 3] -> knows -> [1, 2, 3]
			ImpulseBitSet allTargets = snap.domain("User").all().out("knows").toBitSet();
			assertTrue(allTargets.get(1));
			assertTrue(allTargets.get(2));
			assertTrue(allTargets.get(3));
			assertFalse(allTargets.get(0));

			// 5. MED-09: out(rel, edgePredicate) filters edges (NOT target node attributes)
			List<Long> heavyFrom0 = snap.domain("User").from(0).out("knows", "edge.weight > 15").toList();
			assertEquals(List.of(2L), heavyFrom0);

			// 6. MED-09: in(rel, edgePredicate) filters incoming edges via CSC + edge_ids
			List<Long> heavyInto2 = snap.domain("User").from(2).in("knows", "edge.weight > 25").toList();
			assertEquals(List.of(0L), heavyInto2);

			// 7. MED-09: union / intersect / difference bind branch frontier via
			// QueryParams
			List<Long> unionRes = snap.domain("User").from(0).out("knows").union(snap.domain("User").from(3)).toList();
			assertEquals(List.of(1L, 2L, 3L), unionRes);
			List<Long> interRes = snap.domain("User").from(0).out("knows")
					.intersect(snap.domain("User").from(1).out("knows")).toList();
			assertEquals(List.of(2L), interRes);
			List<Long> diffRes = snap.domain("User").from(0).out("knows")
					.difference(snap.domain("User").from(1).out("knows")).toList();
			assertEquals(List.of(1L), diffRes);

			// 8. Scalar reductions: sum / min / max over active frontier
			assertEquals(70.0, snap.domain("User").from(0).out("knows").sum("age"), 1e-6);
			assertEquals(OptionalDouble.of(30.0), snap.domain("User").from(0).out("knows").min("age"));
			assertEquals(OptionalDouble.of(40.0), snap.domain("User").from(0).out("knows").max("age"));
			assertEquals(OptionalDouble.empty(), snap.domain("User").from(3).out("knows").min("age"));
			assertEquals(0.0, snap.domain("User").from(3).out("knows").sum("age"), 1e-6);

			// 9. toImpAsm via SPI disassemble
			String asm = snap.domain("User").from(0).out("knows").toImpAsm();
			assertTrue(asm.contains("IMPULSE VM BYTECODE DISASSEMBLY"));
			assertTrue(asm.contains("OP_WALK"));
		}
	}
}
