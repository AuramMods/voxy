package me.cortex.voxy.client.core.rendering.building;

import me.cortex.voxy.client.LodWorkTrace;
import me.cortex.voxy.common.util.ExceptionCleanup;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.client.core.model.IdNotYetComputedException;
import me.cortex.voxy.client.core.model.ModelBakerySubsystem;
import me.cortex.voxy.client.core.model.ModelFactory;
import me.cortex.voxy.client.core.rendering.LodStageScheduler;
import me.cortex.voxy.client.core.rendering.SectionUpdateRouter;
import me.cortex.voxy.common.config.section.LodSectionStorage;
import me.cortex.voxy.common.thread.Service;
import me.cortex.voxy.common.thread.ServiceManager;
import me.cortex.voxy.common.util.Pair;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.WorldSection;
import me.cortex.voxy.common.world.other.Mapper;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.PriorityQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Consumer;

//TODO: Add a render cache


public class RenderGenerationService {
    private static final int MAX_HOLDING_SECTION_COUNT = 1000;

    public static final AtomicInteger MESH_FAILED_COUNTER = new AtomicInteger();
    private static final LongAdder COMPLETED_MESHES = new LongAdder();
    private static final AtomicInteger COUNTER = new AtomicInteger();
    private static final class BuildTask {
        WorldSection section;
        final long position;
        boolean hasDoneModelRequestInner;
        boolean hasDoneModelRequestOuter;
        int attempts;
        int addin;
        boolean processing;
        boolean refresh;
        IdNotYetComputedException waitingForModel;
        long priority = Long.MIN_VALUE;
        private BuildTask(long position) {
            this.position = position;
        }
        private void updatePriority(boolean direct) {
            int unique = COUNTER.incrementAndGet();
            int level = WorldEngine.getLevel(this.position);
            int lvl = direct ? level : Math.min(WorldEngine.MAX_LOD_LAYER - level, 3);
            long priority = (direct ? lvl * 4L : lvl * 3L) + Math.min(this.attempts, 3);
            this.priority = ((priority * 2 + this.addin) << 32) + Integer.toUnsignedLong(unique);
            this.addin = 0;
        }
    }

    private final AtomicInteger holdingSectionCount = new AtomicInteger();//Used to limit section holding

    private volatile int taskQueueCount;
    private volatile int schedulableTaskCount;
    private volatile int modelWaitingCount;
    private volatile int plannedMeshDemand;
    private volatile int pendingMeshRefreshes;
    private boolean directTargets;
    private int admittedDetail;
    private boolean lookahead;
    private int primaryStarts;
    private final Long2ObjectOpenHashMap<BuildTask> waitingForModels = new Long2ObjectOpenHashMap<>();
    // The queue and its position index share a lock so a worker and a prune cannot both take a task.
    private final Object taskLock = new Object();
    private static final Comparator<BuildTask> TASK_PRIORITY = (a, b) -> Long.compareUnsigned(a.priority, b.priority);
    private final PriorityQueue<BuildTask> taskQueue = new PriorityQueue<>(5000, TASK_PRIORITY);
    private final List<PriorityQueue<BuildTask>> directQueues = new ArrayList<>(WorldEngine.MAX_LOD_LAYER + 1);
    private final Long2ObjectOpenHashMap<BuildTask> taskMap = new Long2ObjectOpenHashMap<>(5000);

    private final WorldEngine world;
    private final boolean serverBacked;
    private final int minBuildHeight;
    private final int maxBuildHeight;
    private final SectionUpdateRouter watcher;
    private final ModelBakerySubsystem modelBakery;
    private Consumer<BuiltSection> resultConsumer;
    private final boolean emitMeshlets;

    private final Service service;
    private final MeshJobScheduler scheduler;


