package me.cortex.voxy.server;

import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;

final class IdleTerrainScheduler {
    record Selection<T>(T anchor, ChunkyIdleGeneration.Status status) {}

    static <T> Selection<T> select(Iterable<T> anchors, Predicate<T> needsTerrain,
                                   Function<T, ChunkyIdleGeneration.Status> generate, Consumer<T> scanSaved) {
        for (var anchor : anchors) {
            if (!needsTerrain.test(anchor)) continue;
            var status = generate.apply(anchor);
            if (status != ChunkyIdleGeneration.Status.COMPLETE) return new Selection<>(anchor, status);
            scanSaved.accept(anchor);
        }
        return null;
    }
}
