package me.cortex.voxy.client.core.rendering;

import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;

import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongConsumer;
import java.util.function.LongFunction;

final class LodWarmup {
    private static final int SCAN_BUDGET = 128;
    private final LodDemandView radial;
    private final long[] keys;
    private final LongOpenHashSet members;
    private final LongLinkedOpenHashSet pending = new LongLinkedOpenHashSet();
    private int cursor;
    private int remaining;

    static LodWarmup plan(LodDemandView radial, BooleanSupplier superseded) {
        var keys = LodTargetPlan.radialKeys(radial, superseded);
        return keys == null ? null : new LodWarmup(radial, keys);
    }

    LodWarmup(LodDemandView radial, long[] keys) {
        this.radial = radial;
        this.keys = keys;
        this.members = new LongOpenHashSet(keys);
        this.remaining = keys.length;
    }

    boolean matches(LodDemandView view) {
        return this.radial.equals(view);
    }

    boolean contains(long key) {
        return this.members.contains(key);
    }

    void revisit() {
        this.remaining = this.keys.length;
    }

    void retry(long key) {
        if (this.contains(key)) this.pending.addAndMoveToFirst(key);
    }

    boolean settled() {
        return this.remaining == 0 && this.pending.isEmpty();
    }

    void advance(int fetchSlots, int buildSlots, LongFunction<LodStageScheduler.State> status,
                 LongConsumer build, Consumer<long[]> request) {
        if (this.settled() || fetchSlots <= 0 && buildSlots <= 0) return;
        LongLinkedOpenHashSet fetch = null;
        int retries = this.pending.size();
        for (int scan = 0; scan < SCAN_BUDGET && (fetchSlots > 0 || buildSlots > 0); scan++) {
            long key;
            if (retries-- > 0) {
                key = this.pending.removeFirstLong();
            } else {
                if (this.remaining == 0) break;
                key = this.keys[this.cursor++];
                if (this.cursor == this.keys.length) this.cursor = 0;
                this.remaining--;
                if (this.pending.contains(key)) continue;
            }
            switch (status.apply(key)) {
                case NEEDS_DATA -> {
                    if (fetch != null && fetch.contains(key)) continue;
                    if (fetchSlots <= 0) {
                        this.pending.add(key);
                        continue;
                    }
                    if (fetch == null) fetch = new LongLinkedOpenHashSet(fetchSlots);
                    fetch.add(key);
                    fetchSlots--;
                }
                case NEEDS_MESH -> {
                    if (buildSlots > 0) {
                        build.accept(key);
                        buildSlots--;
                    } else {
                        this.pending.add(key);
                    }
                }
                default -> {}
            }
        }
        if (fetch != null) request.accept(fetch.toLongArray());
    }
}
