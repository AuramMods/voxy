package me.cortex.voxy.client.core.rendering.section.geometry;

import me.cortex.voxy.client.core.rendering.building.BuiltSection;
import me.cortex.voxy.common.util.MemoryBuffer;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class BasicAsyncGeometryManagerTest {
    @Test
    void replacementKeepsTheOldAllocationIfTheNewMeshCannotBeUploaded() {
        long allocationSize = 128 * Long.BYTES;
        var manager = new BasicAsyncGeometryManager(64, 2 * allocationSize);
        var original = mesh(32);
        var replacement = mesh(32);
        int originalId = manager.uploadSection(original);
        int installed = originalId;
        int unrelated = manager.uploadSection(mesh(64));

        try {
            assertThrows(BasicAsyncGeometryManager.GeometryCapacityException.class,
                    () -> manager.uploadReplaceSection(originalId, replacement));
            assertEquals(2, manager.getSectionCount());
            assertSame(original.geometryBuffer, manager.getUploads().get(0));
            assertEquals(2 * allocationSize, manager.getGeometryUsedBytes());

            manager.removeSection(unrelated);
            installed = manager.uploadReplaceSection(installed, replacement);
            assertTrue(original.geometryBuffer.isFreed());
            assertSame(replacement.geometryBuffer, manager.getUploads().get(128));
        } finally {
            manager.removeSection(installed);
            if (!replacement.geometryBuffer.isFreed()) replacement.free();
        }
    }

    private static BuiltSection mesh(long position) {
        return new BuiltSection(position, (byte) 0, 0, new MemoryBuffer(Long.BYTES), new int[8], null);
    }
}
