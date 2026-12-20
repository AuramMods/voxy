package me.cortex.voxy.client.core.rendering;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import me.cortex.voxy.client.LodWorkTrace;
import me.cortex.voxy.client.core.PortalLodDraw;
import me.cortex.voxy.client.core.gl.GlBuffer;
import me.cortex.voxy.client.core.rendering.hierachical.AsyncNodeManager;
import me.cortex.voxy.client.core.rendering.hierachical.HierarchicalOcclusionTraverser;
import me.cortex.voxy.client.core.rendering.util.UploadStream;
import me.cortex.voxy.client.network.ClientLodStream;
import me.cortex.voxy.common.world.WorldEngine;
import org.joml.FrustumIntersection;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.lwjgl.system.MemoryUtil;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

import static org.lwjgl.opengl.GL30.glBindBufferBase;
import static org.lwjgl.opengl.GL43.GL_SHADER_STORAGE_BUFFER;

/** Plans one shared mesh frontier for the cameras observing this world. */
public final class DirectLodTerrain {
    private static final int BUILD_LIMIT = 64;
    private static final int CONNECTED_REQUEST_LIMIT = 2;
    private static final long[] NO_SECTIONS = {};
    private static final int RETENTION_LIMIT = HierarchicalOcclusionTraverser.MAX_QUEUE_SIZE / 2;
    private static final int CACHED_PARENT_LIMIT = 64;
    private static final int WARM_FETCH_LIMIT = 32;
    private static final int WARM_BUILD_LIMIT = 32;
    private static final long VIEW_INTERVAL = TimeUnit.MILLISECONDS.toNanos(50);
    private static final long MESH_DEMAND_INTERVAL = TimeUnit.MILLISECONDS.toNanos(100);
    private static final long DOWNGRADE_INTERVAL = TimeUnit.SECONDS.toNanos(1);
    private static final double DOWNGRADE_DISTANCE_MARGIN_SQUARED = 1.2 * 1.2;
    private static final int MASK_BINDING = 7;

    private record ViewSignature(int x, int y, int z, int viewX, int viewY, int viewZ,
                                 int width, int height, float projection, float radius, float subdivision) {}
    private record PortalSignature(ViewSignature camera, PortalLodDraw.TraversalBounds bounds) {}
    private record PortalCamera(PortalSignature signature, LodDemandView view) {}
    private record ShadowCamera(Matrix4fc lightSpace, LodDemandView view) {}
    private record Selection(LodDemandSet demand, LodTargetPlan plan, LongOpenHashSet keys, LodDemandView radial) {}
    private enum Tile { WAITING, DRAWABLE, EMPTY, UNAVAILABLE, REMOVING }

    private final AsyncNodeManager nodes;
    private final ClientLodStream.DirectSession network;
    private final SectionUpdateRouter sectionUpdates;
    private final NearTerrainCoverage nearTerrain;
    private final int minY;
    private final int maxY;
    private final Thread planner;
    private final AtomicReference<LodDemandSet> pending = new AtomicReference<>();
    private volatile boolean running = true;
    private volatile Selection completed;
    private volatile LodWarmup warmPlan;
    private LodDemandSet requested;
    private Selection current;
    private LodVisibilityOrder.Center revealCenter;
    private ViewSignature signature;
    private LodDemandView mainView;
    private final Map<UUID, PortalCamera> portalCameras = new LinkedHashMap<>();
    private final Map<Integer, ShadowCamera> shadowCameras = new LinkedHashMap<>();
    private boolean demandChanged;
    private long nextView;

    private final Long2ObjectOpenHashMap<Tile> tiles = new Long2ObjectOpenHashMap<>();
    private final LodDrawCover cover = new LodDrawCover(key -> {
        Tile tile = this.tiles.get(key);
        return tile == Tile.DRAWABLE || tile == Tile.REMOVING;
    });
    private final LodVisibilityOrder revealOrder = new LodVisibilityOrder();
    private final LongLinkedOpenHashSet cachedDowngrades = new LongLinkedOpenHashSet();
    private long nextDowngrade = System.nanoTime();
    private long earlyDowngrade = LodStageScheduler.NO_DOWNGRADE;
    private final ConcurrentTileSet unavailable = new ConcurrentTileSet();
    private final LongOpenHashSet pendingBuilds = new LongOpenHashSet();
    private final ConcurrentLinkedQueue<Long> refreshed = new ConcurrentLinkedQueue<>();
    private final LongArrayList changedTiles = new LongArrayList();
    private GlBuffer maskBuffer = new GlBuffer(32, true);
    private final int[] waiting = new int[WorldEngine.MAX_LOD_LAYER + 1];
    private int viewId;
    private int stage = -1;
    private int meshDemand;
    private LodWarmup activeWarmPlan;
    private int warmWaiting;
    private long nextMeshDemandSample = System.nanoTime();
    private boolean masksDirty;

