package org.impulsegraph.vm.statement;

import org.impulsegraph.api.ImpulseGraphSnapshot;
import org.impulsegraph.api.bitset.ImpulseBitSet;
import org.impulsegraph.api.bitset.OffHeapBitSet;
import org.impulsegraph.api.memory.OffHeapArena;
import org.impulsegraph.api.statement.ImpulseStatement;
import org.impulsegraph.api.traversal.DomainView;
import org.impulsegraph.api.traversal.MultiLaneTraversal;
import org.impulsegraph.api.traversal.Reducer;
import org.impulsegraph.api.traversal.Traversal;
import org.impulsegraph.storage.csr.GraphSnapshot;
import org.impulsegraph.vm.MockImpulseGraphSnapshot;
import org.impulsegraph.vm.provider.DefaultImpulseEngineProvider;
import org.impulsegraph.vm.traversal.DefaultDomainView;
import org.impulsegraph.vm.traversal.DefaultTraversal;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("Statement, RowReader, DomainView, and Traversal Unit Tests (Compiler-Independent)")
public class StatementAndDomainViewUnitTest {

	@Test
	@DisplayName("BitSetRowReader correctly iterates over set bits and exposes column values")
	public void testBitSetRowReaderWithData() {
		try (OffHeapArena arena = OffHeapArena.ofShared()) {
			ImpulseBitSet bs = new OffHeapBitSet(arena, 100);
			bs.set(5);
			bs.set(12);
			bs.set(88);

			BitSetRowReader reader = new BitSetRowReader(bs, "User");
			assertThat(reader.getColumnCount()).isEqualTo(1);
			assertThat(reader.getColumnName(0)).isEqualTo("User_id");
			assertThat(reader.rowCount()).isEqualTo(3);
			assertThat(reader.rowCount()).isEqualTo(3);

			assertThat(reader.next()).isTrue();
			assertThat(reader.getNodeId(0)).isEqualTo(5L);
			assertThat(reader.getNodeId("User_id")).isEqualTo(5L);
			assertThat(reader.getLong(0)).isEqualTo(5L);
			assertThat(reader.getLong("User_id")).isEqualTo(5L);
			assertThat(reader.getDouble(0)).isEqualTo(5.0);
			assertThat(reader.getDouble("User_id")).isEqualTo(5.0);
			assertThat(reader.getString(0)).isEqualTo("5");
			assertThat(reader.getString("User_id")).isEqualTo("5");

			assertThat(reader.next()).isTrue();
			assertThat(reader.getNodeId(0)).isEqualTo(12L);

			assertThat(reader.next()).isTrue();
			assertThat(reader.getNodeId(0)).isEqualTo(88L);

			assertThat(reader.next()).isFalse();

			BitSetRowReader streamReader = new BitSetRowReader(bs, "User");
			List<Long> streamedIds = streamReader.stream().map(r -> r.getNodeId(0)).toList();
			assertThat(streamedIds).containsExactly(5L, 12L, 88L);
		}
	}

	@Test
	@DisplayName("BitSetRowReader handles null domainName and null bitset gracefully")
	public void testBitSetRowReaderDefaults() {
		try (OffHeapArena arena = OffHeapArena.ofShared()) {
			ImpulseBitSet bs = new OffHeapBitSet(arena, 10);
			bs.set(1);
			BitSetRowReader reader = new BitSetRowReader(bs, null);
			assertThat(reader.getColumnName(0)).isEqualTo("node_id");
			assertThat(reader.next()).isTrue();
			assertThat(reader.getNodeId(0)).isEqualTo(1L);
		}
		BitSetRowReader nullReader = new BitSetRowReader(null, "Test");
		assertThat(nullReader.next()).isFalse();
		assertThat(nullReader.rowCount()).isEqualTo(0L);
	}

