package me.cortex.voxy.server;

import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.config.section.LodSectionStorage;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.other.Mapper;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;

import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

/** A lease on the integrated client's read-only terrain cache for one dimension. */
public final class LocalLodTerrain implements AutoCloseable {
    private final Reader reader;
    private boolean subscribed = true;
    private boolean closed;

    private LocalLodTerrain(Reader reader) {
        this.reader = reader;
    }

    public WorldEngine world() {
        return this.reader.world;
    }

    public void stopUpdates() {
        synchronized (this.reader) {
            if (!this.subscribed) return;
            this.subscribed = false;
            if (--this.reader.subscribers == 0) this.reader.retire();
        }
    }

    @Override
    public void close() {
        synchronized (this.reader) {
            if (this.closed) return;
            this.closed = true;
            this.stopUpdates();
            if (--this.reader.leases == 0) {
                this.reader.retire();
                this.reader.world.retireLocalReader();
            }
        }
    }

    static final class Reader {
        private static final int REFRESH_BATCH_SIZE = 64;
        private final ResourceKey<Level> dimension;
        private final WorldEngine world;
        private final ConcurrentMap<ResourceKey<Level>, Reader> subscription;
        private final Executor worker;
        private final LongLinkedOpenHashSet pending = new LongLinkedOpenHashSet();
        private int leases;
        private int subscribers;
        private boolean refreshScheduled;
        private boolean retired;
        private volatile boolean active;

        Reader(ResourceKey<Level> dimension, LodSectionStorage storage, Mapper mapper,
               ConcurrentMap<ResourceKey<Level>, Reader> subscription, Executor worker) {
            this.dimension = dimension;
            this.world = new WorldEngine(storage, null, mapper);
            this.subscription = subscription;
            this.worker = worker;
        }

        synchronized LocalLodTerrain lease() {
            if (this.retired) return null;
            this.leases++;
            this.subscribers++;
            this.active = true;
            return new LocalLodTerrain(this);
        }

        boolean active() {
            return this.active;
        }

        synchronized void retire() {
            if (this.retired) return;
            this.retired = true;
            this.pauseRefresh();
            this.subscription.remove(this.dimension, this);
        }

        private void pauseRefresh() {
            synchronized (this.pending) {
                this.active = false;
                this.pending.clear();
            }
        }

        synchronized void reportCache() {
            if (!this.retired) Logger.info("Section cache client", this.dimension.location(), this.world.sectionCacheStats());
        }

        void queueRefresh(long[] changed) {
            synchronized (this.pending) {
                if (!this.active) return;
                for (long key : changed) this.pending.add(key);
                if (!this.refreshScheduled && !this.pending.isEmpty()) this.scheduleRefresh();
            }
        }

        private void scheduleRefresh() {
            this.refreshScheduled = true;
            try {
                this.worker.execute(this::drainRefresh);
            } catch (RejectedExecutionException shutdown) {
                this.refreshScheduled = false;
            }
        }

        private void drainRefresh() {
            long[] changed;
            synchronized (this.pending) {
                changed = new long[Math.min(this.pending.size(), REFRESH_BATCH_SIZE)];
                for (int index = 0; index < changed.length; index++) changed[index] = this.pending.removeFirstLong();
            }
            try {
                this.refresh(changed);
            } finally {
                synchronized (this.pending) {
                    if (this.active && !this.pending.isEmpty()) this.scheduleRefresh();
                    else this.refreshScheduled = false;
                }
            }
        }

        private synchronized void refresh(long[] changed) {
            if (!this.active) return;
            for (long key : changed) {
                try {
                    this.world.refreshFromStorage(key);
                } catch (RuntimeException failure) {
                    Logger.warn("Could not refresh local Voxy section " + WorldEngine.pprintPos(key)
                            + " in " + this.dimension.location(), failure);
                }
            }
        }
    }
}
