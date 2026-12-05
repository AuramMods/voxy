package me.cortex.voxy.client.core;

import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2IntMap;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.WorldSection;
import me.cortex.voxy.common.world.other.Mapper;
import net.irisshaders.iris.Iris;
import net.irisshaders.iris.shaderpack.materialmap.WorldRenderingSettings;
import net.minecraft.client.Minecraft;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;
import org.lwjgl.system.MemoryUtil;

import java.nio.ShortBuffer;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongPredicate;
import java.util.function.IntUnaryOperator;

import static org.lwjgl.opengl.GL11C.*;
import static org.lwjgl.opengl.GL12C.*;
import static org.lwjgl.opengl.GL15C.glBindBuffer;
import static org.lwjgl.opengl.GL21C.GL_PIXEL_UNPACK_BUFFER;
import static org.lwjgl.opengl.GL21C.GL_PIXEL_UNPACK_BUFFER_BINDING;
import static org.lwjgl.opengl.GL30C.GL_R16UI;
import static org.lwjgl.opengl.GL30C.GL_RED_INTEGER;
import static org.lwjgl.opengl.GL41C.glProgramUniform4i;

/** Exact block material IDs from cached LOD 0 sections for shader-pack light propagation. */
public final class VoxyLpvVolume implements AutoCloseable {
    private static final long REFRESH_INTERVAL = TimeUnit.MILLISECONDS.toNanos(750);
    private static final int[] UNPACK_PARAMETERS = {
            GL_UNPACK_ALIGNMENT, GL_UNPACK_ROW_LENGTH, GL_UNPACK_IMAGE_HEIGHT,
            GL_UNPACK_SKIP_PIXELS, GL_UNPACK_SKIP_ROWS, GL_UNPACK_SKIP_IMAGES, GL_UNPACK_SWAP_BYTES
    };

    private final WorldEngine world;
    private final int side;
    private final Int2IntOpenHashMap materials = new Int2IntOpenHashMap();
    private final AtomicLong changes = new AtomicLong();
    private ShortBuffer pixels;
    private CompletableFuture<Boolean> pending;
    private Request requested;
    private Request uploaded;
    private long lastRequest;
    private int texture;
    private volatile boolean closing;

    VoxyLpvVolume(WorldEngine world) {
        this.world = world;
        this.side = Iris.getCurrentPack().map(pack -> pack.getShaderPackOptions().getOptionValues())
                .filter(options -> options.getOptionSet().getStringOptions().containsKey("LPV_SIZE"))
                .map(options -> switch (options.getStringValueOrDefault("LPV_SIZE")) {
                    case "6" -> 64;
                    case "7" -> 128;
                    case "8" -> 256;
                    default -> 0;
                }).orElse(0);
    }

    void invalidate() {
        this.changes.incrementAndGet();
    }

    public int bind(int program, int boundsLocation) {
        var minecraft = Minecraft.getInstance();
        if (this.side == 0 || minecraft.level == null || this.closing) {
            glProgramUniform4i(program, boundsLocation, 0, 0, 0, 0);
            return 0;
        }

        if (this.pending != null && this.pending.isDone()) {
            try {
                if (this.pending.join()) {
                    this.upload();
                    this.uploaded = this.requested;
                } else {
                    this.uploaded = null;
                }
            } catch (CompletionException failure) {
                Logger.warn("Could not read Voxy terrain for flood-fill lighting", failure.getCause());
                this.uploaded = null;
                this.requested = null;
                this.lastRequest = System.nanoTime();
            } finally {
                this.pending = null;
            }
        }

        var camera = minecraft.gameRenderer.getMainCamera().getPosition();
        int x = Mth.floor(camera.x) - this.side / 2;
        int y = Mth.floor(camera.y) - this.side / 2;
        int z = Mth.floor(camera.z) - this.side / 2;
        long now = System.nanoTime();
        if (this.pending == null && (this.lastRequest == 0 || now - this.lastRequest >= REFRESH_INTERVAL)) {
            this.lastRequest = now;
            var level = minecraft.level;
            var chunks = level.getChunkSource();
            var request = new Request(x, y, z, this.side, this.changes.get(), level.getMinBuildHeight(),
                    level.getMaxBuildHeight(), key -> chunks.hasChunk(ChunkPos.getX(key), ChunkPos.getZ(key)));
            if (!request.matches(this.requested)) {
                this.requested = request;
                if (request.hasDistantChunks()) {
                    if (this.pixels == null) this.pixels = MemoryUtil.memAllocShort(this.side * this.side * this.side);
                    var blockIds = WorldRenderingSettings.INSTANCE.getBlockStateIds();
                    this.pending = CompletableFuture.supplyAsync(() -> this.read(request, blockIds));
                } else {
                    this.uploaded = null;
                }
            }
        }

        if (this.uploaded == null) {
            glProgramUniform4i(program, boundsLocation, 0, 0, 0, 0);
            return 0;
        }
        glProgramUniform4i(program, boundsLocation, x - this.uploaded.x, y - this.uploaded.y,
                z - this.uploaded.z, this.side);
        return this.texture;
    }