    public DirectLodTerrain(AsyncNodeManager nodes, ClientLodStream.DirectSession network,
                            SectionUpdateRouter sectionUpdates, NearTerrainCoverage nearTerrain, int minY, int maxY) {
        this.nodes = nodes;
        this.network = network;
        this.sectionUpdates = sectionUpdates;
        this.nearTerrain = nearTerrain;
        this.minY = minY;
        this.maxY = maxY;
        this.nodes.enableDirectTargets(this::publication, this::dataArrived);
        this.planner = new Thread(this::planLoop, "Voxy LOD target planner");
        this.planner.setDaemon(true);
        this.planner.start();
    }

    private void planLoop() {
        var rejections = new LodTargetPlan.FrustumRejections();
        while (this.running) {
            var demand = this.pending.getAndSet(null);
            if (demand == null) {
                LockSupport.park();
                continue;
            }
            long started = LodWorkTrace.ENABLED ? System.nanoTime() : 0;
            var plan = LodTargetPlan.select(demand, () -> this.pending.get() != null || !this.running, rejections);
            if (plan == null) {
                if (LodWorkTrace.ENABLED) LodWorkTrace.section("directPlanSuperseded", 0, System.nanoTime() - started, -1);
                continue;
            }
            var keys = new LongOpenHashSet();
            for (int detail = 0; detail <= WorldEngine.MAX_LOD_LAYER; detail++) {
                for (var target : plan.unorderedStage(detail)) keys.add(target.key());
            }
            var radial = demand.hasMainView() ? demand.primary().omnidirectional() : null;
            this.completed = new Selection(demand, plan, keys, radial);
            if (LodWorkTrace.ENABLED) LodWorkTrace.section("directPlanCompleted", 0, System.nanoTime() - started, keys.size());
            if (radial != null && (this.warmPlan == null || !this.warmPlan.matches(radial))) {
                var warm = LodWarmup.plan(radial, () -> this.pending.get() != null || !this.running);
                if (warm != null) this.warmPlan = warm;
            }
        }
    }

    public void capture(Viewport<?> viewport, float radius, float subdivision) {
        var next = signature(viewport, radius, subdivision);
        long now = System.nanoTime();
        if (!next.equals(this.signature) && now >= this.nextView) {
            this.signature = next;
            this.mainView = LodDemandView.captureFolded(viewport, this.minY, this.maxY, radius, subdivision);
            this.demandChanged = true;
        }
        this.publishDemand(now);
    }

    public void capturePortal(UUID path, Viewport<?> viewport, float radius, float subdivision) {
        var draw = viewport.portalDraw;
        var next = new PortalSignature(signature(viewport, radius, subdivision), draw.traversalBounds());
        var previous = this.portalCameras.get(path);
        long now = System.nanoTime();
        if (previous == null || !next.equals(previous.signature())) {
            this.portalCameras.put(path, new PortalCamera(next,
                    LodDemandView.capture(viewport, this.minY, this.maxY, radius, subdivision)));
            this.demandChanged = true;
        }
        this.publishDemand(now);
    }

    public void forgetPortal(UUID path) {
        if (this.portalCameras.remove(path) != null) this.demandChanged = true;
    }

    public void capturePortalShadow(int tile, Matrix4fc lightSpace, double x, double y, double z, float radius) {
        var previous = this.shadowCameras.get(tile);
        if (previous == null || !previous.lightSpace().equals(lightSpace) || previous.view().x() != x
                || previous.view().y() != y || previous.view().z() != z || previous.view().radius() != radius) {
            // An orthographic map has a distance-independent texel size. Request fine casters
            // throughout its bounded volume, while the normal draw cover keeps ready coarse parents.
            double detailScale = radius / LodDemandView.sectionSize(1);
            var view = new LodDemandView(x, y, z, this.minY, this.maxY, radius, detailScale * detailScale,
                    new FrustumIntersection(lightSpace));
            this.shadowCameras.put(tile, new ShadowCamera(new Matrix4f(lightSpace), view));
            this.demandChanged = true;
        }
        this.publishDemand(System.nanoTime());
    }

