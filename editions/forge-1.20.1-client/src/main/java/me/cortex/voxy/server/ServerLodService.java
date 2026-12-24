package me.cortex.voxy.server;

import com.electronwill.nightconfig.core.CommentedConfig;
import it.unimi.dsi.fastutil.longs.LongSet;
import me.cortex.voxy.common.config.section.LodSectionStorage;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.network.DirectLodChannel;
import me.cortex.voxy.common.network.LodChannel;
import me.cortex.voxy.common.voxelization.VoxelizedSection;
import me.cortex.voxy.common.world.WorldEngine;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.ChunkStatus;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.level.ChunkDataEvent;
import net.minecraftforge.event.level.ChunkEvent;
import net.minecraftforge.event.level.LevelEvent;
import net.minecraftforge.event.entity.player.PlayerEvent;
import net.minecraftforge.event.server.ServerStartedEvent;
import net.minecraftforge.event.server.ServerStoppingEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.ModList;
import net.minecraftforge.fml.common.Mod;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

@Mod.EventBusSubscriber(modid = "voxy", bus = Mod.EventBusSubscriber.Bus.FORGE)
public final class ServerLodService implements AutoCloseable {
    private static final boolean REPORT_SECTION_CACHE = Boolean.getBoolean("voxy.reportSectionCache");
    record Dimension(WorldEngine world, LodSectionStorage storage, ServerColumnWriter writer, UUID streamWorld) {}

    private static volatile ServerLodService current;

    private final MinecraftServer server;
    private final Path root;
    private final ServerVoxyConfig config;
    final UUID worldId;
    private final Map<ResourceKey<Level>, Dimension> worlds = new ConcurrentHashMap<>();
    private final ConcurrentMap<ResourceKey<Level>, LocalLodTerrain.Reader> localTerrain = new ConcurrentHashMap<>();
    // Enough for four normal Overworld columns. Retained scratch is bounded to about 3.5 MiB.
    private final ArrayBlockingQueue<VoxelizedSection> voxelBuffers = new ArrayBlockingQueue<>(96);
    private final ThreadPoolExecutor worker;
    private final ThreadPoolExecutor premeshWorker;
    private final ThreadPoolExecutor premeshCompression;
    private final ServerLodGenerator generator;
    private final ServerLodEdits edits;
    private final ServerLodStreams streams;
    private FtbTeamBases teamBases;
    private CompletableFuture<Void> coverageReport;
    private long lastReport = System.nanoTime();

    private ServerLodService(MinecraftServer server) throws IOException {
        this.server = server;
        this.root = server.getWorldPath(LevelResource.ROOT);
        this.config = ServerVoxyConfig.instance();
        var path = Files.createDirectories(this.root.resolve("voxy-server")).resolve("world-id");
        if (Files.notExists(path)) Files.writeString(path, UUID.randomUUID().toString());
        this.worldId = UUID.fromString(Files.readString(path).trim());
        this.worker = newWorkerPool(this.config.chunkJobs(false), "Voxy server storage");
        int premeshJobs = this.config.get(ServerVoxyConfig.PREMESH_JOBS);
        this.premeshWorker = newWorkerPool(premeshJobs, "Voxy server premesh");
        this.premeshCompression = newWorkerPool(premeshJobs, "Voxy premesh compression");
        this.generator = new ServerLodGenerator(this, this.worker, this.premeshWorker);
        this.edits = new ServerLodEdits(this, this.worker);
        this.streams = new ServerLodStreams(this, this.worker);
    }

