package me.cortex.voxy.client.core.model;

import me.cortex.voxy.client.core.gl.GlBuffer;
import me.cortex.voxy.client.core.rendering.util.UploadStream;
import org.lwjgl.system.MemoryUtil;

import java.util.Arrays;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.function.IntUnaryOperator;

public final class BiomeBlendPalette {
    public static final int PALETTE_BASE = 0;
    public static final int PALETTE_CAPACITY = 8192;
    // 流体将四个形状位保留给高度，颜色只使用独立的 9 位索引。
    public static final int FLUID_PALETTE_BASE = PALETTE_CAPACITY;
    public static final int FLUID_PALETTE_CAPACITY = 512;
    public static final int NORMAL_COLOUR_BASE = FLUID_PALETTE_BASE + FLUID_PALETTE_CAPACITY;
    private final PaletteIndices indices = new PaletteIndices(0, PALETTE_CAPACITY, null);
    private final PaletteIndices fluidIndices = new PaletteIndices(FLUID_PALETTE_BASE, FLUID_PALETTE_CAPACITY,
            "Fluid blend palette full (512 entries); further colours keep biome edges");

    private final class PaletteIndices {
        // A positive slot holds the palette index plus one.
        private static final int UNSET = 0;
        private static final int FULL = -1;
        private final AtomicIntegerArray slots = new AtomicIntegerArray(1 << 15);
        private final int uploadBase;
        private final int capacity;
        private final String fullWarning;
        private int nextIndex;

        PaletteIndices(int uploadBase, int capacity, String fullWarning) {
            this.uploadBase = uploadBase;
            this.capacity = capacity;
            this.fullWarning = fullWarning;
        }

        int indexFor(int abgr) {
            int red = (abgr >>> 3) & 31;
            int green = (abgr >>> 11) & 31;
            int blue = (abgr >>> 19) & 31;
            int key = red | (green << 5) | (blue << 10);
            int slot = slots.get(key);
            if (slot == UNSET) slot = assign(key, abgr);
            return slot == FULL ? -1 : slot - 1;
        }

        private synchronized int assign(int key, int abgr) {
            int slot = slots.get(key);
            if (slot != UNSET) return slot;

            int index = nextIndex++;
            if (index >= capacity) {
                if (index == capacity && fullWarning != null) me.cortex.voxy.common.Logger.warn(fullWarning);
                slot = FULL;
            } else {
                pending.add(new int[]{uploadBase + index, abgr | 0xFF000000});
                slot = index + 1;
            }
            slots.set(key, slot);
            return slot;
        }
    }

    public int indexForFluid(int abgr) {
        return disabled ? -1 : fluidIndices.indexFor(abgr);
    }

    public record Snapshot(int[] colours, int[] rowBaseByModelId, int stride, int tintRevision) {
        static final Snapshot EMPTY = new Snapshot(new int[0], new int[0], 0, 0);
        // 返回 RGB，使有效的纯白色与缺失值 -1 分开。
        public int colourOf(int modelId, int biomeId) {
            if (modelId < 0 || modelId >= rowBaseByModelId.length || biomeId < 0 || biomeId >= stride) return -1;
            int base = rowBaseByModelId[modelId], idx = base + biomeId;
            return base < 0 || idx >= colours.length || colours[idx] == 0 ? -1 : colours[idx] & 0xFFFFFF;
        }
    }
    private volatile Snapshot snapshot = Snapshot.EMPTY;
    private final int[] lastTintChange = new int[1 << 16];
    private final ConcurrentLinkedQueue<int[]> pending = new ConcurrentLinkedQueue<>();
    private volatile boolean disabled;
    public Snapshot snapshot() { return snapshot; }
    public boolean hasNewerTint(int revision, int[] modelIds) {
        // Reading the publication first makes the revision table visible.
        if (revision == this.snapshot.tintRevision()) return false;
        for (int modelId : modelIds) {
            if (this.lastTintChange[modelId] > revision) return true;
        }
        return false;
    }

    void publishTintColours(int[] colours, int[] changedModels) {
        var previous = this.snapshot;
        int revision = previous.tintRevision() + 1;
        for (int modelId : changedModels) this.lastTintChange[modelId] = revision;
        this.snapshot = new Snapshot(colours, previous.rowBaseByModelId(), previous.stride(), revision);
    }
    public void disable() { disabled = true; }
    public int indexFor(int abgr) {
        return disabled ? -1 : indices.indexFor(abgr);
    }
    public boolean drainUploads(GlBuffer buffer) {
        boolean wrote = false; int[] entry;
        while ((entry = pending.poll()) != null) {
            MemoryUtil.memPutInt(UploadStream.INSTANCE.upload(buffer, (PALETTE_BASE + entry[0]) * 4L, 4), entry[1]);
            wrote = true;
        }
        return wrote;
    }
    void mirrorRow(int modelId, int base, IntUnaryOperator colourAt, int count) {
        Snapshot old = snapshot;
        int[] rows = grow(old.rowBaseByModelId(), modelId + 1);
        int[] colours = Arrays.copyOf(old.colours(), Math.max(old.colours().length, base + count));
        rows[modelId] = base;
        for (int i = 0; i < count; i++) colours[base + i] = colourAt.applyAsInt(i);
        snapshot = new Snapshot(colours, rows, count, old.tintRevision());
    }
    public void mirrorRebuild(long pairs, int modelCount, long address, int colourCount, int stride) {
        int max = 0;
        for (int i = 0; i < modelCount; i++) max = Math.max(max, (int) MemoryUtil.memGetLong(pairs + i * 8L));
        int[] rows = grow(new int[0], Math.max(snapshot.rowBaseByModelId().length, max + 1));
        for (int i = 0; i < modelCount; i++) { long pair = MemoryUtil.memGetLong(pairs + i * 8L); rows[(int) pair] = (int)(pair >>> 32); }
        int[] colours = new int[colourCount];
        for (int i = 0; i < colourCount; i++) colours[i] = MemoryUtil.memGetInt(address + i * 4L);
        snapshot = new Snapshot(colours, rows, stride, snapshot.tintRevision());
    }
    private static int[] grow(int[] old, int length) {
        int[] result = Arrays.copyOf(old, Math.max(old.length, length));
        Arrays.fill(result, old.length, result.length, -1);
        return result;
    }
}
