package me.cortex.voxy.client.core.rendering;

import org.joml.FrustumIntersection;
import org.joml.Matrix4f;
import org.junit.jupiter.api.Test;

import java.util.HashMap;

import static me.cortex.voxy.client.core.rendering.LodStageScheduler.State.*;
import static org.junit.jupiter.api.Assertions.*;

class LodStageSchedulerTest {
    @Test
    void waitsForPublicationAndReopensFineWorkAfterCoarserWorkBegins() {
        var view = new LodDemandView(-15, 20, -37, -64, 120, 352, 4,
                new FrustumIntersection(new Matrix4f().ortho(-1024, 1024, -1024, 1024, -1024, 1024)));
        var plan = LodTargetPlan.select(view, () -> false);
        long near = plan.stage(0).get(0).key();
        long nextNear = plan.stage(0).get(1).key();
        long coarse = plan.stage(1).get(0).key();
        var status = new HashMap<Long, LodStageScheduler.State>();
        status.put(near, NEEDS_DATA);
        status.put(nextNear, NEEDS_MESH);
        status.put(coarse, NEEDS_MESH);
        var batch = LodStageScheduler.next(plan, key -> status.getOrDefault(key, DRAWABLE), 1, 1);
        assertEquals(0, batch.detail());
        assertArrayEquals(new long[] {near}, batch.fetch());
        assertArrayEquals(new long[] {nextNear}, batch.build());

        status.put(near, UNAVAILABLE);
        status.put(nextNear, WAITING);
        batch = LodStageScheduler.next(plan, key -> status.getOrDefault(key, DRAWABLE), 1, 1);
        assertEquals(0, batch.detail());
        assertEquals(0, batch.build().length);

        status.put(nextNear, DRAWABLE);
        batch = LodStageScheduler.next(plan, key -> status.getOrDefault(key, DRAWABLE), 1, 1);
        assertEquals(1, batch.detail());
        assertArrayEquals(new long[] {coarse}, batch.build());

        status.put(coarse, WAITING);
        status.put(near, NEEDS_MESH);
        batch = LodStageScheduler.next(plan, key -> status.getOrDefault(key, DRAWABLE), 1, 1);
        assertEquals(0, batch.detail());
        assertArrayEquals(new long[] {near}, batch.build());

        status.put(near, VANILLA);
        status.put(coarse, EMPTY);
        assertTrue(LodStageScheduler.next(plan, key -> status.getOrDefault(key, DRAWABLE), 1, 1).settled());
    }
}
