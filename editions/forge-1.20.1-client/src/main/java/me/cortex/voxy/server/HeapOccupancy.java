package me.cortex.voxy.server;

import java.lang.management.ManagementFactory;
import java.lang.management.MemoryType;
import java.lang.management.MemoryUsage;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.DoubleSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/** Tick-thread heap sampler. Poll at most once per admission sample without registering GC listeners. */
final class HeapOccupancy implements DoubleSupplier {
    private static final long MAX_EVENT_AGE_MILLIS = 1_000;

    record Snapshot(long endMillis, Map<String, MemoryUsage> afterGc) {}

    private final long maximum;
    private final DoubleSupplier live;
    private final LongSupplier uptime;
    private final List<String> heapPools;
    private final List<Supplier<Snapshot>> collectors;
    private long lastPoll;

    static DoubleSupplier jvm() {
        var runtime = Runtime.getRuntime();
        long maximum = runtime.maxMemory();
        DoubleSupplier live = () -> (double) (runtime.totalMemory() - runtime.freeMemory()) / maximum;
        try {
            var pools = ManagementFactory.getMemoryPoolMXBeans().stream()
                    .filter(pool -> pool.getType() == MemoryType.HEAP).map(pool -> pool.getName()).toList();
            var collectors = new ArrayList<Supplier<Snapshot>>();
            for (var bean : ManagementFactory.getGarbageCollectorMXBeans()) {
                if (!(bean instanceof com.sun.management.GarbageCollectorMXBean collector)) return live;
                collectors.add(() -> {
                    var info = collector.getLastGcInfo();
                    return info == null ? null : new Snapshot(info.getEndTime(), info.getMemoryUsageAfterGc());
                });
            }
            return new HeapOccupancy(maximum, live, ManagementFactory.getRuntimeMXBean()::getUptime, pools, collectors);
        } catch (RuntimeException | LinkageError unavailable) {
            // Some runtimes omit jdk.management or restrict access to the management beans.
            return live;
        }
    }

    HeapOccupancy(long maximum, DoubleSupplier live, LongSupplier uptime, List<String> heapPools,
                  List<Supplier<Snapshot>> collectors) {
        this.maximum = maximum;
        this.live = live;
        this.uptime = uptime;
        this.heapPools = heapPools;
        this.collectors = collectors;
        this.lastPoll = uptime.getAsLong();
    }

    @Override
    public double getAsDouble() {
        try {
            long previous = this.lastPoll;
            this.lastPoll = this.uptime.getAsLong();
            Snapshot latest = null;
            boolean tied = false;
            for (var collector : this.collectors) {
                var event = collector.get();
                if (event == null || event.endMillis() <= previous) continue;
                if (event.endMillis() > this.lastPoll) return this.live.getAsDouble();
                if (this.lastPoll - event.endMillis() > MAX_EVENT_AGE_MILLIS) continue;
                if (latest == null || event.endMillis() > latest.endMillis()) {
                    latest = event;
                    tied = false;
                } else if (event.endMillis() == latest.endMillis()) {
                    tied = true;
                }
            }
            // G1 young collections can leave the old pool's getCollectionUsage() stale. Only sum
            // heap entries from the same event, never independent pool readings or different GCs.
            if (latest != null && !tied && !this.heapPools.isEmpty()) {
                long used = 0;
                for (var pool : this.heapPools) {
                    var usage = latest.afterGc().get(pool);
                    if (usage == null) return this.live.getAsDouble();
                    used += usage.getUsed();
                }
                if (used >= 0 && used <= this.maximum) return (double) used / this.maximum;
            }
        } catch (RuntimeException | LinkageError unavailable) {
            // Collector data may become unavailable while the server is running.
        }
        return this.live.getAsDouble();
    }
}
