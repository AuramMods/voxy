package me.cortex.voxy.commonImpl;

public final class ChunkyTaskBudget {
    private int limit;
    private int inFlight;
    private boolean stopped;

    public ChunkyTaskBudget(int limit) {
        this.limit = limit;
    }

    public synchronized void setLimit(int limit) {
        this.limit = limit;
        if (this.inFlight < limit) this.notifyAll();
    }

    public synchronized boolean acquire() throws InterruptedException {
        while (!this.stopped && this.inFlight >= this.limit) this.wait();
        if (this.stopped) return false;
        this.inFlight++;
        return true;
    }

    public synchronized void complete() {
        this.inFlight--;
        if (this.inFlight < this.limit) this.notifyAll();
    }

    public synchronized void stop() {
        this.stopped = true;
        this.notifyAll();
    }
}
