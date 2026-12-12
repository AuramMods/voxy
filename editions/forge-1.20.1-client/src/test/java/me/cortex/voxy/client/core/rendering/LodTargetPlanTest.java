package me.cortex.voxy.client.core.rendering;

import me.cortex.voxy.common.world.WorldEngine;
import org.joml.FrustumIntersection;
import org.joml.Matrix4f;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class LodTargetPlanTest {
    @Test
    void sharesOneFrontierAcrossDistantStorageStrips() {
        var views = new java.util.ArrayList<LodDemandView>();
        for (int x : new int[]{0, 640, -10000000}) {
            var bounds = new net.minecraft.world.phys.AABB(x - 32, 0, -32, x + 32, 32, 32);
            views.add(new LodDemandView(x, 16, 0, 0, 32, 96, 8, null, bounds, java.util.List.of()));
        }
        var combined = new LodDemandView(0, 16, 0, 0, 32, 96, 8, null, null, views);
        var plan = LodTargetPlan.select(combined, () -> false);
        var expected = new HashSet<Long>();
        for (var view : views) expected.addAll(keys(LodTargetPlan.select(view, () -> false)));
        assertEquals(12, expected.size());
        assertEquals(expected, keys(plan));
        assertEquals(12, plan.stage(0).size());
        assertEquals(0, LodTargetPlan.offscreen(combined, 96, expected::contains, () -> false).length);
    }

    @Test
    void offscreenWindowBatchesDownloadsAndBuildsWhileEarlierDataIsPending() {
        long[] keys = new long[6];
        for (int i = 0; i < keys.length; i++) keys[i] = WorldEngine.getWorldSectionId(0, i, 0, 0);
        var states = new LodStageScheduler.State[]{LodStageScheduler.State.WAITING,
                LodStageScheduler.State.NEEDS_DATA, LodStageScheduler.State.NEEDS_DATA,
                LodStageScheduler.State.NEEDS_DATA, LodStageScheduler.State.NEEDS_MESH,
                LodStageScheduler.State.NEEDS_MESH};
        var builds = new java.util.ArrayList<Long>();
        var requests = new java.util.ArrayList<long[]>();
        int cursor = DirectLodTerrain.admitWarmWindow(keys, 0, 2, 1, 0,
                key -> states[WorldEngine.getX(key)], builds::add, requests::add);
        assertEquals(0, cursor);
        assertEquals(java.util.List.of(keys[4]), builds);
        assertEquals(1, requests.size());
        assertArrayEquals(new long[]{keys[1], keys[2]}, requests.get(0));

        java.util.Arrays.fill(states, LodStageScheduler.State.EMPTY);
        states[5] = LodStageScheduler.State.NEEDS_MESH;
        cursor = DirectLodTerrain.admitWarmWindow(keys, cursor, 0, 1, 0,
                key -> states[WorldEngine.getX(key)], builds::add, requests::add);
        assertEquals(keys.length, cursor);
        assertEquals(java.util.List.of(keys[4], keys[5]), builds);
        assertEquals(1, requests.size());
    }

    @Test
    void warmsNearestHiddenTilesWithinRangeThatCanBeReusedWhenTurning() {
        var projection = new Matrix4f().perspective(1.2f, 1.5f, 0.1f, 2048);
        var view = new LodDemandView(4, 10, 12, 0, 32, 512, 1, new FrustumIntersection(projection));
        var turned = new LodDemandView(view.x(), view.y(), view.z(), view.minY(), view.maxY(), view.radius(),
                view.detailScaleSquared(), new FrustumIntersection(new Matrix4f(projection).rotateY((float) Math.PI)));
        var visible = keys(LodTargetPlan.select(view, () -> false));
        var nextVisible = keys(LodTargetPlan.select(turned, () -> false));
        var warm = LodTargetPlan.offscreen(view, 128, visible::contains, () -> false);
        var radial = view.omnidirectional(128);

        boolean reusable = false;
        double previous = -1;
        for (long key : warm) {
            assertFalse(visible.contains(key));
            double distance = radial.visibleDistanceSquared(key);
            assertTrue(Double.isFinite(distance) && distance >= previous);
            previous = distance;
            reusable |= nextVisible.contains(key);
        }
        assertTrue(reusable);
        assertNull(LodTargetPlan.offscreen(view, 128, visible::contains, () -> true));
    }

    @Test
    void selectsOneDetailForEachVisibleAreaWithoutAncestors() {
        var view = new LodDemandView(-15.25, 20, -37.5, -64, 120, 352, 4, wideFrustum());
        var plan = LodTargetPlan.select(view, () -> false);
        var keys = keys(plan);
        assertFalse(plan.stage(0).isEmpty());
        assertFalse(plan.stage(1).isEmpty());
        assertFalse(plan.stage(2).isEmpty());

        for (long key : keys) {
            int detail = WorldEngine.getLevel(key);
            int x = WorldEngine.getX(key);
            int y = WorldEngine.getY(key);
            int z = WorldEngine.getZ(key);
            assertFalse(view.refines(detail, view.visibleDistanceSquared(key)));
            while (detail < WorldEngine.MAX_LOD_LAYER) {
                long parent = WorldEngine.getWorldSectionId(++detail, x >>= 1, y >>= 1, z >>= 1);
                assertFalse(keys.contains(parent));
            }
        }
        for (int z = -10; z <= 8; z++) for (int x = -9; x <= 8; x++) for (int y = -2; y < 4; y++) {
            if (!Double.isFinite(view.visibleDistanceSquared(0, x, y, z))) continue;
            int cover = 0;
            for (int detail = 0; detail <= WorldEngine.MAX_LOD_LAYER; detail++) {
                if (keys.contains(WorldEngine.getWorldSectionId(detail, x >> detail, y >> detail, z >> detail))) cover++;
            }
            assertEquals(1, cover);
        }
    }

    @Test
    void zoomRefinesDirectlyAndStagesStayNearestFirst() {
        var wide = new LodDemandView(0, 0, 0, 0, 32, 220, 1, wideFrustum());
        var zoom = new LodDemandView(0, 0, 0, 0, 32, 220, 25, wideFrustum());
        var initial = LodTargetPlan.select(wide, () -> false);
        var closer = LodTargetPlan.select(zoom, () -> false);
        long detailKey = WorldEngine.getWorldSectionId(0, 3, 0, 0);
        assertFalse(keys(initial).contains(detailKey));
        assertTrue(keys(closer).contains(detailKey));
        for (int detail = 0; detail <= WorldEngine.MAX_LOD_LAYER; detail++) {
            double previous = -1;
            for (var target : closer.stage(detail)) {
                assertTrue(target.distanceSquared() >= previous);
                previous = target.distanceSquared();
            }
        }
        assertNull(LodTargetPlan.select(zoom, () -> true));
    }

    @Test
    void portalCamerasAddDistantCoverageAndShareTheFinestOverlappingFrontier() {
        var main = new LodDemandView(0, 16, 0, 0, 32, 220, 1, wideFrustum());
        var nearPortal = new LodDemandView(122, 16, 0, 0, 32, 96, 1, wideFrustum());
        var farPortal = new LodDemandView(760, 16, 16, 0, 32, 96, 1, wideFrustum());
        var demand = new LodDemandSet(List.of(main, nearPortal, farPortal), true);
        var all = keys(LodTargetPlan.select(demand, () -> false, null));
        long mainTile = WorldEngine.getWorldSectionId(0, 0, 0, 0);
        long overlap = WorldEngine.getWorldSectionId(0, 3, 0, 0);
        long distant = WorldEngine.getWorldSectionId(0, 23, 0, 0);

        assertTrue(all.contains(mainTile));
        assertFalse(keys(LodTargetPlan.select(main, () -> false)).contains(overlap));
        assertTrue(all.contains(overlap));
        assertTrue(all.contains(distant));
        assertTrue(demand.visibleThroughPortal(distant));
        assertFalse(Double.isFinite(main.visibleDistanceSquared(distant)));
        assertNull(LodTargetPlan.select(demand, () -> true, null));
        for (long key : all) {
            int x = WorldEngine.getX(key), y = WorldEngine.getY(key), z = WorldEngine.getZ(key);
            for (int detail = WorldEngine.getLevel(key) + 1; detail <= WorldEngine.MAX_LOD_LAYER; detail++) {
                assertFalse(all.contains(WorldEngine.getWorldSectionId(detail, x >>= 1, y >>= 1, z >>= 1)));
            }
        }
    }

    @Test
    void recheckingRejectingPlanesMatchesFreshSelectionThroughTurnsAndTeleports() {
        var rejections = new LodTargetPlan.FrustumRejections();
        for (int i = 0; i < 80; i++) {
            double x = (i < 40 ? 3320.5 : -2070) + 0.85 * i;
            double z = -2263.5 + 0.41 * i;
            var frustum = new FrustumIntersection(new Matrix4f().perspective(1.33f, 1.95f, 0.1f, 2900)
                    .rotateX(0.45f).rotateY(i * 0.069f));
            var view = new LodDemandView(x, 95, z, -64, 576, 2600, 9, frustum);
            var expected = LodTargetPlan.select(view, () -> false);
            if (i == 16) assertNull(LodTargetPlan.select(view, () -> true, rejections));
            var actual = LodTargetPlan.select(view, () -> false, rejections);
            for (int detail = 0; detail <= WorldEngine.MAX_LOD_LAYER; detail++) {
                assertEquals(expected.stage(detail), actual.stage(detail), "view " + i + ", detail " + detail);
            }
        }
    }

    private static Set<Long> keys(LodTargetPlan plan) {
        var keys = new HashSet<Long>();
        for (int detail = 0; detail <= WorldEngine.MAX_LOD_LAYER; detail++) {
            for (var target : plan.stage(detail)) assertTrue(keys.add(target.key()));
        }
        return keys;
    }

    private static FrustumIntersection wideFrustum() {
        return new FrustumIntersection(new Matrix4f().ortho(-1024, 1024, -1024, 1024, -1024, 1024));
    }
}
