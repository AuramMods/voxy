package me.cortex.voxy.client.network;

import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import me.cortex.voxy.client.LodWorkTrace;
import me.cortex.voxy.client.core.IGetVoxyRenderSystem;
import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.client.core.rendering.Viewport;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.commonImpl.VoxyCommon;
import me.cortex.voxy.common.config.section.LodSectionStorage;
import me.cortex.voxy.common.network.DirectLodChannel;
import me.cortex.voxy.common.network.LodChannel;
import me.cortex.voxy.common.network.LodSectionCodec;
import me.cortex.voxy.common.network.PortalLodChannel;
import me.cortex.voxy.common.network.RegistryLodPalette;
import me.cortex.voxy.common.world.LodSectionSnapshot;
import me.cortex.voxy.common.world.SurfaceDataCoverage;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.WorldSection;
import me.cortex.voxy.commonImpl.WorldIdentifier;
import me.cortex.voxy.server.ServerLodService;
import net.minecraft.client.Minecraft;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

import java.io.IOException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.LongConsumer;

@Mod.EventBusSubscriber(modid = "voxy", value = Dist.CLIENT, bus = Mod.EventBusSubscriber.Bus.FORGE)
public final class ClientLodStream {
    public static final boolean DIRECT_TARGETS_ENABLED = !Boolean.getBoolean("voxy.disableDirectLod")
            && !VoxyCommon.IS_MINE_IN_ABYSS;

    private static volatile Context context;
    private static volatile LodChannel.Scope announced;
    private static final Map<Long, PortalLodChannel.Open> portalOffers = new HashMap<>();
    private static final Map<Long, Context> portalContexts = new ConcurrentHashMap<>();
    private static ThreadPoolExecutor worker;
    private static long receivedBytes;
    private static long receivedTiles;
    private static long nextViewScan;
    private static long lastViewTiles;
    private static ViewSignature previousPlan;
    private static long[] previousView;

    private record Context(LodChannel.Scope scope, WorldIdentifier vanilla, WorldIdentifier remote,
                           RegistryAccess registries, WorldEngine world, LodSectionStorage storage, DirectSession direct) {}

    public record PortalWorld(long scope, WorldEngine engine, float radius) {}

    /** Render-thread state for one negotiated world scope. Payloads are verified on the cache worker. */
    public static final class DirectSession {
        private static final int MAX_TRACKED = 32_768;
        private static final long[] NO_SECTIONS = {};
        private final long scope;
        private final LongOpenHashSet waiting = new LongOpenHashSet();
        private final LongOpenHashSet waitingConnected = new LongOpenHashSet();
        private final LongOpenHashSet changed = new LongOpenHashSet();
        private final Long2ObjectLinkedOpenHashMap<Data> data = new Long2ObjectLinkedOpenHashMap<>();
        private volatile long epoch = 1;

        public enum Data { NEEDS_REQUEST, WAITING, PRESENT, UNAVAILABLE }

        private DirectSession(long scope) {
            this.scope = scope;
        }

        public Data state(long key) {
            if (this.waiting.contains(key)) return Data.WAITING;
            return this.data.getOrDefault(key, Data.NEEDS_REQUEST);
        }

        private void result(long key, Data result) {
            this.waiting.remove(key);
            this.waitingConnected.remove(key);
            this.data.putAndMoveToLast(key, result);
            if (result == Data.PRESENT) this.changed.add(key);
            if (result == Data.UNAVAILABLE) LodWorkTrace.section("directDataUnavailable", key, 0, -1);
            if (this.data.size() > MAX_TRACKED) {
                this.changed.remove(this.data.firstLongKey());
                this.data.removeFirst();
            }
        }

        public void drainChanges(LongConsumer consumer) {
            if (this.changed.isEmpty()) return;
            this.changed.forEach(consumer);
            this.changed.clear();
        }

        public int inFlightAt(int detail, LongOpenHashSet visible) {
            int count = 0;
            var iterator = this.waiting.iterator();
            while (iterator.hasNext()) {
                long key = iterator.nextLong();
                if (visible.contains(key) && WorldEngine.getLevel(key) == detail) count++;
            }
            return count;
        }

