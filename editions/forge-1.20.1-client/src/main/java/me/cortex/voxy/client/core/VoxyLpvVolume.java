package me.cortex.voxy.client.core;

import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2IntMap;
import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap;
import me.cortex.voxy.client.ICheekyClientChunkCache;
import me.cortex.voxy.client.LodWorkTrace;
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
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.PalettedContainer;
import org.lwjgl.opengl.GL;
import org.lwjgl.system.MemoryUtil;

import java.nio.ShortBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntUnaryOperator;
import java.util.function.LongPredicate;

import static org.lwjgl.opengl.GL11C.*;
import static org.lwjgl.opengl.GL12C.*;
import static org.lwjgl.opengl.GL15C.glBindBuffer;
import static org.lwjgl.opengl.GL21C.GL_PIXEL_UNPACK_BUFFER;
import static org.lwjgl.opengl.GL21C.GL_PIXEL_UNPACK_BUFFER_BINDING;
import static org.lwjgl.opengl.GL30C.GL_R16UI;
import static org.lwjgl.opengl.GL30C.GL_RED_INTEGER;
import static org.lwjgl.opengl.GL41C.glProgramUniform4i;
import static org.lwjgl.opengl.GL43C.glCopyImageSubData;

/** Exact block material IDs from client chunks and cached LOD 0 for light propagation. */
public final class VoxyLpvVolume implements AutoCloseable {
    private static final long REFRESH_INTERVAL = TimeUnit.MILLISECONDS.toNanos(750);
    private static final int[] UNPACK_PARAMETERS = {
            GL_UNPACK_ALIGNMENT, GL_UNPACK_ROW_LENGTH, GL_UNPACK_IMAGE_HEIGHT,
            GL_UNPACK_SKIP_PIXELS, GL_UNPACK_SKIP_ROWS, GL_UNPACK_SKIP_IMAGES, GL_UNPACK_SWAP_BYTES
    };

