package me.cortex.voxy.client.core.rendering;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import me.cortex.voxy.client.core.gl.GlBuffer;
import me.cortex.voxy.client.core.rendering.hierachical.AsyncNodeManager;
import me.cortex.voxy.client.core.rendering.util.UploadStream;
import me.cortex.voxy.client.network.ClientLodStream;
import me.cortex.voxy.common.world.WorldEngine;
import org.lwjgl.system.MemoryUtil;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

import static org.lwjgl.opengl.GL30.glBindBufferBase;
import static org.lwjgl.opengl.GL43.GL_SHADER_STORAGE_BUFFER;

/** Owns the main viewport's target plan and publishes coverage after the geometry uploads. */
public final class DirectLodTerrain {
    private static final int BUILD_LIMIT = 64;
    private static final long VIEW_INTERVAL = TimeUnit.MILLISECONDS.toNanos(50);
    private static final int MASK_BINDING = 7;
    private static final int[] HIDDEN_MASK = {};

    private record ViewSignature(int x, int y, int z, int viewX, int viewY, int viewZ,
                                 int width, int height, float projection, float radius, float subdivision) {}
    private record Selection(LodDemandView view, LodTargetPlan plan, LongOpenHashSet keys) {}
    private enum Tile { WAITING, DRAWABLE, EMPTY, UNAVAILABLE, REMOVING }

    private final AsyncNodeManager nodes;
    private final ClientLodStream.DirectSession network;
    private final int minY;
    private final int maxY;
    private final Thread planner;
    private final AtomicReference<LodDemandView> pending = new AtomicReference<>();
    private volatile boolean running = true;
    private volatile Selection completed;
    private volatile LongOpenHashSet wanted = new LongOpenHashSet();
    private LodDemandView requested;
    private Selection current;
    private ViewSignature signature;
    private long nextView;

    private final Long2ObjectOpenHashMap<Tile> tiles = new Long2ObjectOpenHashMap<>();
    private final LodDrawCover cover = new LodDrawCover();
    private final LongArrayList changedTiles = new LongArrayList();
    private GlBuffer maskBuffer = new GlBuffer(32, true);
    private int waiting;
    private int stage = -1;
    private boolean masksDirty;

    public DirectLodTerrain(AsyncNodeManager nodes, ClientLodStream.DirectSession network, int minY, int maxY) {
        this.nodes = nodes;
        this.network = network;
        this.minY = minY;
        this.maxY = maxY;
        this.nodes.enableDirectTargets(key -> this.wanted.contains(key), this::publication);
        this.planner = new Thread(this::planLoop, "Voxy LOD target planner");
        this.planner.setDaemon(true);
        this.planner.start();
    }

    private void planLoop() {
        while (this.running) {
            var view = this.pending.getAndSet(null);
            if (view == null) {
                LockSupport.park();
                continue;
            }
            var plan = LodTargetPlan.select(view, () -> this.pending.get() != null || !this.running);
            if (plan == null) continue;
            var keys = new LongOpenHashSet();
            for (int detail = 0; detail <= WorldEngine.MAX_LOD_LAYER; detail++) {
                for (var target : plan.stage(detail)) keys.add(target.key());
            }
            this.completed = new Selection(view, plan, keys);
        }
    }

    public void capture(Viewport<?> viewport, float radius, float subdivision) {
        var next = new ViewSignature((int) Math.floor(viewport.cameraX), (int) Math.floor(viewport.cameraY),
                (int) Math.floor(viewport.cameraZ), Math.round(viewport.modelView.m02() * 128),
                Math.round(viewport.modelView.m12() * 128), Math.round(viewport.modelView.m22() * 128),
                viewport.width, viewport.height,
                viewport.projection.m11(), radius, subdivision);
        long now = System.nanoTime();
        if (!next.equals(this.signature) && now >= this.nextView) {
            this.signature = next;
            this.nextView = now + VIEW_INTERVAL;
            this.requested = LodDemandView.capture(viewport, this.minY, this.maxY, radius, subdivision);
            this.pending.set(this.requested);
            LockSupport.unpark(this.planner);
        }
    }

    /** Called on the render thread after both geometry and node metadata reach the GPU. */
    private void publication(AsyncNodeManager.Publication publication, long key) {
        Tile previous = this.tiles.get(key);
        if (publication == AsyncNodeManager.Publication.REMOVED) {
            this.tiles.remove(key);
            this.masksDirty |= previous == Tile.REMOVING;
            return;
        }
        if (previous == null || previous == Tile.REMOVING) return;
        if (previous == Tile.WAITING) this.waiting--;
        this.tiles.put(key, switch (publication) {
            case MESH -> Tile.DRAWABLE;
            case EMPTY -> Tile.EMPTY;
            case UNAVAILABLE -> Tile.UNAVAILABLE;
            case REMOVED -> throw new IllegalStateException();
        });
        this.changedTiles.add(key);
    }

