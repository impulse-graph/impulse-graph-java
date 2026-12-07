package org.impulsegraph.storage.csr;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import org.impulsegraph.api.memory.OffHeapArena;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

class BinarySnapshotLoaderTest {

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
	@DisplayName("BUG-JAVA-001: LoadedSnapshot Metadata Interface Verification")
	void testLoadedSnapshotMetadataInterface() throws Exception {
		Path snapshotPath = getRbacSnapshotPath();
		assumeTrue(snapshotPath != null && Files.exists(snapshotPath),
				"datasets/rbac_snapshot.imps not found - skipping test");

		byte[] snapshotBytes = Files.readAllBytes(snapshotPath);
		try (OffHeapArena arena = OffHeapArena.ofShared()) {
			// datasets/rbac_snapshot.imps is a legacy unsigned v0.9 fixture without footer
			// SHA-256
			BinarySnapshotLoader.LoadedSnapshot loadedSnapshot = BinarySnapshotLoader.loadSnapshot(snapshotBytes, arena,
					false);
			assertNotNull(loadedSnapshot, "LoadedSnapshot MUST NOT be null");

			// Verify getMetadata returns without AbstractMethodError
			String val = loadedSnapshot.getMetadata("testKey");
			// Default returns null or metadata string if present

			// Verify getMetadataMap returns valid Map
			Map<String, String> metadataMap = loadedSnapshot.getMetadataMap();
			assertNotNull(metadataMap, "Metadata map MUST NOT be null");
		}
	}
}
