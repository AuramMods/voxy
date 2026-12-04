package me.cortex.voxy.server;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.function.IntPredicate;

record TerrainLayers(List<Integer> radii) {
    private static final int MIN_LAYER_RADIUS = 24;

    static TerrainLayers create(int radius, boolean layered) {
        var radii = new ArrayList<Integer>();
        radii.add(radius);
        if (layered) {
            for (int half = radius / 2; half >= MIN_LAYER_RADIUS; half /= 2) radii.add(half);
        }
        Collections.reverse(radii);
        return new TerrainLayers(List.copyOf(radii));
    }

    record Step(int completeRadius, int nextRadius) {
        static final int COMPLETE = Integer.MAX_VALUE;
    }

    static int frontier(Collection<Step> steps) {
        return steps.stream().mapToInt(Step::nextRadius).min().orElse(Step.COMPLETE);
    }

    Step firstPending(IntPredicate pending) {
        int complete = 0;
        for (int radius : this.radii) {
            if (pending.test(radius)) return new Step(complete, radius);
            complete = radius;
        }
        return new Step(complete, Step.COMPLETE);
    }

    int previous(int radius) {
        int index = this.radii.indexOf(radius);
        return index > 0 ? this.radii.get(index - 1) : 0;
    }
}
