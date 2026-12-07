package org.impulsegraph.gradle;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

public class ImpulseGradlePluginTest {

    @Test
    public void testPluginExtensionDefaults() {
        ImpulseGradlePlugin plugin = new ImpulseGradlePlugin();
        ImpulseExtension ext = plugin.getExtension();
        Assertions.assertNotNull(ext);
        Assertions.assertEquals("org.impulsegraph.generated", ext.getPackageName());
    }

    @Test
    public void testDeferredTasksThrowUnsupportedOperationException() {
        ImpulseGradlePlugin plugin = new ImpulseGradlePlugin();

        UnsupportedOperationException genEx = Assertions.assertThrows(UnsupportedOperationException.class,
                plugin::createGenerateTask);
        Assertions.assertTrue(genEx.getMessage().contains("deferred to v0.13.0"));

        UnsupportedOperationException csvEx = Assertions.assertThrows(UnsupportedOperationException.class,
                plugin::createCompileCsvTask);
        Assertions.assertTrue(csvEx.getMessage().contains("deferred to v0.13.0"));

        UnsupportedOperationException inspectEx = Assertions.assertThrows(UnsupportedOperationException.class,
                plugin::createInspectTask);
        Assertions.assertTrue(inspectEx.getMessage().contains("deferred to v0.13.0"));

        CompileCsvToSnapshotTask task = new CompileCsvToSnapshotTask();
        UnsupportedOperationException taskEx = Assertions.assertThrows(UnsupportedOperationException.class,
                task::compileCsv);
        Assertions.assertTrue(taskEx.getMessage().contains("deferred to v0.13.0"));
    }
}