    public RenderGenerationService(WorldEngine world, ModelBakerySubsystem modelBakery, ServiceManager sm,
                                   boolean emitMeshlets, SectionUpdateRouter watcher,
                                   int minBuildHeight, int maxBuildHeight) {
        this.emitMeshlets = emitMeshlets;
        this.world = world;
        this.watcher = watcher;
        this.modelBakery = modelBakery;
        this.serverBacked = world.storage instanceof LodSectionStorage;
        this.minBuildHeight = minBuildHeight;
        this.maxBuildHeight = maxBuildHeight;

        this.service = sm.createService(()->{
            //Thread local instance of the factory
            var factory = new RenderDataFactory(this.world, this.modelBakery.factory, this.emitMeshlets,
                    this.watcher, minBuildHeight);
            IntOpenHashSet seenMissed = new IntOpenHashSet(128);
            return new Pair<>(() -> {
                this.processJob(factory, seenMissed);
            }, factory::free);
        }, 10, "Section mesh generation service");
        this.scheduler = new MeshJobScheduler(this.service::execute, this::getSchedulableTaskCount, this::getQueuedMeshJobs,
                VoxyConfig.CONFIG.meshJobsPerSecond, VoxyConfig.CONFIG.meshWarmupSeconds, System::nanoTime);
    }

    public void enableDirectTargets() {
        for (int detail = 0; detail <= WorldEngine.MAX_LOD_LAYER; detail++) {
            this.directQueues.add(new PriorityQueue<>(64, TASK_PRIORITY));
        }
        this.directTargets = true;
    }

    public void setAdmittedDetail(int detail, boolean lookahead) {
        synchronized (this.taskLock) {
            if (this.admittedDetail == detail && this.lookahead == lookahead) return;
            if (this.admittedDetail != detail) this.primaryStarts = 0;
            this.admittedDetail = detail;
            this.lookahead = lookahead;
            this.updateQueueState();
            this.scheduler.queueChanged();
        }
    }

    public int getSchedulableTaskCount() {
        return this.schedulableTaskCount;
    }

    public void setPlannedMeshDemand(int count) {
        if (this.plannedMeshDemand == count) return;
        this.plannedMeshDemand = count;
        this.scheduler.queueChanged();
    }

    public void setPendingMeshRefreshes(int count) {
        if (this.pendingMeshRefreshes == count) return;
        this.pendingMeshRefreshes = count;
        this.scheduler.queueChanged();
    }

    /** Pending mesh work before and after admission. Runnable queues still gate worker permits. */
    public int getQueuedMeshJobs() {
        return this.taskQueueCount + this.modelWaitingCount + this.plannedMeshDemand + this.pendingMeshRefreshes;
    }

    /** Wake only meshes whose missing model data is now published. */
    public void releaseReadyModels() {
        synchronized (this.taskLock) {
            var iterator = this.waitingForModels.long2ObjectEntrySet().fastIterator();
            while (iterator.hasNext()) {
                var entry = iterator.next();
                var task = entry.getValue();
                var model = task.waitingForModel;
                if (!this.modelAvailable(model)) continue;
                iterator.remove();
                task.waitingForModel = null;
                this.queueTask(task);
            }
        }
    }

    private boolean modelAvailable(IdNotYetComputedException model) {
        if (model.connectedFace != null) return model.connectedFace.modelId() != ModelFactory.ConnectedFaceVariant.PENDING;
        return model.isIdBlockId ? this.modelBakery.factory.hasModelForBlockId(model.id)
                : this.modelBakery.factory.hasFluidStateForClientId(model.id);
    }

    public void updateMeshJobLimit(int jobsPerSecond, int graceSeconds, boolean clientUncapped) {
        this.scheduler.updateLimit(jobsPerSecond, graceSeconds, clientUncapped);
    }

    public void boostMeshJobsAfterTeleport() {
        this.scheduler.boostAfterTeleport();
    }

    public void setInteractiveBypass(boolean active) {
        this.scheduler.setInteractiveBypass(active);
    }

    public boolean isMeshPacingBypassed() {
        return this.scheduler.isUncapped();
    }

    public void frameRendered() {
        this.scheduler.frameRendered();
    }

    public void setResultConsumer(Consumer<BuiltSection> consumer) {
        this.resultConsumer = consumer;
    }

    //NOTE: the biomes are always fully populated/kept up to date