    public boolean forgetPortalShadow(int tile) {
        if (this.shadowCameras.remove(tile) != null) this.demandChanged = true;
        return this.shadowCameras.isEmpty();
    }

    private void publishDemand(long now) {
        if (!this.demandChanged || now < this.nextView) return;
        if (this.mainView == null && this.portalCameras.isEmpty() && this.shadowCameras.isEmpty()) return;
        var views = new ArrayList<LodDemandView>(this.portalCameras.size() + this.shadowCameras.size() + 1);
        if (this.mainView != null) views.add(this.mainView);
        this.portalCameras.values().forEach(camera -> views.add(camera.view()));
        this.shadowCameras.values().forEach(camera -> views.add(camera.view()));
        this.demandChanged = false;
        this.nextView = now + VIEW_INTERVAL;
        this.requested = new LodDemandSet(List.copyOf(views), this.mainView != null);
        this.pending.set(this.requested);
        LockSupport.unpark(this.planner);
    }

    private static ViewSignature signature(Viewport<?> viewport, float radius, float subdivision) {
        return new ViewSignature((int) Math.floor(viewport.cameraX), (int) Math.floor(viewport.cameraY),
                (int) Math.floor(viewport.cameraZ), Math.round(viewport.modelView.m02() * 128),
                Math.round(viewport.modelView.m12() * 128), Math.round(viewport.modelView.m22() * 128),
                viewport.width, viewport.height,
                viewport.projection.m11(), radius, subdivision);
    }

    private void dataArrived(long key) {
        if (this.unavailable.remove(key)) this.refreshed.add(key);
    }

    private boolean inWarmPlan(long key) {
        var warm = this.activeWarmPlan;
        return warm != null && warm.contains(key);
    }

    private void trackBuild(long key) {
        this.pendingBuilds.add(key);
        this.countBuild(key);
    }

    private void countBuild(long key) {
        if (this.current.keys.contains(key)) this.waiting[WorldEngine.getLevel(key)]++;
        else this.warmWaiting++;
    }

    private void finishBuild(long key) {
        this.pendingBuilds.remove(key);
        if (this.current.keys.contains(key)) this.waiting[WorldEngine.getLevel(key)]--;
        else this.warmWaiting--;
    }

    /** Called on the render thread after both geometry and node metadata reach the GPU. */
    private void publication(AsyncNodeManager.Publication publication, long key) {
        Tile previous = this.tiles.get(key);
        if (publication == AsyncNodeManager.Publication.REMOVED) {
            this.tiles.remove(key);
            this.cover.refreshHidden(key);
            if (this.activeWarmPlan != null) this.activeWarmPlan.retry(key);
            this.unavailable.remove(key);
            this.revealOrder.remove(key);
            LodWorkTrace.section("directRemoved", key, 0, this.viewId);
            this.masksDirty |= previous == Tile.REMOVING;
            return;
        }
        if (previous == null || previous == Tile.REMOVING) return;
        if (previous == Tile.WAITING) this.finishBuild(key);
        if (publication == AsyncNodeManager.Publication.UNAVAILABLE) this.unavailable.add(key);
        else this.unavailable.remove(key);
        this.tiles.put(key, switch (publication) {
            case MESH -> Tile.DRAWABLE;
            case EMPTY -> Tile.EMPTY;
            case UNAVAILABLE -> Tile.UNAVAILABLE;
            case REMOVED -> throw new IllegalStateException();
        });
        this.cover.refreshHidden(key);
        if (publication == AsyncNodeManager.Publication.MESH && !this.cover.draws(key)) this.masksDirty = true;
        LodWorkTrace.section(switch (publication) {
            case MESH -> "directDrawable";
            case EMPTY -> "directEmpty";
            case UNAVAILABLE -> "directUnavailable";
            case REMOVED -> throw new IllegalStateException();
        }, key, 0, this.viewId);
        this.changedTiles.add(key);
    }

