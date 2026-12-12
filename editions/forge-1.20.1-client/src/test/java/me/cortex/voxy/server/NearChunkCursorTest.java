package me.cortex.voxy.server;

import me.cortex.voxy.common.world.WorldEngine;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;

import java.util.HashSet;

import static org.junit.jupiter.api.Assertions.*;

class NearChunkCursorTest {
    @Test
    void keepsCoarseTilesFirstAndPrefersTheViewForRefinement() {
        long behind = WorldEngine.getWorldSectionId(1, -1, 0, 0);
        long ahead = WorldEngine.getWorldSectionId(1, 1, 0, 0);
        long coarse = WorldEngine.getWorldSectionId(4, -1, 0, 0);
        long[] keys = {behind, ahead, coarse};
        LodSectionCursor.preferVisible(keys, 0, keys.length, new ChunkPos(0, 0), new Vec3(1, 0, 0));
        assertArrayEquals(new long[]{coarse, ahead, behind}, keys);
    }

    @Test
    void authorizesDistantGeometryAndLimitsFineTilesToNearbyPlayers() {
        var start = new ChunkPos(0, 0);
        long fullDetail = WorldEngine.getWorldSectionId(0, 25, 0, 0);
        long halfway = WorldEngine.getWorldSectionId(1, 12, 0, 0);
        long distant = WorldEngine.getWorldSectionId(3, 3, 0, 0);
        long horizon = WorldEngine.getWorldSectionId(4, 4, 0, 0);
        assertFalse(LodSectionCursor.inRange(fullDetail, start, 128));
        assertFalse(LodSectionCursor.inRange(halfway, start, 128));
        assertTrue(LodSectionCursor.inRange(distant, start, 128));
        assertTrue(LodSectionCursor.inRange(horizon, start, 128));
        assertTrue(LodSectionCursor.inRange(fullDetail, new ChunkPos(40, 0), 128));
    }

    @Test
    void enumeratesEveryChunkInDistanceOrderAtNegativeCoordinates() {
        var center = new ChunkPos(-7, -8);
        var cursor = new NearChunkCursor(center, 3);
        assertEquals(center, cursor.peek().position());
        var positions = new HashSet<ChunkPos>();
        long previous = 0;
        while (cursor.peek() != null) {
            var next = cursor.peek();
            assertTrue(positions.add(next.position()));
            assertTrue(next.distanceSquared() >= previous && next.distanceSquared() <= 9);
            previous = next.distanceSquared();
            cursor.advance();
        }
        assertEquals(29, positions.size());
    }

    @Test
    void outerPassVisitsOnlyNewColumnsInDistanceOrder() {
        var center = new ChunkPos(-7, 11);
        var disk = new NearChunkCursor(center, 46);
        var ring = new NearChunkCursor(center, 46, 24);
        var inner = new NearChunkCursor(center, 24);
        var expected = new HashSet<ChunkPos>();
        while (disk.peek() != null) {
            if (disk.peek().distanceSquared() > 24 * 24) expected.add(disk.peek().position());
            disk.advance();
        }
        assertEquals(disk.size() - inner.size(), ring.size());
        assertEquals(expected.size(), ring.size());
        long previous = 24 * 24;
        while (ring.peek() != null) {
            var next = ring.peek();
            assertTrue(expected.remove(next.position()));
            assertTrue(next.distanceSquared() >= previous);
            previous = next.distanceSquared();
            ring.advance();
        }
        assertTrue(expected.isEmpty());
    }

    @Test
    void clipsAnElevatedObserverToTheFaceAcrossLayeredPasses() {
        var center = new ChunkPos(-3, 0);
        var bounds = new GenerationCoverage.Bounds(-2, 1, -2, 2);
        var area = new GenerationCoverage.Area(center, 5, bounds, 9);
        var cursor = new NearChunkCursor(area, 4);
        var expected = new HashSet<ChunkPos>();
        for (int x = -2; x <= 1; x++) {
            for (int z = -2; z <= 2; z++) {
                int distance = (x + 3) * (x + 3) + z * z + 9;
                if (distance > 16 && distance <= 25) expected.add(new ChunkPos(x, z));
            }
        }
        assertEquals(expected.size(), cursor.size());
        long previous = 16;
        while (cursor.peek() != null) {
            var next = cursor.peek();
            assertTrue(expected.remove(next.position()));
            assertEquals(area.distance(next.position()), next.distanceSquared());
            assertTrue(next.distanceSquared() >= previous);
            previous = next.distanceSquared();
            cursor.advance();
        }
        assertTrue(expected.isEmpty());
        assertNull(new NearChunkCursor(area.withRadius(2), 0).peek());
    }

    @Test
    void generationFollowsTheLookDirectionWithoutSkippingNearerBands() {
        var center = new ChunkPos(-11, 24);
        var cursor = new GenerationChunkCursor(new GenerationCoverage.Area(center, 6), 0);
        var south = GenerationChunkCursor.View.fromYaw(0);
        var north = GenerationChunkCursor.View.fromYaw(180);

        assertEquals(center, cursor.peek(south).position());
        cursor.advance(center);
        assertEquals(new ChunkPos(-11, 25), cursor.peek(south).position());
        assertEquals(new ChunkPos(-11, 23), cursor.peek(north).position());

        var seen = new HashSet<ChunkPos>();
        int previousBand = 0;
        var next = cursor.peek(north);
        while (next != null) {
            int band = (int) Math.sqrt(next.distanceSquared()) / 2;
            assertTrue(band >= previousBand);
            assertTrue(seen.add(next.position()));
            previousBand = band;
            cursor.advance(next.position());
            next = cursor.peek(seen.size() % 2 == 0 ? north : south);
        }
        assertEquals(112, seen.size());
    }

    @Test
    void aScanIsUnfinishedUntilTheLastLookaheadCandidateIsHandled() {
        var cursor = new GenerationChunkCursor(new GenerationCoverage.Area(new ChunkPos(0, 0), 1), 0);
        var view = GenerationChunkCursor.View.OMNIDIRECTIONAL;
        assertFalse(cursor.isExhausted());
        for (int i = 0; i < 5; i++) {
            var next = cursor.peek(view);
            assertNotNull(next);
            assertFalse(cursor.isExhausted());
            cursor.advance(next.position());
        }
        assertTrue(cursor.isExhausted());
    }

    @Test
    void nearbyPlayersHavePriorityOverAnOnlineBaseAnchor() {
        var center = new ChunkPos(0, 0);
        var view = GenerationChunkCursor.View.fromYaw(90);
        assertTrue(view.priority(center, new ChunkPos(12, 0), 144)
                < GenerationChunkCursor.View.ONLINE_BASE.priority(center, center, 0));
    }
}
