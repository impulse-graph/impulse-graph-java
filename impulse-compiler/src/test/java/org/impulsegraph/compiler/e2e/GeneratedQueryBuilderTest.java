package org.impulsegraph.compiler.e2e;

import org.impulsegraph.api.ArgType;
import org.impulsegraph.api.ImpulseGraphQuery;
import org.impulsegraph.api.ImpulseGraphSnapshot;
import org.impulsegraph.api.ImpulseQueryBuilder;
import org.impulsegraph.api.bitset.ImpulseBitSet;
import org.impulsegraph.api.memory.OffHeapArena;
import org.impulsegraph.api.memory.OffHeapSlice;
import org.impulsegraph.api.schema.GraphSchema;
import org.impulsegraph.api.schema.SchemaCodeGenerator;
import org.impulsegraph.api.schema.TypedQueryBuilder;
import org.impulsegraph.storage.csr.RelationSnapshot;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

public class GeneratedQueryBuilderTest {

	@Test
	public void testSchemaCodeGeneratorSourceOutput() {
		GraphSchema.EntityDef user = new GraphSchema.EntityDef("User", Map.of("fuelSurcharge", "DOUBLE"));
		GraphSchema.EntityDef group = new GraphSchema.EntityDef("Group", Map.of());
		GraphSchema.RelationDef userToGroup = new GraphSchema.RelationDef("userToGroup", "User", "Group");

		GraphSchema schema = new GraphSchema(List.of(user, group), List.of(userToGroup));
		SchemaCodeGenerator generator = new SchemaCodeGenerator("org.impulsegraph.generated");

		Map<String, String> classes = generator.generateClasses(schema);

		assertTrue(classes.containsKey("UserQueryBuilder"));
		assertTrue(classes.containsKey("GroupQueryBuilder"));

		String userCode = classes.get("UserQueryBuilder");
		assertTrue(userCode.contains("public GroupQueryBuilder<R> walkUserToGroup()"));
		assertTrue(userCode.contains("public UserQueryBuilder<R> filterFuelSurcharge(String op, double val)"));
	}

	public static class MockUserQueryBuilder<R> extends TypedQueryBuilder<Object, R> {
		public MockUserQueryBuilder(ImpulseQueryBuilder<R> builder) {
			super(builder);
		}

		public static MockUserQueryBuilder<Object> from(Object input) {
			ImpulseQueryBuilder<Object> b = new ImpulseQueryBuilder<>();
			b.input("User", ArgType.SINGLE_NODE);
			return new MockUserQueryBuilder<>(b);
		}

		public MockGroupQueryBuilder<R> walkUserToGroup() {
			this.builder.walkEdge("userToGroup");
			return new MockGroupQueryBuilder<>(this.builder);
		}
	}

	public static class MockGroupQueryBuilder<R> extends TypedQueryBuilder<Object, R> {
		public MockGroupQueryBuilder(ImpulseQueryBuilder<R> builder) {
			super(builder);
		}

		public ImpulseGraphQuery<ImpulseBitSet> walkGroupToRole() {
			this.builder.walkEdge("groupToRole");
			return this.collectRoaringBitset();
		}
	}

	@Test
	public void testStronglyTypedGeneratedQueryExecution() {
		try (OffHeapArena arena = OffHeapArena.ofShared()) {
			OffHeapSlice u2gOffsets = E2eTestHelper.allocateInts(arena, 0, 1, 1);
			OffHeapSlice u2gTargets = E2eTestHelper.allocateInts(arena, 10);
			RelationSnapshot u2g = new RelationSnapshot(arena, 2, 1, u2gOffsets, u2gTargets);

			OffHeapSlice g2rOffsets = E2eTestHelper.allocateInts(arena, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1, 1);
			OffHeapSlice g2rTargets = E2eTestHelper.allocateInts(arena, 5);
			RelationSnapshot g2r = new RelationSnapshot(arena, 12, 1, g2rOffsets, g2rTargets);

			ImpulseGraphSnapshot graph = E2eTestHelper.snapshotWithDomain(arena, "User", 12L,
					Map.of("userToGroup", u2g, "groupToRole", g2r));

			ImpulseGraphQuery<ImpulseBitSet> query = MockUserQueryBuilder.from(0).walkUserToGroup().walkGroupToRole();

			ImpulseBitSet roleIds = query.execute(graph, 0);
			assertNotNull(roleIds);
			assertTrue(roleIds.get(5), "Strongly-typed query MUST reach Role ID 5 via impulse-vm execution engine");

			String astTree = query.exportAst();
			assertTrue(astTree.contains("userToGroup"));
			assertTrue(astTree.contains("groupToRole"));
		}
	}
}
