package me.cortex.voxy.server;

import java.util.concurrent.TimeUnit;
import java.util.function.DoubleSupplier;

/** Limits speculative lookups and the conversions they can start, independently of terrain tickets. */
final class PremeshAdmission {
    private static final long SAMPLE_INTERVAL = TimeUnit.SECONDS.toNanos(1);
    private final DoubleSupplier occupancy;
    private long lastSample;
    private boolean sampled;
    private int highSamples;
    private int lowSamples;
    private int capacity = ServerVoxyConfig.MAX_CHUNK_JOBS;
    private int startsRemaining;

    PremeshAdmission(DoubleSupplier occupancy) {
        this.occupancy = occupancy;
    }

    int beginTick(long now, int limit, int writing) {
        if (!this.sampled || now - this.lastSample >= SAMPLE_INTERVAL) {
            this.sampled = true;
            this.lastSample = now;
            this.sample(this.occupancy.getAsDouble());
        }
        int admitted = Math.min(limit, this.capacity);
        // Outstanding lookups may outnumber the new limit. Count only writes here so they can drain.
        this.startsRemaining = admitted - writing;
        return admitted;
    }

    boolean tryStartConversion() {
        if (this.startsRemaining <= 0) return false;
        this.startsRemaining--;
        return true;
    }

    private void sample(double used) {
        // Ignore isolated allocation peaks. Keep one lane open even under sustained pressure.
        this.highSamples = used >= 0.80 ? Math.min(3, this.highSamples + 1) : 0;
        this.lowSamples = used <= 0.70 ? Math.min(3, this.lowSamples + 1) : 0;
        if (this.highSamples == 3) {
            this.capacity = 1;
        } else if (this.lowSamples == 3) {
            // Require stable headroom, then double once per second instead of restarting a full burst.
            this.capacity = Math.min(ServerVoxyConfig.MAX_CHUNK_JOBS, this.capacity * 2);
        }
    }
}
