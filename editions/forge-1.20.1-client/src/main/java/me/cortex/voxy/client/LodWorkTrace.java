package me.cortex.voxy.client;

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import jdk.jfr.Category;
import jdk.jfr.Event;
import jdk.jfr.Label;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;
import me.cortex.voxy.common.world.WorldEngine;
import org.lwjgl.system.MemoryUtil;

/** Optional JFR evidence from mesh workers, the stream, and actual terrain command generation. */
public final class LodWorkTrace {
    public static final boolean ENABLED = Boolean.getBoolean("voxy.traceLodWork");
    private static final Long2IntOpenHashMap DRAWN = new Long2IntOpenHashMap();
    private static final Long2LongOpenHashMap UPLOADED_AT = new Long2LongOpenHashMap();
    private static volatile int renderer;

    private LodWorkTrace() {}

    public static int renderer() {
        return renderer;
    }

    public static void rendererStarted() {
        if (!ENABLED) return;
        renderer++;
        DRAWN.clear();
        UPLOADED_AT.clear();
        emit("rendererStarted", renderer, 0, 0, -1, System.nanoTime());
    }

    public static void section(String action, long key, long bytes, int quadOffset) {
        if (ENABLED) emit(action, renderer, key, bytes, quadOffset, System.nanoTime());
    }

    public static void upload(long key, long bytes, int quadOffset) {
        long now = System.nanoTime();
        UPLOADED_AT.put(key, now);
        DRAWN.remove(key);
        emit("gpuUpload", renderer, key, bytes, quadOffset, now);
    }

    public static void drawFrame(int generation, long submitted, int inputCount, int count, int rows, long address) {
        // Frame rows use the section field for the number of tiles from traversal.
        emit("drawFrame", generation, Integer.toUnsignedLong(inputCount), count, rows, submitted);
        if (generation != renderer) return;
        for (int i = 0; i < rows; i++, address += 12) {
            long key = ((long) MemoryUtil.memGetInt(address) << 32)
                    | Integer.toUnsignedLong(MemoryUtil.memGetInt(address + 4));
            int quadOffset = MemoryUtil.memGetInt(address + 8);
            if (submitted < UPLOADED_AT.get(key)) continue;
            if (DRAWN.containsKey(key) && DRAWN.get(key) == quadOffset) continue;
            DRAWN.put(key, quadOffset);
            emit("firstDrawCommand", generation, key, 0, quadOffset, submitted);
        }
    }

    private static void emit(String action, int generation, long key, long bytes, int quadOffset, long observedNanos) {
        var event = new Work();
        if (!event.isEnabled()) return;
        event.action = action;
        event.renderer = generation;
        event.section = key;
        event.detail = WorldEngine.getLevel(key);
        event.bytes = bytes;
        event.quadOffset = quadOffset;
        event.observedNanos = observedNanos;
        event.commit();
    }

    @Name("voxy.LodWork")
    @Label("Voxy LOD work")
    @Category("Voxy")
    @StackTrace(false)
    static final class Work extends Event {
        String action;
        int renderer;
        long section;
        int detail;
        long bytes;
        int quadOffset;
        long observedNanos;
    }
}
