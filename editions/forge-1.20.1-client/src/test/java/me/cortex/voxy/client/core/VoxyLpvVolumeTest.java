package me.cortex.voxy.client.core;

import me.cortex.voxy.common.world.WorldSection;
import me.cortex.voxy.common.world.other.Mapper;
import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.Test;

import java.nio.ShortBuffer;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

class VoxyLpvVolumeTest {
    @Test
    void cachedBlockRunsPreserveTwentyBitIdsAcrossLongRunsAndIgnoreLightingAndBiome() {
        long[] voxels = new long[WorldSection.SECTION_VOLUME];
        int[] scratch = new int[voxels.length];
        Arrays.fill(voxels, Mapper.composeMappingId((byte) 1, 0xfffff, 2));
        int[] runs = VoxyLpvVolume.encodeBlockRuns(voxels, scratch);
        assertEquals(voxels.length / 4096, runs.length);
        var saved = new VoxyLpvVolume.CachedSection(runs, 15, true);
        Arrays.fill(voxels, Mapper.composeMappingId((byte) 37, 0xfffff, 18));
        assertTrue(saved.matches(voxels));
        voxels[4096] = Mapper.composeMappingId((byte) 37, 0x7ffff, 18);
        assertFalse(saved.matches(voxels));
        for (int i = 0; i < voxels.length; i++) {
            voxels[i] = Mapper.composeMappingId((byte) 0, 1 + (i & 1), 0);
        }
        var alternating = VoxyLpvVolume.encodeBlockRuns(voxels, scratch);
        assertEquals(voxels.length, alternating.length);
        assertTrue(new VoxyLpvVolume.CachedSection(alternating, 15, true).matches(voxels));
        assertEquals(0xfffff, runs[0] >>> 12);
    }

    @Test
    void preservesBlissPaletteIdsAndClassifiesUnmappedLights() {
        assertEquals(244, VoxyLpvVolume.materialId(244, 10, false));
        assertEquals(1, VoxyLpvVolume.materialId(-1, 0, true));
        assertEquals(0, VoxyLpvVolume.materialId(-1, 0, false));
        assertEquals(200, VoxyLpvVolume.materialId(0, 1, false));
        assertEquals(214, VoxyLpvVolume.materialId(2048, 15, true));
    }

    @Test
    void mergesClientAndCachedBlocksAndIgnoresStaleCachedBlocksInLoadedChunks() {
        int side = 32;
        var request = new VoxyLpvVolume.Request(-18, -8, 13, side, 1, -64, 320,
                key -> key == ChunkPos.asLong(-2, 0));
        var source = new long[WorldSection.SECTION_VOLUME];
        // The cached section starts at (-32, 0, 0) and contains a stale light in the loaded chunk.
        source[WorldSection.getIndex(15, 2, 14)] = Mapper.composeMappingId((byte) 0, 4, 0);
        source[WorldSection.getIndex(16, 2, 14)] = Mapper.composeMappingId((byte) 0, 5, 0);
        source[WorldSection.getIndex(19, 6, 17)] = Mapper.composeMappingId((byte) 0, 6, 0);

        var pixels = ShortBuffer.allocate(side * side * side);
        assertTrue(VoxyLpvVolume.copySection(source, -32, 0, 0, request, id -> 240 + id, pixels));
        assertEquals(0, pixels.get(1 + side * (10 + side)));
        int liveEmitter = 14 + 16 * (15 + 16 * 3);
        int liveSolid = 15 + 16 * (15 + 16 * 3);
        assertTrue(VoxyLpvVolume.copyClientSection(-32, 0, 0, request,
                index -> index == liveEmitter ? 647 : index == liveSolid ? 1 : 0, pixels));
        assertEquals(0, pixels.get(1 + side * (10 + side)));
        assertEquals(647, pixels.get(side * (11 + 2 * side)));
        assertEquals(1, pixels.get(1 + side * (11 + 2 * side)));
        assertEquals(245, pixels.get(2 + side * (10 + side)));
        assertEquals(246, pixels.get(5 + side * (14 + 4 * side)));
    }
}