    public void update() {
        var selected = this.completed;
        boolean changedView = selected != null && selected != this.current && selected.demand == this.requested;
        if (changedView) {
            if (this.network != null && this.current != null) {
                var keys = selected.keys.iterator();
                while (keys.hasNext()) {
                    long key = keys.nextLong();
                    if (!this.current.keys.contains(key)) this.network.revisit(key);
                }
            }
            this.current = selected;
            this.revealCenter = LodVisibilityOrder.Center.from(selected.demand.primary());
            this.nodes.setDirectView(selected.keys);
            Arrays.fill(this.waiting, 0);
            this.warmWaiting = 0;
            this.pendingBuilds.forEach((long key) -> this.countBuild(key));
            if (LodWorkTrace.ENABLED) {
                int revision = ++this.viewId;
                var keys = selected.keys.iterator();
                while (keys.hasNext()) LodWorkTrace.section("directTarget", keys.nextLong(), 0, revision);
                LodWorkTrace.section("directPlan", 0, selected.keys.size(), revision);
            }
            this.masksDirty |= this.cover.retain(selected.demand::retains);
        }
        if (this.current == null) return;
        Long refreshedKey;
        while ((refreshedKey = this.refreshed.poll()) != null) {
            long key = refreshedKey;
            if (this.tiles.get(key) != Tile.UNAVAILABLE) continue;
            this.tiles.put(key, Tile.WAITING);
            this.trackBuild(key);
            LodWorkTrace.section("directRetry", key, 0, this.viewId);
        }

        var warm = this.warmPlan;
        boolean warmPlanChanged = warm != null && warm != this.activeWarmPlan && warm.matches(this.current.radial);
        if (warmPlanChanged) this.activeWarmPlan = warm;
        if (changedView && !warmPlanChanged && this.activeWarmPlan != null) this.activeWarmPlan.revisit();
        if (this.network != null && this.activeWarmPlan != null) {
            this.network.drainChanges(key -> {
                if (!this.current.keys.contains(key) && !this.tiles.containsKey(key)) this.activeWarmPlan.retry(key);
            });
        }

        boolean underPressure = this.tiles.size() > RETENTION_LIMIT
                || this.nodes.getUsedGeometryCapacity() > this.nodes.getGeometryCapacity() * 3 / 4;
        long now = System.nanoTime();
        boolean visibleUpdate = false;
        for (int i = 0; i < this.changedTiles.size(); i++) {
            long key = this.changedTiles.getLong(i);
            visibleUpdate |= this.current.keys.contains(key);
            if (!changedView || !this.current.keys.contains(key)) this.publish(key, false, now);
        }
        if (underPressure && (changedView || !this.changedTiles.isEmpty())) {
            this.masksDirty |= this.cover.retain(this.current.demand::visible);
        }
        if (changedView) {
            this.cachedDowngrades.clear();
            var downgrades = new ArrayList<LodTargetPlan.Target>();
            for (int detail = 0; detail <= WorldEngine.MAX_LOD_LAYER; detail++) {
                for (var target : this.current.plan.unorderedStage(detail)) {
                    this.publish(target.key(), true, now);
                    if (this.cachedDowngrades.remove(target.key())) downgrades.add(target);
                }
                // Within a frontier tier the only order-dependent publication is the cached downgrade queue.
                downgrades.sort(null);
                for (var target : downgrades) this.cachedDowngrades.add(target.key());
                downgrades.clear();
            }
        }
        LodStageScheduler.Batch primary = null;
        int capacity = 0;
        if (this.earlyDowngrade != LodStageScheduler.NO_DOWNGRADE) {
            var tile = this.tiles.get(this.earlyDowngrade);
            if (tile != Tile.WAITING) {
                if ((tile == Tile.DRAWABLE || tile == Tile.EMPTY) && this.current.keys.contains(this.earlyDowngrade)) {
                    this.nextDowngrade = now + DOWNGRADE_INTERVAL;
                }
                this.earlyDowngrade = LodStageScheduler.NO_DOWNGRADE;
            }
        }
        boolean restored = false;
        if (this.current.demand == this.requested) {
            capacity = this.network == null ? 0 : this.network.capacity();
            primary = LodStageScheduler.next(this.current.plan, this::status, capacity, BUILD_LIMIT);
            this.stage = primary.detail();
            if (this.stage >= 0 && this.network != null && (changedView || capacity == 0)
                    && this.network.preempt(this.current.keys, this.stage, LodStageScheduler.LOOKAHEAD_LIMIT)) {
                capacity = this.network.capacity();
                primary = LodStageScheduler.next(this.current.plan, this::status, capacity, BUILD_LIMIT);
                this.stage = primary.detail();
            }
            restored = this.restoreCachedDowngrades(now);
        }

        this.revealOrder.release(now, changedView || !this.changedTiles.isEmpty() || restored, this.revealCenter,
                this::readyToReveal, this::revealIfWanted);
        boolean prune = changedView || warmPlanChanged || visibleUpdate || restored || underPressure && !this.changedTiles.isEmpty();
        this.changedTiles.clear();
        if (prune) {
            boolean sameCenter = this.activeWarmPlan != null && this.activeWarmPlan.matches(this.current.radial);
            int cached = 0;
            var entries = this.tiles.long2ObjectEntrySet().fastIterator();
            while (entries.hasNext()) {
                var entry = entries.next();
                long key = entry.getLongKey();
                var tile = entry.getValue();
                if (tile == Tile.REMOVING || this.current.keys.contains(key) || this.cover.draws(key)) continue;
                if (!underPressure && this.inWarmPlan(key) && (sameCenter || this.current.demand.retains(key))) continue;
                // Keep a few fully hidden parents so moving back across a detail boundary can reuse them.
                if (!underPressure && cached < CACHED_PARENT_LIMIT && tile == Tile.DRAWABLE
                        && WorldEngine.getLevel(key) > 0 && this.cover.hasFinerMesh(key)) {
                    cached++;
                    continue;
                }
                if (tile == Tile.WAITING) this.finishBuild(key);
                this.unavailable.remove(key);
                if (this.nodes.removeTopLevel(key)) entry.setValue(Tile.REMOVING);
                else entries.remove();
                this.cover.refreshHidden(key);
                this.masksDirty |= tile == Tile.DRAWABLE;
            }
        }
        if (this.masksDirty) {
            this.uploadMasks();
            this.nodes.trackShadowChanges().coverageChanged();
            this.masksDirty = false;
        }
        if (primary == null) return;
        if (this.stage < 0) {
            this.meshDemand = 0;
            this.nextMeshDemandSample = now;
            this.nodes.setPlannedMeshDemand(0);
            this.nodes.setAdmittedDetail(WorldEngine.MAX_LOD_LAYER, false);
            long[] connected = this.connectedDemand(capacity);
            if (connected.length != 0) this.network.fetch(connected, connected);
            this.warmOffscreen();
            return;
        }
        int primaryFetches = this.visibleFetches(this.stage);
        int primaryReserve = Math.max(0, LodStageScheduler.PRIMARY_BURST - primaryFetches);
        int previewFetchCapacity = Math.max(0, capacity - Math.min(primary.fetch().length, primaryReserve));
        boolean allowDowngrade = now - this.nextDowngrade >= 0 && this.earlyDowngrade == LodStageScheduler.NO_DOWNGRADE;
        var preview = LodStageScheduler.preview(this.current.plan, primary, this::status,
                key -> !this.cover.covers(key), allowDowngrade ? this::isLateDowngrade : null,
                this::visibleFetches, this.waiting, previewFetchCapacity);

        if (now - this.nextMeshDemandSample >= 0) {
            // The full frontier can be much larger than the current stage, so cap how often it is scanned.
            this.meshDemand = LodStageScheduler.countMeshDemand(this.current.plan, this.tiles::containsKey, this::unadmittedStatus);
            this.nextMeshDemandSample = now + MESH_DEMAND_INTERVAL;
        }
        int admitted = this.stage;
        if (!primary.hasWork()) admitted = preview.settled() ? WorldEngine.MAX_LOD_LAYER : preview.detail() - 1;
        this.nodes.setAdmittedDetail(admitted, admitted < WorldEngine.MAX_LOD_LAYER);
        this.meshDemand = Math.max(0, this.meshDemand - this.enqueueBuilds(primary, BUILD_LIMIT - this.waiting[this.stage])
                - this.enqueueBuilds(preview, preview.build().length));
        this.nodes.setPlannedMeshDemand(this.meshDemand);
        if (preview.downgrade() != LodStageScheduler.NO_DOWNGRADE) {
            this.earlyDowngrade = preview.downgrade();
            this.nextDowngrade = now + DOWNGRADE_INTERVAL;
            LodWorkTrace.section("directDowngradeBuild", this.earlyDowngrade, 0, this.viewId);
        }
        if (this.network != null) {
            long[] connected = this.connectedDemand(previewFetchCapacity - preview.fetch().length);
            var near = primary.fetch();
            int nearLimit = capacity - preview.fetch().length - connected.length;
            if (near.length > nearLimit) near = Arrays.copyOf(near, nearLimit);
            var next = preview.fetch();
            if (connected.length != 0) {
                next = Arrays.copyOf(next, next.length + connected.length);
                System.arraycopy(connected, 0, next, next.length - connected.length, connected.length);
            }
            var demand = LodStageScheduler.orderFetches(near, next);
            if (demand.length != 0) this.network.fetch(demand, connected);
        }
        this.warmOffscreen();
    }

