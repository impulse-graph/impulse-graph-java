package org.impulsegraph.compiler.e2e;

import org.impulsegraph.api.ImpulseGraphSnapshot;
import org.impulsegraph.api.memory.OffHeapArena;
import org.impulsegraph.api.memory.OffHeapSlice;
import org.impulsegraph.storage.csr.BinarySnapshotLoader;
import org.impulsegraph.storage.csr.GraphSnapshot;
import org.impulsegraph.storage.csr.RelationSnapshot;

import java.util.List;
import java.util.Map;

/**
 * Shared test fixture helper for compiler + VM end-to-end tests.
 */
final class E2eTestHelper {

	private E2eTestHelper() {
	}

	static OffHeapSlice allocateInts(OffHeapArena arena, int... values) {
		OffHeapSlice seg = arena.allocate(Math.max(4L, (long) values.length * 4L), 4L);
		if (values.length > 0) {
			seg.copyFromIntArrayLE(values, 0, 0L, values.length);
		}
		return seg;
	}

	static BinarySnapshotLoader.LoadedDomain loadedDomain(int id, String name, long nodeCount) {
		return new BinarySnapshotLoader.LoadedDomain(id, name, (byte) 0, (byte) 4, nodeCount, 0xFFFF, List.of(),
				List.of(), List.of(), List.of());
	}

	static ImpulseGraphSnapshot snapshotWithDomain(OffHeapArena arena, String domainName, long nodeCount,
			Map<String, RelationSnapshot> relations) {
		return snapshotWithDomain(arena, domainName, nodeCount, relations, Map.of());
	}

	static ImpulseGraphSnapshot snapshotWithDomain(OffHeapArena arena, String domainName, long nodeCount,
			Map<String, RelationSnapshot> relations, Map<String, String> metadata) {
		BinarySnapshotLoader.LoadedDomain dom = loadedDomain(0, domainName, nodeCount);
		return new GraphSnapshot(arena, relations, metadata != null ? metadata : Map.of(), Map.of(),
				Map.of(domainName, dom));
	}
}