        public boolean preempt(LongOpenHashSet desired, int detail, int lookaheadLimit) {
            int lowPriority = 0;
            var iterator = this.waiting.iterator();
            while (iterator.hasNext()) {
                long key = iterator.nextLong();
                if (this.waitingConnected.contains(key)) continue;
                if (!desired.contains(key) || (detail >= 0 && WorldEngine.getLevel(key) > detail)) lowPriority++;
            }
            // Keep useful transfers when a moving view only invalidates a minority of the batch.
            if (lowPriority <= lookaheadLimit || lowPriority * 2 <= this.waiting.size()) return false;
            this.changed.addAll(this.waiting);
            this.waiting.clear();
            this.waitingConnected.clear();
            this.epoch++;
            this.fetch(NO_SECTIONS, NO_SECTIONS);
            return true;
        }

        public void revisit(long key) {
            if (this.data.get(key) == Data.UNAVAILABLE) this.data.remove(key);
        }

        public int inFlight() {
            return this.waiting.size();
        }

        public int capacity() {
            return LodChannel.MAX_OFFER - this.waiting.size();
        }

        public int connectedInFlight() {
            return this.waitingConnected.size();
        }

        public void fetch(long[] keys, long[] connected) {
            for (long key : connected) this.waitingConnected.add(key);
            for (long key : keys) {
                this.waiting.add(key);
                LodWorkTrace.section(this.waitingConnected.contains(key) ? "directConnectedDemand" : "directDemand", key, 0, -1);
            }
            DirectLodChannel.send(new DirectLodChannel.Demand(this.epoch,
                    new LodChannel.Request(this.scope, DirectLodChannel.DEMAND, keys)));
        }
    }

    private record ViewSignature(int x, int y, int z, int yaw, int pitch, int width, int height,
                                 int projectionScale, float radius, float precision) {}

    private ClientLodStream() {}