    private final WorldEngine world;
    private final int side;
    private final Int2IntOpenHashMap cachedMaterials = new Int2IntOpenHashMap();
    private final Reference2IntOpenHashMap<BlockState> liveMaterials = new Reference2IntOpenHashMap<>();
    private final AtomicLong changes = new AtomicLong();
    private ShortBuffer pixels;
    private ShortBuffer uploadedPixels;
    private CompletableFuture<LpvUploadPlan> pending;
    private Request requested;
    private List<LevelChunk> requestedClientChunks = List.of();
    private Request uploaded;
    private long lastRequest;
    private int texture;
    private int spareTexture;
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
                var plan = this.pending.join();
                if (plan != null) {
                    this.upload(plan);
                    this.uploaded = this.requested;
                    var reuse = this.uploadedPixels;
                    this.uploadedPixels = this.pixels;
                    this.pixels = reuse;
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
            var chunks = (ICheekyClientChunkCache) level.getChunkSource();
            var clientChunks = new ArrayList<LevelChunk>();
            var request = new Request(x, y, z, this.side, this.changes.get(), level.getMinBuildHeight(),
                    level.getMaxBuildHeight(), key -> {
                        var chunk = chunks.voxy$cheekyGetChunk(ChunkPos.getX(key), ChunkPos.getZ(key));
                        if (chunk == null) return false;
                        clientChunks.add(chunk);
                        return true;
                    });
            if (!request.matches(this.requested) || !clientChunks.equals(this.requestedClientChunks)) {
                this.requested = request;
                this.requestedClientChunks = clientChunks;
                if (request.firstSectionY <= request.lastSectionY) {
                    if (this.pixels == null) this.pixels = MemoryUtil.memAllocShort(this.side * this.side * this.side);
                    var blockIds = WorldRenderingSettings.INSTANCE.getBlockStateIds();
                    var liveSections = snapshotClientSections(clientChunks, request);
                    var previous = this.uploaded;
                    var previousPixels = this.uploadedPixels;
                    // For smaller volumes, a full shifted upload costs less than a copy and several uploads.
                    boolean moveIncrementally = this.side >= 256 && GL.getCapabilities().glCopyImageSubData != 0;
                    this.pending = CompletableFuture.supplyAsync(() -> {
                        if (!this.read(request, blockIds, liveSections)) return null;
                        if (previous == null || previousPixels == null) return LpvUploadPlan.FULL;
                        int dx = request.x - previous.x;
                        int dy = request.y - previous.y;
                        int dz = request.z - previous.z;
                        if (!moveIncrementally && (dx != 0 || dy != 0 || dz != 0)) return LpvUploadPlan.FULL;
                        return LpvUploadPlan.compare(this.side, dx, dy, dz, previousPixels, this.pixels);
                    });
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

    private static List<ClientSection> snapshotClientSections(List<LevelChunk> chunks, Request request) {
        var sections = new ArrayList<ClientSection>();
        for (var chunk : chunks) {
            int firstY = Math.max(chunk.getMinSection(), request.y >> 4);
            int lastY = Math.min(chunk.getMaxSection() - 1, (request.y + request.side - 1) >> 4);
            for (int y = firstY; y <= lastY; y++) {
                var section = chunk.getSection(y - chunk.getMinSection());
                if (section.hasOnlyAir()) continue;
                // Copy the packed palette on the client thread. The worker reads no mutable chunk state.
                sections.add(new ClientSection(chunk.getPos().getMinBlockX(), y << 4,
                        chunk.getPos().getMinBlockZ(), section.getStates().copy()));
            }
        }
        return sections;
    }

    private record ClientSection(int x, int y, int z, PalettedContainer<BlockState> states) {}

    private boolean read(Request request, Object2IntMap<BlockState> blockIds, List<ClientSection> liveSections) {
        MemoryUtil.memSet(this.pixels, 0);
        var mapper = this.world.getMapper();
        IntUnaryOperator shaderMaterial = blockId -> this.cachedMaterials.computeIfAbsent(blockId,
                (int id) -> this.getMaterial(mapper.getBlockStateFromBlockId(id), blockIds));
        boolean nonEmpty = false;
        for (var section : liveSections) {
            if (this.closing) return false;
            nonEmpty |= copyClientSection(section.x, section.y, section.z, request,
                    index -> this.getMaterial(section.states.get(index & 15, index >> 8, (index >> 4) & 15), blockIds),
                    this.pixels);
        }
        for (int y = request.firstSectionY; y <= request.lastSectionY; y++) {
            for (int z = request.z >> 5; z <= (request.z + this.side - 1) >> 5; z++) {
                for (int x = request.x >> 5; x <= (request.x + this.side - 1) >> 5; x++) {
                    if (this.closing) return false;
                    if (!request.intersectsCachedChunks(x, z)) continue;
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
                if (!request.needsCachedChunk(chunkX, chunkZ)) continue;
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

    static boolean copyClientSection(int originX, int originY, int originZ, Request request,
            IntUnaryOperator shaderMaterial, ShortBuffer pixels) {
        int side = request.side;
        int minX = Math.max(originX, request.x);
        int minY = Math.max(originY, request.y);
        int minZ = Math.max(originZ, request.z);
        int maxX = Math.min(originX + 16, request.x + side);
        int maxY = Math.min(originY + 16, request.y + side);
        int maxZ = Math.min(originZ + 16, request.z + side);
        boolean written = false;
        for (int z = minZ; z < maxZ; z++) {
            for (int y = minY; y < maxY; y++) {
                int from = minX - originX + 16 * (z - originZ + 16 * (y - originY));
                int to = minX - request.x + side * (y - request.y + side * (z - request.z));
                for (int x = minX; x < maxX; x++, from++, to++) {
                    int material = shaderMaterial.applyAsInt(from);
                    if (material == 0) continue;
                    pixels.put(to, (short) material);
                    written = true;
                }
            }
        }
        return written;
    }

    private int getMaterial(BlockState state, Object2IntMap<BlockState> blockIds) {
        int material = this.liveMaterials.getOrDefault(state, -1);
        if (material >= 0) return material;
        material = state.isAir() ? 0 : materialId(blockIds == null ? -1 : blockIds.getOrDefault(state, -1),
                state.getLightEmission(), state.canOcclude());
        this.liveMaterials.put(state, material);
        return material;
    }

    static int materialId(int mapped, int emission, boolean occludes) {
        // AuramBliss reserves 1 for ordinary blocks and 200..214 for generic emitters.
        if (mapped > 0 && mapped < 2048) return mapped;
        return emission > 0 ? 199 + Math.min(emission, 15) : occludes ? 1 : 0;
    }

    private void upload(LpvUploadPlan plan) {
        if (!plan.full() && plan.uploads().isEmpty()) return;

        int previousTexture = glGetInteger(GL_TEXTURE_BINDING_3D);
        int previousUnpackBuffer = glGetInteger(GL_PIXEL_UNPACK_BUFFER_BINDING);
        int[] unpack = new int[UNPACK_PARAMETERS.length];
        int written;
        try {
            glBindBuffer(GL_PIXEL_UNPACK_BUFFER, 0);
            for (int i = 0; i < UNPACK_PARAMETERS.length; i++) {
                unpack[i] = glGetInteger(UNPACK_PARAMETERS[i]);
                glPixelStorei(UNPACK_PARAMETERS[i], i == 0 ? 2 : 0);
            }
            if (this.texture == 0) {
                this.texture = this.allocateTexture(this.pixels);
                written = this.side * this.side * this.side;
            } else if (plan.full()) {
                glBindTexture(GL_TEXTURE_3D, this.texture);
                glTexSubImage3D(GL_TEXTURE_3D, 0, 0, 0, 0, this.side, this.side, this.side,
                        GL_RED_INTEGER, GL_UNSIGNED_SHORT, this.pixels);
                written = this.side * this.side * this.side;
            } else {
                int dx = this.requested.x - this.uploaded.x;
                int dy = this.requested.y - this.uploaded.y;
                int dz = this.requested.z - this.uploaded.z;
                boolean shifted = dx != 0 || dy != 0 || dz != 0;
                int target = this.texture;
                if (shifted) {
                    if (this.spareTexture == 0) this.spareTexture = this.allocateTexture(null);
                    target = this.spareTexture;
                    for (var area : plan.copies()) {
                        glCopyImageSubData(this.texture, GL_TEXTURE_3D, 0, area.x() + dx, area.y() + dy, area.z() + dz,
                                target, GL_TEXTURE_3D, 0, area.x(), area.y(), area.z(),
                                area.width(), area.height(), area.depth());
                    }
                }
                written = 0;
                glBindTexture(GL_TEXTURE_3D, target);
                glPixelStorei(GL_UNPACK_ROW_LENGTH, this.side);
                glPixelStorei(GL_UNPACK_IMAGE_HEIGHT, this.side);
                long base = MemoryUtil.memAddress(this.pixels);
                for (var area : plan.uploads()) {
                    long offset = area.x() + this.side * (area.y() + (long) area.z() * this.side);
                    nglTexSubImage3D(GL_TEXTURE_3D, 0, area.x(), area.y(), area.z(), area.width(), area.height(),
                            area.depth(), GL_RED_INTEGER, GL_UNSIGNED_SHORT, base + Short.BYTES * offset);
                    written += area.volume();
                }
                if (shifted) {
                    this.spareTexture = this.texture;
                    this.texture = target;
                }
            }
        } finally {
            glBindTexture(GL_TEXTURE_3D, previousTexture);
            glBindBuffer(GL_PIXEL_UNPACK_BUFFER, previousUnpackBuffer);
            for (int i = 0; i < UNPACK_PARAMETERS.length; i++) glPixelStorei(UNPACK_PARAMETERS[i], unpack[i]);
        }
        if (LodWorkTrace.ENABLED) LodWorkTrace.section("lpvUpload", 0, (long) written * Short.BYTES, plan.uploads().size());
    }

    private int allocateTexture(ShortBuffer initial) {
        int id = glGenTextures();
        glBindTexture(GL_TEXTURE_3D, id);
        glTexParameteri(GL_TEXTURE_3D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
        glTexParameteri(GL_TEXTURE_3D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
        glTexImage3D(GL_TEXTURE_3D, 0, GL_R16UI, this.side, this.side, this.side, 0,
                GL_RED_INTEGER, GL_UNSIGNED_SHORT, initial);
        return id;
    }

    @Override
    public void close() {
        this.closing = true;
        if (this.pending != null) this.pending.handle((result, failure) -> null).join();
        if (this.pixels != null) MemoryUtil.memFree(this.pixels);
        if (this.uploadedPixels != null) MemoryUtil.memFree(this.uploadedPixels);
        if (this.texture != 0) glDeleteTextures(this.texture);
        if (this.spareTexture != 0) glDeleteTextures(this.spareTexture);
    }

    static final class Request {
        final int x, y, z, side;
        final int firstSectionY, lastSectionY;
        private final long revision;
        private final int firstChunkX, firstChunkZ, chunksX, chunksZ;
        private final boolean[] cachedChunks;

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
            this.cachedChunks = new boolean[this.chunksX * this.chunksZ];
            for (int dz = 0; dz < this.chunksZ; dz++) {
                for (int dx = 0; dx < this.chunksX; dx++) {
                    // Client data, including empty sections, takes priority over cached blocks.
                    this.cachedChunks[dx + dz * this.chunksX] =
                            !vanillaChunkLoaded.test(ChunkPos.asLong(this.firstChunkX + dx, this.firstChunkZ + dz));
                }
            }
        }

        boolean matches(Request other) {
            return other != null && this.x == other.x && this.y == other.y && this.z == other.z
                    && this.revision == other.revision && Arrays.equals(this.cachedChunks, other.cachedChunks);
        }

        boolean needsCachedChunk(int x, int z) {
            int dx = x - this.firstChunkX;
            int dz = z - this.firstChunkZ;
            return dx >= 0 && dx < this.chunksX && dz >= 0 && dz < this.chunksZ
                    && this.cachedChunks[dx + dz * this.chunksX];
        }

        boolean intersectsCachedChunks(int sectionX, int sectionZ) {
            int x = sectionX << 1;
            int z = sectionZ << 1;
            return this.needsCachedChunk(x, z) || this.needsCachedChunk(x + 1, z)
                    || this.needsCachedChunk(x, z + 1) || this.needsCachedChunk(x + 1, z + 1);
        }
    }
}
