package org.impulsegraph.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.impulsegraph.api.bitset.ImpulseBitSet;
import org.impulsegraph.api.bitset.OffHeapBitSet;
import org.impulsegraph.api.context.QueryParams;
import org.impulsegraph.api.memory.OffHeapArena;
import org.impulsegraph.api.memory.OffHeapSlice;
import org.impulsegraph.api.meta.DomainMeta;
import org.impulsegraph.api.schema.GraphSchema;
import org.impulsegraph.api.schema.SchemaCodeGenerator;
import org.impulsegraph.api.stats.AttributeStatistics;
import org.impulsegraph.api.stats.GraphStatistics;
import org.impulsegraph.api.stats.RelationStatistics;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("Wave 8.1 API Immutability & Hardening Test Suite")
class Wave8ApiHardeningTest {

	@Test
	@DisplayName("HIGH-42: Decimal64.POW10 is private and Decimal64.pow10 validates [0, 18]")
	void testDecimal64Pow10EncapsulationAndBounds() throws Exception {
		Field pow10Field = Decimal64.class.getDeclaredField("POW10");
		assertThat(Modifier.isPrivate(pow10Field.getModifiers())).isTrue();
		assertThat(Modifier.isPublic(pow10Field.getModifiers())).isFalse();

		long expected = 1L;
		for (int scale = 0; scale <= 18; scale++) {
			assertThat(Decimal64.pow10(scale)).isEqualTo(expected);
			if (scale < 18) {
				expected *= 10L;
			}
		}

		assertThatThrownBy(() -> Decimal64.pow10(-1)).isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("[0, 18]");
		assertThatThrownBy(() -> Decimal64.pow10(19)).isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("[0, 18]");
		assertThatThrownBy(() -> Decimal64.pow10(Integer.MIN_VALUE)).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> Decimal64.pow10(Integer.MAX_VALUE)).isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	@DisplayName("HIGH-42: QueryParams.BoundValue defensively copies mutable arrays/bitsets and uses deep equality")
	void testQueryParamsBoundValueImmutabilityAndDeepEquality() {
		boolean[] bools = {true, false};
		int[] ints = {1, 2, 3};
		long[] longs = {10L, 20L};
		float[] floats = {1.5f, 2.5f};
		double[] doubles = {3.25, 4.75};
		Decimal64[] decimals = {Decimal64.parse("12.34", 10, 2), Decimal64.parse("56.78", 10, 2)};
		String[] strings = {"alpha", "beta"};
		OffHeapBitSet bitSet = OffHeapBitSet.heapBacked(64);
		bitSet.set(3);
		bitSet.set(17);

		QueryParams.BoundValue bvBool = new QueryParams.BoundValue(QueryParams.Kind.BOOL_VECTOR, bools, "VEC<BOOL>");
		QueryParams.BoundValue bvInt = new QueryParams.BoundValue(QueryParams.Kind.INT_VECTOR, ints, "VEC<I64>");
		QueryParams.BoundValue bvLong = new QueryParams.BoundValue(QueryParams.Kind.LONG_VECTOR, longs, "VEC<I64>");
		QueryParams.BoundValue bvFloat = new QueryParams.BoundValue(QueryParams.Kind.FLOAT_VECTOR, floats, "VEC<F64>");
		QueryParams.BoundValue bvDouble = new QueryParams.BoundValue(QueryParams.Kind.DOUBLE_VECTOR, doubles,
				"VEC<F64>");
		QueryParams.BoundValue bvDec = new QueryParams.BoundValue(QueryParams.Kind.DECIMAL64_VECTOR, decimals,
				"VEC<DECIMAL(10, 2)>");
		QueryParams.BoundValue bvStr = new QueryParams.BoundValue(QueryParams.Kind.STRING_VECTOR, strings, "VEC<STR>");
		QueryParams.BoundValue bvBs = new QueryParams.BoundValue(QueryParams.Kind.BITSET, bitSet, "FRONTIER");

		// Mutate caller-owned inputs after construction
		bools[0] = false;
		ints[0] = 999;
		longs[0] = 999L;
		floats[0] = -1.0f;
		doubles[0] = -1.0;
		decimals[0] = Decimal64.parse("0.00", 10, 2);
		strings[0] = "corrupted";
		bitSet.clear(3);
		bitSet.set(50);

		// Stored state must be unaffected
		boolean[] outBools = (boolean[]) bvBool.value();
		int[] outInts = (int[]) bvInt.value();
		long[] outLongs = (long[]) bvLong.value();
		float[] outFloats = (float[]) bvFloat.value();
		double[] outDoubles = (double[]) bvDouble.value();
		Decimal64[] outDecs = (Decimal64[]) bvDec.value();
		String[] outStrs = (String[]) bvStr.value();
		ImpulseBitSet outBs = (ImpulseBitSet) bvBs.value();

		assertThat(outBools).containsExactly(true, false);
		assertThat(outInts).containsExactly(1, 2, 3);
		assertThat(outLongs).containsExactly(10L, 20L);
		assertThat(outFloats).containsExactly(1.5f, 2.5f);
		assertThat(outDoubles).containsExactly(3.25, 4.75);
		assertThat(outDecs).containsExactly(Decimal64.parse("12.34", 10, 2), Decimal64.parse("56.78", 10, 2));
		assertThat(outStrs).containsExactly("alpha", "beta");
		assertThat(outBs.get(3)).isTrue();
		assertThat(outBs.get(17)).isTrue();
		assertThat(outBs.get(50)).isFalse();

		// Mutate values returned by value() getter
		outBools[1] = true;
		outInts[1] = -7;
		outLongs[1] = -7L;
		outFloats[1] = 0.0f;
		outDoubles[1] = 0.0;
		outDecs[1] = Decimal64.parse("0.00", 10, 2);
		outStrs[1] = "mutated";
		outBs.clear(17);

		// Subsequent reads must still reflect original immutable snapshot
		assertThat((boolean[]) bvBool.value()).containsExactly(true, false);
		assertThat((int[]) bvInt.value()).containsExactly(1, 2, 3);
		assertThat((long[]) bvLong.value()).containsExactly(10L, 20L);
		assertThat((float[]) bvFloat.value()).containsExactly(1.5f, 2.5f);
		assertThat((double[]) bvDouble.value()).containsExactly(3.25, 4.75);
		assertThat((Decimal64[]) bvDec.value()).containsExactly(Decimal64.parse("12.34", 10, 2),
				Decimal64.parse("56.78", 10, 2));
		assertThat((String[]) bvStr.value()).containsExactly("alpha", "beta");
		assertThat(((ImpulseBitSet) bvBs.value()).get(17)).isTrue();

		// Deep equals & hashCode for arrays and bitsets
		QueryParams.BoundValue bvIntEq = new QueryParams.BoundValue(QueryParams.Kind.INT_VECTOR, new int[]{1, 2, 3},
				"VEC<I64>");
		QueryParams.BoundValue bvIntDiff = new QueryParams.BoundValue(QueryParams.Kind.INT_VECTOR, new int[]{1, 2, 4},
				"VEC<I64>");
		assertThat(bvInt).isEqualTo(bvIntEq);
		assertThat(bvInt.hashCode()).isEqualTo(bvIntEq.hashCode());
		assertThat(bvInt).isNotEqualTo(bvIntDiff);

		QueryParams.BoundValue bvStrEq = new QueryParams.BoundValue(QueryParams.Kind.STRING_VECTOR,
				new String[]{"alpha", "beta"}, "VEC<STR>");
		assertThat(bvStr).isEqualTo(bvStrEq);
		assertThat(bvStr.hashCode()).isEqualTo(bvStrEq.hashCode());

		OffHeapBitSet bsEq = OffHeapBitSet.heapBacked(128);
		bsEq.set(3);
		bsEq.set(17);
		QueryParams.BoundValue bvBsEq = new QueryParams.BoundValue(QueryParams.Kind.BITSET, bsEq, "FRONTIER");
		assertThat(bvBs).isEqualTo(bvBsEq);
		assertThat(bvBs.hashCode()).isEqualTo(bvBsEq.hashCode());
	}

