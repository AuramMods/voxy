package me.cortex.voxy.server;

import me.cortex.voxy.common.Logger;
import me.cortex.voxy.commonImpl.mixin.minecraft.AccessorChunkMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.fml.ModList;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/** Owns job and ticket lifetimes on the server tick thread. */
final class ServerLodGenerator {
    private enum PointKind { PLAYER, PORTAL, SPAWN, TEAM_BASE }
    private static final int PORTAL_IMPORT_RADIUS = 12;
    private enum SaveScan { REPLAY_NEEDED, REPLAYING }

    private record Area(ServerLevel level, GenerationCoverage.Area columns) {}

    private record Anchor(ServerLevel level, GenerationCoverage.Area columns, ServerPlayer player,
                          PointKind kind, boolean foreground, BlockPos blockCenter) {
        GenerationChunkCursor.View view() {
            if (this.columns.projected()) return GenerationChunkCursor.View.OMNIDIRECTIONAL;
            if (this.player != null) return GenerationChunkCursor.View.fromYaw(this.player.getYRot());
            return this.foreground ? GenerationChunkCursor.View.ONLINE_BASE : GenerationChunkCursor.View.OMNIDIRECTIONAL;
        }

        ChunkPos center() {
            return this.columns.center();
        }

        int radius() {
            return this.columns.radius();
        }

        DistantGenerationReport.Mode mode() {
            return this.foreground ? DistantGenerationReport.Mode.PLAYER : DistantGenerationReport.Mode.IDLE;
        }

        Area scanKey() {
            // Share progress for identical terrain areas even when the scheduling priority changes.
            return new Area(this.level, this.columns);
        }

        Area scanKey(int radius) {
            return new Area(this.level, this.columns.withRadius(radius));
        }

        ChunkyIdleGeneration.Target chunkyTarget(TerrainLayers layers) {
            boolean layered = layers.radii().size() > 1;
            int blockX = layered ? this.center().getMiddleBlockX() : this.blockCenter.getX();
            int blockZ = layered ? this.center().getMiddleBlockZ() : this.blockCenter.getZ();
            return new ChunkyIdleGeneration.Target(this.level, blockX, blockZ, this.radius(), layers.previous(this.radius()),
                    GenerationCoverage.Bounds.of(this.level.getWorldBorder()));
        }

        Anchor atRadius(int radius) {
            return this.radius() == radius ? this : new Anchor(this.level, this.columns.withRadius(radius), this.player,
                    this.kind, this.foreground, this.blockCenter);
        }

        Anchor asForeground() {
            return new Anchor(this.level, this.columns, this.player, this.kind, true, this.blockCenter);
        }

        long distance(ChunkPos position) {
            return this.columns.distance(position);
        }
    }
    private record BaseAnchor(UUID teamId, boolean online, Anchor anchor) {}
    private record Column(ResourceKey<Level> dimension, long position) {}
    private record Candidate(Anchor anchor, ChunkPos position, long distance, double priority) {
        Candidate(Anchor anchor, ChunkPos position, long distance, GenerationChunkCursor.View view) {
            this(anchor, position, distance, view.priority(anchor.center(), position, distance));
        }

        Column column() {
            return new Column(this.anchor.level().dimension(), this.position.toLong());
        }
    }
    private record Lookup(boolean covered, CompoundTag saved) {}
    private record Retry(long readyAt, int attempts, boolean backfill) {}

    private static final boolean TRACE = Boolean.getBoolean("voxy.traceServerLodJobs");
    private static final int MAX_DEFERRED_BACKFILLS = 4096;
    private static final int MAX_RETRIES_PER_SCAN = 2048;
    private static final int MAX_SAVED_HINTS = 1024;

    private static final class Job {
        final Candidate target;
        final ServerLodService.Dimension dimension;
        final CompletableFuture<Lookup> lookup;
        final int attempts;
        ServerChunkTicket ticket;
        Candidate ticketTarget;
        CompletableFuture<long[]> write;
        final boolean backfill;
        boolean generated;
        boolean needsTicket;
        boolean resumeTerrainScan;

        Job(Candidate target, ServerLodService.Dimension dimension, CompletableFuture<Lookup> lookup, int attempts,
                boolean backfill) {
            this.target = target;
            this.dimension = dimension;
            this.lookup = lookup;
            this.attempts = attempts;
            this.backfill = backfill;
        }

        void releaseTicket() {
            if (this.ticket != null) {
                this.ticket.close();
                this.ticket = null;
                if (TRACE) Logger.info("Released Voxy chunk ticket " + this.target.column());
            }
        }
    }

    private static final Comparator<Candidate> PRIORITY = Comparator.comparingDouble(Candidate::priority)
            .thenComparingLong(Candidate::distance)
            .thenComparing(candidate -> candidate.anchor.level().dimension().location())
            .thenComparingInt(candidate -> candidate.position.x)
            .thenComparingInt(candidate -> candidate.position.z);

