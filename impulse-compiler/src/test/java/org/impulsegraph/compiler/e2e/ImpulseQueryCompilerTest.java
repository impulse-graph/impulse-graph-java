package org.impulsegraph.compiler.e2e;

import org.impulsegraph.api.ArgType;
import org.impulsegraph.api.ImpulseGraphQuery;
import org.impulsegraph.api.ImpulseGraphSnapshot;
import org.impulsegraph.api.ReturnType;
import org.impulsegraph.api.bitset.ImpulseBitSet;
import org.impulsegraph.api.context.GraphContext;
import org.impulsegraph.api.context.QueryLanguage;
import org.impulsegraph.api.context.QueryParams;
import org.impulsegraph.api.memory.OffHeapArena;
import org.impulsegraph.api.memory.OffHeapSlice;
import org.impulsegraph.storage.csr.RelationSnapshot;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

public class ImpulseQueryCompilerTest {

	@Test
	public void testAstTreeExportAndDisassemblyFormat() {
		ImpulseGraphQuery<ImpulseBitSet> query = ImpulseGraphQuery.<ImpulseBitSet>builder()
				.input("USER", ArgType.SINGLE_NODE).walkEdge("userToGroup").walkEdge("groupToRole")
				.collect(ReturnType.ROARING_BITSET);

		String astExport = query.exportAst();
		assertNotNull(astExport);
		assertTrue(astExport.contains("userToGroup"));
		assertTrue(astExport.contains("groupToRole"));

		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			RelationSnapshot r1 = new RelationSnapshot(arena, 2, 1, new int[]{0, 1, 1}, new int[]{1});
			RelationSnapshot r2 = new RelationSnapshot(arena, 2, 1, new int[]{0, 0, 1}, new int[]{0});
			ImpulseGraphSnapshot graph = E2eTestHelper.snapshotWithDomain(arena, "USER", 2L,
					Map.of("userToGroup", r1, "groupToRole", r2));

			String disassembly = query.disassemble(graph);
			assertNotNull(disassembly);
			assertTrue(disassembly.contains("IMPULSE VM BYTECODE DISASSEMBLY"));
			assertTrue(disassembly.contains("OP_WALK"));
			assertTrue(disassembly.contains("OP_COLLECT"));
			assertTrue(disassembly.contains("OP_HALT"));
		}
	}

	@Test
	public void testMultiHopQueryCompilationAndExecution() {
		try (OffHeapArena arena = OffHeapArena.ofShared()) {
			OffHeapSlice u2gOffsets = E2eTestHelper.allocateInts(arena, 0, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2);
			OffHeapSlice u2gTargets = E2eTestHelper.allocateInts(arena, 10, 11);
			RelationSnapshot relU2g = new RelationSnapshot(arena, 12, 2, u2gOffsets, u2gTargets);

			OffHeapSlice g2rOffsets = E2eTestHelper.allocateInts(arena, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1, 2, 2, 2);
			OffHeapSlice g2rTargets = E2eTestHelper.allocateInts(arena, 12, 13);
			RelationSnapshot relG2r = new RelationSnapshot(arena, 14, 2, g2rOffsets, g2rTargets);

			Map<String, RelationSnapshot> mapA = new LinkedHashMap<>();
			mapA.put("userToGroup", relU2g);
			mapA.put("groupToRole", relG2r);
			ImpulseGraphSnapshot snapshotA = E2eTestHelper.snapshotWithDomain(arena, "USER", 14L, mapA);

			ImpulseGraphQuery<ImpulseBitSet> query = ImpulseGraphQuery.<ImpulseBitSet>builder()
					.input("USER", ArgType.SINGLE_NODE).walkEdge("userToGroup").walkEdge("groupToRole")
					.collect(ReturnType.ROARING_BITSET);

			ImpulseBitSet result = query.execute(snapshotA, 0);
			assertNotNull(result, "Result MUST be a ImpulseBitSet");

			assertEquals(2, result.cardinality(), "Must reach 2 target roles");
			assertTrue(result.get(12), "Must reach Role 12");
			assertTrue(result.get(13), "Must reach Role 13");
		}
	}

	@Test
	public void testBlueGreenSnapshotRebindAndVerification() throws Exception {
		String scm = "(query (param $u (id \"USER\")) "
				+ "(let ((f0 (seed \"USER\" $u)) (f1 (walk :fwd \"userToGroup\" f0)) (f2 (walk :fwd \"groupToRole\" f1))) "
				+ "(collect :frontier-bitset \"result\" f2)))";
		try (OffHeapArena arena = OffHeapArena.ofShared()) {
			OffHeapSlice u2gOffsetsA = E2eTestHelper.allocateInts(arena, 0, 1, 1);
			OffHeapSlice u2gTargetsA = E2eTestHelper.allocateInts(arena, 5);
			RelationSnapshot relU2gA = new RelationSnapshot(arena, 2, 1, u2gOffsetsA, u2gTargetsA);

			int[] g2rOffArr = new int[52];
			for (int i = 6; i < g2rOffArr.length; i++) {
				g2rOffArr[i] = 1;
			}
			OffHeapSlice g2rOffsetsA = E2eTestHelper.allocateInts(arena, g2rOffArr);
			OffHeapSlice g2rTargetsA = E2eTestHelper.allocateInts(arena, 50);
			RelationSnapshot relG2rA = new RelationSnapshot(arena, 51, 1, g2rOffsetsA, g2rTargetsA);

			Map<String, RelationSnapshot> mapA = new LinkedHashMap<>();
			mapA.put("userToGroup", relU2gA);
			mapA.put("groupToRole", relG2rA);
			ImpulseGraphSnapshot snapshotA = E2eTestHelper.snapshotWithDomain(arena, "USER", 51L, mapA);

			// Snapshot B swaps relation order: groupToRole is rel 0, userToGroup is rel 1
			OffHeapSlice u2gOffsetsB = E2eTestHelper.allocateInts(arena, 0, 1, 1);
			OffHeapSlice u2gTargetsB = E2eTestHelper.allocateInts(arena, 5);
			RelationSnapshot relU2gB = new RelationSnapshot(arena, 2, 1, u2gOffsetsB, u2gTargetsB);

			OffHeapSlice g2rOffsetsB = E2eTestHelper.allocateInts(arena, g2rOffArr);
			OffHeapSlice g2rTargetsB = E2eTestHelper.allocateInts(arena, 50);
			RelationSnapshot relG2rB = new RelationSnapshot(arena, 51, 1, g2rOffsetsB, g2rTargetsB);

			Map<String, RelationSnapshot> mapB = new LinkedHashMap<>();
			mapB.put("groupToRole", relG2rB);
			mapB.put("userToGroup", relU2gB);
			ImpulseGraphSnapshot snapshotB = E2eTestHelper.snapshotWithDomain(arena, "USER", 51L, mapB);

			try (GraphContext ctx = GraphContext.of(snapshotA)) {
				ctx.pin(QueryLanguage.IMPSCHEME, scm);
				QueryParams params = QueryParams.builder().bindNode("u", 0L).build();

				ImpulseBitSet resA = ctx.impScheme(scm, params).toBitSet();
				assertTrue(resA.get(50), "Snapshot A must reach Role 50");

				ctx.swap(snapshotB, false);

				ImpulseBitSet resB = ctx.impScheme(scm, params).toBitSet();
				assertTrue(resB.get(50), "Snapshot B must reach Role 50 after swap re-binding");
			}
		}
	}

	@Test
	public void testBlueGreenVerificationFailureMissingRelation() {
		String scm = "(query (param $u (id \"USER\")) "
				+ "(let ((f0 (seed \"USER\" $u)) (f1 (walk :fwd \"userToGroup\" f0))) "
				+ "(collect :frontier-bitset \"result\" f1)))";
		try (OffHeapArena arena = OffHeapArena.ofShared()) {
			OffHeapSlice u2gOffsets = E2eTestHelper.allocateInts(arena, 0, 1);
			OffHeapSlice u2gTargets = E2eTestHelper.allocateInts(arena, 5);
			RelationSnapshot relU2g = new RelationSnapshot(arena, 1, 1, u2gOffsets, u2gTargets);
			ImpulseGraphSnapshot snapshotA = E2eTestHelper.snapshotWithDomain(arena, "USER", 6L,
					Map.of("userToGroup", relU2g));

			ImpulseGraphSnapshot snapshotB = E2eTestHelper.snapshotWithDomain(arena, "USER", 6L, Map.of());

			try (GraphContext ctx = GraphContext.of(snapshotA)) {
				ctx.pin(QueryLanguage.IMPSCHEME, scm);
				RuntimeException ex = assertThrows(RuntimeException.class, () -> ctx.swap(snapshotB, false));
				assertTrue(ex.getMessage().contains("userToGroup"));
			}
		}
	}

	@Test
	public void testRepeatLoopCompilation() {
		ImpulseGraphQuery<ImpulseBitSet> query = ImpulseGraphQuery.<ImpulseBitSet>builder()
				.input("USER", ArgType.SINGLE_NODE).repeat(b -> b.walkEdge("friend"), 3)
				.collect(ReturnType.ROARING_BITSET);

		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			RelationSnapshot rel = new RelationSnapshot(arena, 4, 3, new int[]{0, 1, 2, 3, 3}, new int[]{1, 2, 3});
			ImpulseGraphSnapshot graph = E2eTestHelper.snapshotWithDomain(arena, "USER", 4L, Map.of("friend", rel));

			String dis = query.disassemble(graph);
			assertTrue(dis.contains("OP_WALK"));
			assertTrue(dis.contains("OP_COLLECT"));
			assertTrue(dis.contains("OP_HALT"));
		}
	}

	@Test
	public void testRepeatUntilStableCompilation() {
		ImpulseGraphQuery<ImpulseBitSet> query = ImpulseGraphQuery.<ImpulseBitSet>builder()
				.input("USER", ArgType.SINGLE_NODE).repeatUntilStable(b -> b.walkEdge("parent"))
				.collect(ReturnType.ROARING_BITSET);

		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			RelationSnapshot rel = new RelationSnapshot(arena, 3, 2, new int[]{0, 1, 2, 2}, new int[]{1, 2});
			ImpulseGraphSnapshot graph = E2eTestHelper.snapshotWithDomain(arena, "USER", 3L, Map.of("parent", rel));

			String dis = query.disassemble(graph);
			assertTrue(dis.contains("OP_WALK"));
			assertTrue(dis.contains("OP_COLLECT"));
		}
	}

	@Test
	public void testRepeatLoopBoundedExecution() {
		try (OffHeapArena arena = OffHeapArena.ofShared()) {
			OffHeapSlice offsets = E2eTestHelper.allocateInts(arena, 0, 1, 2, 3, 4, 4);
			OffHeapSlice targets = E2eTestHelper.allocateInts(arena, 1, 2, 3, 4);
			RelationSnapshot relNext = new RelationSnapshot(arena, 5, 4, offsets, targets);
			ImpulseGraphSnapshot snapshot = E2eTestHelper.snapshotWithDomain(arena, "NODE", 5L,
					Map.of("next", relNext));

			ImpulseGraphQuery<ImpulseBitSet> query2Hop = ImpulseGraphQuery.<ImpulseBitSet>builder()
					.input("NODE", ArgType.SINGLE_NODE).repeat(2, b -> b.walkEdge("next"))
					.collect(ReturnType.ROARING_BITSET);
			ImpulseBitSet res2 = query2Hop.execute(snapshot, 0);
			assertEquals(1, res2.cardinality());
			assertTrue(res2.get(2), "2-hop repeat must reach node 2");

			ImpulseGraphQuery<ImpulseBitSet> query3Hop = ImpulseGraphQuery.<ImpulseBitSet>builder()
					.input("NODE", ArgType.SINGLE_NODE).repeat(3, b -> b.walkEdge("next"))
					.collect(ReturnType.ROARING_BITSET);
			ImpulseBitSet res3 = query3Hop.execute(snapshot, 0);
			assertEquals(1, res3.cardinality());
			assertTrue(res3.get(3), "3-hop repeat must reach node 3");
		}
	}

	@Test
	public void testRepeatUntilStableTransitiveClosureDag() {
		try (OffHeapArena arena = OffHeapArena.ofShared()) {
			OffHeapSlice offsets = E2eTestHelper.allocateInts(arena, 0, 1, 2, 3, 3);
			OffHeapSlice targets = E2eTestHelper.allocateInts(arena, 1, 2, 3);
			RelationSnapshot relNext = new RelationSnapshot(arena, 4, 3, offsets, targets);
			ImpulseGraphSnapshot snapshot = E2eTestHelper.snapshotWithDomain(arena, "NODE", 4L,
					Map.of("next", relNext));

			ImpulseGraphQuery<ImpulseBitSet> query = ImpulseGraphQuery.<ImpulseBitSet>builder()
					.input("NODE", ArgType.SINGLE_NODE).repeatUntilStable(b -> b.walkEdge("next"))
					.collect(ReturnType.ROARING_BITSET);

			ImpulseBitSet res = query.execute(snapshot, 0);
			assertEquals(4, res.cardinality(), "Transitive closure must reach all 4 nodes");
			assertTrue(res.get(0));
			assertTrue(res.get(1));
			assertTrue(res.get(2));
			assertTrue(res.get(3));
		}
	}

	@Test
	public void testRepeatUntilStableCyclicGraph() {
		try (OffHeapArena arena = OffHeapArena.ofShared()) {
			OffHeapSlice offsets = E2eTestHelper.allocateInts(arena, 0, 1, 2, 3);
			OffHeapSlice targets = E2eTestHelper.allocateInts(arena, 1, 2, 0);
			RelationSnapshot relNext = new RelationSnapshot(arena, 3, 3, offsets, targets);
			ImpulseGraphSnapshot snapshot = E2eTestHelper.snapshotWithDomain(arena, "NODE", 3L,
					Map.of("next", relNext));

			ImpulseGraphQuery<ImpulseBitSet> query = ImpulseGraphQuery.<ImpulseBitSet>builder()
					.input("NODE", ArgType.SINGLE_NODE).repeatUntilStable(b -> b.walkEdge("next"))
					.collect(ReturnType.ROARING_BITSET);

			ImpulseBitSet res = query.execute(snapshot, 0);
			assertEquals(3, res.cardinality(), "Must collect all 3 nodes in cycle");
			assertTrue(res.get(0));
			assertTrue(res.get(1));
			assertTrue(res.get(2));
		}
	}
}
