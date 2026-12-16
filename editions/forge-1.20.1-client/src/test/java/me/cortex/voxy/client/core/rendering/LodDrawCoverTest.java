package me.cortex.voxy.client.core.rendering;

import me.cortex.voxy.common.world.WorldEngine;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class LodDrawCoverTest {
    @Test
    void incrementalMasksMatchSpatialCoverageThroughChurn() {
        var resident = new HashSet<Long>();
        var cover = new LodDrawCover(resident::contains);
        var random = new Random(317);
        for (int step = 0; step < 800; step++) {
            int level = random.nextInt(WorldEngine.MAX_LOD_LAYER + 1);
            long key = WorldEngine.getWorldSectionId(level, (random.nextInt(32) - 16) >> level,
                    (random.nextInt(16) - 16) >> level, random.nextInt(16) >> level);
            switch (random.nextInt(10)) {
                case 0 -> cover.retain(region -> WorldEngine.getX(region) < 0);
                case 1 -> {
                    resident.remove(key);
                    cover.refreshHidden(key);
                    cover.clearMesh(key);
                }
                case 2 -> {
                    resident.remove(key);
                    cover.refreshHidden(key);
                    cover.publish(key, false);
                }
                case 3 -> {
                    resident.add(key);
                    cover.refreshHidden(key);
                }
                default -> {
                    resident.add(key);
                    cover.refreshHidden(key);
                    cover.publish(key, true);
                }
            }
            var expected = new HashMap<Long, int[]>();
            for (long mesh : resident) expected.put(mesh, new int[0]);
            cover.forEachRegion((region, mesh) -> {
                if (mesh == LodDrawCover.NO_MESH) return;
                if (region == mesh) {
                    expected.remove(mesh);
                    return;
                }
                int width = 1 << WorldEngine.getLevel(mesh);
                int side = 1 << WorldEngine.getLevel(region);
                int[] words = expected.get(mesh);
                if (words.length == 0) {
                    words = new int[(width * width * width + 31) / 32];
                    expected.put(mesh, words);
                }
                for (int voxel = 0; voxel < side * side * side; voxel++) {
                    int localX = Math.floorMod(WorldEngine.getX(region) * side + voxel % side, width);
                    int localZ = Math.floorMod(WorldEngine.getZ(region) * side + voxel / side % side, width);
                    int localY = Math.floorMod(WorldEngine.getY(region) * side + voxel / (side * side), width);
                    int index = localX + width * (localZ + width * localY);
                    words[index / 32] |= 1 << (index % 32);
                }
            });
            assertEquals(expected.keySet(), cover.meshMasks().keySet(), "step " + step);
            expected.forEach((mesh, words) -> assertArrayEquals(words, cover.meshMasks().get(mesh.longValue())));
        }
    }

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
    void clipsOnlyTheReplacedSubregionOfACoarseDraw() {
        var cover = new LodDrawCover();
        long coarse = WorldEngine.getWorldSectionId(4, -1, 0, 0);
        cover.publish(coarse, true);
        assertTrue(cover.meshMasks().isEmpty());

        int x = 13, y = 7, z = 4;
        long fine = WorldEngine.getWorldSectionId(0, x - 16, y, z);
        cover.publish(fine, true);
        var masks = cover.meshMasks();
        assertEquals(1, masks.size());
        var words = masks.get(coarse);
        int bit = x + 16 * (z + 16 * y);
        assertEquals(128, words.length);
        assertEquals(4095, java.util.Arrays.stream(words).map(Integer::bitCount).sum());
        assertEquals(0, words[bit >>> 5] & 1 << (bit & 31));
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

    @Test
    void detectsPartialHolesAndFullyCoveredDescendants() {
        var cover = new LodDrawCover();
        long region = WorldEngine.getWorldSectionId(1, -1, 0, 0);
        long parent = WorldEngine.getWorldSectionId(2, -1, 0, 0);
        assertFalse(cover.covers(region));
        cover.publish(parent, true);
        assertTrue(cover.covers(region));
        cover.retain(key -> false);
        for (int i = 0; i < 8; i++) {
            assertFalse(cover.covers(region));
            cover.publish(WorldEngine.getWorldSectionId(0, -2 + (i & 1), i >> 2, (i >> 1) & 1), i > 0);
        }
        assertTrue(cover.covers(region));
        assertFalse(cover.covers(parent));
    }

    @Test
    void liveEditCanEmptyAReplacedParentWithoutErasingItsFineNeighbor() {
        var cover = new LodDrawCover();
        long coarse = WorldEngine.getWorldSectionId(1, 0, 0, 0);
        long fine = WorldEngine.getWorldSectionId(0, 1, 0, 0);
        cover.publish(coarse, true);
        cover.publish(fine, true);

        assertTrue(cover.clearMesh(coarse));
        assertFalse(cover.draws(coarse));
        assertEquals(LodDrawCover.NO_MESH, cover.at(0, 0, 0));
        assertEquals(fine, cover.at(1, 0, 0));
        assertTrue(cover.meshMasks().isEmpty());

        assertTrue(cover.retain(key -> key == fine));
        assertEquals(LodDrawCover.NO_COVER, cover.at(0, 0, 0));
        assertEquals(fine, cover.at(1, 0, 0));
    }

    @Test
    void detectsFinerMeshesWithoutMistakingClippedParentsOrEmptyChildrenForFineDraws() {
        var cover = new LodDrawCover();
        long parent = WorldEngine.getWorldSectionId(2, -1, 0, 0);
        long child = WorldEngine.getWorldSectionId(1, -2, 0, 0);
        long fine = WorldEngine.getWorldSectionId(0, -4, 0, 0);

        cover.publish(parent, true);
        cover.publish(fine, false);
        assertFalse(cover.hasFinerMesh(parent));
        assertFalse(cover.hasFinerMesh(child));

        cover.publish(fine, true);
        assertTrue(cover.hasFinerMesh(parent));
        assertTrue(cover.hasFinerMesh(child));

        cover.publish(child, true);
        assertFalse(cover.draws(fine));
        assertFalse(cover.hasFinerMesh(child));
        assertTrue(cover.hasFinerMesh(parent));
    }
}
