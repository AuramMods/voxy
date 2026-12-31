package me.cortex.voxy.server;

import java.lang.management.ManagementFactory;
import java.lang.management.MemoryType;
import java.util.function.DoubleSupplier;
import java.util.function.LongSupplier;

/** Tick-thread heap sampler. Never force a collection or reuse a stale post-GC reading. */
final class HeapOccupancy implements DoubleSupplier {
    private final long maximum;
    private final LongSupplier live;
    private final LongSupplier collections;
    private final LongSupplier afterGc;
    private long lastCollection;

    static DoubleSupplier jvm() {
        var runtime = Runtime.getRuntime();
        long maximum = runtime.maxMemory();
        LongSupplier live = () -> runtime.totalMemory() - runtime.freeMemory();
        try {
            var collectors = ManagementFactory.getGarbageCollectorMXBeans();
            var pools = ManagementFactory.getMemoryPoolMXBeans().stream()
                    .filter(pool -> pool.getType() == MemoryType.HEAP).toList();
            return new HeapOccupancy(maximum, live, () -> {
                long count = 0;
                for (var collector : collectors) count += Math.max(0, collector.getCollectionCount());
                return count;
            }, () -> {
                if (pools.isEmpty()) return -1;
                long used = 0;
                for (var pool : pools) {
                    var usage = pool.getCollectionUsage();
                    if (usage == null) return -1;
                    used += usage.getUsed();
                }
                return used;
            });
        } catch (RuntimeException | LinkageError unavailable) {
            return () -> (double) live.getAsLong() / maximum;
        }
    }

    HeapOccupancy(long maximum, LongSupplier live, LongSupplier collections, LongSupplier afterGc) {
        this.maximum = maximum;
        this.live = live;
        this.collections = collections;
        this.afterGc = afterGc;
        this.lastCollection = collections.getAsLong();
    }

    @Override
    public double getAsDouble() {
        try {
            long count = this.collections.getAsLong();
            if (count != this.lastCollection) {
                this.lastCollection = count;
                long used = this.afterGc.getAsLong();
                if (used >= 0 && used <= this.maximum) return (double) used / this.maximum;
            }
        } catch (RuntimeException | LinkageError unavailable) {
            // A collector can stop reporting pool usage while the server is running.
        }
        return (double) this.live.getAsLong() / this.maximum;
    }
}
