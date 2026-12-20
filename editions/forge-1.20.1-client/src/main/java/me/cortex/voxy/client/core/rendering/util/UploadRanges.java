package me.cortex.voxy.client.core.rendering.util;

import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongList;
import me.cortex.voxy.common.util.AllocationArena;

import static me.cortex.voxy.common.util.AllocationArena.SIZE_LIMIT;

final class UploadRanges {
    interface Flush {
        void range(long address, long length);
    }

    private final AllocationArena arena = new AllocationArena();
    private final Flush flush;
    private LongArrayList frame = new LongArrayList();
    private int flushed;
    private long length;

    UploadRanges(long capacity, Flush flush) {
        this.arena.setLimit(capacity);
        this.flush = flush;
    }

    long reserve(int size) {
        if (this.flushed < this.frame.size()) {
            long base = this.frame.getLong(this.frame.size() - 1);
            if (this.arena.expand(base, size)) {
                long address = base + this.length;
                this.length += size;
                return address;
            }
        }
        long base = this.arena.alloc(size);
        if (base != SIZE_LIMIT) {
            this.frame.add(base);
            this.length = size;
        }
        return base;
    }

    void commit() {
        while (this.flushed < this.frame.size()) {
            long base = this.frame.getLong(this.flushed);
            long size = this.flushed == this.frame.size() - 1 ? this.length : this.arena.getSize(base);
            this.flush.range(base, size);
            this.flushed++;
        }
    }

    LongList endFrame() {
        if (this.flushed != this.frame.size()) throw new IllegalStateException("Uncommitted upload ranges");
        if (this.frame.isEmpty()) return LongList.of();
        LongArrayList submitted = this.frame;
        this.frame = new LongArrayList();
        this.flushed = 0;
        return submitted;
    }

    void retire(LongList submitted) {
        submitted.forEach(this.arena::free);
    }
}