	@Test
	@DisplayName("HIGH-42: QueryParams.Builder.bindNodes(int[]) widens node IDs unsigned")
	void testQueryParamsBindNodesUnsignedWidening() {
		QueryParams params = QueryParams.builder().bindNodes("seeds", new int[]{0, 42, 0x8000_0000, -1}).build();
		QueryParams.BoundValue bv = params.get("seeds");
		assertThat(bv).isNotNull();
		assertThat(bv.kind()).isEqualTo(QueryParams.Kind.NODES);
		assertThat((long[]) bv.value()).containsExactly(0L, 42L, 2_147_483_648L, 4_294_967_295L);
	}

	@Test
	@DisplayName("HIGH-42: GraphStatistics is strictly immutable")
	void testGraphStatisticsImmutability() {
		RelationStatistics relStats = new RelationStatistics(10, 20, 8, 5, 2.0, 1.0, 2, 4, 5, 0.2, null);
		AttributeStatistics attrStats = AttributeStatistics.empty("score");

		Map<String, RelationStatistics> mutableRels = new HashMap<>();
		mutableRels.put("knows", relStats);
		Map<String, AttributeStatistics> mutableAttrs = new HashMap<>();
		mutableAttrs.put("user.score", attrStats);

		GraphStatistics gs = new GraphStatistics(mutableRels, mutableAttrs);

		// Mutating caller maps after construction must not affect GraphStatistics
		mutableRels.put("injected", relStats);
		mutableAttrs.put("user.injected", attrStats);
		assertThat(gs.getRelationStatistics("injected")).isNull();
		assertThat(gs.getAttributeStatistics("user.injected")).isNull();

		// Returned maps must be unmodifiable
		assertThatThrownBy(() -> gs.getAllRelationStatistics().put("x", relStats))
				.isInstanceOf(UnsupportedOperationException.class);
		assertThatThrownBy(() -> gs.getAllAttributeStatistics().put("x", attrStats))
				.isInstanceOf(UnsupportedOperationException.class);

		// No public mutator methods remain
		for (Method m : GraphStatistics.class.getMethods()) {
			assertThat(m.getName()).doesNotStartWith("put").doesNotStartWith("add").doesNotStartWith("set");
		}
	}

