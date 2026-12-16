package me.cortex.voxy.client.core.rendering;

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;

import java.util.function.LongPredicate;
import me.cortex.voxy.common.world.WorldEngine;

/** Disjoint spatial coverage for published meshes, including partially replaced parents. */
public final class LodDrawCover {
    public static final long NO_MESH = Long.MIN_VALUE;
    public static final long NO_COVER = Long.MIN_VALUE + 1;

    @FunctionalInterface
    public interface RegionConsumer {
        void accept(long region, long mesh);
    }

    // Region keys and their mesh keys differ only while an old mesh covers part of its footprint.
    private final Long2LongOpenHashMap regions = new Long2LongOpenHashMap();
    private final Long2IntOpenHashMap descendants = new Long2IntOpenHashMap();
    private final Long2IntOpenHashMap meshRegions = new Long2IntOpenHashMap();
    private static final int[] HIDDEN_MASK = {};
    private final Long2ObjectOpenHashMap<int[]> masks = new Long2ObjectOpenHashMap<>();
    private final LongPredicate resident;

    public LodDrawCover() {
        this(key -> false);
    }

    LodDrawCover(LongPredicate resident) {
        this.resident = resident;
        this.regions.defaultReturnValue(NO_COVER);
    }

    /** Publishes one drawable or confirmed empty target. Pending targets leave existing cover in place. */
    public boolean publish(long key, boolean hasMesh) {
        long newOwner = hasMesh ? key : NO_MESH;
        if (this.regions.get(key) == newOwner) return false;
        long ancestor = key;
        while (WorldEngine.getLevel(ancestor) < WorldEngine.MAX_LOD_LAYER) {
            ancestor = parent(ancestor);
            long owner = this.regions.get(ancestor);
            if (owner == NO_COVER) continue;

            this.removeRegion(ancestor, owner);
            long branch = ancestor;
            while (branch != key) {
                int nextDetail = WorldEngine.getLevel(branch) - 1;
                long next = atDetail(key, nextDetail);
                for (int i = 0; i < 8; i++) {
                    long sibling = child(branch, i);
                    if (sibling != next) this.addRegion(sibling, owner);
                }
                branch = next;
            }
            break;
        }
        this.removeSubtree(key);
        this.addRegion(key, newOwner);
        return true;
    }

    public boolean retain(LongPredicate visible) {
        var discarded = new LongArrayList();
        this.forEachRegion((region, mesh) -> {
            if (!visible.test(region)) discarded.add(region);
        });
        var keys = discarded.iterator();
        while (keys.hasNext()) {
            long key = keys.nextLong();
            this.removeRegion(key, this.regions.get(key));
        }
        return !discarded.isEmpty();
    }

    public boolean clearMesh(long mesh) {
        if (this.meshRegions.remove(mesh) == 0) return false;
        this.refreshHidden(mesh);
        var iterator = this.regions.long2LongEntrySet().fastIterator();
        while (iterator.hasNext()) {
            var entry = iterator.next();
            if (entry.getLongValue() == mesh) entry.setValue(NO_MESH);
        }
        return true;
    }

    public long at(int x, int y, int z) {
        for (int detail = 0; detail <= WorldEngine.MAX_LOD_LAYER; detail++) {
            long key = WorldEngine.getWorldSectionId(detail, x >> detail, y >> detail, z >> detail);
            long owner = this.regions.get(key);
            if (owner != NO_COVER) return owner;
        }
        return NO_COVER;
    }

    public boolean draws(long mesh) {
        return this.meshRegions.containsKey(mesh);
    }

    boolean hasFinerMesh(long key) {
        return this.hasFinerMesh(key, WorldEngine.getLevel(key));
    }

    private boolean hasFinerMesh(long key, int detail) {
        long owner = this.regions.get(key);
        if (owner != NO_COVER) return owner != NO_MESH && WorldEngine.getLevel(owner) < detail;
        if (!this.descendants.containsKey(key)) return false;
        for (int i = 0; i < 8; i++) {
            if (this.hasFinerMesh(child(key, i), detail)) return true;
        }
        return false;
    }

    /** Confirmed empty regions count as covered, including when children partition the region. */
    boolean covers(long key) {
        long ancestor = key;
        while (WorldEngine.getLevel(ancestor) < WorldEngine.MAX_LOD_LAYER) {
            ancestor = parent(ancestor);
            if (this.regions.containsKey(ancestor)) return true;
        }
        return this.coversSubtree(key);
    }

