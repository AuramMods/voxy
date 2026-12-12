package me.cortex.voxy.client.core.rendering;

import me.cortex.voxy.common.world.WorldEngine;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static me.cortex.voxy.common.world.WorldEngine.UPDATE_TYPE_BLOCK_BIT;
import static org.junit.jupiter.api.Assertions.*;

class ConnectedSectionUpdateTest {
    @Test
    void remeshesOnlyWatchedSectionsThatSampledTheChangedDiagonal() {
        var router = new SectionUpdateRouter();
        var remeshed = new ArrayList<Long>();
        router.setCallbacks(key -> {}, remeshed::add, ignored -> {});
        long origin = WorldEngine.getWorldSectionId(0, -2, -1, -2);
        long diagonal = WorldEngine.getWorldSectionId(0, -1, 0, -1);
        long other = WorldEngine.getWorldSectionId(0, -1, -1, -2);
        router.watch(origin, UPDATE_TYPE_BLOCK_BIT);
        router.watch(other, UPDATE_TYPE_BLOCK_BIT);
        router.trackConnectedNeighbors(origin, 1 << 26, 1 << 26);
        router.trackConnectedNeighbors(other, 1 << 14, 1 << 14);
        assertEquals(0, router.missingConnectedNeighbors(1, key -> false).length);
        assertArrayEquals(new long[] {diagonal}, router.missingConnectedNeighbors(1, key -> key == diagonal));
        router.updateConnectedNeighbors(WorldEngine.getWorldSectionId(1, -1, 0, -1));
        assertTrue(remeshed.isEmpty());
        router.updateConnectedNeighbors(diagonal);
        assertEquals(List.of(origin), remeshed);

        router.trackConnectedNeighbors(origin, 1 << 26, 0);
        assertEquals(0, router.missingConnectedNeighbors(1, key -> key == diagonal).length);
        router.unwatch(origin, UPDATE_TYPE_BLOCK_BIT);
        router.updateConnectedNeighbors(diagonal);
        assertEquals(List.of(origin), remeshed);
    }
}
