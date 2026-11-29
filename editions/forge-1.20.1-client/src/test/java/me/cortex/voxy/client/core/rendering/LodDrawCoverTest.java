package me.cortex.voxy.client.core.rendering;

import me.cortex.voxy.common.world.WorldEngine;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class LodDrawCoverTest {
    @Test
    void replacesPartOfAnOldMeshAndKeepsTheRestCovered() {
        var cover = new LodDrawCover();
        long coarse = WorldEngine.getWorldSectionId(2, -1, -1, 0);
        long fine = WorldEngine.getWorldSectionId(0, -4, -1, 1);
        cover.publish(coarse, true);
        cover.publish(fine, true);

        assertEquals(fine, cover.at(-4, -1, 1));
        assertEquals(coarse, cover.at(-3, -1, 1));
        assertEquals(coarse, cover.at(-1, -4, 3));
        assertEquals(LodDrawCover.NO_COVER, cover.at(0, -1, 1));
        assertTrue(cover.draws(coarse));
        assertTrue(cover.draws(fine));

        long empty = WorldEngine.getWorldSectionId(0, -3, -1, 1);
        cover.publish(empty, false);
        assertEquals(LodDrawCover.NO_MESH, cover.at(-3, -1, 1));
        assertEquals(fine, cover.at(-4, -1, 1));

        long coarseReplacement = WorldEngine.getWorldSectionId(1, -2, -1, 0);
        cover.publish(coarseReplacement, true);
        assertEquals(coarseReplacement, cover.at(-4, -1, 1));
        assertEquals(coarseReplacement, cover.at(-3, -1, 1));
        assertEquals(coarse, cover.at(-1, -4, 3));
        assertFalse(cover.draws(fine));
    }

    @Test
    void parentIsReleasedOnlyWhenItsLastRegionHasBeenReplaced() {
        var cover = new LodDrawCover();
        long coarse = WorldEngine.getWorldSectionId(1, 0, 0, 0);
        cover.publish(coarse, true);
        for (int i = 0; i < 8; i++) {
            assertTrue(cover.draws(coarse));
            cover.publish(WorldEngine.getWorldSectionId(0, i & 1, i >> 2, (i >> 1) & 1), i == 0);
        }
        assertFalse(cover.draws(coarse));
        assertTrue(cover.draws(WorldEngine.getWorldSectionId(0, 0, 0, 0)));
    }
}
