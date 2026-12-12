package me.cortex.voxy.server;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashSet;
import java.util.List;

import static me.cortex.voxy.server.ChunkyIdleGeneration.Status.COMPLETE;
import static me.cortex.voxy.server.ChunkyIdleGeneration.Status.NATIVE;
import static me.cortex.voxy.server.ChunkyIdleGeneration.Status.OWNED;
import static me.cortex.voxy.server.ChunkyIdleGeneration.Status.WAITING;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.fail;

class IdleTerrainSchedulerTest {
    @Test
    void startsNextChunkyAreaWhileTheCompletedAreasSavedScanIsStillQueued() {
        var pendingPremesh = new LinkedHashSet<String>();
        var anchors = List.of("overworld", "nether", "end");
        var next = IdleTerrainScheduler.select(anchors, anchor -> !pendingPremesh.contains(anchor), anchor -> switch (anchor) {
            case "overworld" -> COMPLETE;
            case "nether" -> OWNED;
            default -> fail("Only one Chunky area can own generation");
        }, pendingPremesh::add);

        assertEquals(List.of("overworld"), List.copyOf(pendingPremesh));
        assertEquals(new IdleTerrainScheduler.Selection<>("nether", OWNED), next);
        assertEquals(next, IdleTerrainScheduler.select(anchors, anchor -> !pendingPremesh.contains(anchor), anchor -> {
            assertEquals("nether", anchor);
            return OWNED;
        }, anchor -> fail("Do not enqueue the overworld scan again")));
    }

    @Test
    void preservesNativeFallbackAndWaitsForTheCurrentTaskToYield() {
        for (var status : List.of(NATIVE, WAITING)) {
            var next = IdleTerrainScheduler.select(List.of("overworld", "nether"), anchor -> true, anchor -> {
                assertEquals("overworld", anchor);
                return status;
            }, anchor -> fail("Only a completed Chunky task can queue a saved scan"));
            assertEquals(new IdleTerrainScheduler.Selection<>("overworld", status), next);
        }
    }
}
