package me.cortex.voxy.client.core.rendering;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import me.cortex.voxy.common.world.WorldEngine;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.function.LongConsumer;
import java.util.function.LongPredicate;

import static org.junit.jupiter.api.Assertions.*;

class LodVisibilityOrderTest {
    @Test
    void revealsReadySectionsOutwardWhenTheCenterFinishesLast() {
        var center = new LodVisibilityOrder.Center(-2, 0, 0);
        var cover = new LodDrawCover();
        var order = new LodVisibilityOrder();
        long near = key(0, -2, 0);
        long middle = key(0, -1, 0);
        long far = key(0, 0, 0);
        var wanted = new LongOpenHashSet(new long[]{near, middle, far});
        var revealed = new ArrayList<Long>();
        LongPredicate ready = key -> !center.hasPendingInwardNeighbor(key, cover, wanted::contains, ignored -> false);
        LongConsumer publish = key -> {
            cover.publish(key, true);
            revealed.add(key);
        };

        assertTrue(order.defer(far, 0));
        assertTrue(order.defer(middle, 1));
        order.release(2, true, center, ready, publish);
        assertTrue(revealed.isEmpty());
        assertEquals(LodDrawCover.NO_COVER, cover.at(0, 0, 0));

        publish.accept(near);
        order.release(3, true, center, ready, publish);
        assertEquals(List.of(near, middle, far), revealed);
    }

    @Test
    void bothInwardFacesCanUseMixedDetailOrConfirmedEmptyCoverage() {
        var center = new LodVisibilityOrder.Center(-3, 0, -3);
        var cover = new LodDrawCover();
        long target = key(1, 0, 0);
        long west = key(0, -1, 0);
        long north = key(1, 0, -1);
        var wanted = new LongOpenHashSet(new long[]{target, west, north});

        assertTrue(center.hasPendingInwardNeighbor(target, cover, wanted::contains, ignored -> false));
        cover.publish(west, false);
        assertTrue(center.hasPendingInwardNeighbor(target, cover, wanted::contains, ignored -> false));
        assertFalse(center.hasPendingInwardNeighbor(target, cover, wanted::contains, key -> key == north));
        cover.publish(north, true);
        assertFalse(center.hasPendingInwardNeighbor(target, cover, wanted::contains, ignored -> false));
    }

    @Test
    void timeoutStillReleasesWorkAfterAReplan() {
        var order = new LodVisibilityOrder();
        var beforeTurn = new LodVisibilityOrder.Center(0, 0, 0);
        var afterTurn = new LodVisibilityOrder.Center(-1, 0, 0);
        var revealed = new ArrayList<Long>();
        long key = key(0, 1, 0);
        long deadline = LodVisibilityOrder.MAX_WAIT_NANOS;
        assertTrue(order.defer(key, 0));
        order.release(deadline - 2, false, beforeTurn, stillWaiting -> fail("checked before a change or timeout"), revealed::add);

        assertTrue(order.defer(key, deadline - 1));
        order.release(deadline - 1, true, afterTurn, ignored -> false, revealed::add);
        assertTrue(revealed.isEmpty());
        order.release(deadline, false, afterTurn, ignored -> false, revealed::add);
        assertEquals(List.of(key), revealed);
    }

    private static long key(int detail, int x, int z) {
        return WorldEngine.getWorldSectionId(detail, x, 0, z);
    }
}