    //Asks the Model system to bake all blocks that currently dont have a model
    private void computeAndRequestRequiredModels(IntOpenHashSet seenMissedIds, int bitMsk, long[] auxData) {
        final var factory = this.modelBakery.factory;
        for (int i = 0; i < 6; i++) {
            if ((bitMsk&(1<<i))==0) continue;
            for (int j = 0; j < 32*32; j++) {
                int block = Mapper.getBlockId(auxData[j+(i*32*32)]);
                if (block != 0 && !factory.hasModelForBlockId(block)) {
                    if (seenMissedIds.add(block)) {
                        this.modelBakery.requestBlockBake(block);
                    }
                }
            }
        }
    }

    private void computeAndRequestRequiredModels(IntOpenHashSet seenMissedIds, WorldSection section) {
        //Know this is... very much not safe, however it reduces allocation rates and other garbage, am sure its "fine"
        final var factory = this.modelBakery.factory;
        for (long state : section._unsafeGetRawDataArray()) {
            int block = Mapper.getBlockId(state);
            if (block != 0 && !factory.hasModelForBlockId(block)) {
                if (seenMissedIds.add(block)) {
                    this.modelBakery.requestBlockBake(block);
                }
            }
        }
    }

    private WorldSection acquireSection(long pos) {
        return this.world.acquireIfExists(pos);
    }

    private static boolean putTaskFirst(long pos) {
        //Level 3 or 4
        return WorldEngine.getLevel(pos) > 2;
    }

    //TODO: add a generated render data cache
    private void processJob(RenderDataFactory factory, IntOpenHashSet seenMissedIds) {
        BuildTask task;
        synchronized (this.taskLock) {
            task = this.directTargets ? this.pollDirectTask() : this.taskQueue.poll();
            if (task != null) {
                if (this.directTargets) task.processing = true;
                else this.taskMap.remove(task.position);
                this.updateQueueState();
            }
            this.scheduler.jobStarted(task != null);
        }
        if (task == null) return;
        long revision = this.watcher.meshRevision(task.position);
        if (revision == 0) {
            if (this.directTargets) this.finishDirectTask(task);
            this.releaseHeldSection(task);
            return;
        }
        LodWorkTrace.section("meshStart", task.position, 0, -1);

        WorldSection section = task.section == null ? this.acquireSection(task.position) : task.section;
        BuiltSection mesh = null;
        boolean requeued = false;
        try {
            if (section == null) {
                mesh = BuiltSection.unavailable(task.position);
                LodWorkTrace.section("meshUnavailable", task.position, 0, -1);
            } else {
                section.assertNotFree();
                if (this.directTargets && this.serverBacked && section.getSurfaceData()
                        .hasMissingTerrainInputs(section.y, this.minBuildHeight, this.maxBuildHeight)) {
                    // The section watch retries on the next storage update. Keep any published fallback.
                    mesh = BuiltSection.unavailable(task.position);
                    LodWorkTrace.section("meshIncomplete", task.position, 0, -1);
                } else {
                    mesh = factory.generateMesh(section);
                    LodWorkTrace.section(mesh.isEmpty() ? "meshEmpty" : "meshBuilt", task.position,
                            mesh.isEmpty() ? 0 : mesh.geometryBuffer.size, -1);
                }
            }
        } catch (IdNotYetComputedException e) {
            if (e.connectedFace == null) this.requestMissingModels(task, section, seenMissedIds, e);
            if (this.directTargets || e.connectedFace != null) this.waitForModel(task, e);
            else requeued = this.requeueTask(task, section);
        } finally {
            if (!requeued && section != null) {
                if (task.section == null) section.release();
                else this.releaseHeldSection(task);
            }
        }
        if (mesh != null) {
            if (this.directTargets && !this.finishDirectTask(task)) {
                mesh.free();
            } else if (this.resultConsumer != null) {
                boolean hasGeometry = !mesh.isEmpty();
                this.resultConsumer.accept(mesh.withInputRevision(revision));
                if (hasGeometry) COMPLETED_MESHES.increment();
            } else {
                mesh.free();
            }
        }
    }


