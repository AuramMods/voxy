package me.cortex.voxy.client.core.rendering;

import org.joml.FrustumIntersection;
import org.joml.Matrix4f;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.HashSet;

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

    @Test
    void fillsUncoveredNextBandWhileNewFineWorkKeepsArriving() {
        var view = new LodDemandView(-15, 20, -37, -64, 120, 352, 4,
                new FrustumIntersection(new Matrix4f().ortho(-1024, 1024, -1024, 1024, -1024, 1024)));
        var plan = LodTargetPlan.select(view, () -> false);
        var next = plan.stage(1);
        var drawn = new HashSet<Long>();
        int limit = LodStageScheduler.LOOKAHEAD_LIMIT;
        for (int update = 0; update < 3; update++) {
            long fine = plan.stage(0).get(update).key();
            assertEquals(0, LodStageScheduler.next(plan, key -> key == fine ? WAITING : NEEDS_MESH, 0, 8).detail());
            int remaining = limit - 1;
            var preview = LodStageScheduler.lookahead(plan, 0, key -> NEEDS_MESH,
                    key -> key != next.get(0).key() && !drawn.contains(key), null, 0, 1, 0);
            assertEquals(1, preview.detail());
            assertEquals(0, preview.fetch().length);
            assertArrayEquals(next.subList(1 + update * remaining, 1 + (update + 1) * remaining)
                    .stream().mapToLong(LodTargetPlan.Target::key).toArray(), preview.build());
            for (long key : preview.build()) drawn.add(key);
        }
        assertTrue(LodStageScheduler.lookahead(plan, 0, key -> NEEDS_MESH, key -> true, null, limit, limit, 0).settled());
        assertTrue(LodStageScheduler.lookahead(plan, 0, key -> NEEDS_MESH, key -> false, null, 0, 0, 0).settled());
    }

    @Test
    void putsBoundedNetworkLookaheadAfterTheFirstFineBurst() {
        var view = new LodDemandView(-15, 20, -37, -64, 120, 352, 4,
                new FrustumIntersection(new Matrix4f().ortho(-1024, 1024, -1024, 1024, -1024, 1024)));
        var plan = LodTargetPlan.select(view, () -> false);
        var primary = LodStageScheduler.next(plan, key -> NEEDS_DATA, LodStageScheduler.PRIMARY_BURST + 1, 0);
        var preview = LodStageScheduler.lookahead(plan, primary.detail(), key -> NEEDS_DATA, key -> true, null, 2, 0, 1);
        assertArrayEquals(new long[] {plan.stage(1).get(0).key()}, preview.fetch());
        var ordered = LodStageScheduler.orderFetches(primary.fetch(), preview.fetch());
        int firstCoarse = LodStageScheduler.PRIMARY_BURST;
        assertArrayEquals(java.util.Arrays.copyOf(primary.fetch(), firstCoarse),
                java.util.Arrays.copyOf(ordered, firstCoarse));
        assertEquals(preview.fetch()[0], ordered[firstCoarse]);
        assertEquals(primary.fetch()[firstCoarse], ordered[firstCoarse + 1]);
    }

    @Test
    void admitsOnlyOneCoveredDowngradeAndNeverFetchesItsMissingData() {
        var view = new LodDemandView(-15, 20, -37, -64, 120, 352, 4,
                new FrustumIntersection(new Matrix4f().ortho(-1024, 1024, -1024, 1024, -1024, 1024)));
        var plan = LodTargetPlan.select(view, () -> false);
        var adjacent = plan.stage(1);
        long missing = adjacent.get(0).key();
        long cached = adjacent.get(1).key();
        long uncovered = adjacent.get(2).key();
        var preview = LodStageScheduler.lookahead(plan, 0, key -> key == missing ? NEEDS_DATA : NEEDS_MESH,
                key -> key == uncovered, target -> true, 0, 0, 4);

        assertEquals(cached, preview.downgrade());
        assertArrayEquals(new long[] {cached, uncovered}, preview.build());
        assertEquals(0, preview.fetch().length);

        var throttled = LodStageScheduler.lookahead(plan, 0, key -> NEEDS_MESH,
                key -> key == uncovered, null, 0, 0, 4);
        assertEquals(LodStageScheduler.NO_DOWNGRADE, throttled.downgrade());
        assertArrayEquals(new long[] {uncovered}, throttled.build());
    }
}