    public static void open() {
        worker = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(128), task -> {
            var thread = new Thread(task, "Voxy multiplayer LODs");
            thread.setDaemon(true);
            return thread;
        });
        LodChannel.setClientHandler(ClientLodStream::receive);
        DirectLodChannel.setClientHandler(ClientLodStream::receiveDirect);
        PortalLodChannel.setClientHandler(ClientLodStream::receivePortal);
    }

    public static void close() {
        announced = null;
        context = null;
        previousPlan = null;
        previousView = null;
        LodChannel.setClientHandler(message -> {});
        DirectLodChannel.setClientHandler(message -> {});
        PortalLodChannel.setClientHandler(message -> {});
        portalOffers.clear();
        for (var entry : portalContexts.entrySet()) closePortal(entry.getKey());
        if (worker != null) {
            worker.shutdown();
            try {
                if (!worker.awaitTermination(5, TimeUnit.SECONDS)) {
                    Logger.warn("Voxy multiplayer cache worker has pending work at logout");
                }
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
            }
            worker = null;
        }
        Logger.info("Voxy LOD session received " + receivedBytes + " compressed bytes");
        receivedBytes = 0;
        receivedTiles = 0;
    }

    public static WorldIdentifier identity(WorldIdentifier vanilla) {
        var ready = context;
        if (ready != null && ready.vanilla.equals(vanilla)) return ready.remote;
        return vanilla;
    }

    public static boolean isChangingDimension(ResourceLocation destination) {
        var scope = announced;
        return scope != null && !scope.dimension().equals(destination);
    }

    public static boolean hasScope() {
        var scope = announced;
        var level = Minecraft.getInstance().level;
        return level != null && (isReadingLocalTerrain()
                || scope != null && scope.dimension().equals(level.dimension().location()));
    }

    public static long getReceivedSectionCount() {
        return receivedTiles;
    }

    public static boolean isReadingLocalTerrain() {
        var client = Minecraft.getInstance();
        return client.level != null && ServerLodService.hasLocalTerrain(client.getSingleplayerServer(),
                client.level.dimension());
    }

    public static float clampRadius(float blocks) {
        if (isReadingLocalTerrain()) {
            return ServerLodService.clampLocalRadius(Minecraft.getInstance().getSingleplayerServer(), blocks);
        }
        var ready = announced;
        var level = Minecraft.getInstance().level;
        return ready == null || level == null || !ready.dimension().equals(level.dimension().location())
                ? blocks : Math.min(blocks, ready.radiusChunks() * 16f);
    }

    public static DirectSession directSession(WorldEngine world) {
        var current = context;
        if (current != null && current.world == world) return current.direct;
        for (var secondary : portalContexts.values()) {
            if (secondary.world == world) return secondary.direct;
        }
        return null;
    }

    public static PortalWorld portalWorld(ResourceLocation dimension) {
        for (var secondary : portalContexts.values()) {
            if (secondary.scope.dimension().equals(dimension)) {
                return new PortalWorld(secondary.scope.scope(), secondary.world, secondary.scope.radiusChunks() * 16f);
            }
        }
        return null;
    }

    public static boolean isPortalScopeActive(long scope) {
        return portalContexts.containsKey(scope);
    }

    public static void prioritize(Viewport<?> viewport) {
        var ready = context;
        var minecraft = Minecraft.getInstance();
        var level = minecraft.level;
        long now = System.nanoTime();
        if (ready == null || ready.direct != null || level == null || previousPlan != null && now < nextViewScan) return;
        nextViewScan = now + TimeUnit.MILLISECONDS.toNanos(500);
        var camera = minecraft.gameRenderer.getMainCamera();
        float radius = clampRadius(VoxyConfig.CONFIG.getLodRenderDistanceBlocks());
        var signature = new ViewSignature((int) Math.floor(viewport.cameraX), (int) Math.floor(viewport.cameraY),
                (int) Math.floor(viewport.cameraZ), Math.round(camera.getYRot() / 4), Math.round(camera.getXRot() / 4),
                viewport.width, viewport.height, Math.round(viewport.projection.m11() * 256), radius,
                VoxyConfig.CONFIG.subDivisionSize);
        if (lastViewTiles == receivedTiles && signature.equals(previousPlan)) return;
        previousPlan = signature;
        lastViewTiles = receivedTiles;
        var view = new ClientLodDemand(viewport, level.getMinBuildHeight(), level.getMaxBuildHeight(), radius);
        submit(ready, () -> {
            var wanted = view.plan(ready.storage);
            var keys = Arrays.copyOf(wanted, Math.min(wanted.length, LodChannel.MAX_OFFER));
            int pinned = Math.min(keys.length, LodChannel.MAX_OFFER / 4);
            int count = pinned;
            for (int i = pinned; i < wanted.length && count < keys.length; i++) {
                if (ready.storage.remoteTile(wanted[i]) == null) keys[count++] = wanted[i];
            }
            var demand = Arrays.copyOf(keys, count);
            Minecraft.getInstance().execute(() -> {
                if (context != ready || Arrays.equals(previousView, demand)) return;
                long batch = previousView == null ? LodChannel.VIEW_READY : LodChannel.VIEW_CHANGED;
                previousView = demand;
                LodChannel.request(new LodChannel.Request(ready.scope.scope(), batch, demand));
            });
        });
    }

    @SubscribeEvent
    public static void onTick(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END) return;
        var pending = announced;
        var level = Minecraft.getInstance().level;
        if (context == null && pending != null && level != null && pending.dimension().equals(level.dimension().location())) {
            begin(pending);
        }
        if (level != null) portalOffers.values().forEach(ClientLodStream::beginPortal);
    }

    private static void receivePortal(PortalLodChannel.Update update) {
        if (update instanceof PortalLodChannel.Open open) {
            if (DIRECT_TARGETS_ENABLED && open.scope().radiusChunks() >= 1 && open.scope().radiusChunks() <= 2048) {
                portalOffers.put(open.scope().scope(), open);
                beginPortal(open);
            }
        } else if (update instanceof PortalLodChannel.Close close) {
            portalOffers.remove(close.scope());
            closePortal(close.scope());
        }
    }

    private static void beginPortal(PortalLodChannel.Open open) {
        var scope = open.scope();
        var level = Minecraft.getInstance().level;
        if (worker == null || level == null || level.dimension().location().equals(scope.dimension())
                || portalContexts.containsKey(scope.scope())) return;
        var dimension = ResourceKey.create(Registries.DIMENSION, scope.dimension());
        var type = ResourceKey.create(Registries.DIMENSION_TYPE, open.dimensionType());
        var remote = new WorldIdentifier(dimension, open.biomeSeed(), type, scope.world());
        var world = remote.getOrCreateEngine();
        if (world == null || !(world.storage instanceof LodSectionStorage storage)) return;
        world.acquireRef();
        portalContexts.put(scope.scope(), new Context(scope, null, remote, level.registryAccess(), world, storage,
                new DirectSession(scope.scope())));
        Logger.info("Opened Voxy portal LOD stream for " + scope.dimension());
    }

    private static void closePortal(long scope) {
        var secondary = portalContexts.remove(scope);
        if (secondary != null) secondary.world.releaseRef();
    }

    private static void receive(LodChannel.ClientMessage message) {
        if (message instanceof LodChannel.Scope scope) {
            begin(scope);
        } else if (message instanceof LodChannel.Offer offer) {
            var ready = context;
            if (ready != null && ready.direct == null && ready.scope.scope() == offer.scope()) {
                submit(ready, () -> requestMissing(ready, offer));
            }
        } else if (message instanceof LodChannel.Section section) {
            var ready = context;
            if (ready != null && ready.direct == null && ready.scope.scope() == section.scope()) {
                receivedBytes += section.data().length;
                receivedTiles++;
                LodWorkTrace.section("payloadReceived", section.key(), section.data().length, -1);
                submit(ready, () -> accept(ready, section, true));
            }
        }
    }

    private static void begin(LodChannel.Scope scope) {
        if (scope.radiusChunks() < 1 || scope.radiusChunks() > 2048) return;
        announced = scope;
        var minecraft = Minecraft.getInstance();
        var level = minecraft.level;
        if (worker == null || level == null || !scope.dimension().equals(level.dimension().location())) {
            context = null;
            return;
        }
        var vanilla = WorldIdentifier.of(level);
        if (vanilla == null) return;
        var remote = new WorldIdentifier(vanilla.key, vanilla.biomeSeed, vanilla.dimension, scope.world());
        var world = remote.getOrCreateEngine();
        if (world == null || !(world.storage instanceof LodSectionStorage storage)) return;
        var previous = context;
        if (previous != null && previous.scope.equals(scope)) return;
        var connection = minecraft.getConnection();
        var direct = DIRECT_TARGETS_ENABLED && connection != null
                && DirectLodChannel.available(connection.getConnection()) ? new DirectSession(scope.scope()) : null;
        context = new Context(scope, vanilla, remote, level.registryAccess(), world, storage, direct);
        previousPlan = null;
        previousView = null;
        nextViewScan = 0;
        if (previous == null || previous.world != world || previous.scope.radiusChunks() != scope.radiusChunks()
                || previous.direct != direct) {
            var renderer = (IGetVoxyRenderSystem) minecraft.levelRenderer;
            renderer.voxy$shutdownRenderer();
            renderer.voxy$createRenderer();
            Logger.info("Opened Voxy multiplayer LOD stream for " + scope.dimension());
        }
    }

    private static void submit(Context ready, Runnable task) {
        var pool = worker;
        if (pool == null) return;
        ready.world.acquireRef();
        try {
            pool.execute(() -> {
                try {
                    if (isCurrent(ready)) task.run();
                } catch (RuntimeException error) {
                    Logger.warn("Voxy multiplayer cache job failed: " + error);
                } finally {
                    ready.world.releaseRef();
                }
            });
        } catch (RejectedExecutionException ex) {
            ready.world.releaseRef();
        }
    }

    private static boolean isCurrent(Context ready, long epoch) {
        return isCurrent(ready) && ready.direct != null && ready.direct.epoch == epoch;
    }

    private static boolean isCurrent(Context ready) {
        return context == ready || portalContexts.get(ready.scope.scope()) == ready;
    }

    private static Context directContext(long scope) {
        var main = context;
        return main != null && main.scope.scope() == scope ? main : portalContexts.get(scope);
    }

    private static void receiveDirect(DirectLodChannel.Reply message) {
        if (message instanceof DirectLodChannel.Offer wrapped) {
            var offer = wrapped.offer();
            var ready = directContext(offer.scope());
            if (ready == null || !isCurrent(ready, wrapped.epoch())) return;
            submit(ready, () -> reconcileDirect(ready, wrapped.epoch(), offer));
        } else if (message instanceof DirectLodChannel.Tile wrapped) {
            var tile = wrapped.tile();
            var ready = directContext(tile.scope());
            if (ready == null || !isCurrent(ready, wrapped.epoch())) return;
            if (tile.version() == null) {
                ready.direct.result(tile.key(), DirectSession.Data.UNAVAILABLE);
                return;
            }
            receivedBytes += tile.data().length;
            receivedTiles++;
            LodWorkTrace.section("payloadReceived", tile.key(), tile.data().length, -1);
            submit(ready, () -> {
                if (!isCurrent(ready, wrapped.epoch())) return;
                var result = accept(ready, tile, false) ? DirectSession.Data.PRESENT : DirectSession.Data.UNAVAILABLE;
                Minecraft.getInstance().execute(() -> {
                    if (isCurrent(ready, wrapped.epoch())) ready.direct.result(tile.key(), result);
                });
            });
        }
    }

    private static void reconcileDirect(Context ready, long epoch, LodChannel.Offer offer) {
        var keys = offer.keys();
        var missing = new long[keys.length];
        var results = new DirectSession.Data[keys.length];
        int count = 0;
        for (int i = 0; i < keys.length; i++) {
            if (!isCurrent(ready, epoch)) return;
            long key = keys[i];
            var version = offer.versions()[i];
            if (version == null) {
                results[i] = DirectSession.Data.UNAVAILABLE;
            } else if (ready.storage.needsRemote(key, ready.scope.session(), version)) {
                missing[count++] = key;
            } else {
                results[i] = DirectSession.Data.PRESENT;
            }
        }
        var request = new LodChannel.Request(offer.scope(), offer.batch(), Arrays.copyOf(missing, count));
        Minecraft.getInstance().execute(() -> {
            if (!isCurrent(ready, epoch)) return;
            for (int i = 0; i < keys.length; i++) {
                if (results[i] != null) ready.direct.result(keys[i], results[i]);
            }
            if (LodWorkTrace.ENABLED) for (long key : request.keys()) LodWorkTrace.section("payloadRequested", key, 0, -1);
            DirectLodChannel.send(new DirectLodChannel.Demand(epoch, request));
        });
    }

    private static void requestMissing(Context ready, LodChannel.Offer offer) {
        var keys = new long[offer.keys().length];
        int count = 0;
        boolean available = false;
        for (int i = 0; i < keys.length; i++) {
            if (context != ready) return;
            long key = offer.keys()[i];
            var version = offer.versions()[i];
            if (version == null) {
                var tile = ready.storage.remoteTile(key);
                if (tile != null && !ready.scope.session().equals(tile.session())) forget(ready, key);
            } else {
                available = true;
                if (ready.storage.needsRemote(key, ready.scope.session(), version)) keys[count++] = key;
            }
        }
        if (!available) return;
        var request = new LodChannel.Request(offer.scope(), offer.batch(), Arrays.copyOf(keys, count));
        Minecraft.getInstance().execute(() -> {
            if (context == ready) {
                if (LodWorkTrace.ENABLED) for (long key : request.keys()) LodWorkTrace.section("payloadRequested", key, 0, -1);
                LodChannel.request(request);
            }
        });
    }

    private static boolean accept(Context ready, LodChannel.Section message, boolean hierarchy) {
        if (message.version() == null || message.version().revision() < 1) return false;
        if (!ready.storage.needsRemote(message.key(), ready.scope.session(), message.version())) return true;
        var palette = new RegistryLodPalette(ready.world.getMapper(), ready.registries);
        LodSectionSnapshot snapshot;
        try {
            snapshot = LodSectionCodec.decode(message.key(), message.data(), palette);
        } catch (IOException failure) {
            Logger.warn("Discarded invalid Voxy section: " + failure.getMessage());
            return false;
        }
        if (!isCurrent(ready)) return false;
        int level = WorldEngine.getLevel(snapshot.key());
        byte children = snapshot.children();
        var target = ready.world.acquire(snapshot.key());
        try {
            synchronized (target) {
                byte previous = target.getNonEmptyChildren();
                byte drawable = hierarchy ? drawableChildren(ready, snapshot.key(), children, previous) : children;
                if (drawable != children) {
                    snapshot = new LodSectionSnapshot(snapshot.key(), drawable, snapshot.coverage(), snapshot.voxels());
                }
                if (ready.storage.commitRemote(snapshot, ready.scope.session(), message.version(), children)) {
                    snapshot.copyInto(target);
                    notifyMeshUpdate(ready.world, target, previous != drawable);
                }
            }
        } finally {
            target.release();
        }
        if (hierarchy && level < WorldEngine.MAX_LOD_LAYER) {
            refreshParent(ready, parent(snapshot.key()));
        }
        return true;
    }

    private static void forget(Context ready, long key) {
        if (!ready.storage.forgetRemote(key, ready.scope.session())) return;
        int level = WorldEngine.getLevel(key);
        var target = ready.world.acquireIfExists(key);
        if (target != null) {
            try {
                synchronized (target) {
                    boolean hadChildren = target.getNonEmptyChildren() != 0;
                    new LodSectionSnapshot(key, (byte) 0, SurfaceDataCoverage.legacy(level),
                            new long[WorldSection.SECTION_VOLUME]).copyInto(target);
                    notifyMeshUpdate(ready.world, target, hadChildren);
                }
            } finally {
                target.release(WorldSection.RELEASE_HINT_DONT_CACHE);
            }
        }
        if (level < WorldEngine.MAX_LOD_LAYER) refreshParent(ready, parent(key));
    }

    private static long parent(long key) {
        return WorldEngine.getWorldSectionId(WorldEngine.getLevel(key) + 1, WorldEngine.getX(key) >> 1,
                WorldEngine.getY(key) >> 1, WorldEngine.getZ(key) >> 1);
    }

    private static void refreshParent(Context ready, long key) {
        var tile = ready.storage.remoteTile(key);
        if (tile == null) return;
        var section = ready.world.acquireIfExists(key);
        if (section == null) return;
        try {
            synchronized (section) {
                byte previous = section.getNonEmptyChildren();
                byte children = drawableChildren(ready, key, tile.children(), previous);
                if (previous != children) {
                    section._unsafeSetNonEmptyChildren(children);
                    ready.storage.saveSection(section);
                    ready.world.markDirty(section, WorldEngine.UPDATE_TYPE_CHILD_EXISTENCE_BIT
                            | WorldEngine.UPDATE_TYPE_DONT_SAVE, 0);
                }
            }
        } finally {
            section.release();
        }
    }

    private static byte drawableChildren(Context ready, long key, byte advertised, byte previous) {
        int lod = WorldEngine.getLevel(key) - 1;
        if (lod < 0 || advertised == 0) return advertised;
        int baseX = WorldEngine.getX(key) * 2;
        int baseY = WorldEngine.getY(key) * 2;
        int baseZ = WorldEngine.getZ(key) * 2;
        int available = 0;
        for (int child = 0; child < 8; child++) {
            if ((advertised & 1 << child) == 0) continue;
            long childKey = WorldEngine.getWorldSectionId(lod, baseX + (child & 1),
                    baseY + ((child >> 2) & 1), baseZ + ((child >> 1) & 1));
            if (ready.storage.remoteTile(childKey) != null) available |= 1 << child;
        }
        return selectDrawableChildren(previous, advertised, (byte) available);
    }

    static byte selectDrawableChildren(byte previous, byte advertised, byte available) {
        // A cold parent waits for full coverage. A parent already split keeps every usable child.
        return (available & advertised) == advertised ? advertised : (byte) (previous & advertised & available);
    }

    private static void notifyMeshUpdate(WorldEngine world, WorldSection section, boolean childrenChanged) {
        int flags = WorldEngine.UPDATE_TYPE_BLOCK_BIT | WorldEngine.UPDATE_TYPE_DONT_SAVE;
        if (childrenChanged) flags |= WorldEngine.UPDATE_TYPE_CHILD_EXISTENCE_BIT;
        world.markDirty(section, flags, WorldEngine.ALL_MESH_NEIGHBORS);
    }
}