    private void requestMissingModels(BuildTask task, WorldSection section, IntOpenHashSet seenMissedIds,
                                      IdNotYetComputedException error) {
        if (error.isIdBlockId && !this.modelBakery.factory.hasModelForBlockId(error.id)
                && seenMissedIds.add(error.id)) {
            this.modelBakery.requestBlockBake(error.id);
        }

        if (task.hasDoneModelRequestOuter || task.hasDoneModelRequestInner) {
            MESH_FAILED_COUNTER.incrementAndGet();
        }

        if (task.hasDoneModelRequestInner && task.hasDoneModelRequestOuter) {
            task.attempts++;
            return;
        }
        if (task.hasDoneModelRequestInner) {
            task.attempts++;
        } else {
            if (error.auxData == null) this.computeAndRequestRequiredModels(seenMissedIds, section);
            task.hasDoneModelRequestInner = true;
        }
        if (task.hasDoneModelRequestOuter) {
            task.attempts++;
        } else if (error.auxData != null) {
            this.computeAndRequestRequiredModels(seenMissedIds, error.auxBitMsk, error.auxData);
            task.hasDoneModelRequestOuter = true;
        }
        // Give the model bakery time to handle the new requests.
        task.addin = WorldEngine.getLevel(task.position) > 2 ? 1 : 0;
    }

    private boolean finishDirectTask(BuildTask task) {
        synchronized (this.taskLock) {
            this.taskMap.remove(task.position);
            if (!this.service.isLive() || !this.isWatched(task.position)) return false;
            if (!task.refresh) return true;
            this.queueTask(new BuildTask(task.position));
            return false;
        }
    }

    private void waitForModel(BuildTask task, IdNotYetComputedException model) {
        synchronized (this.taskLock) {
            if (!this.service.isLive() || !this.isWatched(task.position)) {
                this.taskMap.remove(task.position, task);
                return;
            }
            if (!this.directTargets && this.taskMap.putIfAbsent(task.position, task) != null) return;
            task.processing = false;
            task.refresh = false;
            if (this.modelAvailable(model)) {
                this.queueTask(task);
            } else {
                task.waitingForModel = model.connectedFace != null ? model : new IdNotYetComputedException(model.id, model.isIdBlockId);
                this.waitingForModels.put(task.position, task);
                this.updateQueueState();
                this.scheduler.queueChanged();
            }
        }
    }

    public void enqueueTask(long pos) {
        synchronized (this.taskLock) {
            if (!this.service.isLive() || !this.isWatched(pos)) return;
            var pending = this.taskMap.get(pos);
            if (pending == null) {
                this.queueTask(new BuildTask(pos));
            } else if (pending.processing) {
                pending.refresh = true;
            } else if (pending.waitingForModel != null) {
                this.waitingForModels.remove(pos);
                this.queueTask(new BuildTask(pos));
            }
        }
    }

    private boolean requeueTask(BuildTask task, WorldSection section) {
        synchronized (this.taskLock) {
            if (!this.service.isLive() || !this.isWatched(task.position)) return false;
            BuildTask pending = this.taskMap.get(task.position);
            if (pending != null) {
                pending.hasDoneModelRequestInner |= task.hasDoneModelRequestInner;
                pending.hasDoneModelRequestOuter |= task.hasDoneModelRequestOuter;
                return false;
            }
            if (task.section == null && this.holdingSectionCount.get() < MAX_HOLDING_SECTION_COUNT) {
                this.holdingSectionCount.incrementAndGet();
                task.section = section;
            }
            this.queueTask(task);
            // At the reference limit, the queued task will reacquire the section on its next start.
            if (task.section == null) section.release();
            return true;
        }
    }

    private void queueTask(BuildTask task) {
        task.updatePriority(this.directTargets);
        this.taskMap.put(task.position, task);
        if (this.directTargets) this.directQueues.get(WorldEngine.getLevel(task.position)).add(task);
        else this.taskQueue.add(task);
        this.updateQueueState();
        this.scheduler.queueChanged();
    }

