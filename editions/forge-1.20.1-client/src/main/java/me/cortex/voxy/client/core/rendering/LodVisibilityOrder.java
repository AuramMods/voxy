package me.cortex.voxy.client.core.rendering;

import it.unimi.dsi.fastutil.longs.Long2LongLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import me.cortex.voxy.common.world.WorldEngine;

import java.util.concurrent.TimeUnit;
import java.util.function.LongConsumer;
import java.util.function.LongPredicate;

/** Briefly holds newly built meshes that would leave a gap on their camera-facing side. */
final class LodVisibilityOrder {
    static final long MAX_WAIT_NANOS = TimeUnit.MILLISECONDS.toNanos(250);
    private static final int MAX_DEFERRED = 128;

    private final Long2LongLinkedOpenHashMap deferred = new Long2LongLinkedOpenHashMap();
    private final LongArrayList ordered = new LongArrayList();

    record Center(int x, int y, int z) {
        static Center from(LodDemandView view) {
            return new Center((int) Math.floor(view.x() / 32.0),
                    clamp((int) Math.floor(view.y() / 32.0), view.minY() >> 5, (view.maxY() - 1) >> 5),
                    (int) Math.floor(view.z() / 32.0));
        }

        long horizontalDistanceSquared(long key) {
            int detail = WorldEngine.getLevel(key);
            int side = 1 << detail;
            int minX = WorldEngine.getX(key) << detail;
            int minZ = WorldEngine.getZ(key) << detail;
            long dx = this.x - clamp(this.x, minX, minX + side - 1);
            long dz = this.z - clamp(this.z, minZ, minZ + side - 1);
            return dx * dx + dz * dz;
        }

        boolean hasPendingInwardNeighbor(long key, LodDrawCover cover, LongPredicate wanted,
                                         LongPredicate unavailable) {
            int detail = WorldEngine.getLevel(key);
            int side = 1 << detail;
            int minX = WorldEngine.getX(key) << detail;
            int minY = WorldEngine.getY(key) << detail;
            int minZ = WorldEngine.getZ(key) << detail;
            int edgeX = clamp(this.x, minX, minX + side - 1);
            int edgeY = clamp(this.y, minY, minY + side - 1);
            int edgeZ = clamp(this.z, minZ, minZ + side - 1);
            // Probe the nearest point across each inward face. The neighbor can have a different detail.
            return (edgeX != this.x && pendingAt(edgeX + Integer.compare(this.x, edgeX), edgeY, edgeZ,
                    cover, wanted, unavailable))
                    || (edgeZ != this.z && pendingAt(edgeX, edgeY, edgeZ + Integer.compare(this.z, edgeZ),
                    cover, wanted, unavailable));
        }
    }

    boolean defer(long key, long now) {
        if (this.deferred.containsKey(key)) return true;
        if (this.deferred.size() >= MAX_DEFERRED) return false;
        this.deferred.put(key, now + MAX_WAIT_NANOS);
        return true;
    }

    void remove(long key) {
        this.deferred.remove(key);
    }

    void release(long now, boolean coverageChanged, Center center, LongPredicate ready, LongConsumer publish) {
        if (this.deferred.isEmpty()) return;
        if (!coverageChanged && now - this.deferred.get(this.deferred.firstLongKey()) < 0) return;
        this.ordered.clear();
        this.ordered.addAll(this.deferred.keySet());
        // A single pass can release a whole run when its nearest section finishes.
        this.ordered.unstableSort((a, b) -> Long.compare(center.horizontalDistanceSquared(a), center.horizontalDistanceSquared(b)));
        for (int i = 0; i < this.ordered.size(); i++) {
            long key = this.ordered.getLong(i);
            if (now - this.deferred.get(key) >= 0 || ready.test(key)) {
                this.deferred.remove(key);
                publish.accept(key);
            }
        }
    }

    private static boolean pendingAt(int x, int y, int z, LodDrawCover cover, LongPredicate wanted,
                                     LongPredicate unavailable) {
        if (cover.at(x, y, z) != LodDrawCover.NO_COVER) return false;
        for (int detail = 0; detail <= WorldEngine.MAX_LOD_LAYER; detail++) {
            long key = WorldEngine.getWorldSectionId(detail, x >> detail, y >> detail, z >> detail);
            if (wanted.test(key)) return !unavailable.test(key);
        }
        return false;
    }

    private static int clamp(int value, int min, int max) {
        return Math.min(max, Math.max(min, value));
    }
}
