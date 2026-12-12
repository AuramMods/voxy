package me.cortex.voxy.server;

import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TerrainLayersTest {
    @Test
    void halvesTheConfiguredRadiusWithIntegerDivisionAndAnInclusiveMinimum() {
        assertEquals(List.of(32, 64, 128, 256, 512), TerrainLayers.create(512, true).radii());
        assertEquals(List.of(46, 93, 186, 372), TerrainLayers.create(372, true).radii());
        assertEquals(List.of(24, 48), TerrainLayers.create(48, true).radii());
        assertEquals(List.of(47), TerrainLayers.create(47, true).radii());
        assertEquals(List.of(8), TerrainLayers.create(8, true).radii());
    }

    @Test
    void newNetherBaseCatchesUpBeforeAnyTargetCanResumeTheLargerPass() {
        var layers = TerrainLayers.create(512, true);
        var overworld = layers.firstPending(radius -> radius > 64);
        var netherSpawn = layers.firstPending(radius -> radius > 64);
        assertEquals(128, TerrainLayers.frontier(List.of(overworld, netherSpawn)));
        var newBase = layers.firstPending(radius -> true);
        assertEquals(new TerrainLayers.Step(0, 32), newBase);
        assertEquals(32, TerrainLayers.frontier(List.of(overworld, netherSpawn, newBase)));
        var baseAt32 = layers.firstPending(radius -> radius > 32);
        assertEquals(64, TerrainLayers.frontier(List.of(overworld, netherSpawn, baseAt32)));
        var baseAt64 = layers.firstPending(radius -> radius > 64);
        assertEquals(128, TerrainLayers.frontier(List.of(overworld, netherSpawn, baseAt64)));
        assertEquals(TerrainLayers.Step.COMPLETE, TerrainLayers.frontier(List.of(layers.firstPending(radius -> false))));
    }

    @Test
    void disabledUsesOnlyTheOriginalRadius() {
        var layers = TerrainLayers.create(512, false);
        assertEquals(List.of(512), layers.radii());
        assertEquals(new TerrainLayers.Step(0, 512), layers.firstPending(radius -> true));
        assertEquals(0, layers.previous(512));
    }

    @Test
    void chunkyRejectsTheFinishedInnerDiskAndClipsToTheWorldBorder() {
        var center = new ChunkPos(-9, 25);
        var bounds = new GenerationCoverage.Bounds(-50, 50, -50, 50);
        var target = new ChunkyIdleGeneration.Target(null, center.getMiddleBlockX(), center.getMiddleBlockZ(), 64, 32, bounds);
        assertFalse(target.contains(center.toLong()));
        assertFalse(target.contains(ChunkPos.asLong(23, 25)));
        assertTrue(target.contains(ChunkPos.asLong(24, 25)));
        assertFalse(target.contains(ChunkPos.asLong(-51, 25)));
    }
}
