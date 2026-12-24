package me.cortex.voxy.client.core.rendering.util;

import me.cortex.voxy.client.core.gl.GlPersistentMappedBuffer;
import org.lwjgl.system.MemoryUtil;

import static org.lwjgl.opengl.GL11C.glGetInteger;
import static org.lwjgl.opengl.GL30C.glBindBufferRange;
import static org.lwjgl.opengl.GL31C.GL_UNIFORM_BUFFER;
import static org.lwjgl.opengl.GL31C.GL_UNIFORM_BUFFER_OFFSET_ALIGNMENT;
import static org.lwjgl.opengl.GL45C.*;

/**
 * Small per-view uniforms that the GPU reads directly from mapped memory. Copying them into a private buffer instead
 * ends the current render pass and submits its command buffer on tile-based and Metal-backed drivers.
 */
public final class UniformRing {
    // Even with every portal and cube face visible, this covers far more frames than the driver queues.
    private static final int SLOTS = 256;
    private final GlPersistentMappedBuffer buffer;
    private final int size;
    private final int stride;
    private int slot;

    public UniformRing(int size) {
        this.size = size;
        this.stride = UploadStream.alignUp(size, Math.max(16, glGetInteger(GL_UNIFORM_BUFFER_OFFSET_ALIGNMENT)));
        this.buffer = new GlPersistentMappedBuffer((long) this.stride * SLOTS,
                GL_CLIENT_STORAGE_BIT | GL_MAP_WRITE_BIT | GL_MAP_UNSYNCHRONIZED_BIT | GL_MAP_FLUSH_EXPLICIT_BIT).name("UniformRing");
        MemoryUtil.memSet(this.buffer.addr(), 0, this.stride);
        this.flush();
    }

    /** Moves to the next slot and returns its address. Call {@link #flush} after writing it. */
    public long next() {
        this.slot = (this.slot + 1) % SLOTS;
        return this.buffer.addr() + this.offset();
    }

    public void flush() {
        glFlushMappedNamedBufferRange(this.buffer.id, this.offset(), this.size);
    }

    public void bind(int binding) {
        glBindBufferRange(GL_UNIFORM_BUFFER, binding, this.buffer.id, this.offset(), this.size);
    }

    public void free() {
        this.buffer.free();
    }

    private long offset() {
        return (long) this.slot * this.stride;
    }
}
