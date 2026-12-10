package me.cortex.voxy.client.core.rendering;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import me.cortex.voxy.client.core.gl.GlBuffer;
import me.cortex.voxy.client.core.rendering.util.UploadStream;
import me.cortex.voxy.commonImpl.VoxyCommon;
import net.minecraft.core.SectionPos;
import org.lwjgl.system.MemoryUtil;

/** Embeddium section coverage for the opaque and translucent terrain handoffs. */
public final class NearTerrainCoverage {
    private LongOpenHashSet submitted = new LongOpenHashSet();
    private LongOpenHashSet submittedTranslucent = new LongOpenHashSet();
    private LongOpenHashSet translucentSections = new LongOpenHashSet();
    private LongOpenHashSet opaqueSections = new LongOpenHashSet();
    private GlBuffer buffer = new GlBuffer(48);
    private boolean dirty = true;
    private long revision;

    public long getRevision() {
        return this.revision;
    }
    public void beginSolidPass() {
        this.submitted.clear();
        this.submittedTranslucent.clear();
    }

    /** Chunk renderer replacement invalidates the old draw list immediately. */
    public void invalidateDraws() {
        this.beginSolidPass();
        this.dirty |= !this.opaqueSections.isEmpty() || !this.translucentSections.isEmpty();
        this.opaqueSections.clear();
        this.translucentSections.clear();
    }

    public void submit(int x, int y, int z) {
        this.submitted.add(sectionKey(x, y, z));
    }

    public void submitTranslucent(int x, int y, int z) {
        this.submittedTranslucent.add(sectionKey(x, y, z));
    }

    public boolean fullySubmitsTile(int x, int y, int z, int minY, int maxY) {
        for (int dy = 0; dy < 2; dy++) {
            int sectionY = y + dy;
            if ((sectionY + 1) * 16 <= minY || sectionY * 16 >= maxY) continue;
            for (int dz = 0; dz < 2; dz++) {
                for (int dx = 0; dx < 2; dx++) {
                    if (!this.opaqueSections.contains(sectionKey(x + dx, sectionY, z + dz))) return false;
                }
            }
        }
        return true;
    }

    private static long sectionKey(int x, int y, int z) {
        if (VoxyCommon.IS_MINE_IN_ABYSS) {
            int sector = (x + 512) >> 10;
            x -= sector << 10;
            y += 16 + (256 - 32 - sector * 30);
        }
        return SectionPos.asLong(x, y, z);
    }

    public void upload(Viewport<?> viewport, boolean enabled) {
        if (!enabled) {
            this.submitted.clear();
            this.submittedTranslucent.clear();
        }
        if (!this.opaqueSections.equals(this.submitted)) {
            var previous = this.opaqueSections;
            this.opaqueSections = this.submitted;
            this.submitted = previous;
            this.dirty = true;
        }
        if (!this.translucentSections.equals(this.submittedTranslucent)) {
            var previous = this.translucentSections;
            this.translucentSections = this.submittedTranslucent;
            this.submittedTranslucent = previous;
            this.dirty = true;
        }
        if (this.dirty) {
            this.upload();
            this.dirty = false;
            this.revision++;
        }
        this.bind(viewport);
        // Never let a pass reuse a collection from a frame where no near draw ran.
        this.submitted.clear();
        this.submittedTranslucent.clear();
    }

    public void bind(Viewport<?> viewport) {
        viewport.nearTerrainSections = this.buffer;
    }

    private void upload() {
        int slots = tableSize(this.opaqueSections.size());
        int translucentSlots = this.translucentSections.isEmpty() ? 0 : tableSize(this.translucentSections.size());
        long bytes = (slots + translucentSlots + 1L) * 16;
        if (bytes > this.buffer.size()) {
            this.buffer.free();
            this.buffer = new GlBuffer(bytes);
        }
        long header = UploadStream.INSTANCE.upload(this.buffer, 0, bytes);
        MemoryUtil.memSet(header, 0, bytes);
        MemoryUtil.memPutInt(header, slots - 1);
        MemoryUtil.memPutInt(header + 8, translucentSlots);
        long ptr = header + 16;
        var opaque = this.opaqueSections.iterator();
        while (opaque.hasNext()) {
            writeSection(ptr, slots - 1, opaque.nextLong());
        }
        long translucentPtr = ptr + slots * 16L;
        var translucent = this.translucentSections.iterator();
        while (translucent.hasNext()) {
            writeSection(translucentPtr, translucentSlots - 1, translucent.nextLong());
        }
        UploadStream.INSTANCE.commit();
    }

    private static int tableSize(int count) {
        return Integer.highestOneBit(Math.max(1, count) * 2 - 1) << 1;
    }

    private static void writeSection(long table, int mask, long pos) {
        int x = SectionPos.x(pos);
        int y = SectionPos.y(pos);
        int z = SectionPos.z(pos);
        int slot = (x * 73856093 ^ y * 19349663 ^ z * 83492791) & mask;
        while (MemoryUtil.memGetInt(table + slot * 16L + 12) != 0) {
            slot = (slot + 1) & mask;
        }
        long entry = table + slot * 16L;
        MemoryUtil.memPutInt(entry, x);
        MemoryUtil.memPutInt(entry + 4, y);
        MemoryUtil.memPutInt(entry + 8, z);
        MemoryUtil.memPutInt(entry + 12, 1);
    }

    public void free() {
        this.buffer.free();
    }
}
