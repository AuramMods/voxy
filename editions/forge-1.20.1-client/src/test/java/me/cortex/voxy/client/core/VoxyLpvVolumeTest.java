package me.cortex.voxy.client.core;

import me.cortex.voxy.common.world.WorldSection;
import me.cortex.voxy.common.world.other.Mapper;
import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.Test;

import java.nio.ShortBuffer;

import static org.junit.jupiter.api.Assertions.*;

class VoxyLpvVolumeTest {
    @Test
    void preservesBlissPaletteIdsAndClassifiesUnmappedLights() {
        assertEquals(244, VoxyLpvVolume.materialId(244, 10));
        assertEquals(1, VoxyLpvVolume.materialId(-1, 0));
        assertEquals(200, VoxyLpvVolume.materialId(0, 1));
        assertEquals(214, VoxyLpvVolume.materialId(2048, 15));
    }

    @Test
    void copiesCachedBlocksIntoTextureOrderAndLeavesLoadedChunksToVanilla() {
        int side = 32;
        var request = new VoxyLpvVolume.Request(-18, -8, 13, side, 1, -64, 320,
                key -> key == ChunkPos.asLong(-2, 0));
        var source = new long[WorldSection.SECTION_VOLUME];
        // The section starts at (-32, 0, 0). The first emitter is inside the loaded chunk.
        source[WorldSection.getIndex(15, 2, 14)] = Mapper.composeMappingId((byte) 0, 4, 0);
        source[WorldSection.getIndex(16, 2, 14)] = Mapper.composeMappingId((byte) 0, 5, 0);
        source[WorldSection.getIndex(19, 6, 17)] = Mapper.composeMappingId((byte) 0, 6, 0);

        var pixels = ShortBuffer.allocate(side * side * side);
        assertTrue(VoxyLpvVolume.copySection(source, -32, 0, 0, request, id -> 240 + id, pixels));
        assertEquals(0, pixels.get(1 + side * (10 + side)));
        assertEquals(245, pixels.get(2 + side * (10 + side)));
        assertEquals(246, pixels.get(5 + side * (14 + 4 * side)));
    }
}
