package org.impulsegraph.gradle;

import java.io.File;

/**
 * Quarantined Gradle task placeholder for binary {@code .imps} snapshot
 * inspection ({@code impulseInspect}).
 *
 * <p>
 * Deferred to v0.13.0; use {@code impulse-cli} ({@code impulse-graph inspect})
 * for snapshot inspection.
 */
public class InspectSnapshotTask {

	private File snapshotFile;

	public void setSnapshotFile(File snapshotFile) {
		this.snapshotFile = snapshotFile;
	}

	public void inspect() throws Exception {
		throw new UnsupportedOperationException(ImpulseGradlePlugin.DEFERRED_MESSAGE);
	}
}
