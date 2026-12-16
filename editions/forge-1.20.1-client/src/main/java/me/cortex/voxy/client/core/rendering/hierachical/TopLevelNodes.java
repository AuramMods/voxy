package me.cortex.voxy.client.core.rendering.hierachical;

import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;

import java.util.BitSet;

final class TopLevelNodes {
    private static final int MAX_GAP_BYTES = 1024;
    private final Int2IntOpenHashMap slots = new Int2IntOpenHashMap();
    private final int[] ids;
    private final BitSet dirty = new BitSet();

    @FunctionalInterface
    interface Writer {
        void write(int[] ids, int first, int count);
    }

    TopLevelNodes(int capacity) {
        this.ids = new int[capacity];
        this.slots.defaultReturnValue(-1);
    }

    int size() {
        return this.slots.size();
    }

    void add(int id) {
        int slot = this.size();
        if (slot == this.ids.length) throw new IllegalStateException("Top level node count greater than capacity");
        if (this.slots.putIfAbsent(id, slot) != -1) throw new IllegalStateException("Duplicate top level node");
        this.ids[slot] = id;
        this.dirty.set(slot);
    }

    void remove(int id) {
        int slot = this.slots.remove(id);
        if (slot == -1) throw new IllegalStateException("Missing top level node");
        int last = this.size();
        if (slot == last) return;
        int moved = this.ids[last];
        this.ids[slot] = moved;
        this.slots.put(moved, slot);
        this.dirty.set(slot);
    }

    void flush(Writer writer) {
        int size = this.size();
        int first = this.dirty.nextSetBit(0);
        while (first >= 0 && first < size) {
            int end = first + 1;
            int next = this.dirty.nextSetBit(end);
            while (next >= 0 && next < size && next - end <= MAX_GAP_BYTES / Integer.BYTES) {
                end = next + 1;
                next = this.dirty.nextSetBit(end);
            }
            writer.write(this.ids, first, end - first);
            first = next;
        }
        this.dirty.clear();
    }
}