    private boolean coversSubtree(long key) {
        if (this.regions.containsKey(key)) return true;
        if (!this.descendants.containsKey(key)) return false;
        for (int i = 0; i < 8; i++) {
            if (!this.coversSubtree(child(key, i))) return false;
        }
        return true;
    }

    public void forEachRegion(RegionConsumer consumer) {
        var iterator = this.regions.long2LongEntrySet().fastIterator();
        while (iterator.hasNext()) {
            var e = iterator.next();
            consumer.accept(e.getLongKey(), e.getLongValue());
        }
    }

    Long2ObjectOpenHashMap<int[]> meshMasks() {
        return this.masks;
    }

    void refreshHidden(long mesh) {
        if (this.draws(mesh)) return;
        if (this.resident.test(mesh)) this.masks.put(mesh, HIDDEN_MASK);
        else this.masks.remove(mesh);
    }

    private void updatePartial(long region, long mesh, boolean visible) {
        int meshDetail = WorldEngine.getLevel(mesh);
        int detail = WorldEngine.getLevel(region);
        int meshSide = 1 << meshDetail;
        int side = 1 << detail;
        int minX = (WorldEngine.getX(region) << detail) - (WorldEngine.getX(mesh) << meshDetail);
        int minY = (WorldEngine.getY(region) << detail) - (WorldEngine.getY(mesh) << meshDetail);
        int minZ = (WorldEngine.getZ(region) << detail) - (WorldEngine.getZ(mesh) << meshDetail);
        int[] words = this.masks.get(mesh);
        if (words == null || words == HIDDEN_MASK) {
            words = new int[(meshSide * meshSide * meshSide + 31) >>> 5];
            this.masks.put(mesh, words);
        }
        int rowMask = (1 << side) - 1;
        for (int localY = minY; localY < minY + side; localY++) {
            for (int localZ = minZ; localZ < minZ + side; localZ++) {
                int bit = minX + meshSide * (localZ + meshSide * localY);
                int bits = rowMask << (bit & 31);
                if (visible) words[bit >>> 5] |= bits;
                else words[bit >>> 5] &= ~bits;
            }
        }
    }

    private void removeSubtree(long key) {
        long owner = this.regions.get(key);
        if (owner != NO_COVER) {
            this.removeRegion(key, owner);
        } else if (this.descendants.containsKey(key)) {
            for (int i = 0; i < 8; i++) this.removeSubtree(child(key, i));
        }
    }

    private void addRegion(long region, long owner) {
        this.regions.put(region, owner);
        if (owner != NO_MESH) {
            this.meshRegions.addTo(owner, 1);
            if (owner == region) this.masks.remove(owner);
            else this.updatePartial(region, owner, true);
        }
        while (WorldEngine.getLevel(region) < WorldEngine.MAX_LOD_LAYER) {
            region = parent(region);
            this.descendants.addTo(region, 1);
        }
    }

    private void removeRegion(long region, long owner) {
        this.regions.remove(region);
        if (owner != NO_MESH) {
            decrement(this.meshRegions, owner);
            if (this.draws(owner)) this.updatePartial(region, owner, false);
            else this.refreshHidden(owner);
        }
        while (WorldEngine.getLevel(region) < WorldEngine.MAX_LOD_LAYER) {
            region = parent(region);
            decrement(this.descendants, region);
        }
    }

    private static void decrement(Long2IntOpenHashMap count, long key) {
        if (count.addTo(key, -1) == 1) count.remove(key);
    }

    private static long parent(long key) {
        return atDetail(key, WorldEngine.getLevel(key) + 1);
    }

    private static long atDetail(long key, int detail) {
        int shift = detail - WorldEngine.getLevel(key);
        return WorldEngine.getWorldSectionId(detail,
                WorldEngine.getX(key) >> shift, WorldEngine.getY(key) >> shift, WorldEngine.getZ(key) >> shift);
    }

    private static long child(long key, int octant) {
        return WorldEngine.getWorldSectionId(WorldEngine.getLevel(key) - 1,
                WorldEngine.getX(key) * 2 + (octant & 1), WorldEngine.getY(key) * 2 + (octant >> 2),
                WorldEngine.getZ(key) * 2 + ((octant >> 1) & 1));
    }
}
