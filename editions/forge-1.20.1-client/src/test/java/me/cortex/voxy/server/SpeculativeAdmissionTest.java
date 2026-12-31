package me.cortex.voxy.server;

import me.cortex.voxy.commonImpl.ChunkyTaskBudget;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(5)
class SpeculativeAdmissionTest {
    private static final long SECOND = TimeUnit.SECONDS.toNanos(1);

    @Test void freshPostCollectionUsageWinsAndStaleOrUnavailableUsageFallsBack() {
        var collections = new AtomicLong(7);
        var live = new AtomicLong(95);
        var collected = new AtomicLong(60);
        var occupancy = new HeapOccupancy(100, live::get, collections::get, () -> {
            if (collected.get() == -2) throw new UnsupportedOperationException();
            return collected.get();
        });
        assertEquals(0.95, occupancy.getAsDouble());
        collections.incrementAndGet();
        assertEquals(0.60, occupancy.getAsDouble());
        assertEquals(0.95, occupancy.getAsDouble());

        collected.set(85);
        collections.incrementAndGet();
        assertEquals(0.85, occupancy.getAsDouble());
        live.set(55);
        assertEquals(0.55, occupancy.getAsDouble());
        for (long invalid : new long[]{-1, 101, -2}) {
            collected.set(invalid);
            collections.incrementAndGet();
            assertEquals(0.55, occupancy.getAsDouble());
        }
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