    private final ServerLodService service;
    private final ChunkyIdleGeneration chunky;
    private final Executor worker;
    private final Executor premeshWorker;
    private final PremeshAdmission premeshAdmission = new PremeshAdmission(HeapOccupancy.jvm());
    private final Map<Area, GenerationChunkCursor> cursors = new LinkedHashMap<>();
    private final Map<Area, GenerationChunkCursor> premeshCursors = new LinkedHashMap<>();
    private final Set<Area> chunkyCompleted = new HashSet<>();
    private final Set<Area> overflowScans = new HashSet<>();
    private final Map<Area, SaveScan> savedRescans = new HashMap<>();
    private final Set<Column> savedHints = new LinkedHashSet<>();
    private final Map<Column, Job> active = new LinkedHashMap<>();
    private final Map<Column, Integer> deferredBackfills = new LinkedHashMap<>();
    private final Map<Column, Retry> retries = new HashMap<>();
    private final Set<Area> finishedBackgroundScans = new HashSet<>();
    private Set<Anchor> previousEligible = Set.of();
    private Set<Anchor> previousPremeshEligible = Set.of();
    private Map<Area, TerrainLayers.Step> terrainSteps = Map.of();
    private Map<ServerLevel, GenerationCoverage.Bounds> terrainBounds = Map.of();
    private TerrainLayers layers;
    private Anchor chunkyAnchor;
    private Set<ResourceKey<Level>> workingDimensions = Set.of();
    private PremeshPriority<ResourceKey<Level>> premeshPriority = new PremeshPriority<>(Set.of(), Set.of());
    private List<TeamBaseTracker.Base> baseSnapshot;
    private int baseRadius;
    private Map<ResourceKey<Level>, List<BaseAnchor>> baseAnchors = Map.of();
    private Set<Anchor> ticketAnchors = Set.of();
    private final Set<ServerLevel> unloaded = Collections.newSetFromMap(new java.util.WeakHashMap<>());
    private final Set<Column> examined = Collections.newSetFromMap(new LinkedHashMap<>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Column, Boolean> eldest) {
            return this.size() > 65_536;
        }
    });
    private final Map<ResourceKey<Level>, Map<DistantGenerationReport.Mode, Integer>> completed = new LinkedHashMap<>();
    private boolean generationOn;
    private boolean foregroundBusy;
    private int ticketStartsPerTick = Integer.MAX_VALUE;
    private int previousBackfillLimit = Integer.MAX_VALUE;
    private int ticketTimeouts;
    private String lastTicketTimeout;

    ServerLodGenerator(ServerLodService service, Executor worker, Executor premeshWorker) {
        this.service = service;
        this.worker = worker;
        this.premeshWorker = premeshWorker;
        this.chunky = ModList.get().isLoaded("chunky") ? new ChunkyIdleGeneration() : null;
        this.generationOn = service.config().get(ServerVoxyConfig.GENERATE);
    }

    void tick(boolean playersOnline, int limit) {
        List<ServerPlayer> players = playersOnline ? this.service.generationPlayers() : List.of();
        var server = this.service.server();
        boolean hasPlayers = server.getPlayerCount() != 0;
        boolean foregroundBusy = hasPlayers && this.service.hasPendingPlayerChunks();
        // The integrated owner can opt into idle generation while still requesting real chunks.
        boolean overBudget = hasPlayers && server.getAverageTickTime() > 50.0f;
        limit = admissionLimit(limit, foregroundBusy, overBudget);
        boolean enabled = this.service.config().get(ServerVoxyConfig.GENERATE);
        var layers = TerrainLayers.create(this.service.config().get(ServerVoxyConfig.RADIUS),
                this.service.config().get(ServerVoxyConfig.LAYERED_PRIORITY));
        boolean layersChanged = !layers.equals(this.layers);
        this.layers = layers;
        if (this.generationOn != enabled || layersChanged) {
            this.generationOn = enabled;
            this.finishedBackgroundScans.clear();
            this.cursors.clear();
            this.premeshCursors.clear();
            this.chunkyCompleted.clear();
            this.overflowScans.clear();
            this.examined.clear();
            if (this.chunky != null) this.chunky.discard();
        }

        Set<Anchor> foreground = new LinkedHashSet<>();
        Set<Anchor> background = new LinkedHashSet<>();
        this.collectAnchors(players, foreground, background);
        Set<Anchor> eligible = new LinkedHashSet<>(foreground);
        if (!playersOnline || this.generationOn) eligible.addAll(background);
        Set<Anchor> premeshEligible = new LinkedHashSet<>(eligible);
        Set<ResourceKey<Level>> playerDimensions = this.collectPremeshPlayers(premeshEligible);

        boolean layered = this.generationOn && layers.radii().size() > 1;
        if (layered) this.refreshTerrainBounds(eligible);
        if (!this.previousEligible.equals(eligible)) {
            var retained = this.scanAreas(eligible, layered);
            this.cursors.keySet().retainAll(retained);
            this.chunkyCompleted.retainAll(retained);
            this.overflowScans.retainAll(retained);
            this.finishedBackgroundScans.retainAll(retained);
            if (!layered) this.examined.clear();
            this.previousEligible = eligible;
        }
        if (!this.previousPremeshEligible.equals(premeshEligible)) {
            var retained = this.scanAreas(premeshEligible, layered);
            this.premeshCursors.keySet().retainAll(retained);
            this.savedRescans.keySet().retainAll(retained);
            this.deferredBackfills.keySet().removeIf(key -> !inScope(premeshEligible, key));
            this.savedHints.removeIf(key -> !inScope(premeshEligible, key));
            this.previousPremeshEligible = premeshEligible;
        }
        int backfillLimit = limit == 0 ? 0 : this.service.config().get(ServerVoxyConfig.PREMESH_JOBS);
        backfillLimit = admissionLimit(backfillLimit, foregroundBusy, overBudget);
        if (hasPlayers) backfillLimit = (int) Math.min(backfillLimit, Math.max(1L, 2L * this.previousBackfillLimit));
        int writing = 0;
        for (var job : this.active.values()) {
            if (job.backfill && job.write != null && !job.write.isDone()) writing++;
        }
        backfillLimit = this.premeshAdmission.beginTick(System.nanoTime(), backfillLimit, writing);
        this.previousBackfillLimit = backfillLimit;
        var readyBackfills = new HashMap<Column, Lookup>();
        this.active.entrySet().removeIf(entry -> {
            var job = entry.getValue();
            try {
                return this.advance(job, inScope(job.backfill ? premeshEligible : eligible, entry.getKey()), readyBackfills);
            } catch (RuntimeException failure) {
                this.failed(entry.getKey(), job, failure);
                return true;
            }
        });

        if (layered) {
            this.terrainSteps = this.findTerrainSteps(eligible);
            int frontier = TerrainLayers.frontier(this.terrainSteps.values());
            foreground = this.atTerrainFrontier(foreground, frontier);
            background = this.atTerrainFrontier(background, frontier);
        } else {
            this.terrainSteps = Map.of();
            this.terrainBounds = Map.of();
        }

        boolean useChunky = this.chunky != null && this.generationOn && this.service.config().get(ServerVoxyConfig.USE_CHUNKY);
        if (this.chunky != null) {
            this.chunky.tick(useChunky, playersOnline,
                    (key, count) -> this.countCompleted(key, DistantGenerationReport.Mode.CHUNKY, count));
        }
        boolean allowIdle = !playersOnline || (this.generationOn && !foregroundBusy && this.hasFullForegroundCoverage(foreground));
        Anchor idle = null;
        Anchor chunkyAnchor = null;
        if (!playersOnline && useChunky) {
            int chunkyLimit = !hasPlayers && limit > 0 ? Integer.MAX_VALUE : limit;
            var next = IdleTerrainScheduler.select(background, this::needsChunkyTerrain,
                    anchor -> this.generateWithChunky(anchor, chunkyLimit),
                    anchor -> this.chunkyCompleted.add(anchor.scanKey()));
            if (next == null) {
                this.chunky.pause();
                idle = this.nextNativeIdleAnchor(background);
            } else if (next.status() == ChunkyIdleGeneration.Status.NATIVE) {
                idle = next.anchor();
            } else {
                if (next.status() == ChunkyIdleGeneration.Status.OWNED) chunkyAnchor = next.anchor();
            }
        } else if (allowIdle) {
            idle = this.nextNativeIdleAnchor(background);
        }

        Set<Anchor> ticketAnchors = idle == null ? foreground : Set.of(idle);
        this.ticketAnchors = ticketAnchors;
        this.parkUnissuedTickets(ticketAnchors);
        var generating = new HashSet<ResourceKey<Level>>();
        if (this.generationOn) {
            for (var anchor : ticketAnchors) generating.add(anchor.level().dimension());
        }
        if (chunkyAnchor != null) {
            generating.add(chunkyAnchor.level().dimension());
        }
        this.chunkyAnchor = chunkyAnchor;
        this.workingDimensions = generating;
        this.premeshPriority = new PremeshPriority<>(playerDimensions, generating);
        if (backfillLimit > this.activeBackfills()) {
            var scans = layered ? this.includeChunkyScans(premeshEligible) : premeshEligible;
            for (var tier : this.premeshPriority.group(scans, anchor -> anchor.level().dimension())) {
                if (tier.isEmpty()) continue;
                if (backfillLimit <= this.activeBackfills()) break;
                this.scheduleBackfills(tier, backfillLimit - this.activeBackfills(), readyBackfills);
                this.scheduleSavedHints(tier, backfillLimit - this.activeBackfills());
                if (chunkyAnchor != null && tier.contains(chunkyAnchor.atRadius(this.baseRadius))) {
                    this.importChunkyColumns(chunkyAnchor, chunkyAnchor.chunkyTarget(layers), backfillLimit - this.activeBackfills());
                }
                this.scheduleSavedScans(tier, backfillLimit - this.activeBackfills());
            }
        }

        int[] visits = {128};
        int available = limit - this.active.size() + this.activeBackfills();
        for (int count = 0; count < available; count++) {
            var next = this.nextCandidate(ticketAnchors, visits);
            if (next == null) break;
            this.scheduleNext(next);
        }
        // Existing tickets and writes still complete above while new starts yield.
        if (TRACE && foregroundBusy != this.foregroundBusy) {
            Logger.info(foregroundBusy ? "Paused new Voxy tickets for player chunk demand"
                    : "Resuming Voxy tickets after player chunks are ready");
        }
        this.foregroundBusy = foregroundBusy;
        if (foregroundBusy) {
            this.ticketStartsPerTick = 0;
        } else {
            this.ticketStartsPerTick = hasPlayers
                    ? (int) Math.min(limit, Math.max(1L, this.ticketStartsPerTick * 2L)) : limit;
            this.issueTickets(ticketAnchors, visits, limit, this.ticketStartsPerTick);
        }
    }

    static int admissionLimit(int configured, boolean playerDemand, boolean overBudget) {
        if (playerDemand) return 0;
        return overBudget ? Math.min(1, configured) : configured;
    }

    private Set<Area> scanAreas(Set<Anchor> anchors, boolean layered) {
        var areas = new HashSet<Area>();
        for (var anchor : anchors) {
            areas.add(anchor.scanKey());
            if (layered) {
                for (int radius : this.layers.radii()) areas.add(anchor.scanKey(radius));
            }
        }
        return areas;
    }

    private void refreshTerrainBounds(Set<Anchor> anchors) {
        var bounds = new HashMap<ServerLevel, GenerationCoverage.Bounds>();
        for (var anchor : anchors) {
            bounds.computeIfAbsent(anchor.level(), level -> GenerationCoverage.Bounds.of(level.getWorldBorder()));
        }
        for (var entry : bounds.entrySet()) {
            var level = entry.getKey();
            var previous = this.terrainBounds.get(level);
            if (previous == null || previous.contains(entry.getValue())) continue;
            this.cursors.keySet().removeIf(area -> area.level() == level);
            this.chunkyCompleted.removeIf(area -> area.level() == level);
            this.finishedBackgroundScans.removeIf(area -> area.level() == level);
            this.premeshCursors.keySet().removeIf(area -> area.level() == level);
            this.examined.removeIf(column -> column.dimension().equals(level.dimension()));
            if (this.chunky != null) this.chunky.unload(level);
        }
        this.terrainBounds = bounds;
    }

    private Map<Area, TerrainLayers.Step> findTerrainSteps(Set<Anchor> anchors) {
        var steps = new LinkedHashMap<Area, TerrainLayers.Step>();
        for (var anchor : anchors) {
            steps.computeIfAbsent(anchor.scanKey(), ignored -> this.layers.firstPending(radius -> {
                var area = anchor.scanKey(radius);
                var cursor = this.cursors.get(area);
                return (!this.chunkyCompleted.contains(area) && (cursor == null || !cursor.isExhausted()))
                        || this.hasUnresolvedTerrain(anchor.atRadius(radius));
            }));
        }
        return steps;
    }

    private Set<Anchor> atTerrainFrontier(Set<Anchor> anchors, int frontier) {
        var selected = new LinkedHashSet<Anchor>();
        if (frontier == TerrainLayers.Step.COMPLETE) return selected;
        for (var anchor : anchors) {
            if (this.terrainSteps.get(anchor.scanKey()).nextRadius() == frontier) selected.add(anchor.atRadius(frontier));
        }
        return selected;
    }

    private ChunkyIdleGeneration.Status generateWithChunky(Anchor anchor, int limit) {
        // Chunky's circle cannot express a face's clipped footprint.
        if (anchor.columns().projected()) {
            this.chunky.pause();
            return ChunkyIdleGeneration.Status.NATIVE;
        }
        var target = anchor.chunkyTarget(this.layers);
        this.chunky.pauseUnless(target);
        return this.hasNativeTicket(anchor.level()) ? ChunkyIdleGeneration.Status.WAITING : this.chunky.generate(target, limit);
    }

    private Set<Anchor> includeChunkyScans(Set<Anchor> anchors) {
        var scans = new LinkedHashSet<>(anchors);
        for (var anchor : anchors) {
            for (int radius : this.layers.radii()) {
                var pass = anchor.atRadius(radius);
                if (this.chunkyCompleted.contains(pass.scanKey())) scans.add(pass);
            }
        }
        return scans;
    }

    private void importChunkyColumns(Anchor anchor, ChunkyIdleGeneration.Target target, int slots) {
        for (int visits = 0; slots > 0 && visits < 128; visits++) {
            Long packed = this.chunky.pollCompletedChunk(target);
            if (packed == null) return;
            var position = new ChunkPos(packed);
            long distance = anchor.distance(position);
            if (distance == Long.MAX_VALUE || !anchor.level().getWorldBorder().isWithinBounds(position)) continue;
            var candidate = new Candidate(anchor, position, distance, anchor.view());
            var key = candidate.column();
            if (this.active.containsKey(key) || this.deferredBackfills.containsKey(key) || this.retries.containsKey(key)) {
                continue;
            }
            this.schedule(candidate, 0, true);
            slots--;
        }
    }

    void chunkSaved(ServerLevel level, long position) {
        var key = new Column(level.dimension(), position);
        if (this.savedHints.contains(key)) return;
        var active = this.active.get(key);
        if (active != null && (active.ticket != null || active.write != null)) return;
        if (!inScope(this.previousPremeshEligible, key)) return;
        if (this.savedHints.size() >= MAX_SAVED_HINTS) {
            Column displaced = null;
            int rank = this.premeshPriority.rank(key.dimension());
            for (var queued : this.savedHints) {
                int queuedRank = this.premeshPriority.rank(queued.dimension());
                if (queuedRank <= rank) continue;
                displaced = queued;
                rank = queuedRank;
                if (rank == 2) break;
            }
            if (displaced == null) {
                this.rescanSavedColumn(key);
                return;
            }
            this.savedHints.remove(displaced);
            this.rescanSavedColumn(displaced);
        }
        this.savedHints.add(key);
    }

    private void rescanSavedColumn(Column key) {
        for (var anchor : this.previousPremeshEligible) {
            if (applies(anchor, key)) this.savedRescans.put(anchor.scanKey(), SaveScan.REPLAY_NEEDED);
        }
    }

    private void scheduleSavedHints(Set<Anchor> anchors, int available) {
        var hints = this.savedHints.iterator();
        while (available > 0 && hints.hasNext()) {
            var key = hints.next();
            if (this.active.containsKey(key)) continue;
            var candidate = priorityAt(anchors, key);
            if (candidate == null) continue;
            hints.remove();
            if (this.deferredBackfills.containsKey(key) || this.retries.containsKey(key)) continue;
            this.schedule(candidate, 0, true);
            available--;
        }
    }

    private GenerationChunkCursor cursor(Anchor anchor) {
        return this.cursors.computeIfAbsent(anchor.scanKey(), key -> new GenerationChunkCursor(key.columns(),
                this.generationOn ? this.layers.previous(key.columns().radius()) : 0));
    }

    private GenerationChunkCursor premeshCursor(Anchor anchor) {
        return this.premeshCursors.computeIfAbsent(anchor.scanKey(), key -> new GenerationChunkCursor(key.columns(), 0));
    }

    private boolean hasFullForegroundCoverage(Set<Anchor> anchors) {
        for (var anchor : anchors) {
            if (!this.chunkyCompleted.contains(anchor.scanKey()) && !this.cursor(anchor).isExhausted()) return false;
        }
        for (var entry : this.active.entrySet()) {
            var job = entry.getValue();
            // Only unresolved lookups and Minecraft generation block background tickets. Writes already have full terrain.
            if (!job.backfill && job.write == null && inScope(anchors, entry.getKey())) return false;
        }
        return this.retries.entrySet().stream().noneMatch(entry -> !entry.getValue().backfill() && inScope(anchors, entry.getKey()));
    }

    private void parkUnissuedTickets(Set<Anchor> anchors) {
        var jobs = this.active.entrySet().iterator();
        while (jobs.hasNext()) {
            var entry = jobs.next();
            var job = entry.getValue();
            if (!job.needsTicket || job.ticket != null || job.write != null || inScope(anchors, entry.getKey())) continue;
            // The cursor has passed this column. Keep it retryable while unissued background work yields its slot.
            this.retries.put(entry.getKey(), new Retry(0, job.attempts, false));
            jobs.remove();
        }
    }

    private int activeBackfills() {
        return (int) this.active.values().stream().filter(job -> job.backfill).count();
    }

    private void scheduleBackfills(Set<Anchor> anchors, int available, Map<Column, Lookup> ready) {
        if (available <= 0 || this.deferredBackfills.isEmpty()) return;
        var candidates = new ArrayList<Candidate>();
        for (var key : this.deferredBackfills.keySet()) {
            var candidate = priorityAt(anchors, key);
            if (candidate != null) candidates.add(candidate);
        }
        candidates.sort(PRIORITY);
        for (int index = 0; index < Math.min(available, candidates.size()); index++) {
            var candidate = candidates.get(index);
            int attempts = this.deferredBackfills.remove(candidate.column());
            this.schedule(candidate, attempts, true, ready.get(candidate.column()));
        }
    }

    private void scheduleSavedScans(Set<Anchor> anchors, int available) {
        if (available <= 0) return;
        var scanAnchors = new LinkedHashSet<Anchor>();
        for (var anchor : anchors) {
            var area = anchor.scanKey();
            var cursor = this.premeshCursors.get(area);
            var rescan = this.savedRescans.get(area);
            if (cursor == null || cursor.isExhausted()) {
                if (rescan == SaveScan.REPLAY_NEEDED) {
                    this.savedRescans.put(area, SaveScan.REPLAYING);
                    this.premeshCursors.remove(area);
                } else if (rescan == SaveScan.REPLAYING && cursor != null) {
                    this.savedRescans.remove(area);
                    rescan = null;
                }
            }
            if (anchor.kind() == PointKind.PLAYER || anchor.kind() == PointKind.PORTAL || this.chunkyCompleted.contains(area)
                    || (this.overflowScans.contains(area)
                    && this.cursor(anchor).isExhausted() && !this.hasUnresolvedTerrain(anchor)) || rescan != null) {
                scanAnchors.add(anchor);
            }
        }
        int[] visits = {128};
        while (available-- > 0) {
            var retry = this.nextRetry(anchors, System.nanoTime(), true);
            var next = this.nextFresh(scanAnchors, visits, true);
            if (retry != null && (next == null || PRIORITY.compare(retry, next) < 0)) {
                int attempts = this.retries.remove(retry.column()).attempts();
                this.schedule(retry, attempts, true);
            } else if (next != null) {
                this.premeshCursor(next.anchor()).advance(next.position());
                this.schedule(next, 0, true);
            } else break;
        }
    }

    private Candidate nextCandidate(Set<Anchor> anchors, int[] visits) {
        boolean canScan = this.retries.size() < MAX_RETRIES_PER_SCAN
                || this.retries.entrySet().stream().filter(entry -> !entry.getValue().backfill() && inScope(anchors, entry.getKey()))
                .limit(MAX_RETRIES_PER_SCAN).count() < MAX_RETRIES_PER_SCAN;
        var next = canScan ? this.nextFresh(anchors, visits, false) : null;
        var retry = this.nextRetry(anchors, System.nanoTime(), false);
        return retry != null && (next == null || PRIORITY.compare(retry, next) < 0) ? retry : next;
    }

    private void scheduleNext(Candidate candidate) {
        var retry = this.retries.remove(candidate.column());
        if (retry == null) {
            this.cursor(candidate.anchor()).advance(candidate.position());
            this.examined.add(candidate.column());
        }
        this.schedule(candidate, retry == null ? 0 : retry.attempts(), false);
    }

    private void issueTickets(Set<Anchor> anchors, int[] visits, int limit, int startsRemaining) {
        if (!this.generationOn || visits[0] < 0) return;
        long running = this.active.values().stream()
                .filter(job -> !job.backfill && (job.ticket != null || job.write != null)).count();
        if (running >= limit) return;
        var ready = this.active.entrySet().stream()
                .filter(entry -> !entry.getValue().backfill && entry.getValue().write == null && entry.getValue().ticket == null)
                .map(entry -> priorityAt(anchors, entry.getKey()))
                .filter(java.util.Objects::nonNull)
                .sorted(PRIORITY)
                .toList();
        if (ready.isEmpty()) return;
        var frontier = this.nextCandidate(anchors, visits);
        if (visits[0] < 0) return;
        for (var candidate : ready) {
            if (running >= limit || startsRemaining == 0) break;
            Job job = this.active.get(candidate.column());
            if (frontier != null && PRIORITY.compare(frontier, candidate) < 0) {
                // A new anchor can expose closer work while all slots are occupied by saved-chunk lookups.
                if (job.needsTicket) {
                    this.active.remove(candidate.column());
                    this.retries.put(candidate.column(), new Retry(0, job.attempts, false));
                    this.scheduleNext(frontier);
                }
                break;
            }
            // Resolve nearer candidates before issuing a ticket for a farther one.
            if (!job.needsTicket) break;
            var level = candidate.anchor().level();
            if (this.chunky != null && this.chunky.hasOutstandingTask(level)) continue;
            try {
                job.ticket = new ServerChunkTicket(level.getChunkSource(), candidate.position(),
                        level.getServer().getTickCount());
                job.ticketTarget = candidate;
                running++;
                startsRemaining--;
                if (TRACE) Logger.info("Issued Voxy chunk ticket " + candidate.column()
                        + " at distance squared " + candidate.distance());
            } catch (RuntimeException failure) {
                this.failed(candidate.column(), job, failure);
                this.active.remove(candidate.column());
            }
        }
    }

    private void failed(Column column, Job job, RuntimeException failure) {
        job.releaseTicket();
        int attempts = job.attempts + 1;
        boolean timedOut = failure instanceof ServerChunkTicket.TimedOut;
        long delay = timedOut ? Math.min(60, 10L << Math.min(attempts - 1, 3)) : Math.min(60, 1L << Math.min(attempts, 6));
        boolean needsTerrainScan = this.generationOn && this.layers.radii().size() > 1
                && job.resumeTerrainScan && job.write == null;
        this.retries.put(column, new Retry(System.nanoTime() + TimeUnit.SECONDS.toNanos(delay), attempts,
                job.backfill && !needsTerrainScan));
        if (timedOut) {
            this.ticketTimeouts++;
            this.lastTicketTimeout = column.dimension().location() + " " + failure.getMessage();
        } else if (attempts == 1 || attempts % 8 == 0) {
            Logger.warn("Voxy chunk job failed for " + column + ", retry " + attempts + ": " + failure);
        }
    }

    private static Candidate priorityAt(Set<Anchor> anchors, Column column) {
        var position = new ChunkPos(column.position());
        Candidate best = null;
        for (var anchor : anchors) {
            if (!applies(anchor, column)) continue;
            var candidate = new Candidate(anchor, position, anchor.distance(position), anchor.view());
            if (best == null || PRIORITY.compare(candidate, best) < 0) best = candidate;
        }
        return best;
    }

    private Candidate nextFresh(Set<Anchor> anchors, int[] visits, boolean backfill) {
        while (visits[0]-- > 0) {
            Candidate nearest = null;
            for (var anchor : anchors) {
                if (!backfill && this.chunkyCompleted.contains(anchor.scanKey())) continue;
                var current = this.peek(anchor, backfill);
                if (current == null) continue;
                if (nearest == null || PRIORITY.compare(current, nearest) < 0) nearest = current;
            }
            if (nearest == null) return null;
            var key = nearest.column();
            var currentJob = this.active.get(key);
            if ((backfill || !this.examined.contains(key)) && !this.retries.containsKey(key) && currentJob == null
                    && !this.deferredBackfills.containsKey(key)
                    && nearest.anchor.level().getWorldBorder().isWithinBounds(nearest.position())) {
                return nearest;
            }
            if (!backfill && currentJob != null && currentJob.backfill) currentJob.resumeTerrainScan = true;
            if (!backfill && this.generationOn && this.layers.radii().size() > 1) {
                var retry = this.retries.get(key);
                if (retry != null && retry.backfill() && !this.examined.contains(key)) {
                    this.retries.put(key, new Retry(retry.readyAt(), retry.attempts(), false));
                }
            }
            (backfill ? this.premeshCursor(nearest.anchor()) : this.cursor(nearest.anchor())).advance(nearest.position());
        }
        return null;
    }

    private Candidate peek(Anchor anchor, boolean backfill) {
        var view = anchor.view();
        var candidate = (backfill ? this.premeshCursor(anchor) : this.cursor(anchor)).peek(view);
        return candidate == null ? null : new Candidate(anchor, candidate.position(), candidate.distanceSquared(), view);
    }

    private Candidate nextRetry(Set<Anchor> anchors, long now, boolean backfill) {
        Candidate nearest = null;
        for (var entry : this.retries.entrySet()) {
            if (backfill != entry.getValue().backfill() || now < entry.getValue().readyAt()) continue;
            var pos = new ChunkPos(entry.getKey().position());
            for (var anchor : anchors) {
                if (!anchor.level().dimension().equals(entry.getKey().dimension())) continue;
                long distance = anchor.distance(pos);
                if (distance == Long.MAX_VALUE || !anchor.level().getWorldBorder().isWithinBounds(pos)) continue;
                var candidate = new Candidate(anchor, pos, distance, anchor.view());
                if (nearest == null || PRIORITY.compare(candidate, nearest) < 0) nearest = candidate;
            }
        }
        return nearest;
    }

    private void schedule(Candidate target, int attempts, boolean backfill) {
        this.schedule(target, attempts, backfill, null);
    }

    private void schedule(Candidate target, int attempts, boolean backfill, Lookup ready) {
        var level = target.anchor.level();
        var dimension = this.service.dimension(level);
        var map = (AccessorChunkMap) level.getChunkSource().chunkMap;
        var position = target.position();
        var future = ready != null ? CompletableFuture.completedFuture(ready)
                : CompletableFuture.supplyAsync(() -> dimension.storage().hasColumn(position.toLong()),
                        backfill ? this.premeshWorker : this.worker)
                .thenCompose(covered -> covered ? CompletableFuture.completedFuture(new Lookup(true, null))
                        : map.voxy$readSavedChunk(position).thenApply(saved -> new Lookup(false,
                        saved.filter(ServerChunkSnapshot::isFull).orElse(null))));
        this.active.put(target.column(), new Job(target, dimension, future, attempts, backfill));
    }

    private boolean advance(Job job, boolean eligible, Map<Column, Lookup> readyBackfills) {
        if (job.write != null) {
            if (!job.write.isDone()) return false;
            var changed = job.write.join();
            if (changed != null) {
                this.service.publish(job.target.anchor.level(), changed);
                var mode = job.generated && job.ticketTarget != null ? job.ticketTarget.anchor().mode()
                        : DistantGenerationReport.Mode.PREMESH;
                this.countCompleted(job.target.column().dimension(), mode, 1);
            }
            return true;
        }
        if (!eligible) {
            job.releaseTicket();
            this.examined.remove(job.target.column());
            return job.lookup.isDone();
        }
        var level = job.target.anchor.level();
        var pos = job.target.position();
        if (job.ticket != null) {
            if (!this.generationOn) {
                job.releaseTicket();
                return true;
            }
            var chunk = job.ticket.poll(level.getServer().getTickCount());
            if (chunk == null) return false;
            ServerChunkSnapshot snapshot;
            try {
                snapshot = ServerChunkSnapshot.fromLive(level, chunk);
            } finally {
                job.releaseTicket();
            }
            this.write(job, snapshot);
            return false;
        }
        if (!job.lookup.isDone()) return false;
        var result = job.lookup.join();
        if (result.covered()) return true;
        var loaded = level.getChunkSource().getChunkNow(pos.x, pos.z);
        boolean readyLive = loaded != null && loaded.isLightCorrect();
        if (readyLive || result.saved() != null) {
            if (!job.backfill) {
                if (this.deferredBackfills.size() < MAX_DEFERRED_BACKFILLS) {
                    this.deferredBackfills.put(job.target.column(), job.attempts);
                    readyBackfills.put(job.target.column(), result);
                } else {
                    if (this.layers.radii().size() > 1) this.rescanSavedColumn(job.target.column());
                    else this.overflowScans.add(job.target.anchor().scanKey());
                }
                return true;
            }
            // Keep the completed lookup in active until there is room to snapshot or decode it.
            if (!this.premeshAdmission.tryStartConversion()) return false;
            if (readyLive) {
                this.write(job, ServerChunkSnapshot.fromLive(level, loaded));
            } else {
                this.write(job, () -> ServerChunkSnapshot.fromSaved(level, pos, result.saved()).orElseThrow());
            }
        } else if (job.backfill) {
            if (this.generationOn && job.resumeTerrainScan) {
                this.retries.put(job.target.column(), new Retry(0, job.attempts, false));
            }
            return true;
        } else if (this.generationOn) {
            job.generated = loaded == null;
            job.needsTicket = true;
        } else {
            return true;
        }
        return false;
    }

    private void write(Job job, ServerChunkSnapshot snapshot) {
        this.write(job, () -> snapshot);
    }

    private void write(Job job, Supplier<ServerChunkSnapshot> prepare) {
        var level = job.target.anchor().level();
        long key = job.target.position().toLong();
        var dimension = job.dimension;
        BooleanSupplier current = () -> !this.service.pendingEdit(level, key);
        if (job.backfill) {
            var completion = new CompletableFuture<long[]>();
            job.write = completion;
            CompletableFuture.runAsync(() -> {
                if (current.getAsBoolean()) {
                    dimension.writer().premesh(this.service.voxelize(prepare.get(), dimension), current, completion);
                } else {
                    completion.complete(null);
                }
            }, this.premeshWorker).whenComplete((ignored, failure) -> {
                if (failure != null) completion.completeExceptionally(failure);
            });
        } else {
            job.write = CompletableFuture.supplyAsync(() -> {
                if (!current.getAsBoolean()) return null;
                try (var column = this.service.voxelize(prepare.get(), dimension)) {
                    return dimension.writer().commit(column, true, current);
                }
            }, this.worker);
        }
    }

    private void collectAnchors(List<ServerPlayer> players, Set<Anchor> foreground, Set<Anchor> background) {
        var config = this.service.config();
        int radius = config.get(ServerVoxyConfig.RADIUS);
        var server = this.service.server();
        for (var player : players) {
            if (!this.unloaded.contains(player.serverLevel())) {
                addPlayerAnchors(player, radius, foreground);
            }
        }

        this.refreshBaseAnchors(radius);
        Set<UUID> onlineTeams = this.service.onlineGenerationTeams(players);
        if (!onlineTeams.isEmpty()) {
            for (var bases : this.baseAnchors.values()) {
                for (var base : bases) {
                    if (base.online() && onlineTeams.contains(base.teamId())
                            && !this.unloaded.contains(base.anchor().level())) {
                        foreground.add(base.anchor().asForeground());
                    }
                }
            }
        }

        for (String configured : config.get(ServerVoxyConfig.SPAWN_DIMENSIONS)) {
            var key = ResourceKey.create(Registries.DIMENSION, new ResourceLocation(configured));
            var level = server.getLevel(key);
            if (level == null || this.unloaded.contains(level)) continue;
            var spawn = spawnAnchor(level, radius, config);
            addTerrainAnchors(spawn, Vec3.atBottomCenterOf(spawn.blockCenter().atY(level.getSeaLevel())), background);
            for (var base : this.baseAnchors.getOrDefault(key, List.of())) background.add(base.anchor());
        }
    }

    private Set<ResourceKey<Level>> collectPremeshPlayers(Set<Anchor> anchors) {
        var dimensions = new HashSet<ResourceKey<Level>>();
        int radius = this.service.config().get(ServerVoxyConfig.RADIUS);
        for (var player : this.service.server().getPlayerList().getPlayers()) {
            if (this.unloaded.contains(player.serverLevel())) continue;
            dimensions.add(player.serverLevel().dimension());
            addPlayerAnchors(player, radius, anchors);
        }
        for (var portal : this.service.portalImportAreas()) {
            if (this.unloaded.contains(portal.level())) continue;
            dimensions.add(portal.level().dimension());
            var center = portal.center();
            var columns = new GenerationCoverage.Area(center, Math.min(radius, PORTAL_IMPORT_RADIUS));
            anchors.add(new Anchor(portal.level(), columns, null, PointKind.PORTAL,
                    true, new BlockPos(center.getMiddleBlockX(), 0, center.getMiddleBlockZ())));
        }
        return dimensions;
    }

    private static void addPlayerAnchors(ServerPlayer player, int radius, Set<Anchor> anchors) {
        var columns = new GenerationCoverage.Area(player.chunkPosition(), radius);
        addTerrainAnchors(new Anchor(player.serverLevel(), columns, player, PointKind.PLAYER, true, null),
                player.position(), anchors);
    }

    private static void addTerrainAnchors(Anchor origin, Vec3 observer, Collection<Anchor> anchors) {
        var views = PlanetSectionSamples.terrainViews(origin.level(), observer);
        if (views == null) {
            anchors.add(origin);
            return;
        }
        views.forEach((bounds, position) -> {
            double vertical = Math.max(0, Math.max(bounds.minY - position.y, position.y - bounds.maxY));
            long height = (long) (vertical / 16);
            var center = new ChunkPos(BlockPos.containing(position));
            var columns = new GenerationCoverage.Area(center, origin.radius(), GenerationCoverage.Bounds.of(bounds),
                    height * height);
            if (columns.horizontalSquared(origin.radius()) >= 0) {
                anchors.add(new Anchor(origin.level(), columns, origin.player(), origin.kind(),
                        origin.foreground(), origin.blockCenter()));
            }
        });
    }

    private void refreshBaseAnchors(int radius) {
        var snapshot = this.service.teamBases();
        if (snapshot == this.baseSnapshot && radius == this.baseRadius) return;
        this.baseSnapshot = snapshot;
        this.baseRadius = radius;
        var bases = new LinkedHashMap<ResourceKey<Level>, List<BaseAnchor>>();
        for (var base : snapshot) {
            var center = base.center();
            var key = ResourceKey.create(Registries.DIMENSION, new ResourceLocation(center.dimension()));
            var level = this.service.server().getLevel(key);
            if (level == null || this.unloaded.contains(level)) continue;
            var position = new ChunkPos(center.x(), center.z());
            var blockCenter = new BlockPos(position.getMiddleBlockX(), 0, position.getMiddleBlockZ());
            var columns = new GenerationCoverage.Area(position, radius);
            var anchor = new Anchor(level, columns, null, PointKind.TEAM_BASE, false, blockCenter);
            var projected = new ArrayList<Anchor>();
            addTerrainAnchors(anchor, Vec3.atBottomCenterOf(blockCenter.atY(level.getSeaLevel())), projected);
            for (var view : projected) {
                bases.computeIfAbsent(key, ignored -> new ArrayList<>()).add(new BaseAnchor(base.teamId(), base.anyMemberOnline(), view));
            }
        }
        this.baseAnchors = bases;
    }

    private boolean needsChunkyTerrain(Anchor anchor) {
        return !this.chunkyCompleted.contains(anchor.scanKey()) && this.needsNativeTerrain(anchor);
    }

    private boolean needsNativeTerrain(Anchor anchor) {
        return (!this.finishedBackgroundScans.contains(anchor.scanKey())
                && !this.chunkyCompleted.contains(anchor.scanKey()) && !this.cursor(anchor).isExhausted())
                || this.hasUnresolvedTerrain(anchor);
    }

    private Anchor nextNativeIdleAnchor(Set<Anchor> anchors) {
        for (var anchor : anchors) {
            var area = anchor.scanKey();
            if (this.needsNativeTerrain(anchor)) return anchor;

            if (!this.finishedBackgroundScans.add(area)) continue;
            if (this.chunky != null && !anchor.columns().projected() && !this.chunkyCompleted.contains(area)) {
                this.chunky.forget(anchor.chunkyTarget(this.layers));
            }
            String point = anchor.kind() == PointKind.SPAWN ? "spawn" : "team base";
            String finished = this.generationOn ? " terrain pass" : " saved-column discovery";
            Logger.info("Voxy finished idle " + point + finished + " in " + anchor.level().dimension().location()
                    + " at chunk " + anchor.center() + " and radius " + anchor.radius());
        }
        return null;
    }

    private boolean hasUnresolvedTerrain(Anchor anchor) {
        return this.active.values().stream().anyMatch(job -> unresolvedTerrain(anchor, job))
                || this.retries.entrySet().stream().anyMatch(entry -> !entry.getValue().backfill() && applies(anchor, entry.getKey()));
    }

    private static boolean unresolvedTerrain(Anchor anchor, Job job) {
        return (!job.backfill || job.resumeTerrainScan) && job.write == null && applies(anchor, job.target.column());
    }

    private boolean hasNativeTicket(ServerLevel level) {
        return this.active.values().stream().anyMatch(job -> job.ticket != null && job.target.anchor().level() == level);
    }

    private static boolean inScope(Set<Anchor> anchors, Column column) {
        for (var anchor : anchors) {
            if (applies(anchor, column)) return true;
        }
        return false;
    }

    private static boolean applies(Anchor anchor, Column column) {
        if (!column.dimension().equals(anchor.level().dimension())) return false;
        var position = new ChunkPos(column.position());
        return anchor.distance(position) != Long.MAX_VALUE && anchor.level().getWorldBorder().isWithinBounds(position);
    }

    private static Anchor spawnAnchor(ServerLevel level, int radius, ServerVoxyConfig config) {
        var id = level.dimension().location();
        BlockPos spawn = BlockPos.ZERO;
        if (level == level.getServer().overworld()) {
            var data = level.getLevelData();
            spawn = new BlockPos(data.getXSpawn(), 0, data.getZSpawn());
            var border = level.getWorldBorder();
            if (!border.isWithinBounds(spawn)) spawn = BlockPos.containing(border.getCenterX(), 0, border.getCenterZ());
        }
        for (String value : config.get(ServerVoxyConfig.SPAWN_ANCHORS)) {
            var anchor = ServerVoxyConfig.parseAnchor(value);
            if (anchor != null && anchor.dimension().equals(id)) {
                spawn = new BlockPos(anchor.x(), 0, anchor.z());
                break;
            }
        }
        return new Anchor(level, new GenerationCoverage.Area(new ChunkPos(spawn), radius), null, PointKind.SPAWN, false, spawn);
    }

    DistantGenerationReport report() {
        this.reportTicketTimeouts();
        var targets = this.generationTargets();
        var layers = this.reportLayers();
        var focused = new ArrayList<Candidate>();
        if (this.generationOn) {
            for (var anchor : this.ticketAnchors) {
                if (this.chunkyCompleted.contains(anchor.scanKey())) continue;
                var next = this.peek(anchor, false);
                if (next != null) focused.add(next);
            }
            var retry = this.nextRetry(this.ticketAnchors, System.nanoTime(), false);
            if (retry != null) focused.add(retry);
        }
        var inFlight = new ArrayList<Candidate>();
        var modes = new HashMap<ResourceKey<Level>, Set<DistantGenerationReport.Mode>>();
        for (var job : this.active.values()) {
            var key = job.target.column().dimension();
            if (job.backfill) {
                modes.computeIfAbsent(key, ignored -> EnumSet.noneOf(DistantGenerationReport.Mode.class))
                        .add(DistantGenerationReport.Mode.PREMESH);
                continue;
            }
            if (job.ticketTarget == null || (job.ticket == null && job.write == null)) continue;
            modes.computeIfAbsent(key, ignored -> EnumSet.noneOf(DistantGenerationReport.Mode.class))
                    .add(job.ticketTarget.anchor().mode());
            inFlight.add(job.ticketTarget);
            if (this.generationOn) {
                var current = priorityAt(this.ticketAnchors, job.target.column());
                if (current != null) focused.add(current);
            }
        }
        focused.sort(PRIORITY);
        inFlight.sort(PRIORITY);
        var order = new LinkedHashSet<ResourceKey<Level>>();
        var chunkyDimension = this.chunky == null ? null : this.chunky.activeDimension();
        if (chunkyDimension != null) {
            order.add(chunkyDimension);
            modes.computeIfAbsent(chunkyDimension, ignored -> EnumSet.noneOf(DistantGenerationReport.Mode.class))
                    .add(DistantGenerationReport.Mode.CHUNKY);
        }
        for (var candidate : focused) order.add(candidate.column().dimension());
        if (this.generationOn) {
            for (var anchor : this.ticketAnchors) order.add(anchor.level().dimension());
        }
        for (var candidate : inFlight) order.add(candidate.column().dimension());
        for (var anchor : this.previousEligible) {
            var key = anchor.level().dimension();
            if (!targets.containsKey(key) || this.finishedBackgroundScans.contains(anchor.scanKey())) continue;
            var cursor = this.cursors.get(anchor.scanKey());
            if (cursor == null || !cursor.isExhausted()) order.add(key);
        }
        order.addAll(targets.keySet());
        order.addAll(modes.keySet());
        order.addAll(this.completed.keySet());
        var dimensions = new ArrayList<DistantGenerationReport.Dimension>(order.size());
        for (var key : order) {
            dimensions.add(new DistantGenerationReport.Dimension(key, targets.get(key), layers.get(key),
                    Map.copyOf(this.completed.getOrDefault(key, Map.of())), Set.copyOf(modes.getOrDefault(key, Set.of()))));
        }
        var result = new DistantGenerationReport(this.generationOn, dimensions);
        this.completed.clear();
        return result;
    }

    private Map<ResourceKey<Level>, DistantGenerationReport.Layer> reportLayers() {
        if (!this.generationOn || this.layers == null) return Map.of();
        var steps = this.terrainSteps.isEmpty() ? this.findTerrainSteps(this.previousEligible) : this.terrainSteps;
        var report = new HashMap<ResourceKey<Level>, DistantGenerationReport.Layer>();
        var seen = new HashSet<Area>();
        for (var anchor : this.previousEligible) {
            if (!seen.add(anchor.scanKey())) continue;
            var key = anchor.level().dimension();
            var step = steps.get(anchor.scanKey());
            GenerationCoverage.Count progress = null;
            if (step.nextRadius() != TerrainLayers.Step.COMPLETE && this.workingDimensions.contains(key)) {
                var pass = anchor.atRadius(step.nextRadius());
                if (this.chunkyAnchor != null && this.chunkyAnchor.scanKey().equals(pass.scanKey())) {
                    progress = this.chunky.progress(this.chunkyAnchor.chunkyTarget(this.layers));
                } else if (this.ticketAnchors.stream().anyMatch(ticket -> ticket.scanKey().equals(pass.scanKey()))) {
                    var cursor = this.cursors.get(pass.scanKey());
                    if (cursor != null) {
                        int unresolved = (int) (this.active.values().stream().filter(job -> unresolvedTerrain(pass, job)).count()
                                + this.retries.entrySet().stream()
                                .filter(entry -> !entry.getValue().backfill() && applies(pass, entry.getKey())).count());
                        progress = cursor.progress(unresolved);
                    }
                }
            }
            report.merge(key, new DistantGenerationReport.Layer(step, progress), DistantGenerationReport.Layer::merge);
        }
        return report;
    }

    private void countCompleted(ResourceKey<Level> key, DistantGenerationReport.Mode mode, int count) {
        this.completed.computeIfAbsent(key, ignored -> new EnumMap<>(DistantGenerationReport.Mode.class))
                .merge(mode, count, Integer::sum);
    }

    private Map<ResourceKey<Level>, GenerationCoverage.Target> generationTargets() {
        if (!this.generationOn) return Map.of();
        var targets = new LinkedHashMap<ResourceKey<Level>, GenerationCoverage.Target>();
        for (var anchor : this.previousEligible) {
            var target = targets.computeIfAbsent(anchor.level().dimension(), key ->
                    new GenerationCoverage.Target(GenerationCoverage.Bounds.of(anchor.level().getWorldBorder()), new ArrayList<>()));
            target.areas().add(anchor.columns());
        }
        return targets;
    }

    void levelLoaded() {
        this.baseSnapshot = null;
        if (this.chunky != null) this.chunky.reset();
    }

    void close() {
        if (this.chunky != null) this.chunky.discard();
        this.active.values().forEach(Job::releaseTicket);
        this.reportTicketTimeouts();
    }

    private void reportTicketTimeouts() {
        if (this.ticketTimeouts == 0) return;
        Logger.warn("Voxy deferred " + this.ticketTimeouts + " timed-out chunk tickets. Last: " + this.lastTicketTimeout);
        this.ticketTimeouts = 0;
        this.lastTicketTimeout = null;
    }

    void unload(ServerLevel level) {
        this.baseSnapshot = null;
        if (this.chunky != null) this.chunky.unload(level);
        this.unloaded.add(level);
        this.savedHints.removeIf(key -> key.dimension().equals(level.dimension()));
        this.savedRescans.keySet().removeIf(area -> area.level() == level);
        this.active.values().stream().filter(job -> job.target.anchor().level() == level).forEach(Job::releaseTicket);
    }
}
