package me.cortex.voxy.client.core.rendering;

import it.unimi.dsi.fastutil.longs.LongArrayList;
import me.cortex.voxy.common.world.WorldEngine;

import java.util.function.LongFunction;

/** Admits payload and mesh work from the finest unsettled stage of the current view. */
public final class LodStageScheduler {
    public enum State {
        NEEDS_DATA, NEEDS_MESH, WAITING, DRAWABLE, EMPTY, VANILLA, UNAVAILABLE;

        boolean settled() {
            return this == DRAWABLE || this == EMPTY || this == VANILLA || this == UNAVAILABLE;
        }
    }

    public record Batch(int detail, long[] fetch, long[] build) {
        private static final Batch SETTLED = new Batch(-1, new long[0], new long[0]);

        public boolean settled() {
            return this.detail == -1;
        }
    }

    private LodStageScheduler() {}

    /** A WAITING tile holds its stage while data, a model bake, or GPU publication is in flight. */
    public static Batch next(LodTargetPlan plan, LongFunction<State> status, int fetchLimit, int buildLimit) {
        for (int detail = 0; detail <= WorldEngine.MAX_LOD_LAYER; detail++) {
            boolean pending = false;
            LongArrayList fetch = null;
            LongArrayList build = null;
            for (var target : plan.stage(detail)) {
                long key = target.key();
                State state = status.apply(key);
                if (state.settled()) continue;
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
            if (pending) {
                return new Batch(detail, fetch == null ? Batch.SETTLED.fetch() : fetch.toLongArray(),
                        build == null ? Batch.SETTLED.build() : build.toLongArray());
            }
        }
        return Batch.SETTLED;
    }
}