    private int visibleFetches(int detail) {
        return this.network == null ? 0 : this.network.inFlightAt(detail, this.current.keys);
    }

    private void warmOffscreen() {
        var plan = this.activeWarmPlan;
        if (plan == null || plan.settled() || !plan.matches(this.current.radial)
                || this.tiles.size() >= RETENTION_LIMIT - BUILD_LIMIT * 2
                || this.nodes.getUsedGeometryCapacity() >= this.nodes.getGeometryCapacity() * 2 / 3) return;
        int fetchSlots = this.network == null ? 0 : WARM_FETCH_LIMIT - this.network.inFlight();
        plan.advance(fetchSlots, WARM_BUILD_LIMIT - this.warmWaiting,
                this::warmStatus, key -> {
                    this.enqueueBuild(key);
                    LodWorkTrace.section("directOffscreenWarmup", key, 0, this.viewId);
                }, keys -> this.network.fetch(keys, NO_SECTIONS));
    }

    private LodStageScheduler.State warmStatus(long key) {
        if (this.current.keys.contains(key) || this.tiles.containsKey(key)) return LodStageScheduler.State.WAITING;
        return this.dataStatus(key);
    }

    private boolean isLateDowngrade(LodTargetPlan.Target target) {
        // Allow the ordinary scheduler to handle tiles just past the detail boundary.
        return !this.current.demand.refines(target.key(), DOWNGRADE_DISTANCE_MARGIN_SQUARED)
                && this.cover.hasFinerMesh(target.key());
    }

