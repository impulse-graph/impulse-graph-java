package org.impulsegraph.samples;

import org.impulsegraph.api.ImpulseGraphSnapshot;
import org.impulsegraph.api.RelationSnapshot;
import org.impulsegraph.api.bitset.ImpulseBitSet;
import org.impulsegraph.api.memory.OffHeapArena;
import org.impulsegraph.api.memory.OffHeapSlice;
import org.impulsegraph.api.traversal.DomainView;
import org.impulsegraph.storage.csr.BinarySnapshotLoader;
import org.impulsegraph.storage.csr.DefaultSnapshotBuilder;
import org.impulsegraph.storage.csr.GraphSnapshot;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Demonstrates SIMD-accelerated CEL attribute filtering on edge attributes
 * using {@link OffHeapArena} and explicit key/schema guards.
 */
public class SimdFilteredQuerySample {

	private static final byte TYPE_INT32 = 0x03;
	private static final byte TYPE_FLOAT32 = 0x06;
	private static final byte TYPE_VAR_STRING = 0x0B;

	public static void main(String[] args) throws Exception {
		boolean deleteOnExit = args.length == 0 || !Files.exists(Path.of(args[0]));
		Path snapshotFile = deleteOnExit ? createSampleBioSnapshot() : Path.of(args[0]);

		try (OffHeapArena arena = OffHeapArena.ofShared()) {
			BinarySnapshotLoader.LoadedSnapshot loaded = BinarySnapshotLoader.loadSnapshot(snapshotFile, arena, true);
			ImpulseGraphSnapshot snap = loaded.getGraph();

			requireRelationAttribute(snap, "INHIBITOR", "potency_ic50");
			requireRelationAttribute(snap, "INTERACTS_WITH", "confidence");
			requireRelationAttribute(snap, "TREATS", "phase");

			DomainView compoundDomain = snap.domain("Compound");
			long sourceCompoundId = resolveRequiredDenseId(compoundDomain, "DB00001");

			// 1. Traverse INHIBITOR edges with float32 edge predicate (potency_ic50 < 50.0)
			ImpulseBitSet potentInhibitors = compoundDomain.from(sourceCompoundId)
					.out("INHIBITOR", "edge.potency_ic50 < 50.0").toBitSet();
			System.out.printf("Potent inhibitors for DB00001 (%d): %s%n", potentInhibitors.cardinality(),
					snap.domain("Gene").from(potentInhibitors).toKeyList());

			// 2. Multi-hop traversal with edge confidence and clinical phase filters
			DomainView geneDomain = snap.domain("Gene");
			long gene1001 = resolveRequiredDenseId(geneDomain, "GENE_1001");
			long gene1002 = resolveRequiredDenseId(geneDomain, "GENE_1002");

			ImpulseBitSet downstreamTargets = geneDomain.from(gene1001, gene1002)
					.out("INTERACTS_WITH", "edge.confidence >= 0.85").out("TREATS", "edge.phase >= 3").toBitSet();
			System.out.printf("Downstream treatment candidates (%d): %s%n", downstreamTargets.cardinality(),
					snap.domain("Disease").from(downstreamTargets).toKeyList());

			if (potentInhibitors.cardinality() == 0 || downstreamTargets.cardinality() == 0) {
				throw new IllegalStateException("Expected non-empty filtered traversal results");
			}
		} finally {
			if (deleteOnExit) {
				Files.deleteIfExists(snapshotFile);
			}
		}
	}

	private static long resolveRequiredDenseId(DomainView domain, String key) {
		long denseId = domain.toDenseId(key);
		if (denseId < 0) {
			throw new IllegalArgumentException("Key '" + key + "' not found in domain '" + domain.domainName() + "'");
		}
		return denseId;
	}

	private static void requireRelationAttribute(ImpulseGraphSnapshot snap, String relationName, String attrName) {
		RelationSnapshot rel = snap.getRelationSnapshot(relationName);
		if (rel == null) {
			throw new IllegalStateException("Missing required relation '" + relationName + "'");
		}
		boolean hasAttr = rel.getAttributeMetas().stream().anyMatch(m -> attrName.equals(m.name()));
		if (!hasAttr) {
			throw new IllegalStateException(
					"Relation '" + relationName + "' missing required attribute '" + attrName + "'");
		}
	}

