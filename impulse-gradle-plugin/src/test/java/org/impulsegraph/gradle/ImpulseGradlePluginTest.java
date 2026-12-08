package org.impulsegraph.gradle;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

public class ImpulseGradlePluginTest {

	@Test
	public void testPluginExtensionDefaults() {
		ImpulseGradlePlugin plugin = new ImpulseGradlePlugin();
		ImpulseExtension ext = plugin.getExtension();
		Assertions.assertNotNull(ext);
		Assertions.assertEquals("org.impulsegraph.generated", ext.getPackageName());
	}

	@Test
	public void testDeferredTasksThrowUnsupportedOperationException(@TempDir Path tempDir) {
		ImpulseGradlePlugin plugin = new ImpulseGradlePlugin();

		UnsupportedOperationException genEx = Assertions.assertThrows(UnsupportedOperationException.class,
				plugin::createGenerateTask);
		Assertions.assertEquals(ImpulseGradlePlugin.DEFERRED_MESSAGE, genEx.getMessage());

		UnsupportedOperationException csvEx = Assertions.assertThrows(UnsupportedOperationException.class,
				plugin::createCompileCsvTask);
		Assertions.assertEquals(ImpulseGradlePlugin.DEFERRED_MESSAGE, csvEx.getMessage());

		UnsupportedOperationException inspectEx = Assertions.assertThrows(UnsupportedOperationException.class,
				plugin::createInspectTask);
		Assertions.assertEquals(ImpulseGradlePlugin.DEFERRED_MESSAGE, inspectEx.getMessage());

		CompileCsvToSnapshotTask csvTask = new CompileCsvToSnapshotTask();
		UnsupportedOperationException csvTaskEx = Assertions.assertThrows(UnsupportedOperationException.class,
				csvTask::compileCsv);
		Assertions.assertEquals(ImpulseGradlePlugin.DEFERRED_MESSAGE, csvTaskEx.getMessage());

		Path nonExistentOut = tempDir.resolve("should-not-be-created");
		GenerateQueryBuildersTask genTask = new GenerateQueryBuildersTask();
		genTask.setOutputDirectory(nonExistentOut.toFile());
		UnsupportedOperationException genTaskEx = Assertions.assertThrows(UnsupportedOperationException.class,
				genTask::generate);
		Assertions.assertEquals(ImpulseGradlePlugin.DEFERRED_MESSAGE, genTaskEx.getMessage());
		Assertions.assertFalse(Files.exists(nonExistentOut),
				"Quarantined generate() must not create output directories or temp files");

		InspectSnapshotTask inspectTask = new InspectSnapshotTask();
		UnsupportedOperationException inspectTaskEx = Assertions.assertThrows(UnsupportedOperationException.class,
				inspectTask::inspect);
		Assertions.assertEquals(ImpulseGradlePlugin.DEFERRED_MESSAGE, inspectTaskEx.getMessage());
	}
}
