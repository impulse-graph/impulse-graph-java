package org.impulsegraph.samples;

import org.impulsegraph.api.ImpulseGraphSnapshot;
import org.impulsegraph.api.bitset.ImpulseBitSet;
import org.impulsegraph.api.memory.OffHeapArena;
import org.impulsegraph.api.traversal.DomainView;
import org.impulsegraph.storage.csr.BinarySnapshotLoader;
import org.impulsegraph.storage.csr.DefaultSnapshotBuilder;
import org.impulsegraph.storage.csr.GraphSnapshot;
import org.impulsegraph.storage.csr.RelationSnapshot;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * Demonstrates loading an immutable v0.11 {@code .imps} snapshot via
 * {@link OffHeapArena} and executing fluent multi-hop traversals and bitset set
 * arithmetic.
 */
public class BasicTraversalSample {

	public static void main(String[] args) throws Exception {
		boolean deleteOnExit = args.length == 0 || !Files.exists(Path.of(args[0]));
		Path snapshotFile = deleteOnExit ? createSampleSocialSnapshot() : Path.of(args[0]);

		// 1. Memory-map snapshot off-heap with an OffHeapArena lifecycle
		try (OffHeapArena arena = OffHeapArena.ofShared()) {
			BinarySnapshotLoader.LoadedSnapshot loaded = BinarySnapshotLoader.loadSnapshot(snapshotFile, arena, true);
			ImpulseGraphSnapshot snap = loaded.getGraph();

			System.out.printf("Snapshot loaded: %d relation(s), %d bytes off-heap.%n", snap.getRelationCount(),
					snap.getOffHeapMemorySizeBytes());

			// 2. Anchor query to the User entity domain
			DomainView userDomain = snap.domain("User");
			if (!snap.getRelationNames().contains("knows")) {
				throw new IllegalStateException("Expected relation 'knows' in snapshot: " + snap.getRelationNames());
			}

			// 3. Bidirectional Key <-> Dense ID resolution with explicit missing-key guard
			long aliceId = resolveRequiredDenseId(userDomain, "usr_alice");
			long bobId = resolveRequiredDenseId(userDomain, "usr_bob");
			System.out.printf("Resolved keys: usr_alice -> %d, usr_bob -> %d.%n", aliceId, bobId);

			// 4. Single-hop traversal: direct friends of Alice
			ImpulseBitSet friends = userDomain.from(aliceId).out("knows").toBitSet();
			System.out.printf("Alice's direct friends (%d): %s%n", friends.cardinality(),
					userDomain.from(friends).toKeyList());

			// 5. Multi-hop traversal: friends of friends (2 hops)
			ImpulseBitSet fof = userDomain.from(aliceId).out("knows").out("knows").toBitSet();
			System.out.printf("Alice's 2-hop friends (%d): %s%n", fof.cardinality(), userDomain.from(fof).toKeyList());

			// 6. Set arithmetic: mutual friends between Alice and Bob
			ImpulseBitSet aliceFriends = userDomain.from(aliceId).out("knows").toBitSet();
			ImpulseBitSet bobFriends = userDomain.from(bobId).out("knows").toBitSet();
			aliceFriends.and(bobFriends);
			List<String> mutualKeys = userDomain.from(aliceFriends).toKeyList();
			if (friends.cardinality() == 0 || fof.cardinality() == 0 || mutualKeys.isEmpty()) {
				throw new IllegalStateException("Expected non-empty traversal results");
			}
			System.out.printf("Mutual friends between Alice and Bob (%d): %s%n", aliceFriends.cardinality(),
					mutualKeys);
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

	private static Path createSampleSocialSnapshot() throws IOException {
		// Users: 0=usr_alice, 1=usr_bob, 2=usr_charlie, 3=usr_dave, 4=usr_eve
		// knows edges:
		// 0 (alice) -> 1 (bob), 2 (charlie)
		// 1 (bob) -> 2 (charlie), 3 (dave)
		// 2 (charlie) -> 3 (dave), 4 (eve)
		int[] offsets = {0, 2, 4, 6, 6, 6};
		int[] targets = {1, 2, 2, 3, 3, 4};
		List<String> keys = List.of("usr_alice", "usr_bob", "usr_charlie", "usr_dave", "usr_eve");

		byte[] bytes;
		try (OffHeapArena buildArena = OffHeapArena.ofConfined()) {
			RelationSnapshot knows = new RelationSnapshot(buildArena, keys.size(), targets.length, offsets, targets);
			GraphSnapshot graph = new GraphSnapshot(buildArena, Map.of("knows", knows));
			bytes = new DefaultSnapshotBuilder().withVersion((short) 11).withDomain(0, "User", (byte) 0x0B, keys.size())
					.withDomainKeyAttribute(0, "user_key", (byte) 0x0B, keys).withRelationDomain("knows", 0, 0)
					.withCsc(true)
					.build(new BinarySnapshotLoader.DefaultLoadedSnapshot(BinarySnapshotLoader.SNAPSHOT_MAGIC,
							(short) 11, graph, Map.of(), Map.of(), Map.of(), Map.of()));
		}

		Path temp = Files.createTempFile("impulse-basic-traversal-sample-", ".imps");
		Files.write(temp, bytes);
		return temp;
	}
}
