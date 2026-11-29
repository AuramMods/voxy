package me.cortex.voxy.client.core.rendering;

import it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.WorldSection;

import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.StampedLock;
import java.util.function.LongConsumer;

import static me.cortex.voxy.common.world.WorldEngine.UPDATE_TYPE_BLOCK_BIT;

public class SectionUpdateRouter implements ISectionWatcher {
    private static final int SLICES = 1<<4;
    public interface IChildUpdate {void accept(WorldSection section);}

    private final Long2ByteOpenHashMap[] slices = new Long2ByteOpenHashMap[SLICES];
    private final Long2LongOpenHashMap[] meshRevisions = new Long2LongOpenHashMap[SLICES];
    private final AtomicLong revisionCounter = new AtomicLong();
    private final StampedLock[] locks = new StampedLock[SLICES];
    {
        for (int i = 0; i < this.slices.length; i++) {
            this.slices[i] = new Long2ByteOpenHashMap();
            this.meshRevisions[i] = new Long2LongOpenHashMap();
            this.locks[i] = new StampedLock();
        }
    }

    private LongConsumer initialRenderMeshGen;
    private LongConsumer renderMeshGen;
    private IChildUpdate childUpdateCallback;
    private LongConsumer meshUnwatched = ignored -> {};

    public void setMeshUnwatchedCallback(LongConsumer callback) {
        this.meshUnwatched = callback;
    }

    public void setCallbacks(LongConsumer initialRenderMeshGen, LongConsumer renderMeshGen, IChildUpdate childUpdateCallback) {
        if (this.renderMeshGen != null) {
            throw new IllegalStateException();
        }
        this.initialRenderMeshGen = initialRenderMeshGen;
        this.renderMeshGen = renderMeshGen;
        this.childUpdateCallback = childUpdateCallback;
    }

    public boolean watch(int lvl, int x, int y, int z, int types) {
        return this.watch(WorldEngine.getWorldSectionId(lvl, x, y, z), types);
    }

    public boolean watch(long position, int types) {
        int idx = getSliceIndex(position);
        var set = this.slices[idx];
        var lock = this.locks[idx];
        int delta;
        long stamp = lock.writeLock();
        try {
            int current = set.get(position);
            delta = types & ~current;
            if (delta != 0) set.put(position, (byte) (current | types));
            if ((delta & UPDATE_TYPE_BLOCK_BIT) != 0) {
                this.meshRevisions[idx].put(position, this.revisionCounter.incrementAndGet());
            }
        } finally {
            lock.unlockWrite(stamp);
        }
        if (((delta&types)&UPDATE_TYPE_BLOCK_BIT)!=0) {
            //If we added it, immediately invoke for an update
            this.initialRenderMeshGen.accept(position);
        }
        return delta!=0;
    }

    public boolean unwatch(int lvl, int x, int y, int z, int types) {
        return this.unwatch(WorldEngine.getWorldSectionId(lvl, x, y, z), types);
    }

    public boolean unwatch(long position, int types) {//Types is types to unwatch
        int idx = getSliceIndex(position);
        var set = this.slices[idx];
        var lock = this.locks[idx];

        boolean meshRemoved;
        int remaining;
        long stamp = lock.writeLock();
        try {
            int current = set.get(position);
            if (current == 0) {
                throw new IllegalStateException("Section pos not in map " + WorldEngine.pprintPos(position));
            }
            remaining = current & ~types;
            meshRemoved = (current & types & UPDATE_TYPE_BLOCK_BIT) != 0;
            if (meshRemoved) this.meshRevisions[idx].remove(position);
            if (remaining == 0) set.remove(position);
            else if (remaining != current) set.put(position, (byte) remaining);
        } finally {
            lock.unlockWrite(stamp);
        }
        if (meshRemoved) this.meshUnwatched.accept(position);
        return remaining == 0;
    }

    public int get(long position) {
        int idx = getSliceIndex(position);
        var set = this.slices[idx];
        var lock = this.locks[idx];
        long stamp = lock.readLock();
        int ret = set.getOrDefault(position, (byte) 0);
        lock.unlockRead(stamp);
        return ret;
    }

    public void forwardEvent(WorldSection section, int type) {
        int types = this.get(section.key) & type;
        if ((types & WorldEngine.UPDATE_TYPE_CHILD_EXISTENCE_BIT) != 0) {
            this.childUpdateCallback.accept(section);
        }
        if ((types & UPDATE_TYPE_BLOCK_BIT) != 0) this.triggerRemesh(section.key);
    }

    public long meshRevision(long position) {
        int idx = getSliceIndex(position);
        var lock = this.locks[idx];
        long stamp = lock.readLock();
        try {
            return this.meshRevisions[idx].get(position);
        } finally {
            lock.unlockRead(stamp);
        }
    }

    public void triggerRemesh(long position) {
        int idx = getSliceIndex(position);
        var lock = this.locks[idx];
        long stamp = lock.writeLock();
        try {
            if (!this.meshRevisions[idx].containsKey(position)) return;
            this.meshRevisions[idx].put(position, this.revisionCounter.incrementAndGet());
        } finally {
            lock.unlockWrite(stamp);
        }
        this.renderMeshGen.accept(position);
    }

    private static int getSliceIndex(long value) {
        value = (value ^ value >>> 30) * -4658895280553007687L;
        value = (value ^ value >>> 27) * -7723592293110705685L;
        return (int) ((value ^ value >>> 31)&(SLICES-1));
    }
}
