package me.cortex.voxy.server;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Function;

record PremeshPriority<K>(Set<K> players, Set<K> generating) {
    int rank(K dimension) {
        if (this.players.contains(dimension)) return 0;
        return this.generating.contains(dimension) ? 1 : 2;
    }

    <T> List<Set<T>> group(Iterable<T> anchors, Function<T, K> dimension) {
        List<Set<T>> tiers = List.of(new LinkedHashSet<>(), new LinkedHashSet<>(), new LinkedHashSet<>());
        for (var anchor : anchors) tiers.get(this.rank(dimension.apply(anchor))).add(anchor);
        return tiers;
    }
}