    private static ThreadPoolExecutor newWorkerPool(int jobs, String name) {
        return new ThreadPoolExecutor(jobs, jobs, 0, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), job -> {
            var thread = new Thread(job, name);
            thread.setDaemon(true);
            return thread;
        });
    }

    MinecraftServer server() {
        return this.server;
    }

    ServerVoxyConfig config() {
        return this.config;
    }

    ServerChunkSnapshot.Prepared voxelize(ServerChunkSnapshot snapshot, Dimension dimension) {
        return snapshot.voxelize(dimension.world().getMapper(), this.voxelBuffers);
    }

    Dimension dimension(ServerLevel level) {
        return this.dimension(level.dimension());
    }

    private record Cache(Path path, UUID streamWorld) {}

    private Cache cache(ResourceKey<Level> key) {
        var directory = DimensionType.getStorageFolder(key, this.root).resolve("voxy-server");
        var level = this.server.getLevel(key);
        var encoding = level == null ? null : PlanetCacheEncoding.of(level.getChunkSource().getGenerator());
        if (encoding == null) return new Cache(directory.resolve("lod.sqlite"), this.worldId);
        var streamWorld = UUID.nameUUIDFromBytes((this.worldId + "/" + key.location() + "/" + encoding)
                .getBytes(StandardCharsets.UTF_8));
        return new Cache(directory.resolve(encoding.toString()).resolve("lod.sqlite"), streamWorld);
    }

    private Dimension dimension(ResourceKey<Level> dimension) {
        return this.worlds.computeIfAbsent(dimension, key -> {
            var cache = this.cache(key);
            var path = cache.path();
            try {
                Files.createDirectories(path.getParent());
                var storage = new LodSectionStorage(path);
                try {
                    var world = new WorldEngine(storage);
                    var level = this.server.getLevel(key);
                    var owners = level == null ? null : PlanetSectionSamples.forGenerator(level.getChunkSource().getGenerator());
                    var padded = level == null ? null : PlanetSectionSamples.paddedSections(level.getChunkSource().getGenerator());
                    return new Dimension(world, storage, new ServerColumnWriter(world, storage, this.premeshCompression, owners, padded), cache.streamWorld());
                } catch (RuntimeException | Error ex) {
                    storage.close();
                    throw ex;
                }
            } catch (SQLException | ClassNotFoundException | IOException ex) {
                throw new IllegalStateException("Opening Voxy LOD storage for " + key.location(), ex);
            }
        });
    }

    static ServerLodService forServer(MinecraftServer server) {
        var service = current;
        return service != null && service.server == server ? service : null;
    }

    /** Called on the server thread by the portal owner after it authorizes the destination areas. */
    public static void setPortalViews(ServerPlayer player, Map<ResourceLocation, ? extends Collection<ChunkPos>> destinations) {
        var service = forServer(player.serverLevel().getServer());
        if (service != null) service.streams.setPortalViews(player, destinations);
    }

    /** One server-authorized background per player, independent of the player's Optics apertures. */
    public static void setBackgroundView(ServerPlayer player, ResourceLocation dimension, ChunkPos center) {
        var service = forServer(player.serverLevel().getServer());
        if (service != null) service.streams.setBackgroundView(player, dimension, center);
    }

    Set<ServerLodStreams.PortalArea> portalImportAreas() {
        return this.streams.portalImportAreas();
    }

    public static LocalLodTerrain openLocalTerrain(MinecraftServer server, ResourceKey<Level> key) {
        var service = forServer(server);
        if (service == null || server.isDedicatedServer()) return null;
        synchronized (service) {
            if (forServer(server) != service) return null;
            return service.openLocalTerrain(key);
        }
    }

    public static boolean hasLocalTerrain(MinecraftServer server, ResourceKey<Level> key) {
        var service = forServer(server);
        var terrain = service == null ? null : service.localTerrain.get(key);
        return terrain != null && terrain.active();
    }

    private LocalLodTerrain openLocalTerrain(ResourceKey<Level> key) {
        var current = this.localTerrain.get(key);
        var lease = current == null ? null : current.lease();
        if (lease != null) return lease;
        var dimension = this.dimension(key);
        try {
            var storage = LodSectionStorage.openReadOnly(this.cache(key).path());
            try {
                var reader = new LocalLodTerrain.Reader(key, storage, dimension.world().getMapper(), this.localTerrain, this.worker);
                var opened = reader.lease();
                this.localTerrain.put(key, reader);
                Logger.info("Reading Voxy LODs directly from the local save for " + key.location());
                return opened;
            } catch (RuntimeException | Error failure) {
                storage.close();
                throw failure;
            }
        } catch (SQLException failure) {
            Logger.warn("Could not open local Voxy LOD terrain for " + key.location(), failure);
            return null;
        }
    }

    public static void applyLocalConfig(MinecraftServer server, CommentedConfig config) {
        if (server.isDedicatedServer()) return;
        server.execute(() -> {
            var service = forServer(server);
            if (service != null) service.config.apply(config);
        });
    }

    public static CommentedConfig localConfig(MinecraftServer server) {
        var service = forServer(server);
        return service == null ? null : service.config.snapshot();
    }

    public static float clampLocalRadius(MinecraftServer server, float blocks) {
        var service = forServer(server);
        return service == null ? blocks : Math.min(blocks, service.config.get(ServerVoxyConfig.RADIUS) * 16f);
    }

    public static void blockChanged(ServerLevel level, BlockPos position) {
        var service = forServer(level.getServer());
        if (service != null && level.getServer().isSameThread()) {
            service.edits.blockChanged(level, new ChunkPos(position));
            var images = PlanetSectionSamples.paddedColumns(level.getChunkSource().getGenerator());
            if (images != null) images.accept(position, column ->
                    service.edits.foldedNeighborChanged(level, column, level.getServer().getTickCount()));
        }
    }

    static void chunksChanged(ServerLevel level, LongSet positions) {
        var server = level.getServer();
        server.execute(() -> {
            var service = forServer(server);
            if (service != null) service.edits.chunksChanged(level, positions);
        });
    }

    public static void lightChanged(ServerLevel level, long position) {
        var service = forServer(level.getServer());
        if (service != null) service.edits.lightChanged(level, position);
    }

    boolean pendingEdit(ServerLevel level, long position) {
        return this.edits.isPending(level, position);
    }

    void publish(ServerLevel level, long[] changed) {
        this.streams.publish(level, changed);
        this.publishLocal(level, changed);
    }

    void publishLocal(ServerLevel level, long[] changed) {
        var terrain = this.localTerrain.get(level.dimension());
        if (terrain != null && changed.length != 0) {
            terrain.queueRefresh(changed);
        }
    }

    @SubscribeEvent
    public static void onChunkLoad(ChunkEvent.Load event) {
        if (event.getLevel() instanceof ServerLevel level && event.getChunk() instanceof LevelChunk chunk) {
            chunkAvailable(level, chunk.getPos().toLong());
        }
    }

    @SubscribeEvent
    public static void onChunkSave(ChunkDataEvent.Save event) {
        if (event.getLevel() instanceof ServerLevel level && event.getChunk().getStatus() == ChunkStatus.FULL) {
            var server = level.getServer();
            var service = forServer(server);
            if (service == null || !server.isSameThread()) return;
            long position = event.getChunk().getPos().toLong();
            service.edits.chunkAvailable(level, position);
            service.generator.chunkSaved(level, position);
        }
    }

    private static void chunkAvailable(ServerLevel level, long position) {
        var server = level.getServer();
        var service = forServer(server);
        if (service != null && server.isSameThread()) service.edits.chunkAvailable(level, position);
    }

    @SubscribeEvent
    public static void onChunkUnload(ChunkEvent.Unload event) {
        if (event.getLevel() instanceof ServerLevel level && event.getChunk() instanceof LevelChunk chunk
                && level.getServer().isSameThread()) {
            var service = forServer(level.getServer());
            if (service != null) service.edits.unloading(level, chunk);
        }
    }

    @SubscribeEvent
    public static void onLevelLoad(LevelEvent.Load event) {
        if (event.getLevel() instanceof ServerLevel level) {
            var service = forServer(level.getServer());
            if (service != null) service.generator.levelLoaded();
        }
    }

    @SubscribeEvent
    public static void onLevelUnload(LevelEvent.Unload event) {
        if (event.getLevel() instanceof ServerLevel level) {
            var service = forServer(level.getServer());
            if (service != null) service.generator.unload(level);
        }
    }

    @SubscribeEvent
    public static void onStarted(ServerStartedEvent event) throws IOException {
        var server = event.getServer();
        var service = new ServerLodService(server);
        try {
            service.dimension(server.overworld());
            if (ModList.get().isLoaded("ftbchunks") && ModList.get().isLoaded("ftbteams")) {
                service.teamBases = new FtbTeamBases(server, service.root.resolve("voxy-server/team-bases.json"), service.worker);
            }
        } catch (RuntimeException | Error ex) {
            service.close();
            throw ex;
        }
        current = service;
        LodChannel.setServerHandler(service.streams::request);
        DirectLodChannel.setServerHandler(service.streams::directRequest);
        Logger.info("Opened Voxy server LOD storage for " + service.worldId);
    }

    @SubscribeEvent
    public static void onPlayerLogout(PlayerEvent.PlayerLoggedOutEvent event) {
        if (event.getEntity() instanceof ServerPlayer player) {
            var service = forServer(player.serverLevel().getServer());
            if (service != null && service.teamBases != null) service.teamBases.onLogout(player);
        }
    }

    Set<UUID> onlineGenerationTeams(List<ServerPlayer> players) {
        return this.teamBases == null || players.isEmpty() ? Set.of() : this.teamBases.teamsOf(players);
    }

    List<TeamBaseTracker.Base> teamBases() {
        return this.teamBases == null ? List.of() : this.teamBases.cleanBases();
    }

    @SubscribeEvent
    public static void onTick(TickEvent.ServerTickEvent event) {
        var service = forServer(event.getServer());
        if (service == null || event.phase != TickEvent.Phase.END) return;
        service.edits.tick(event.getServer().getTickCount());
        if (service.teamBases != null) service.teamBases.tick(System.nanoTime());
        boolean playersOnline = !service.generationPlayers().isEmpty();
        int jobs = service.config.chunkJobs(playersOnline);
        resizeWorkers(service.worker, jobs);
        int premeshJobs = service.config.get(ServerVoxyConfig.PREMESH_JOBS);
        resizeWorkers(service.premeshWorker, premeshJobs);
        resizeWorkers(service.premeshCompression, premeshJobs);
        // AuramCore wraps this call to yield the generation budget during landing chunk delivery.
        service.generator.tick(playersOnline, jobs);
        service.streams.tick();
        if (event.getServer().getTickCount() % 200 == 0) {
            for (var dimension : service.worlds.values()) dimension.world().trimIdleSectionCache();
        }
        long now = System.nanoTime();
        long elapsed = now - service.lastReport;
        if (elapsed >= TimeUnit.SECONDS.toNanos(60)) {
            service.reportProgress(elapsed);
            if (REPORT_SECTION_CACHE) {
                service.worlds.forEach((key, dimension) ->
                        Logger.info("Section cache server", key.location(), dimension.world().sectionCacheStats()));
                service.localTerrain.values().forEach(LocalLodTerrain.Reader::reportCache);
            }
            service.lastReport = now;
        }
    }

    private void reportProgress(long elapsed) {
        var progress = this.generator.report();
        if (!progress.enabled() || progress.dimensions().isEmpty()) {
            Logger.info(progress.format(elapsed, Map.of(), false));
        } else if (this.coverageReport != null && !this.coverageReport.isDone()) {
            Logger.info(progress.format(elapsed, Map.of(), true));
        } else {
            this.coverageReport = CompletableFuture.runAsync(
                    () -> Logger.info(progress.format(elapsed, this.readCoverage(progress), false)), this.worker);
        }
    }

    private Map<ResourceKey<Level>, GenerationCoverage.Count> readCoverage(DistantGenerationReport progress) {
        var counts = new HashMap<ResourceKey<Level>, GenerationCoverage.Count>();
        for (var dimension : progress.dimensions()) {
            var key = dimension.key();
            var target = dimension.target();
            if (target == null) continue;
            try {
                counts.put(key, GenerationCoverage.read(this.cache(key).path(), target.bounds(), target.areas()));
            } catch (SQLException | RuntimeException failure) {
                Logger.warn("Could not read Voxy generation coverage for " + key.location(), failure);
            }
        }
        return counts;
    }

    List<ServerPlayer> generationPlayers() {
        var players = this.server.getPlayerList().getPlayers();
        if (this.server.isDedicatedServer() || !this.config.get(ServerVoxyConfig.SINGLEPLAYER_IDLE_GENERATION)) {
            return players;
        }
        return players.stream().filter(player -> !this.server.isSingleplayerOwner(player.getGameProfile())).toList();
    }

    boolean hasPendingPlayerChunks() {
        boolean pending = false;
        for (var level : this.server.getAllLevels()) {
            var cache = level.getChunkSource();
            // Poll every dimension so completed requests don't accumulate behind the first busy world.
            pending |= ((PlayerChunkDemand) cache.chunkMap.getDistanceManager()).voxy$hasPendingPlayerChunks(cache);
        }
        return pending;
    }

    private static void resizeWorkers(ThreadPoolExecutor worker, int jobs) {
        int current = worker.getMaximumPoolSize();
        if (current == jobs) return;
        if (jobs > current) worker.setMaximumPoolSize(jobs);
        worker.setCorePoolSize(jobs);
        if (jobs < current) worker.setMaximumPoolSize(jobs);
    }

    @SubscribeEvent
    public static void onStopping(ServerStoppingEvent event) {
        var service = forServer(event.getServer());
        if (service == null) return;
        synchronized (service) {
            current = null;
        }
        LodChannel.setServerHandler((player, request) -> {});
        DirectLodChannel.setServerHandler((player, request) -> {});
        service.close();
    }

    @Override
    public void close() {
        if (this.teamBases != null) this.teamBases.close();
        this.generator.close();
        this.localTerrain.values().forEach(LocalLodTerrain.Reader::retire);
        this.edits.flush(this.server.getTickCount());
        this.worker.shutdown();
        this.premeshWorker.shutdown();
        try {
            boolean storageStopped = stopWorkers(this.worker);
            boolean premeshStopped = stopWorkers(this.premeshWorker);
            this.premeshCompression.shutdown();
            boolean compressionStopped = stopWorkers(this.premeshCompression);
            if (!storageStopped || !premeshStopped || !compressionStopped) {
                Logger.warn("Voxy storage or premesh workers are still shutting down");
                return;
            }
        } catch (InterruptedException ex) {
            this.worker.shutdownNow();
            this.premeshWorker.shutdownNow();
            this.premeshCompression.shutdown();
            Thread.currentThread().interrupt();
            return;
        }
        this.worlds.values().forEach(dimension -> dimension.world().free());
        this.worlds.clear();
    }

    private static boolean stopWorkers(ThreadPoolExecutor worker) throws InterruptedException {
        if (worker.awaitTermination(10, TimeUnit.SECONDS)) return true;
        worker.shutdownNow();
        return worker.awaitTermination(10, TimeUnit.SECONDS);
    }
}