	@Test
	@DisplayName("ImpulseStatementImpl validates constructor args, fluent bindings, and closed traps")
	public void testStatementValidationAndClosedTraps() {
		try (OffHeapArena arena = OffHeapArena.ofShared()) {
			ImpulseGraphSnapshot snap = new MockImpulseGraphSnapshot(Map.of());
			assertThatThrownBy(() -> new ImpulseStatementImpl(null, "FROM User"))
					.isInstanceOf(NullPointerException.class).hasMessageContaining("snapshot must not be null");
			assertThatThrownBy(() -> new ImpulseStatementImpl(snap, null)).isInstanceOf(NullPointerException.class)
					.hasMessageContaining("queryString must not be null");

			ImpulseStatementImpl stmt = new ImpulseStatementImpl(snap, "FROM User WHERE id = $id");
			ImpulseBitSet bs = new OffHeapBitSet(arena, 10);
			assertThat(stmt.bindNode("$id", 42L)).isSameAs(stmt);
			assertThat(stmt.bindNode(1, 42L)).isSameAs(stmt);
			assertThat(stmt.bindNodes("$nodes", new long[]{1L, 2L})).isSameAs(stmt);
			assertThat(stmt.bindNodes(2, new long[]{3L, 4L})).isSameAs(stmt);
			assertThat(stmt.bindBitset("$bitset", bs)).isSameAs(stmt);
			assertThat(stmt.bindLong("$num", 100L)).isSameAs(stmt);
			assertThat(stmt.bindDouble("$ratio", 3.14)).isSameAs(stmt);
			assertThat(stmt.bindString("$str", "hello")).isSameAs(stmt);
			assertThat(stmt.bindStrings("$strs", List.of("alpha", "beta"))).isSameAs(stmt);
			assertThat(stmt.clearBindings()).isSameAs(stmt);

			stmt.close();
			assertThatThrownBy(stmt::execute).isInstanceOf(IllegalStateException.class)
					.hasMessageContaining("Statement is already closed");
			assertThatThrownBy(stmt::executeBitSet).isInstanceOf(IllegalStateException.class)
					.hasMessageContaining("Statement is already closed");
			assertThatThrownBy(stmt::executeScalar).isInstanceOf(IllegalStateException.class)
					.hasMessageContaining("Statement is already closed");
			assertThatThrownBy(stmt::count).isInstanceOf(IllegalStateException.class)
					.hasMessageContaining("Statement is already closed");
		}
	}

	@Test
	@DisplayName("DefaultDomainView caches instances, validates constructor, and resolves keys")
	public void testDomainViewUnitOperations() {
		try (OffHeapArena arena = OffHeapArena.ofShared()) {
			ImpulseGraphSnapshot mockSnap = new MockImpulseGraphSnapshot(Map.of());
			DomainView dv1 = DefaultDomainView.getOrCreate(mockSnap, "User", 0, 100L);
			DomainView dv2 = DefaultDomainView.getOrCreate(mockSnap, "User", 0, 100L);
			assertThat(dv1).isSameAs(dv2);
			assertThat(DefaultDomainView.getOrCreate(mockSnap, null, 1, 50L).domainName()).isEqualTo("default");

			assertThatThrownBy(() -> new DefaultDomainView(null, "User", 1, 100L))
					.isInstanceOf(NullPointerException.class).hasMessageContaining("snapshot must not be null");

			DefaultDomainView dv = new DefaultDomainView(mockSnap, "User", 2, 250L);
			assertThat(dv.domainName()).isEqualTo("User");
			assertThat(dv.domainId()).isEqualTo(2);
			assertThat(dv.nodeCount()).isEqualTo(250L);
			assertThat(new DefaultDomainView(mockSnap, null, 0, 10L).domainName()).isEqualTo("node");
			assertThat(dv.all()).isNotNull();
			assertThat(dv.from(10L)).isNotNull();
			assertThat(dv.from(10L, 20L)).isNotNull();
			ImpulseBitSet bs = new OffHeapBitSet(arena, 100);
			bs.set(5);
			assertThat(dv.from(bs)).isNotNull();

			Map<String, String> metadata = Map.of("domain.User.key.super", "15", "domain.User.key.out_of_bounds",
					"9999", "domain.User.key.nan", "not_a_number", "domain.User.id.10", "custom_super_user");
			ImpulseGraphSnapshot metaSnap = new GraphSnapshot(arena, Map.of(), metadata);
			DefaultDomainView metaDv = new DefaultDomainView(metaSnap, "User", 0, 100L);
			assertThat(metaDv.toDenseId(null)).isEqualTo(-1L);
			assertThat(metaDv.toDenseId("super")).isEqualTo(15L);
			assertThat(metaDv.toDenseId("out_of_bounds")).isEqualTo(-1L);
			assertThat(metaDv.toDenseId("nan")).isEqualTo(-1L);
			assertThat(metaDv.toDenseId("42")).isEqualTo(42L);
			assertThat(metaDv.toDenseId("150")).isEqualTo(-1L);
			assertThat(metaDv.toDenseId("User_7")).isEqualTo(7L);
			assertThat(metaDv.toDenseId("User#8")).isEqualTo(8L);
			assertThat(metaDv.toDenseId("User_999")).isEqualTo(-1L);
			assertThat(metaDv.toDenseId("User_invalid")).isEqualTo(-1L);
			assertThat(metaDv.toDenseId("completely_random")).isEqualTo(-1L);
			assertThat(metaDv.toKey(10L)).isEqualTo("custom_super_user");
			assertThat(metaDv.toKey(20L)).isEqualTo("User_20");
		}
	}

