package me.cortex.voxy.client.core.rendering.building;

import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.IntSupplier;
import java.util.function.LongSupplier;

/** Paces starts from the mesh priority queue without occupying a worker while it waits. */
final class MeshJobScheduler {
    private static final long SECOND = TimeUnit.SECONDS.toNanos(1);
    private static final long TELEPORT_BOOST = TimeUnit.SECONDS.toNanos(30);
    private static final int QUEUE_SCALE = 512;
    private static final ScheduledThreadPoolExecutor TIMER = createTimer();

    private final Runnable submitJob;
    private final LongSupplier clock;
    private final IntSupplier runnableJobs;
    private final IntSupplier queuedJobs;
    private int baseRate;
    private long gracePeriod;
    private int scheduledRate;
    private boolean submitted;
    private boolean waitingForFrame = true;
    private boolean clientUncapped;
    private boolean interactiveBypass;
    private boolean closed;
    private long firstFrame;
    private long lastStart;
    private long teleportUntil;
    private long wakeupGeneration;
    private ScheduledFuture<?> wakeup;

    MeshJobScheduler(Runnable submitJob, IntSupplier runnableJobs, IntSupplier queuedJobs, int baseRate,
                     int graceSeconds, LongSupplier clock) {
        this.submitJob = submitJob;
        this.runnableJobs = runnableJobs;
        this.queuedJobs = queuedJobs;
        this.clock = clock;
        this.baseRate = baseRate;
        this.gracePeriod = TimeUnit.SECONDS.toNanos(graceSeconds);
        this.lastStart = clock.getAsLong();
        this.teleportUntil = this.lastStart;
    }

    synchronized void queueChanged() {
        if (this.wakeup != null && this.scheduledRate != this.currentRate(this.clock.getAsLong())) {
            this.cancelWakeup();
        }
        this.dispatch();
    }

    synchronized void jobStarted(boolean started) {
        this.submitted = false;
        if (started) this.lastStart = this.clock.getAsLong();
        this.dispatch();
    }

    synchronized void updateLimit(int baseRate, int graceSeconds, boolean clientUncapped) {
        long gracePeriod = TimeUnit.SECONDS.toNanos(graceSeconds);
        if (this.baseRate == baseRate && this.gracePeriod == gracePeriod && this.clientUncapped == clientUncapped) return;
        this.baseRate = baseRate;
        this.gracePeriod = gracePeriod;
        this.clientUncapped = clientUncapped;
        this.queueChanged();
    }

    synchronized void boostAfterTeleport() {
        this.teleportUntil = this.clock.getAsLong() + TELEPORT_BOOST;
        this.queueChanged();
    }

    synchronized void setInteractiveBypass(boolean active) {
        if (this.interactiveBypass == active) return;
        this.interactiveBypass = active;
        this.queueChanged();
    }

    synchronized boolean isUncapped() {
        return this.isUncapped(this.clock.getAsLong());
    }

    private boolean isUncapped(long now) {
        return this.baseRate == 0 || this.clientUncapped || this.interactiveBypass || now - this.teleportUntil < 0
                || (this.gracePeriod > 0 && (this.waitingForFrame || now - this.firstFrame < this.gracePeriod));
    }

    private int currentRate(long now) {
        return this.runnableJobs.getAsInt() == 0 || this.isUncapped(now)
                ? 0 : scaledRate(this.baseRate, this.queuedJobs.getAsInt());
    }

    static int scaledRate(int baseRate, int queued) {
        return (int) ((long) baseRate * Math.max(QUEUE_SCALE, queued) / QUEUE_SCALE);
    }

    synchronized void restartGracePeriod() {
        if (this.waitingForFrame) return;
        this.waitingForFrame = true;
        this.cancelWakeup();
        this.dispatch();
    }

    synchronized void frameRendered() {
        if (!this.waitingForFrame) return;
        this.firstFrame = this.clock.getAsLong();
        this.waitingForFrame = false;
    }

    synchronized void close() {
        this.closed = true;
        this.cancelWakeup();
    }

    private void dispatch() {
        // Keep at most one permit ahead of the workers so a bypass cannot leave a
        // backlog of already-admitted jobs when the cap comes back on.
        if (this.closed || this.runnableJobs.getAsInt() == 0 || this.submitted || this.wakeup != null) return;

        long now = this.clock.getAsLong();
        int rate = this.currentRate(now);
        if (rate > 0) {
            long interval = (SECOND + rate - 1) / rate;
            long delay = interval - (now - this.lastStart);
            if (delay > 0) {
                this.scheduledRate = rate;
                long generation = ++this.wakeupGeneration;
                this.wakeup = TIMER.schedule(() -> this.wake(generation), delay, TimeUnit.NANOSECONDS);
                return;
            }
        }

        this.submitted = true;
        this.submitJob.run();
    }

    private synchronized void wake(long generation) {
        if (generation != this.wakeupGeneration) return;
        this.wakeup = null;
        this.dispatch();
    }

    private void cancelWakeup() {
        if (this.wakeup == null) return;
        this.wakeupGeneration++;
        this.wakeup.cancel(false);
        this.wakeup = null;
    }

    private static ScheduledThreadPoolExecutor createTimer() {
        var timer = new ScheduledThreadPoolExecutor(1, runnable -> {
            var thread = new Thread(runnable, "Voxy mesh pacing");
            thread.setDaemon(true);
            return thread;
        });
        timer.setRemoveOnCancelPolicy(true);
        return timer;
    }
}
