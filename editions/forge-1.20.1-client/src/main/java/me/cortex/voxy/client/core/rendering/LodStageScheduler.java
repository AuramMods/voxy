package me.cortex.voxy.client.core.rendering;

import it.unimi.dsi.fastutil.longs.LongArrayList;
import me.cortex.voxy.common.world.WorldEngine;

import java.util.Arrays;
import java.util.function.LongFunction;
import java.util.function.LongPredicate;
import java.util.function.Predicate;

/** Admits payload and mesh work from the finest unsettled stage of the current view. */
public final class LodStageScheduler {
    static final int LOOKAHEAD_LIMIT = 4;
    public static final int PRIMARY_BURST = 8;

    public enum State {
        NEEDS_DATA, NEEDS_MESH, WAITING, DRAWABLE, EMPTY, VANILLA, UNAVAILABLE;

        boolean settled() {
            return this == DRAWABLE || this == EMPTY || this == VANILLA || this == UNAVAILABLE;
        }
    }

    static final long NO_DOWNGRADE = Long.MIN_VALUE;

    public record Batch(int detail, long[] fetch, long[] build, long downgrade) {
        private static final Batch SETTLED = new Batch(-1, new long[0], new long[0], NO_DOWNGRADE);

        public boolean settled() {
            return this.detail == -1;
        }
    }

    private LodStageScheduler() {}

    /** A WAITING tile holds its stage while data, a model bake, or GPU publication is in flight. */
    public static Batch next(LodTargetPlan plan, LongFunction<State> status, int fetchLimit, int buildLimit) {
        for (int detail = 0; detail <= WorldEngine.MAX_LOD_LAYER; detail++) {
            var batch = collect(plan, detail, status, key -> true, null, fetchLimit, buildLimit);
            if (!batch.settled()) return batch;
        }
        return Batch.SETTLED;
    }

    static Batch lookahead(LodTargetPlan plan, int primary, LongFunction<State> status, LongPredicate uncovered,
                           Predicate<LodTargetPlan.Target> lateDowngrade,
                           int fetchInFlight, int buildInFlight, int fetchCapacity) {
        if (primary < 0 || primary >= WorldEngine.MAX_LOD_LAYER) return Batch.SETTLED;
        int fetchLimit = Math.max(0, Math.min(fetchCapacity, LOOKAHEAD_LIMIT - fetchInFlight));
        int buildLimit = Math.max(0, LOOKAHEAD_LIMIT - buildInFlight);
        if (fetchLimit == 0 && buildLimit == 0) return Batch.SETTLED;
        return collect(plan, primary + 1, status, uncovered, lateDowngrade, fetchLimit, buildLimit);
    }

    static long[] orderFetches(long[] primary, long[] lookahead) {
        if (lookahead.length == 0) return primary;
        int burst = Math.min(primary.length, PRIMARY_BURST);
        long[] ordered = Arrays.copyOf(primary, primary.length + lookahead.length);
        System.arraycopy(primary, burst, ordered, burst + lookahead.length, primary.length - burst);
        System.arraycopy(lookahead, 0, ordered, burst, lookahead.length);
        return ordered;
    }

    private static Batch collect(LodTargetPlan plan, int detail, LongFunction<State> status, LongPredicate include,
                                 Predicate<LodTargetPlan.Target> lateDowngrade, int fetchLimit, int buildLimit) {
        boolean pending = false;
        long downgrade = NO_DOWNGRADE;
        LongArrayList fetch = null;
        LongArrayList build = null;
        for (var target : plan.stage(detail)) {
            long key = target.key();
            State state = status.apply(key);
            if (state.settled()) continue;
            if (!include.test(key)) {
                // An already covered tile can borrow one build slot, using available data only.
                if (state != State.NEEDS_MESH || buildLimit == 0 || downgrade != NO_DOWNGRADE
                        || lateDowngrade == null || !lateDowngrade.test(target)) continue;
                downgrade = key;
            }
            pending = true;

            if (state == State.NEEDS_DATA && fetchLimit > 0) {
                if (fetch == null) fetch = new LongArrayList();
                fetch.add(key);
                fetchLimit--;
            } else if (state == State.NEEDS_MESH && buildLimit > 0) {
                if (build == null) build = new LongArrayList();
                build.add(key);
                buildLimit--;
            }
            if (fetchLimit == 0 && buildLimit == 0) break;
        }
        if (!pending) return Batch.SETTLED;
        return new Batch(detail, fetch == null ? Batch.SETTLED.fetch() : fetch.toLongArray(),
                build == null ? Batch.SETTLED.build() : build.toLongArray(), downgrade);
    }
}