    public void update() {
        var selected = this.completed;
        boolean changedView = selected != null && selected != this.current && selected.view == this.requested;
        if (changedView) {
            if (this.network != null && this.current != null) {
                var keys = selected.keys.iterator();
                while (keys.hasNext()) {
                    long key = keys.nextLong();
                    if (!this.current.keys.contains(key)) this.network.revisit(key);
                }
            }
            this.current = selected;
            this.wanted = selected.keys;
            this.masksDirty |= this.cover.retain(region -> Double.isFinite(selected.view.visibleDistanceSquared(region)));
        }
        if (this.current == null) return;

        if (changedView) {
            for (int detail = 0; detail <= WorldEngine.MAX_LOD_LAYER; detail++) {
                for (var target : this.current.plan.stage(detail)) this.publish(target.key());
            }
        } else {
            for (int i = 0; i < this.changedTiles.size(); i++) this.publish(this.changedTiles.getLong(i));
        }
        this.changedTiles.clear();

        var entries = this.tiles.long2ObjectEntrySet().fastIterator();
        while (entries.hasNext()) {
            var entry = entries.next();
            long key = entry.getLongKey();
            var tile = entry.getValue();
            if (tile == Tile.REMOVING || this.current.keys.contains(key) || this.cover.draws(key)) continue;
            if (tile == Tile.WAITING) this.waiting--;
            if (this.nodes.removeTopLevel(key)) entry.setValue(Tile.REMOVING);
            else entries.remove();
            this.masksDirty |= tile == Tile.DRAWABLE;
        }
        if (this.masksDirty) {
            this.uploadMasks();
            this.nodes.trackShadowChanges().coverageChanged();
            this.masksDirty = false;
        }
        if (this.current.view != this.requested) return;

        int fetchLimit = this.network == null ? 0 : this.network.capacity();
        var batch = LodStageScheduler.next(this.current.plan, this::status, fetchLimit, BUILD_LIMIT - this.waiting);
        this.stage = batch.detail();
        if (this.network != null) {
            this.network.preempt(this.current.keys, this.stage);
            if (batch.fetch().length != 0) this.network.fetch(batch.fetch());
        }
        for (long key : batch.build()) {
            this.tiles.put(key, Tile.WAITING);
            this.waiting++;
            this.nodes.addTopLevel(key);
        }
    }

    private LodStageScheduler.State status(long key) {
        var tile = this.tiles.get(key);
        if (tile != null) {
            return switch (tile) {
                case DRAWABLE -> LodStageScheduler.State.DRAWABLE;
                case EMPTY -> LodStageScheduler.State.EMPTY;
                case UNAVAILABLE -> LodStageScheduler.State.UNAVAILABLE;
                case WAITING, REMOVING -> LodStageScheduler.State.WAITING;
            };
        }
        if (this.network == null) return LodStageScheduler.State.NEEDS_MESH;
        return switch (this.network.state(key)) {
            case NEEDS_REQUEST -> LodStageScheduler.State.NEEDS_DATA;
            case WAITING -> LodStageScheduler.State.WAITING;
            case PRESENT -> LodStageScheduler.State.NEEDS_MESH;
            case UNAVAILABLE -> LodStageScheduler.State.UNAVAILABLE;
        };
    }

    private void publish(long key) {
        var tile = this.tiles.get(key);
        if (tile == Tile.DRAWABLE) {
            if (this.current.keys.contains(key)) {
                this.masksDirty |= this.cover.publish(key, true);
            } else if (!this.cover.draws(key)) {
                this.masksDirty = true;
            }
        } else if (tile == Tile.EMPTY && this.current.keys.contains(key)) {
            this.masksDirty |= this.cover.publish(key, false);
        }
    }

    private void uploadMasks() {
        var masks = this.cover.partialMeshMasks();
        var entries = this.tiles.long2ObjectEntrySet().fastIterator();
        while (entries.hasNext()) {
            var entry = entries.next();
            long key = entry.getLongKey();
            if (!this.cover.draws(key) && (entry.getValue() == Tile.DRAWABLE || entry.getValue() == Tile.REMOVING)) {
                masks.put(key, HIDDEN_MASK);
            }
        }
        int slots = Integer.highestOneBit(Math.max(1, masks.size() * 4 - 1)) << 1;
        int maskWords = masks.values().stream().mapToInt(words -> words.length).sum();
        long payloadStart = 16L + slots * 16L;
        long size = payloadStart + maskWords * 4L;
        if (size > this.maskBuffer.size()) {
            this.maskBuffer.free();
            this.maskBuffer = new GlBuffer(Long.highestOneBit(size - 1) << 1);
        }
        long base = UploadStream.INSTANCE.upload(this.maskBuffer, 0, size);
        MemoryUtil.memSet(base, 0, size);
        MemoryUtil.memPutInt(base, slots - 1);
        int wordOffset = (int) (payloadStart / 4L);
        var iterator = masks.long2ObjectEntrySet().fastIterator();
        while (iterator.hasNext()) {
            var entry = iterator.next();
            long key = entry.getLongKey();
            int high = (int) (key >>> 32);
            int low = (int) key;
            int slot = (high * 73856093 ^ low * 19349663) & (slots - 1);
            long address;
            while (MemoryUtil.memGetInt((address = base + 16L + slot * 16L) + 8) != 0) {
                slot = (slot + 1) & (slots - 1);
            }
            int[] words = entry.getValue();
            MemoryUtil.memPutInt(address, high);
            MemoryUtil.memPutInt(address + 4, low);
            MemoryUtil.memPutInt(address + 8, words.length == 0 ? -1 : wordOffset);
            for (int word : words) MemoryUtil.memPutInt(base + 4L * wordOffset++, word);
        }
        UploadStream.INSTANCE.commit();
    }

    public void bind() {
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, MASK_BINDING, this.maskBuffer.id);
    }

    public void addDebug(java.util.List<String> debug) {
        debug.add("Direct LOD stage " + this.stage + ", waiting " + this.waiting + ", resident " + this.tiles.size());
    }

    public void close() {
        this.running = false;
        LockSupport.unpark(this.planner);
        this.maskBuffer.free();
    }
}
