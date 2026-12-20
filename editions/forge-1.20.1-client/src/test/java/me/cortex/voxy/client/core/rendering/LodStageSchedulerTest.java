package me.cortex.voxy.client.core.rendering;

import me.cortex.voxy.common.world.WorldEngine;
import org.joml.FrustumIntersection;
import org.joml.Matrix4f;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;

import static me.cortex.voxy.client.core.rendering.LodStageScheduler.State.*;
import static org.junit.jupiter.api.Assertions.*;

class LodStageSchedulerTest {
    @Test
    void waitingForFinePublicationDoesNotLeaveFartherVisibleGapsIdle() {
        var view = new LodDemandView(-16, 0, -32, -64, 224, 1024, 4, null);
        var plan = LodTargetPlan.select(view, () -> false);
        var waiting = new int[WorldEngine.MAX_LOD_LAYER + 1];
        long fine = plan.stage(0).get(0).key();
        long adjacent = plan.stage(1).get(0).key();
        long far = plan.stage(3).get(0).key();
        long distant = plan.stage(3).get(1).key();
        var states = new HashMap<>(Map.of(fine, WAITING, adjacent, WAITING, far, NEEDS_MESH, distant, NEEDS_DATA));
        java.util.function.LongFunction<LodStageScheduler.State> status = key -> states.getOrDefault(key, DRAWABLE);
        var primary = LodStageScheduler.next(plan, status, 64, 64);
        var preview = LodStageScheduler.preview(plan, primary, status, key -> true, null, detail -> 0, waiting, 4);
        assertEquals(0, primary.detail());
        assertEquals(3, preview.detail());
        assertArrayEquals(new long[]{far}, preview.build());
        assertArrayEquals(new long[]{distant}, preview.fetch());
        states.put(fine, NEEDS_MESH);
        primary = LodStageScheduler.next(plan, status, 64, 64);
        preview = LodStageScheduler.preview(plan, primary, status, key -> true, null, detail -> 0, waiting, 4);
        assertArrayEquals(new long[]{fine}, primary.build());
        assertFalse(preview.hasWork());
    }

    @Test
    void countsMissingMeshesBeyondTheAdmissionWindowAndAcrossStages() {
        var view = new LodDemandView(-16, 0, -32, -64, 224, 1_024, 16,
                new FrustumIntersection(new Matrix4f().ortho(-2_048, 2_048, -2_048, 2_048, -2_048, 2_048)));
        var plan = LodTargetPlan.select(view, () -> false);
        long vanilla = plan.stage(0).get(0).key();
        long admitted = plan.stage(0).get(1).key();
        long unavailable = plan.stage(1).get(0).key();
        long networkWaiting = plan.stage(1).get(1).key();
        var exceptions = Map.of(vanilla, VANILLA, unavailable, UNAVAILABLE, networkWaiting, WAITING);
        int targets = 0;
        for (int detail = 0; detail <= WorldEngine.MAX_LOD_LAYER; detail++) {
            targets += plan.unorderedStage(detail).size();
        }
        assertTrue(targets > 1_024);
        assertEquals(64, LodStageScheduler.next(plan, key -> NEEDS_MESH, 0, 64).build().length);
        assertEquals(targets - 3, LodStageScheduler.countMeshDemand(plan, key -> key == admitted,
                key -> exceptions.getOrDefault(key, NEEDS_DATA)));
        assertEquals(0, LodStageScheduler.countMeshDemand(plan, key -> false, key -> DRAWABLE));
    }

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

    @Test
    void boundedAdmissionMatchesTheFullOrderWithMixedResidencyAndTies() {
        var view = new LodDemandView(-16, 0, -32, -64, 128, 650, 16,
                new FrustumIntersection(new Matrix4f().ortho(-1024, 1024, -1024, 1024, -1024, 1024)));
        var plan = LodTargetPlan.select(view, () -> false);
        var primary = plan.stage(0);
        var adjacent = plan.stage(1);
        var states = new HashMap<Long, LodStageScheduler.State>();
        for (var target : primary) states.put(target.key(), DRAWABLE);
        for (int i = 0; i < adjacent.size(); i++) {
            states.put(adjacent.get(i).key(), switch (i % 5) {
                case 0 -> NEEDS_MESH;
                case 1, 4 -> NEEDS_DATA;
                case 2 -> WAITING;
                default -> UNAVAILABLE;
            });
        }
        var uncovered = new HashSet<Long>();
        for (int i = 0; i < adjacent.size(); i++) if (i % 4 != 0) uncovered.add(adjacent.get(i).key());
        for (int limit = 1; limit <= LodStageScheduler.LOOKAHEAD_LIMIT; limit++) {
            long covered = adjacent.stream().mapToLong(LodTargetPlan.Target::key)
                    .filter(key -> !uncovered.contains(key) && states.get(key) == NEEDS_MESH)
                    .findFirst().orElseThrow();
            long[] build = adjacent.stream().mapToLong(LodTargetPlan.Target::key)
                    .filter(key -> (key == covered || uncovered.contains(key)) && states.get(key) == NEEDS_MESH)
                    .limit(limit).toArray();
            long[] fetch = adjacent.stream().mapToLong(LodTargetPlan.Target::key)
                    .filter(key -> uncovered.contains(key) && states.get(key) == NEEDS_DATA).limit(limit).toArray();
            int occupied = LodStageScheduler.LOOKAHEAD_LIMIT - limit;
            var preview = LodStageScheduler.lookahead(plan, 0, states::get, uncovered::contains,
                    target -> true, occupied, occupied, limit);
            assertEquals(1, preview.detail());
            assertArrayEquals(fetch, preview.fetch());
            assertArrayEquals(build, preview.build());
            assertEquals(java.util.Arrays.stream(build).anyMatch(key -> key == covered)
                    ? covered : LodStageScheduler.NO_DOWNGRADE, preview.downgrade());
        }
    }
}