	private static Path createSampleBioSnapshot() throws IOException {
		List<String> compoundKeys = List.of("DB00001", "DB00002");
		List<String> geneKeys = List.of("GENE_1001", "GENE_1002", "GENE_1003");
		List<String> diseaseKeys = List.of("DOID_100", "DOID_200");

		byte[] bytes;
		try (OffHeapArena buildArena = OffHeapArena.ofConfined()) {
			// INHIBITOR: Compound(2) -> Gene(3)
			// DB00001 -> GENE_1001 (12.5), GENE_1002 (120.0); DB00002 -> GENE_1003 (35.0)
			OffHeapSlice inhOff = allocInts(buildArena, new int[]{0, 2, 3});
			OffHeapSlice inhTgt = allocInts(buildArena, new int[]{0, 1, 2});
			OffHeapSlice inhPotency = allocFloats(buildArena, new float[]{12.5f, 120.0f, 35.0f});
			org.impulsegraph.storage.csr.RelationSnapshot inhibitor = new org.impulsegraph.storage.csr.RelationSnapshot(
					buildArena, compoundKeys.size(), 3, inhOff, inhTgt, List.of(inhPotency));
			inhibitor.setTargetNodeCount(geneKeys.size());
			inhibitor.setAttributeNames(List.of("potency_ic50"));
			inhibitor.setAttributeTypeCodes(List.of(TYPE_FLOAT32));

			// INTERACTS_WITH: Gene(3) -> Gene(3)
			// GENE_1001 -> GENE_1002 (0.92), GENE_1003 (0.40); GENE_1002 -> GENE_1003
			// (0.95)
			OffHeapSlice intOff = allocInts(buildArena, new int[]{0, 2, 3, 3});
			OffHeapSlice intTgt = allocInts(buildArena, new int[]{1, 2, 2});
			OffHeapSlice intConf = allocFloats(buildArena, new float[]{0.92f, 0.40f, 0.95f});
			org.impulsegraph.storage.csr.RelationSnapshot interacts = new org.impulsegraph.storage.csr.RelationSnapshot(
					buildArena, geneKeys.size(), 3, intOff, intTgt, List.of(intConf));
			interacts.setTargetNodeCount(geneKeys.size());
			interacts.setAttributeNames(List.of("confidence"));
			interacts.setAttributeTypeCodes(List.of(TYPE_FLOAT32));

			// TREATS: Gene(3) -> Disease(2)
			// GENE_1002 -> DOID_100 (phase 2); GENE_1003 -> DOID_200 (phase 3)
			OffHeapSlice trOff = allocInts(buildArena, new int[]{0, 0, 1, 2});
			OffHeapSlice trTgt = allocInts(buildArena, new int[]{0, 1});
			OffHeapSlice trPhase = allocInts(buildArena, new int[]{2, 3});
			org.impulsegraph.storage.csr.RelationSnapshot treats = new org.impulsegraph.storage.csr.RelationSnapshot(
					buildArena, geneKeys.size(), 2, trOff, trTgt, List.of(trPhase));
			treats.setTargetNodeCount(diseaseKeys.size());
			treats.setAttributeNames(List.of("phase"));
			treats.setAttributeTypeCodes(List.of(TYPE_INT32));

			Map<String, org.impulsegraph.storage.csr.RelationSnapshot> rels = new LinkedHashMap<>();
			rels.put("INHIBITOR", inhibitor);
			rels.put("INTERACTS_WITH", interacts);
			rels.put("TREATS", treats);
			GraphSnapshot graph = new GraphSnapshot(buildArena, rels);

			bytes = new DefaultSnapshotBuilder().withVersion((short) 11)
					.withDomain(0, "Compound", TYPE_VAR_STRING, compoundKeys.size())
					.withDomainKeyAttribute(0, "compound_id", TYPE_VAR_STRING, compoundKeys)
					.withDomain(1, "Gene", TYPE_VAR_STRING, geneKeys.size())
					.withDomainKeyAttribute(1, "gene_id", TYPE_VAR_STRING, geneKeys)
					.withDomain(2, "Disease", TYPE_VAR_STRING, diseaseKeys.size())
					.withDomainKeyAttribute(2, "disease_id", TYPE_VAR_STRING, diseaseKeys)
					.withRelationDomain("INHIBITOR", 0, 1).withRelationDomain("INTERACTS_WITH", 1, 1)
					.withRelationDomain("TREATS", 1, 2).withCsc(true)
					.build(new BinarySnapshotLoader.DefaultLoadedSnapshot(BinarySnapshotLoader.SNAPSHOT_MAGIC,
							(short) 11, graph, Map.of(), Map.of(), Map.of(), Map.of()));
		}

		Path temp = Files.createTempFile("impulse-simd-filtered-sample-", ".imps");
		Files.write(temp, bytes);
		return temp;
	}

	private static OffHeapSlice allocInts(OffHeapArena arena, int[] values) {
		OffHeapSlice slice = arena.allocate((long) values.length * Integer.BYTES, Integer.BYTES);
		slice.copyFromIntArrayLE(values, 0, 0L, values.length);
		return slice;
	}

	private static OffHeapSlice allocFloats(OffHeapArena arena, float[] values) {
		OffHeapSlice slice = arena.allocate((long) values.length * Float.BYTES, Float.BYTES);
		slice.copyFromFloatArrayLE(values, 0, 0L, values.length);
		return slice;
	}
}