	@Test
	@DisplayName("MED-20: BytesIdMapper defensively clones byte[] and all *IdMapper.clear() are synchronized")
	void testIdMapperDefensiveCloningAndSynchronizedClear() throws Exception {
		BytesIdMapper mapper = new BytesIdMapper("KEY");

		byte[] key = new byte[]{0x10, 0x20, 0x30};
		mapper.registerMapping(key, 42L);

		// Mutate caller array after registerMapping
		key[0] = (byte) 0xFF;

		assertThat(mapper.getId(new byte[]{0x10, 0x20, 0x30})).isEqualTo(42L);
		assertThat(mapper.getId(key)).isNull();

		byte[] resolved = mapper.getExternalKey(42L);
		assertThat(resolved).containsExactly(0x10, 0x20, 0x30);

		// Mutate returned byte[]
		resolved[1] = (byte) 0xAA;
		assertThat(mapper.getExternalKey(42L)).containsExactly(0x10, 0x20, 0x30);

		// Also verify getOrAssignId isolates input array
		byte[] key2 = new byte[]{0x01, 0x02};
		long id2 = mapper.getOrAssignId(key2);
		key2[0] = 0x7F;
		assertThat(mapper.getExternalKey(id2)).containsExactly(0x01, 0x02);

		// Verify clear() is synchronized across all 4 IdMapper implementations
		for (Class<?> cls : List.of(BytesIdMapper.class, LongIdMapper.class, StringIdMapper.class,
				UuidIdMapper.class)) {
			Method clearMethod = cls.getMethod("clear");
			assertThat(Modifier.isSynchronized(clearMethod.getModifiers()))
					.as("%s.clear() must be synchronized", cls.getSimpleName()).isTrue();
		}
	}

	@Test
	@DisplayName("HIGH-44: ImpulseGraphSnapshot default getMaxNodeCount returns 0 when empty and awaitDrained throws")
	void testSnapshotAndRelationDefaults() {
		MinimalSnapshot empty = new MinimalSnapshot(List.of(), Map.of());
		assertThat(empty.getMaxNodeCount()).isEqualTo(0);
		assertThatThrownBy(() -> empty.awaitDrained(10, TimeUnit.MILLISECONDS))
				.isInstanceOf(UnsupportedOperationException.class).hasMessageContaining("awaitDrained");

		// Computes max across both domains and relations (including CSC)
		try (OffHeapArena arena = OffHeapArena.ofConfined()) {
			OffHeapSlice cscOffsets4 = arena.allocate(6L * 4L, 4L); // 5 CSC nodes at width 4
			OffHeapSlice cscOffsets8 = arena.allocate(8L * 8L, 8L); // 7 CSC nodes at width 8
			StubRelation relWithCsc4 = new StubRelation(3, cscOffsets4, (byte) 4);
			StubRelation relWithCsc8 = new StubRelation(2, cscOffsets8, (byte) 8);
			StubRelation badWidthRel = new StubRelation(2, cscOffsets4, (byte) 0);

			assertThat(relWithCsc4.getCscNodeCount()).isEqualTo(5);
			assertThat(relWithCsc8.getCscNodeCount()).isEqualTo(7);
			assertThatThrownBy(badWidthRel::getCscNodeCount).isInstanceOf(IllegalStateException.class)
					.hasMessageContaining("edgeIndexWidth");

			DomainMeta dom = new DomainMeta(0, "User", (byte) 0, (byte) 4, 12L, 0xFFFF, List.of());
			MinimalSnapshot populated = new MinimalSnapshot(List.of(dom), Map.of("r1", relWithCsc4));
			assertThat(populated.getMaxNodeCount()).isEqualTo(12);

			MinimalSnapshot relDominated = new MinimalSnapshot(List.of(), Map.of("r2", relWithCsc8));
			assertThat(relDominated.getMaxNodeCount()).isEqualTo(7);
		}

		// Confirm setCscSegments is not present on RelationSnapshot API
		for (Method m : RelationSnapshot.class.getMethods()) {
			assertThat(m.getName()).isNotEqualTo("setCscSegments");
		}
	}