    private boolean restoreCachedDowngrades(long now) {
        boolean restored = false;
        while (!this.cachedDowngrades.isEmpty()) {
            long key = this.cachedDowngrades.firstLong();
            boolean outOfPriority = this.stage >= 0 && WorldEngine.getLevel(key) > this.stage;
            if (outOfPriority && now - this.nextDowngrade < 0) break;
            this.cachedDowngrades.removeFirstLong();
            if (this.tiles.get(key) != Tile.DRAWABLE || !this.cover.publish(key, true)) continue;
            restored = true;
            LodWorkTrace.section("directCachedDowngrade", key, 0, this.viewId);
            if (outOfPriority) {
                this.nextDowngrade = now + DOWNGRADE_INTERVAL;
                break;
            }
        }
        this.masksDirty |= restored;
        return restored;
    }

    private long[] connectedDemand(int capacity) {
        if (this.network == null || capacity <= 0) return NO_SECTIONS;
        int limit = Math.min(capacity, CONNECTED_REQUEST_LIMIT - this.network.connectedInFlight());
        return this.sectionUpdates.missingConnectedNeighbors(limit, key ->
                !this.current.keys.contains(key) && this.network.state(key) == ClientLodStream.DirectSession.Data.NEEDS_REQUEST);
    }

    private int enqueueBuilds(LodStageScheduler.Batch batch, int available) {
        int buildCount = Math.max(0, Math.min(batch.build().length, available));
        for (int i = 0; i < buildCount; i++) {
            this.enqueueBuild(batch.build()[i]);
        }
        return buildCount;
    }

    private void enqueueBuild(long key) {
        this.tiles.put(key, Tile.WAITING);
        this.trackBuild(key);
        this.nodes.addTopLevel(key);
    }

    private LodStageScheduler.State status(long key) {
        var tile = this.tiles.get(key);
        if (tile == null) return this.unadmittedStatus(key);
        return switch (tile) {
            case DRAWABLE -> LodStageScheduler.State.DRAWABLE;
            case EMPTY -> LodStageScheduler.State.EMPTY;
            case UNAVAILABLE -> LodStageScheduler.State.UNAVAILABLE;
            case WAITING, REMOVING -> LodStageScheduler.State.WAITING;
        };
    }

