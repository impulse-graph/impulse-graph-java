package org.impulsegraph.compiler.e2e;

import org.impulsegraph.api.ArgType;
import org.impulsegraph.api.ImpulseGraphQuery;
import org.impulsegraph.api.ReturnType;
import org.impulsegraph.api.bitset.ImpulseBitSet;
import org.impulsegraph.api.bitset.OffHeapBitSet;
import org.impulsegraph.api.memory.OffHeapArena;
import org.impulsegraph.storage.csr.BinarySnapshotLoader;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class RbacQueryExecutionTest {

	private static Path getRbacSnapshotPath() {
		Path curr = Paths.get("").toAbsolutePath();
		while (curr != null && !Files.exists(curr.resolve("datasets/rbac_snapshot.imps"))) {
			curr = curr.getParent();
		}
		if (curr == null) {
			return null;
		}
		return curr.resolve("datasets/rbac_snapshot.imps");
	}

	@Test
	@DisplayName("BUG-JAVA-003: 3-tier RBAC query execution reachability traversal (USER -> userToGroup -> groupToRole -> collect)")
	void testRbacAstQueryExecution() throws Exception {
		Path snapshotPath = getRbacSnapshotPath();
		assumeTrue(snapshotPath != null && Files.exists(snapshotPath),
				"datasets/rbac_snapshot.imps not found - skipping test");

		try (OffHeapArena arena = OffHeapArena.ofShared()) {
			BinarySnapshotLoader.LoadedSnapshot loadedSnapshot = BinarySnapshotLoader.loadSnapshot(snapshotPath, arena);
			assertNotNull(loadedSnapshot, "LoadedSnapshot MUST NOT be null");

			ImpulseGraphQuery<Object> userToRolesQuery = ImpulseGraphQuery.builder()
					.input("USER", ArgType.ROARING_BITSET).walkEdge("userToGroup").walkEdge("groupToRole")
					.collect(ReturnType.ROARING_BITSET);

			ImpulseBitSet inputUsers = new OffHeapBitSet(arena, 1000);
			inputUsers.set(0);

			Object result = userToRolesQuery.execute(loadedSnapshot.graph(), inputUsers);
			assertNotNull(result, "Execute result MUST NOT be null");
			assertTrue(result instanceof ImpulseBitSet, "Execute result MUST be a ImpulseBitSet");

			ImpulseBitSet reachedRoles = (ImpulseBitSet) result;
			assertFalse(reachedRoles.equals(inputUsers), "Execute result MUST NOT return input seed pass-through stub");
			assertTrue(reachedRoles.get(0), "Role 0 MUST be reached for User 0");
			assertTrue(reachedRoles.get(1), "Role 1 MUST be reached for User 0");
			assertTrue(reachedRoles.get(2), "Role 2 MUST be reached for User 0");
		}
	}
}