	@Test
	@DisplayName("MED-18: SchemaCodeGenerator validates identifiers and relation domain references")
	void testSchemaCodeGeneratorValidation() {
		// Invalid package names
		assertThatThrownBy(() -> new SchemaCodeGenerator("")).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> new SchemaCodeGenerator("com..example")).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> new SchemaCodeGenerator("123.example")).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> new SchemaCodeGenerator("com.class.gen")).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> new SchemaCodeGenerator("com.evil; import java.io.*;"))
				.isInstanceOf(IllegalArgumentException.class);

		SchemaCodeGenerator gen = new SchemaCodeGenerator("com.example.valid");

		// Invalid domain name (injection / leading digit / keyword)
		GraphSchema badDomainInjection = new GraphSchema(
				List.of(new GraphSchema.EntityDef("User { static { } } //", Map.of())), List.of());
		assertThatThrownBy(() -> gen.generateClasses(badDomainInjection)).isInstanceOf(IllegalArgumentException.class);

		GraphSchema badDomainKeyword = new GraphSchema(List.of(new GraphSchema.EntityDef("class", Map.of())),
				List.of());
		assertThatThrownBy(() -> gen.generateClasses(badDomainKeyword)).isInstanceOf(IllegalArgumentException.class);

		// Invalid attribute name
		GraphSchema badAttr = new GraphSchema(
				List.of(new GraphSchema.EntityDef("User", Map.of("age\" + hack() + \"", "int"))), List.of());
		assertThatThrownBy(() -> gen.generateClasses(badAttr)).isInstanceOf(IllegalArgumentException.class);

		// Invalid relation name
		GraphSchema badRelName = new GraphSchema(List.of(new GraphSchema.EntityDef("User", Map.of())),
				List.of(new GraphSchema.RelationDef("follows() { }", "User", "User")));
		assertThatThrownBy(() -> gen.generateClasses(badRelName)).isInstanceOf(IllegalArgumentException.class);

		// Missing source domain
		GraphSchema missingSource = new GraphSchema(List.of(new GraphSchema.EntityDef("Post", Map.of())),
				List.of(new GraphSchema.RelationDef("authored", "Ghost", "Post")));
		assertThatThrownBy(() -> gen.generateClasses(missingSource)).isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("source domain").hasMessageContaining("Ghost");

		// Missing target domain
		GraphSchema missingTarget = new GraphSchema(List.of(new GraphSchema.EntityDef("User", Map.of())),
				List.of(new GraphSchema.RelationDef("authored", "User", "MissingPost")));
		assertThatThrownBy(() -> gen.generateClasses(missingTarget)).isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("target domain").hasMessageContaining("MissingPost");

		// Valid schema generates clean TypedQueryBuilder/ImpulseQueryBuilder code with
		// no legacy AST imports
		GraphSchema valid = new GraphSchema(
				List.of(new GraphSchema.EntityDef("User", Map.of("age", "int")),
						new GraphSchema.EntityDef("Post", Map.of("title", "string"))),
				List.of(new GraphSchema.RelationDef("authored", "User", "Post")));
		Map<String, String> generated = gen.generateClasses(valid);
		assertThat(generated).containsOnlyKeys("UserQueryBuilder", "PostQueryBuilder");
		assertThat(generated.get("UserQueryBuilder")).contains("import org.impulsegraph.api.ImpulseQueryBuilder;")
				.contains("import org.impulsegraph.api.schema.TypedQueryBuilder;")
				.doesNotContain("org.impulsegraph.compiler.ast");
	}

	private static final class MinimalSnapshot implements ImpulseGraphSnapshot {
		private final List<DomainMeta> domains;
		private final Map<String, RelationSnapshot> relations;

		MinimalSnapshot(List<DomainMeta> domains, Map<String, RelationSnapshot> relations) {
			this.domains = domains;
			this.relations = relations;
		}

		@Override
		public List<DomainMeta> getDomains() {
			return domains;
		}

		@Override
		public int getRelationCount() {
			return relations.size();
		}

		@Override
		public Set<String> getRelationNames() {
			return relations.keySet();
		}

		@Override
		public long getNodeCount(String domainName) {
			return 0L;
		}

		@Override
		public long getEdgeCount(String relationName) {
			return 0L;
		}

		@Override
		public OffHeapSlice getRelationTargetsSegment(String relationName) {
			return OffHeapSlice.NULL;
		}

		@Override
		public RelationSnapshot getRelationSnapshot(String relationName) {
			return relations.get(relationName);
		}

		@Override
		public Map<String, RelationSnapshot> getAllRelationSnapshots() {
			return relations;
		}

		@Override
		public Set<String> getDomainNames() {
			return Set.of();
		}

		@Override
		public String getDomainName(int domainId) {
			return null;
		}

		@Override
		public GraphSchema getSchema(String domainName) {
			return null;
		}

		@Override
		public GraphStatistics getGraphStatistics() {
			return new GraphStatistics();
		}

		@Override
		public void enterQuery() {
		}

		@Override
		public void exitQuery() {
		}

		@Override
		public long getOffHeapMemorySizeBytes() {
			return 0L;
		}

		@Override
		public String getSha256Checksum() {
			return "";
		}

		@Override
		public String getMetadata(String key) {
			return null;
		}

		@Override
		public Map<String, String> getMetadataMap() {
			return Map.of();
		}

		@Override
		public void close() {
		}
	}

	private static final class StubRelation implements RelationSnapshot {
		private final int nodeCount;
		private final OffHeapSlice cscOffsets;
		private final byte edgeIndexWidth;

		StubRelation(int nodeCount, OffHeapSlice cscOffsets, byte edgeIndexWidth) {
			this.nodeCount = nodeCount;
			this.cscOffsets = cscOffsets;
			this.edgeIndexWidth = edgeIndexWidth;
		}

		@Override
		public long getEdgeCount() {
			return 0L;
		}

		@Override
		public OffHeapSlice getRowOffsetsSegment() {
			return OffHeapSlice.NULL;
		}

		@Override
		public OffHeapSlice getColumnTargetsSegment() {
			return OffHeapSlice.NULL;
		}

		@Override
		public OffHeapSlice getCscColumnTargetsSegment() {
			return OffHeapSlice.NULL;
		}

		@Override
		public OffHeapSlice getCscRowOffsetsSegment() {
			return cscOffsets;
		}

		@Override
		public boolean hasCsc() {
			return cscOffsets != null && !cscOffsets.isNull();
		}

		@Override
		public boolean hasCsr() {
			return true;
		}

		@Override
		public int getNodeCount() {
			return nodeCount;
		}

		@Override
		public int getDegree(int nodeId) {
			return 0;
		}

		@Override
		public int getInDegree(int nodeId) {
			return 0;
		}

		@Override
		public int[] getTargets(int nodeId) {
			return new int[0];
		}

		@Override
		public void copyTargetsSimd(int nodeId, ImpulseBitSet frontier) {
		}

		@Override
		public void copyInTargetsSimd(int nodeId, ImpulseBitSet frontier) {
		}

		@Override
		public void copyTargetsSimdFilteredFloat(int nodeId, OffHeapSlice attrSegment, float threshold, byte cmpOp,
				ImpulseBitSet outBs) {
		}

		@Override
		public List<OffHeapSlice> getAttributeSegments() {
			return List.of();
		}

		@Override
		public RelationStatistics getStatistics() {
			return null;
		}

		@Override
		public long readEdgeIndex(OffHeapSlice segment, long nodeId) {
			return 0L;
		}

		@Override
		public int readNodeId(OffHeapSlice segment, long index) {
			return 0;
		}

		@Override
		public int readSrcNodeId(OffHeapSlice segment, long index) {
			return 0;
		}

		@Override
		public byte getSrcNodeIdWidth() {
			return 4;
		}

		@Override
		public byte getNodeIdWidth() {
			return 4;
		}

		@Override
		public byte getEdgeIndexWidth() {
			return edgeIndexWidth;
		}
	}
}