	@Test
	@DisplayName("DefaultTraversal chaining, DefaultMultiLaneTraversal honest UnsupportedOperationException traps, and provider")
	public void testTraversalChainingMultiLaneTrapsAndProvider() {
		try (OffHeapArena arena = OffHeapArena.ofShared()) {
			ImpulseGraphSnapshot snap = new MockImpulseGraphSnapshot(Map.of());
			assertThatThrownBy(() -> new DefaultTraversal<>(null, "User", 0L)).isInstanceOf(NullPointerException.class)
					.hasMessageContaining("snapshot must not be null");

			DefaultTraversal<ImpulseBitSet> trav = new DefaultTraversal<>(snap, "User", 0L);
			assertThat(trav.filter("age > 18")).isSameAs(trav);
			assertThat(trav.project("state.x = 1.0")).isSameAs(trav);
			assertThat(trav.out("knows")).isSameAs(trav);
			assertThat(trav.out("knows", Reducer.OR)).isSameAs(trav);
			assertThat(trav.outWithState("knows", "state.w = 1.0")).isSameAs(trav);
			assertThat(trav.in("knows")).isSameAs(trav);
			assertThat(trav.in("knows", Reducer.OR)).isSameAs(trav);
			assertThat(trav.withParam("key", "val")).isSameAs(trav);
			assertThat(trav.repeatUntilStable(t -> t.out("knows"))).isSameAs(trav);
			assertThat(trav.repeat(2, t -> t.out("knows"))).isSameAs(trav);

			DefaultDomainView dv = new DefaultDomainView(snap, "User", 0, 10L);
			MultiLaneTraversal mlt = dv.multiLane().fromSeeds(0L, 1L);
			assertThatThrownBy(() -> mlt.toSteinerSubgraph(2)).isInstanceOf(UnsupportedOperationException.class);
			assertThatThrownBy(() -> mlt.filter("age > 10")).isInstanceOf(UnsupportedOperationException.class);
			assertThatThrownBy(() -> mlt.outWhere("knows", "edge.w > 1"))
					.isInstanceOf(UnsupportedOperationException.class);
			assertThatThrownBy(() -> mlt.inWhere("knows", "edge.w > 1"))
					.isInstanceOf(UnsupportedOperationException.class);

			DefaultImpulseEngineProvider provider = new DefaultImpulseEngineProvider();
			DomainView createdDv = provider.createDomainView(snap, "Account", 1, 500L);
			assertThat(createdDv).isInstanceOf(DefaultDomainView.class);
			assertThat(createdDv.domainName()).isEqualTo("Account");
			assertThat(createdDv.nodeCount()).isEqualTo(500L);
			ImpulseStatement stmt = provider.createStatement(snap, "FROM Account");
			assertThat(stmt).isInstanceOf(ImpulseStatementImpl.class);
			assertThatThrownBy(() -> provider.loadSnapshot(Path.of("/nonexistent/snapshot.imps"), arena))
					.isInstanceOf(java.io.UncheckedIOException.class);
		}
	}

	@Test
	@DisplayName("DefaultDomainView toDenseId and toKey round-trip across valid IDs 0..500")
	void testDomainViewRoundTrip() {
		ImpulseGraphSnapshot snap = new MockImpulseGraphSnapshot(Map.of());
		DefaultDomainView dv = new DefaultDomainView(snap, "User", 0, 1000L);
		for (int id = 0; id <= 500; id++) {
			assertThat(dv.toDenseId(String.valueOf(id))).isEqualTo((long) id);
			assertThat(dv.toKey(id)).isEqualTo("User_" + id);
		}
	}
}
