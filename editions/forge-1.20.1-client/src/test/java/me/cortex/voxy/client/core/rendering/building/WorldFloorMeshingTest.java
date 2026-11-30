package me.cortex.voxy.client.core.rendering.building;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class WorldFloorMeshingTest {
    @Test
    void resolvesTheDimensionFloorInsideBothFineAndCoarseSections() {
        assertEquals(0, RenderDataFactory.worldFloorLayer(-64, -2, 0));
        assertEquals(0, RenderDataFactory.worldFloorLayer(-64, -1, 1));
        assertEquals(16, RenderDataFactory.worldFloorLayer(-64, -1, 2));
        assertEquals(28, RenderDataFactory.worldFloorLayer(-64, -1, 4));
        assertEquals(0, RenderDataFactory.worldFloorLayer(0, 0, 4));
        assertEquals(16, RenderDataFactory.worldFloorLayer(48, 1, 0));
    }

    @Test
    void adjacentSectionsHaveNoFloorVoxel() {
        assertEquals(-32, RenderDataFactory.worldFloorLayer(-64, -1, 0));
        assertEquals(32, RenderDataFactory.worldFloorLayer(-64, -3, 0));
        assertEquals(0, RenderDataFactory.bedrockFloorLayers(-64, -1, 0));
        assertEquals(0, RenderDataFactory.bedrockFloorLayers(-64, -3, 0));
    }

    @Test
    void marksOnlyVoxelsOverlappingTheBedrockBand() {
        assertEquals(0b11111, RenderDataFactory.bedrockFloorLayers(-64, -2, 0));
        assertEquals(0b11 << 16, RenderDataFactory.bedrockFloorLayers(-64, -1, 2));
        assertEquals(1 << 28, RenderDataFactory.bedrockFloorLayers(-64, -1, 4));
        assertEquals(0b11111 << 16, RenderDataFactory.bedrockFloorLayers(48, 1, 0));
    }
}