    private LodStageScheduler.State unadmittedStatus(long key) {
        if (WorldEngine.getLevel(key) == 0 && this.hasVanillaCoverageWithFallback(key)) {
            return LodStageScheduler.State.VANILLA;
        }
        return this.dataStatus(key);
    }

    private LodStageScheduler.State dataStatus(long key) {
        if (this.network == null) return LodStageScheduler.State.NEEDS_MESH;
        return switch (this.network.state(key)) {
            case NEEDS_REQUEST -> LodStageScheduler.State.NEEDS_DATA;
            case WAITING -> LodStageScheduler.State.WAITING;
            case PRESENT -> LodStageScheduler.State.NEEDS_MESH;
            case UNAVAILABLE -> LodStageScheduler.State.UNAVAILABLE;
        };
    }

    private boolean hasVanillaCoverageWithFallback(long key) {
        int x = WorldEngine.getX(key);
        int y = WorldEngine.getY(key);
        int z = WorldEngine.getZ(key);
        // Keep a Voxy fallback before relying on vanilla coverage that may unload as the player moves.
        return this.cover.at(x, y, z) != LodDrawCover.NO_COVER
                && this.nearTerrain.fullySubmitsTile(x << 1, y << 1, z << 1, this.minY, this.maxY)
                && !this.current.demand.visibleThroughPortal(key);
    }

    private void publish(long key, boolean useCachedBudget, long now) {
        var tile = this.tiles.get(key);
        if (!this.current.keys.contains(key) && this.inWarmPlan(key) && !this.current.demand.visible(key)
                && (tile == Tile.DRAWABLE || tile == Tile.EMPTY)) {
            this.masksDirty |= this.cover.publish(key, tile == Tile.DRAWABLE);
            return;
        }
        if (tile == Tile.DRAWABLE && this.current.keys.contains(key)) {
            if (useCachedBudget && key != this.earlyDowngrade && this.cover.hasFinerMesh(key)) {
                this.revealOrder.remove(key);
                this.cachedDowngrades.add(key);
                return;
            }
            this.cachedDowngrades.remove(key);
            if (this.needsInwardNeighbor(key) && this.revealOrder.defer(key, now)) return;
            this.revealOrder.remove(key);
            this.masksDirty |= this.cover.publish(key, true);
        } else if (tile == Tile.EMPTY) {
            this.revealOrder.remove(key);
            if (this.current.keys.contains(key)) this.masksDirty |= this.cover.publish(key, false);
            else this.masksDirty |= this.cover.clearMesh(key);
        }
    }

    private boolean needsInwardNeighbor(long key) {
        return !this.cover.draws(key) && !this.cover.covers(key)
                && this.revealCenter.hasPendingInwardNeighbor(key, this.cover, this.current.keys::contains,
                this::isUnavailable);
    }

    private boolean isUnavailable(long key) {
        var tile = this.tiles.get(key);
        if (tile != null) return tile == Tile.EMPTY || tile == Tile.UNAVAILABLE;
        return this.network != null && this.network.state(key) == ClientLodStream.DirectSession.Data.UNAVAILABLE;
    }

    private boolean readyToReveal(long key) {
        return !this.current.keys.contains(key) || this.tiles.get(key) != Tile.DRAWABLE
                || !this.needsInwardNeighbor(key);
    }

    private void revealIfWanted(long key) {
        if (this.current.keys.contains(key) && this.tiles.get(key) == Tile.DRAWABLE) {
            this.masksDirty |= this.cover.publish(key, true);
        }
    }

    private void uploadMasks() {
        var masks = this.cover.meshMasks();
        int slots = masks.isEmpty() ? 1 : Integer.highestOneBit(masks.size() * 4 - 1) << 1;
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
            // Fold the upper coordinate and LOD bits into the slot index, matching direct_cover.glsl.
            int hash = high ^ (low * 0x9e3779b9);
            hash = (hash ^ (hash >>> 16)) * 0x85ebca6b;
            int slot = (hash ^ (hash >>> 13)) & (slots - 1);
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
        this.bind(MASK_BINDING);
    }

    public void bind(int binding) {
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, binding, this.maskBuffer.id);
    }

    public void addDebug(List<String> debug) {
        debug.add("Direct LOD stage " + this.stage + ", waiting " + Arrays.stream(this.waiting).sum()
                + ", background " + this.warmWaiting + ", resident " + this.tiles.size());
    }

    public void close() {
        this.running = false;
        LockSupport.unpark(this.planner);
        this.maskBuffer.free();
    }
}
