package me.cortex.voxy.server;

import me.cortex.voxy.commonImpl.ChunkyTaskBudget;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(5)
class SpeculativeAdmissionTest {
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