    private boolean read(Request request, Object2IntMap<BlockState> blockIds) {
        MemoryUtil.memSet(this.pixels, 0);
        var mapper = this.world.getMapper();
        IntUnaryOperator shaderMaterial = blockId -> this.materials.computeIfAbsent(blockId, (int id) -> {
            var state = mapper.getBlockStateFromBlockId(id);
            int mapped = blockIds == null ? -1 : blockIds.getOrDefault(state, -1);
            return materialId(mapped, state.getLightEmission());
        });
        boolean nonEmpty = false;
        for (int y = request.firstSectionY; y <= request.lastSectionY; y++) {
            for (int z = request.z >> 5; z <= (request.z + this.side - 1) >> 5; z++) {
                for (int x = request.x >> 5; x <= (request.x + this.side - 1) >> 5; x++) {
                    if (this.closing) return false;
                    if (!request.intersectsDistantChunks(x, z)) continue;
                    var section = this.world.acquireIfExists(0, x, y, z);
                    if (section == null) continue;
                    try {
                        synchronized (section) {
                            if (section.getNonEmptyBlockCount() != 0) {
                                nonEmpty |= copySection(section._unsafeGetRawDataArray(), x << 5, y << 5, z << 5,
                                        request, shaderMaterial, this.pixels);
                            }
                        }
                    } finally {
                        section.release();
                    }
                }
            }
        }
        return nonEmpty;
    }

    static boolean copySection(long[] data, int originX, int originY, int originZ, Request request,
            IntUnaryOperator shaderMaterial, ShortBuffer pixels) {
        int side = request.side;
        int minX = Math.max(originX, request.x);
        int minY = Math.max(originY, request.y);
        int minZ = Math.max(originZ, request.z);
        int maxX = Math.min(originX + 32, request.x + side);
        int maxY = Math.min(originY + 32, request.y + side);
        int maxZ = Math.min(originZ + 32, request.z + side);
        boolean written = false;
        for (int chunkZ = minZ >> 4; chunkZ <= (maxZ - 1) >> 4; chunkZ++) {
            for (int chunkX = minX >> 4; chunkX <= (maxX - 1) >> 4; chunkX++) {
                if (!request.isDistant(chunkX, chunkZ)) continue;
                int firstX = Math.max(minX, chunkX << 4);
                int lastX = Math.min(maxX, (chunkX + 1) << 4);
                int firstZ = Math.max(minZ, chunkZ << 4);
                int lastZ = Math.min(maxZ, (chunkZ + 1) << 4);
                for (int z = firstZ; z < lastZ; z++) {
                    for (int y = minY; y < maxY; y++) {
                        int from = WorldSection.getIndex(firstX - originX, y - originY, z - originZ);
                        int to = firstX - request.x + side * ((y - request.y) + side * (z - request.z));
                        for (int x = firstX; x < lastX; x++, from++, to++) {
                            int blockId = Mapper.getBlockId(data[from]);
                            if (blockId == 0) continue;
                            pixels.put(to, (short) shaderMaterial.applyAsInt(blockId));
                            written = true;
                        }
                    }
                }
            }
        }
        return written;
    }

    static int materialId(int mapped, int emission) {
        // AuramBliss reserves 1 for ordinary blocks and 200..214 for generic emitters.
        if (mapped > 0 && mapped < 2048) return mapped;
        return emission > 0 ? 199 + Math.min(emission, 15) : 1;
    }