    private BuildTask pollDirectTask() {
        int detail = 0;
        while (detail <= this.admittedDetail && this.directQueues.get(detail).isEmpty()) detail++;
        if (this.lookahead && (detail > this.admittedDetail || this.primaryStarts >= LodStageScheduler.PRIMARY_BURST)) {
            var preview = this.directQueues.get(this.admittedDetail + 1).poll();
            if (preview != null) {
                this.primaryStarts = 0;
                return preview;
            }
        }
        if (detail > this.admittedDetail) return null;
        if (this.primaryStarts < LodStageScheduler.PRIMARY_BURST) this.primaryStarts++;
        return this.directQueues.get(detail).remove();
    }

    private void updateQueueState() {
        this.modelWaitingCount = this.waitingForModels.size();
        if (!this.directTargets) {
            this.taskQueueCount = this.taskQueue.size();
            this.schedulableTaskCount = this.taskQueueCount;
            return;
        }
        int total = 0;
        int schedulable = 0;
        int maxDetail = this.admittedDetail + (this.lookahead ? 1 : 0);
        for (int detail = 0; detail < this.directQueues.size(); detail++) {
            int count = this.directQueues.get(detail).size();
            total += count;
            if (detail <= maxDetail) schedulable += count;
        }
        this.taskQueueCount = total;
        this.schedulableTaskCount = schedulable;
    }

    private boolean isWatched(long pos) {
        return (this.watcher.get(pos) & WorldEngine.UPDATE_TYPE_BLOCK_BIT) != 0;
    }

    public void pruneUnwatchedTasks() {
        synchronized (this.taskLock) {
            boolean changed = false;
            var waiting = this.waitingForModels.keySet().iterator();
            while (waiting.hasNext()) {
                long key = waiting.nextLong();
                if (this.isWatched(key)) continue;
                this.taskMap.remove(key);
                waiting.remove();
                changed = true;
            }
            for (var queue : this.directTargets ? this.directQueues : List.of(this.taskQueue)) {
                changed |= queue.removeIf(task -> {
                    if (this.isWatched(task.position)) return false;
                    this.taskMap.remove(task.position);
                    this.releaseHeldSection(task);
                    return true;
                });
            }
            if (!changed) return;
            this.updateQueueState();
            this.scheduler.queueChanged();
        }
    }

    private void releaseHeldSection(BuildTask task) {
        if (task.section == null) return;
        var section = task.section;
        task.section = null;
        this.holdingSectionCount.decrementAndGet();
        section.release();
    }

    public void shutdown() {
        var cleanup = new ExceptionCleanup(null);
        this.scheduler.close();
        cleanup.run(this.service::shutdown);
        synchronized (this.taskLock) {
            for (var queue : this.directTargets ? this.directQueues : List.of(this.taskQueue)) {
                BuildTask task;
                while ((task = queue.poll()) != null) {
                    BuildTask pending = task;
                    cleanup.run(() -> this.releaseHeldSection(pending));
                    if (this.taskMap.remove(task.position) != task) {
                        cleanup.run(() -> { throw new IllegalStateException("Mesh task map mismatch"); });
                    }
                }
            }
            this.waitingForModels.keySet().forEach((long key) -> this.taskMap.remove(key));
            this.waitingForModels.clear();
            this.updateQueueState();
            if (!this.taskMap.isEmpty() || this.holdingSectionCount.get() != 0) {
                cleanup.run(() -> { throw new IllegalStateException("Mesh task cleanup incomplete"); });
            }
        }
        cleanup.rethrow();
    }

    private long lastChangedTime = 0;
    public void addDebugData(List<String> debug) {
        if (System.currentTimeMillis()-this.lastChangedTime > 100) {
            MESH_FAILED_COUNTER.set(0);
            this.lastChangedTime = System.currentTimeMillis();
        }
        debug.add("RSSQ/TFC: " + this.getQueuedMeshJobs() + "/" + MESH_FAILED_COUNTER.get());//render section service queue, Task Fail Counter

    }

    public int getTaskCount() {
        return this.taskQueueCount;
    }

    public static long getCompletedMeshCount() {
        return COMPLETED_MESHES.sum();
    }
}
