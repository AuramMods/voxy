package me.cortex.voxy.client.core.rendering;

import me.cortex.voxy.common.world.WorldEngine;

import java.util.Arrays;
import java.util.Comparator;
import java.util.PriorityQueue;
import java.util.function.IntUnaryOperator;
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

        boolean hasWork() {
            return this.fetch.length != 0 || this.build.length != 0;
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

    /** Counts the full frontier before the bounded stage queues admit their next batches. */
    static int countMeshDemand(LodTargetPlan plan, LongPredicate admitted, LongFunction<State> unadmittedStatus) {
        int count = 0;
        for (int detail = 0; detail <= WorldEngine.MAX_LOD_LAYER; detail++) {
            for (var target : plan.unorderedStage(detail)) {
                long key = target.key();
                if (!admitted.test(key) && !unadmittedStatus.apply(key).settled()) count++;
            }
        }
        return count;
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

    static Batch preview(LodTargetPlan plan, Batch primary, LongFunction<State> status, LongPredicate uncovered,
                         Predicate<LodTargetPlan.Target> lateDowngrade, IntUnaryOperator fetching,
                         int[] building, int fetchCapacity) {
        for (int detail = primary.detail + 1; detail <= WorldEngine.MAX_LOD_LAYER; detail++) {
            var batch = lookahead(plan, detail - 1, status, uncovered, lateDowngrade,
                    fetching.applyAsInt(detail), building[detail], fetchCapacity);
            if (primary.hasWork() || batch.hasWork()) return batch;
        }
        return Batch.SETTLED;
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
        LodTargetPlan.Target downgrade = null;
        var fetch = new Nearest(fetchLimit);
        var build = new Nearest(buildLimit);
        for (var target : plan.unorderedStage(detail)) {
            long key = target.key();
            State state = status.apply(key);
            if (state.settled()) continue;
            if (include.test(key)) {
                pending = true;
                if (state == State.NEEDS_DATA) fetch.offer(target);
                if (state == State.NEEDS_MESH) build.offer(target);
            } else if (state == State.NEEDS_MESH && buildLimit > 0 && lateDowngrade != null
                    && (downgrade == null || target.compareTo(downgrade) < 0) && lateDowngrade.test(target)) {
                downgrade = target;
            }
        }
        // A covered tile can use one build slot if it outranks the farthest uncovered candidate.
        boolean admittedDowngrade = downgrade != null && build.offer(downgrade);
        if (!pending && !admittedDowngrade) return Batch.SETTLED;
        return new Batch(detail, fetch.orderedKeys(), build.orderedKeys(),
                admittedDowngrade ? downgrade.key() : NO_DOWNGRADE);
    }

    private static final class Nearest {
        private final int limit;
        private PriorityQueue<LodTargetPlan.Target> targets;

        private Nearest(int limit) {
            this.limit = limit;
        }

        private boolean offer(LodTargetPlan.Target target) {
            if (this.limit <= 0) return false;
            if (this.targets == null) this.targets = new PriorityQueue<>(Comparator.reverseOrder());
            if (this.targets.size() == this.limit) {
                if (target.compareTo(this.targets.element()) >= 0) return false;
                this.targets.remove();
            }
            this.targets.add(target);
            return true;
        }

        private long[] orderedKeys() {
            if (this.targets == null) return Batch.SETTLED.build();
            long[] keys = new long[this.targets.size()];
            for (int i = keys.length - 1; i >= 0; i--) keys[i] = this.targets.remove().key();
            return keys;
        }
    }
}