    private void upload() {
        int previousTexture = glGetInteger(GL_TEXTURE_BINDING_3D);
        int previousUnpackBuffer = glGetInteger(GL_PIXEL_UNPACK_BUFFER_BINDING);
        int[] unpack = new int[UNPACK_PARAMETERS.length];
        try {
            glBindBuffer(GL_PIXEL_UNPACK_BUFFER, 0);
            for (int i = 0; i < UNPACK_PARAMETERS.length; i++) {
                unpack[i] = glGetInteger(UNPACK_PARAMETERS[i]);
                glPixelStorei(UNPACK_PARAMETERS[i], i == 0 ? 2 : 0);
            }
            if (this.texture == 0) {
                this.texture = glGenTextures();
                glBindTexture(GL_TEXTURE_3D, this.texture);
                glTexParameteri(GL_TEXTURE_3D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
                glTexParameteri(GL_TEXTURE_3D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
                glTexImage3D(GL_TEXTURE_3D, 0, GL_R16UI, this.side, this.side, this.side, 0,
                        GL_RED_INTEGER, GL_UNSIGNED_SHORT, this.pixels);
            } else {
                glBindTexture(GL_TEXTURE_3D, this.texture);
                glTexSubImage3D(GL_TEXTURE_3D, 0, 0, 0, 0, this.side, this.side, this.side,
                        GL_RED_INTEGER, GL_UNSIGNED_SHORT, this.pixels);
            }
        } finally {
            glBindTexture(GL_TEXTURE_3D, previousTexture);
            glBindBuffer(GL_PIXEL_UNPACK_BUFFER, previousUnpackBuffer);
            for (int i = 0; i < UNPACK_PARAMETERS.length; i++) glPixelStorei(UNPACK_PARAMETERS[i], unpack[i]);
        }
    }

    @Override
    public void close() {
        this.closing = true;
        if (this.pending != null) this.pending.handle((result, failure) -> null).join();
        if (this.pixels != null) MemoryUtil.memFree(this.pixels);
        if (this.texture != 0) glDeleteTextures(this.texture);
    }

    static final class Request {
        final int x, y, z, side;
        final int firstSectionY, lastSectionY;
        private final long revision;
        private final int firstChunkX, firstChunkZ, chunksX, chunksZ;
        private final boolean[] distantChunks;
        private final boolean hasDistantChunks;

        Request(int x, int y, int z, int side, long revision, int minBuildHeight, int maxBuildHeight,
                LongPredicate vanillaChunkLoaded) {
            this.x = x;
            this.y = y;
            this.z = z;
            this.side = side;
            this.revision = revision;
            this.firstSectionY = Math.max(y, minBuildHeight) >> 5;
            this.lastSectionY = (Math.min(y + side, maxBuildHeight) - 1) >> 5;
            this.firstChunkX = x >> 4;
            this.firstChunkZ = z >> 4;
            this.chunksX = ((x + side - 1) >> 4) - this.firstChunkX + 1;
            this.chunksZ = ((z + side - 1) >> 4) - this.firstChunkZ + 1;
            this.distantChunks = new boolean[this.chunksX * this.chunksZ];
            boolean hasDistant = false;
            for (int dz = 0; dz < this.chunksZ; dz++) {
                for (int dx = 0; dx < this.chunksX; dx++) {
                    // Client chunk residency is captured on the render thread, before the worker reads Voxy.
                    boolean distant = !vanillaChunkLoaded.test(ChunkPos.asLong(this.firstChunkX + dx, this.firstChunkZ + dz));
                    this.distantChunks[dx + dz * this.chunksX] = distant;
                    hasDistant |= distant;
                }
            }
            this.hasDistantChunks = hasDistant;
        }

        boolean hasDistantChunks() {
            return this.hasDistantChunks && this.firstSectionY <= this.lastSectionY;
        }

        boolean matches(Request other) {
            return other != null && this.x == other.x && this.y == other.y && this.z == other.z
                    && this.revision == other.revision && Arrays.equals(this.distantChunks, other.distantChunks);
        }

        boolean isDistant(int x, int z) {
            int dx = x - this.firstChunkX;
            int dz = z - this.firstChunkZ;
            return dx >= 0 && dx < this.chunksX && dz >= 0 && dz < this.chunksZ
                    && this.distantChunks[dx + dz * this.chunksX];
        }

        boolean intersectsDistantChunks(int sectionX, int sectionZ) {
            int x = sectionX << 1;
            int z = sectionZ << 1;
            return this.isDistant(x, z) || this.isDistant(x + 1, z)
                    || this.isDistant(x, z + 1) || this.isDistant(x + 1, z + 1);
        }
    }
}
