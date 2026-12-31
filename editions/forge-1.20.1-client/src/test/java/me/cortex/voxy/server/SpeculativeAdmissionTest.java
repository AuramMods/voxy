package me.cortex.voxy.server;

import me.cortex.voxy.commonImpl.ChunkyTaskBudget;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.lang.management.MemoryUsage;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(5)
class SpeculativeAdmissionTest {
    private static final long SECOND = TimeUnit.SECONDS.toNanos(1);

    private static final List<String> HEAP = List.of("G1 Eden Space", "G1 Old Gen", "G1 Survivor Space");

    private static MemoryUsage usage(long used) {
        return new MemoryUsage(0, used, 100, 100);
    }

    private static HeapOccupancy.Snapshot snapshot(long end, int old, int survivors) {
        return new HeapOccupancy.Snapshot(end, Map.of(
                "G1 Eden Space", usage(0), "G1 Old Gen", usage(old),
                "G1 Survivor Space", usage(survivors), "Metaspace", usage(30)));
    }

    @Test void runningJvmProvidesAnOccupancyFraction() {
        double sample = HeapOccupancy.jvm().getAsDouble();
        assertTrue(sample >= 0 && sample <= 1);
    }

    @Test void youngCollectionsIncludePromotionsEvenWhenTheOldCollectorIsIdle() {
        var uptime = new AtomicLong();
        var old = snapshot(100, 65, 0);
        var young = new AtomicReference<HeapOccupancy.Snapshot>();
        var heap = new HeapOccupancy(100, () -> 0.96, uptime::get, HEAP, List.of(young::get, () -> old));
        var admission = new PremeshAdmission(heap);
        // Mixing the previous old reading (65) with fresh survivors (2) would falsely recover at 67%.
        for (int second = 1; second <= 10; second++) {
            uptime.set(second * 1000L);
            young.set(snapshot(uptime.get() - 10, 82, 2));
            assertEquals(second < 3 ? 16 : 1, admission.beginTick(second * SECOND, 16, 0));
        }
        uptime.addAndGet(1000);
        young.set(snapshot(uptime.get() - 10, 82, 2));
        assertEquals(0.84, heap.getAsDouble());
    }

    @Test void onlyFreshCompleteUnambiguousEventsOverrideLiveUsage() {
        var uptime = new AtomicLong(100);
        var young = new AtomicReference<>(snapshot(90, 65, 2));
        var old = new AtomicReference<HeapOccupancy.Snapshot>();
        var heap = new HeapOccupancy(100, () -> 0.95, uptime::get, HEAP, List.of(young::get, old::get));
        uptime.set(200);
        assertEquals(0.95, heap.getAsDouble());
        young.set(snapshot(210, 82, 2));
        old.set(snapshot(220, 60, 0));
        uptime.set(300);
        assertEquals(0.60, heap.getAsDouble());
        uptime.set(400);
        assertEquals(0.95, heap.getAsDouble());
        young.set(snapshot(410, 82, 2));
        old.set(snapshot(410, 60, 0));
        uptime.set(500);
        assertEquals(0.95, heap.getAsDouble());
        young.set(new HeapOccupancy.Snapshot(550, Map.of("G1 Survivor Space", usage(2))));
        uptime.set(600);
        assertEquals(0.95, heap.getAsDouble());
        young.set(snapshot(610, 99, 2));
        uptime.set(700);
        assertEquals(0.95, heap.getAsDouble());
        young.set(snapshot(710, 60, 2));
        uptime.set(10_000); // A server pause must not turn an old event into a recovery signal.
        assertEquals(0.95, heap.getAsDouble());
        var unavailable = new HeapOccupancy(100, () -> 0.55, uptime::get, HEAP,
                List.of(() -> { throw new UnsupportedOperationException(); }));
        assertEquals(0.55, unavailable.getAsDouble());
    }

    @Test void transientPeaksAndRepeatedTicksDoNotThrottle() {
        var samples = new AtomicInteger();
        var admission = new PremeshAdmission(() -> samples.incrementAndGet() % 3 == 0 ? 0.75 : 0.95);
        for (int tick = 0; tick < 200; tick++) {
            assertEquals(16, admission.beginTick(tick * SECOND / 20, 16, 0));
        }
        assertEquals(10, samples.get());
    }

    @Test void sustainedPressureHoldsThroughDeadBandAndRecoversGradually() {
        var percent = new AtomicInteger(80);
        var admission = new PremeshAdmission(() -> percent.get() / 100.0);
        assertEquals(16, admission.beginTick(0, 16, 0));
        assertEquals(16, admission.beginTick(SECOND, 16, 0));
        assertEquals(1, admission.beginTick(2 * SECOND, 16, 0));
        percent.set(70);
        assertEquals(1, admission.beginTick(3 * SECOND, 16, 0));
        assertEquals(1, admission.beginTick(4 * SECOND, 16, 0));
        percent.set(75);
        assertEquals(1, admission.beginTick(5 * SECOND, 16, 0));
        percent.set(70);
        int second = 6;
        for (int expected : new int[]{1, 1, 2, 4, 8, 16, 16}) {
            assertEquals(expected, admission.beginTick(second++ * SECOND, 16, 0));
        }
        assertEquals(5, admission.beginTick(second * SECOND, 5, 0));
    }

    @Test void pendingPlayerWorkWinsAndAvailableCapacityReturns() {
        assertEquals(0, ServerLodGenerator.admissionLimit(32, true, true));
        assertEquals(0, ServerLodGenerator.admissionLimit(32, true, false));
        assertEquals(1, ServerLodGenerator.admissionLimit(32, false, true));
        assertEquals(32, ServerLodGenerator.admissionLimit(32, false, false));
        assertEquals(0, ServerLodGenerator.admissionLimit(0, false, true));
    }

    @Test void chunkyDrainsThenResumesTheSameWorkerAcrossPlayerDemandAndSlowTicks() throws Exception {
        var budget = new ChunkyTaskBudget(2);
        assertTrue(budget.acquire());
        assertTrue(budget.acquire());
        budget.setLimit(ServerLodGenerator.admissionLimit(2, false, true));
        budget.complete();
        var next = waitingWorker(budget);
        budget.setLimit(ServerLodGenerator.admissionLimit(2, true, false));
        budget.complete();
        assertFalse(next.isDone());
        budget.setLimit(ServerLodGenerator.admissionLimit(2, false, true));
        assertTrue(next.get());
        var following = waitingWorker(budget);
        budget.complete();
        assertTrue(following.get());
        budget.setLimit(ServerLodGenerator.admissionLimit(2, false, false));
        assertTrue(budget.acquire());
    }

    @Test void stoppingChunkyWakesAWorkerEvenWithNoCapacity() throws Exception {
        var budget = new ChunkyTaskBudget(0);
        var next = waitingWorker(budget);
        budget.stop();
        assertFalse(next.get());
        budget.setLimit(16);
        assertFalse(budget.acquire());
    }

    private static CompletableFuture<Boolean> waitingWorker(ChunkyTaskBudget budget) throws InterruptedException {
        var entered = new CountDownLatch(1);
        var result = new CompletableFuture<Boolean>();
        var worker = new Thread(() -> {
            synchronized (budget) {
                entered.countDown();
                try {
                    result.complete(budget.acquire());
                } catch (InterruptedException interrupted) {
                    result.completeExceptionally(interrupted);
                }
            }
        });
        worker.setDaemon(true);
        worker.start();
        entered.await();
        synchronized (budget) {
            assertFalse(result.isDone());
        }
        return result;
    }
}
