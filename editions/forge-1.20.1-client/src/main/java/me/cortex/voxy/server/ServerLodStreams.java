package me.cortex.voxy.server;

import com.google.common.hash.Hashing;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.config.section.LodSectionStorage.TileVersion;
import me.cortex.voxy.common.config.section.LodSectionStorage.WireTile;
import me.cortex.voxy.common.network.DirectLodChannel;
import me.cortex.voxy.common.network.LodChannel;
import me.cortex.voxy.common.network.LodSectionCodec;
import me.cortex.voxy.common.network.RegistryLodPalette;
import me.cortex.voxy.common.world.WorldEngine;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.ToDoubleBiFunction;

final class ServerLodStreams {
    private static final int MAX_QUERY = LodChannel.MAX_OFFER;
    private static final int MAX_METADATA_LOOKUPS_PER_TICK = 12;
    private static final int MAX_PENDING_CHANGES = 512;
    private static final int MAX_DIRECT_SUBSCRIPTIONS = 32_768;
    private static final int SECTIONS_PER_GROUP = 4;
    private static final byte[] EMPTY_PAYLOAD = {};

    private record View(ChunkPos center, Vec3 position) {
        View(ServerPlayer player) {
            this(player.chunkPosition(), player.position());
        }
    }

    private static final class Stream {
        final ServerPlayer player;
        final ServerLevel level;
        final ServerLodService.Dimension dimension;
        final long scope;
        final int radius;
        final ToDoubleBiFunction<Vec3, AABB> foldedDistance;
        final Set<Long> offered = new HashSet<>();
        final Set<Long> changes = new LinkedHashSet<>();
        final Set<Long> visibleDemand = new LinkedHashSet<>();
        final Set<Long> visibleSubscriptions = new LinkedHashSet<>();
        final ArrayDeque<Long> requests = new ArrayDeque<>();
        final LodStreamBudget budget;
        volatile long directEpoch;
        long waitUntil;
        long batch;
        long nextDemand;
        boolean clientReady;
        long nextPass;
        View view;
        ChunkPos scanCenter;
        boolean reconcile = true;
        LodSectionCursor cursor;
        CompletableFuture<LodChannel.Offer> offer;
        long[] querying;
        long[] encoding;
        LodChannel.Offer sentOffer;
        CompletableFuture<ArrayDeque<LodChannel.Section>> sections;
        final ArrayDeque<LodChannel.Section> ready = new ArrayDeque<>();

        Stream(ServerPlayer player, ServerLodService.Dimension dimension, long scope, int radius, int rateKiB) {
            this.player = player;
            this.level = player.serverLevel();
            this.dimension = dimension;
            this.scope = scope;
            this.radius = radius;
            this.foldedDistance = PlanetSectionSamples.streamDistance(this.level.getChunkSource().getGenerator());
            this.budget = new LodStreamBudget(rateKiB, 4096);
        }
    }

    private final ServerLodService service;
    private final Executor worker;
    private final Map<UUID, Stream> streams = new HashMap<>();
    private final java.util.concurrent.atomic.AtomicInteger tasks = new java.util.concurrent.atomic.AtomicInteger();
    private long nextScope;
    private final LodStreamBudget budget;
    private final UUID session = UUID.randomUUID();

    ServerLodStreams(ServerLodService service, Executor worker) {
        this.service = service;
        this.worker = worker;
        this.budget = new LodStreamBudget(service.config().get(ServerVoxyConfig.SERVER_STREAM_RATE), 0);
    }

    void tick() {
        var config = this.service.config();
        this.budget.tick(config.get(ServerVoxyConfig.SERVER_STREAM_RATE));
        int playerRate = config.get(ServerVoxyConfig.PLAYER_STREAM_RATE);
        int lookups = 0;
        long now = System.nanoTime();
        var online = new HashSet<UUID>();
        var ready = new ArrayList<Stream>();
        for (var player : this.service.server().getPlayerList().getPlayers()) {
            if (player.connection.connection.isMemoryConnection() || !LodChannel.available(player)) continue;
            online.add(player.getUUID());
            int radius = config.get(ServerVoxyConfig.RADIUS);
            var stream = this.streams.get(player.getUUID());
            if (stream == null || stream.player != player || stream.level != player.serverLevel() || stream.radius != radius) {
                if (stream != null) stream.directEpoch++;
                var dimension = this.service.dimension(player.serverLevel());
                stream = new Stream(player, dimension, ++this.nextScope, radius, playerRate);
                this.streams.put(player.getUUID(), stream);
                LodChannel.send(player, new LodChannel.Scope(dimension.streamWorld(), this.session,
                        stream.level.dimension().location(), stream.scope, radius));
            }
            stream.budget.tick(playerRate);
            if (stream.clientReady) ready.add(stream);
        }
        ready.sort(Comparator.comparingInt(stream ->
                stream.directEpoch != 0 && !stream.visibleDemand.isEmpty() ? 0 : stream.directEpoch != 0 ? 1 : 2));
        for (var stream : ready) {
            boolean mayQuery = lookups < MAX_METADATA_LOOKUPS_PER_TICK && this.tasks.get() < 32;
            if (this.sendNext(stream.player, stream, now, mayQuery)) lookups++;
        }
        var streams = this.streams.entrySet().iterator();
        while (streams.hasNext()) {
            var entry = streams.next();
            if (online.contains(entry.getKey())) continue;
            entry.getValue().directEpoch++;
            streams.remove();
        }
    }

    void publish(ServerLevel level, long[] changed) {
        for (var stream : this.streams.values()) {
            if (level != stream.level || stream.view == null) continue;
            for (long key : changed) {
                if (stream.changes.size() >= MAX_PENDING_CHANGES) break;
                if (watches(stream, key, stream.view)) stream.changes.add(key);
            }
        }
    }

    private boolean sendNext(ServerPlayer player, Stream stream, long now, boolean mayQuery) {
        var view = new View(player);
        var center = view.center();
        stream.view = view;
        int step = Math.max(1, Math.min(8, stream.radius / 4));
        long epoch = stream.directEpoch;
        if (epoch == 0 && (stream.scanCenter == null || Math.abs(stream.scanCenter.x - center.x) >= step
                || Math.abs(stream.scanCenter.z - center.z) >= step || stream.cursor == null && now >= stream.nextPass)) {
            stream.scanCenter = center;
            stream.cursor = new LodSectionCursor(center, stream.radius,
                    stream.level.getMinBuildHeight(), stream.level.getMaxBuildHeight());
        }

        if (stream.sections != null && stream.sections.isDone()) {
            var completed = completed(stream.sections);
            if (completed != null) {
                stream.ready.addAll(completed);
            } else if (epoch != 0) {
                for (long key : stream.encoding) stream.ready.add(unavailable(stream, key));
            }
            stream.sections = null;
            stream.encoding = null;
        }
        while (!stream.ready.isEmpty()) {
            var ready = stream.ready.peekFirst();
            boolean inRange = inRange(stream, ready.key(), view, stream.radius);
            if (epoch == 0 && !inRange) {
                stream.ready.removeFirst();
                continue;
            }
            if (!inRange && ready.version() != null) ready = unavailable(stream, ready.key());
            int bytes = ready.data().length + LodStreamBudget.SECTION_OVERHEAD_BYTES
                    + (epoch != 0 ? LodStreamBudget.DIRECT_EPOCH_BYTES : 0);
            if (!stream.budget.canSend(bytes) || !this.budget.canSend(bytes)) break;
            if (epoch == 0) LodChannel.send(player, ready);
            else DirectLodChannel.send(player, new DirectLodChannel.Tile(epoch, ready));
            stream.budget.sent(bytes);
            this.budget.sent(bytes);
            stream.ready.removeFirst();
        }
        if (stream.sections == null && stream.ready.isEmpty() && !stream.requests.isEmpty() && mayQuery) {
            long[] keys = new long[SECTIONS_PER_GROUP];
            int count = 0;
            while (count < keys.length && !stream.requests.isEmpty()) {
                long key = stream.requests.removeFirst();
                if (epoch != 0 || inRange(stream, key, view, stream.radius)) keys[count++] = key;
            }
            int total = count;
            if (total > 0) {
                if (epoch != 0) stream.encoding = Arrays.copyOf(keys, total);
                stream.sections = this.submit(() -> encodeSections(stream, keys, total, epoch, view));
                return true;
            }
        }
        if (!stream.requests.isEmpty() || !stream.ready.isEmpty() || stream.sections != null) return false;
        if (!stream.offered.isEmpty()) {
            if (now >= stream.waitUntil) this.sendOffer(player, stream, stream.sentOffer, now);
            return false;
        }

        if (stream.offer != null && stream.offer.isDone()) {
            var offer = completed(stream.offer);
            if (offer == null && epoch != 0) {
                offer = new LodChannel.Offer(stream.scope, stream.batch, stream.querying, new TileVersion[stream.querying.length]);
            }
            if (offer != null && offer.keys().length != 0) {
                if (!this.sendOffer(player, stream, offer, now)) return false;
                for (int i = 0; i < offer.keys().length; i++) {
                    if (offer.versions()[i] != null) stream.offered.add(offer.keys()[i]);
                }
                if (!stream.offered.isEmpty()) stream.sentOffer = offer;
                stream.offer = null;
                stream.querying = null;
                return false;
            }
            stream.offer = null;
            stream.querying = null;
        }

        if (stream.offer == null && mayQuery && (stream.cursor != null || !stream.changes.isEmpty()
                || !stream.visibleDemand.isEmpty())) {
            long[] keys = new long[MAX_QUERY];
            int count = 0;
            var visible = stream.visibleDemand.iterator();
            while (count < keys.length && visible.hasNext()) {
                long key = visible.next();
                visible.remove();
                if (epoch != 0 || inRange(stream, key, view, stream.radius)) keys[count++] = key;
            }
            var changes = stream.changes.iterator();
            int liveLimit = epoch != 0 && count > 0 ? count
                    : stream.cursor == null ? keys.length : keys.length / 4;
            while (count < liveLimit && changes.hasNext()) {
                long key = changes.next();
                changes.remove();
                if (watches(stream, key, view)) keys[count++] = key;
            }
            int firstScanKey = count;
            while (count < keys.length && stream.cursor != null && stream.cursor.hasNext()) {
                long key = stream.cursor.next();
                if (inDetailRange(stream, key, view)) {
                    keys[count++] = key;
                }
            }
            boolean reconcile = stream.reconcile;
            if (stream.cursor != null && !stream.cursor.hasNext()) {
                stream.cursor = null;
                stream.reconcile = false;
                stream.nextPass = now + 5_000_000_000L;
            }
            int total = count;
            if (total > 0) {
                if (total - firstScanKey > 1) {
                    LodSectionCursor.preferVisible(keys, firstScanKey, total, center, player.getLookAngle());
                }
                long batch = ++stream.batch;
                if (epoch != 0) stream.querying = Arrays.copyOf(keys, total);
                stream.offer = this.submit(() -> offer(stream, keys, total, reconcile, batch, epoch, view));
                return true;
            }
        }
        return false;
    }

    private boolean sendOffer(ServerPlayer player, Stream stream, LodChannel.Offer offer, long now) {
        int bytes = offer.keys().length * 26 + 16
                + (stream.directEpoch != 0 ? LodStreamBudget.DIRECT_EPOCH_BYTES : 0);
        if (!stream.budget.canSend(bytes) || !this.budget.canSend(bytes)) return false;
        stream.waitUntil = now + 3_000_000_000L;
        if (stream.directEpoch == 0) LodChannel.send(player, offer);
        else DirectLodChannel.send(player, new DirectLodChannel.Offer(stream.directEpoch, offer));
        stream.budget.sent(bytes);
        this.budget.sent(bytes);
        return true;
    }

    private static boolean watches(Stream stream, long key, View view) {
        return stream.directEpoch == 0 && inDetailRange(stream, key, view)
                || stream.visibleSubscriptions.contains(key) && inRange(stream, key, view, stream.radius);
    }

    void request(ServerPlayer player, LodChannel.Request request) {
        var stream = this.streams.get(player.getUUID());
        if (stream == null || stream.player != player || stream.scope != request.scope()
                || stream.level != player.serverLevel() || stream.directEpoch != 0) return;
        if (request.batch() == LodChannel.VIEW_READY || request.batch() == LodChannel.VIEW_CHANGED) {
            long now = System.nanoTime();
            if (stream.clientReady && (request.batch() == LodChannel.VIEW_READY || now < stream.nextDemand)) return;
            stream.clientReady = true;
            stream.nextDemand = now + 150_000_000L;
            var wanted = new HashSet<Long>();
            var view = new View(player);
            for (long key : request.keys()) {
                if (inRange(stream, key, view, stream.radius)) {
                    wanted.add(key);
                    if (!stream.visibleSubscriptions.contains(key)) stream.visibleDemand.add(key);
                }
            }
            stream.visibleDemand.retainAll(wanted);
            stream.visibleSubscriptions.clear();
            stream.visibleSubscriptions.addAll(wanted);
            return;
        }
        requestPayloads(player, stream, request);
    }

    void directRequest(ServerPlayer player, DirectLodChannel.Demand message) {
        var request = message.request();
        var stream = this.streams.get(player.getUUID());
        long epoch = message.epoch();
        if (stream == null || stream.player != player || stream.scope != request.scope()
                || stream.level != player.serverLevel() || epoch <= 0 || epoch < stream.directEpoch) return;
        if (request.batch() != DirectLodChannel.DEMAND) {
            if (epoch == stream.directEpoch) requestPayloads(player, stream, request);
            return;
        }
        if (epoch > stream.directEpoch) {
            if (stream.directEpoch == 0) {
                stream.budget.useDirectFrames();
                this.budget.useDirectFrames();
            }
            stream.directEpoch = epoch;
            stream.cursor = null;
            stream.offer = null;
            stream.querying = null;
            stream.encoding = null;
            stream.sentOffer = null;
            stream.offered.clear();
            stream.requests.clear();
            stream.ready.clear();
            stream.sections = null;
            stream.visibleDemand.clear();
            stream.changes.clear();
        }
        stream.clientReady = true;
        var view = new View(player);
        for (long key : request.keys()) {
            if (stream.visibleDemand.size() >= MAX_QUERY * 2) break;
            stream.visibleDemand.add(key);
            if (!validDirectKey(stream, key, view)) continue;
            stream.visibleSubscriptions.remove(key);
            stream.visibleSubscriptions.add(key);
        }
        var subscribed = stream.visibleSubscriptions.iterator();
        while (stream.visibleSubscriptions.size() > MAX_DIRECT_SUBSCRIPTIONS && subscribed.hasNext()) {
            subscribed.next();
            subscribed.remove();
        }
    }

    private static boolean inDetailRange(Stream stream, long key, View view) {
        if (stream.foldedDistance == null) return LodSectionCursor.inRange(key, view.center(), stream.radius);
        return inRange(stream, key, view, LodSectionCursor.detailRadius(WorldEngine.getLevel(key), stream.radius));
    }

    private static boolean inRange(Stream stream, long key, View view, int radius) {
        if (stream.foldedDistance == null) return LodSectionCursor.inWorldRange(key, view.center(), radius);
        if (!LodSectionCursor.validKey(key)) return false;
        int size = 32 << WorldEngine.getLevel(key);
        double x = (double) WorldEngine.getX(key) * size;
        double z = (double) WorldEngine.getZ(key) * size;
        int y = WorldEngine.getY(key) * size;
        int minY = Math.max(y, stream.level.getMinBuildHeight());
        int maxY = Math.min(y + size, stream.level.getMaxBuildHeight());
        if (minY >= maxY) return false;
        double range = radius * 16.0;
        return stream.foldedDistance.applyAsDouble(view.position(), new AABB(x, minY, z, x + size, maxY, z + size)) <= range * range;
    }

    private static boolean validDirectKey(Stream stream, long key, View view) {
        if (!inRange(stream, key, view, stream.radius)) return false;
        int size = 32 << WorldEngine.getLevel(key);
        int minY = WorldEngine.getY(key) * size;
        return minY < stream.level.getMaxBuildHeight() && minY + size > stream.level.getMinBuildHeight();
    }

    private static void requestPayloads(ServerPlayer player, Stream stream, LodChannel.Request request) {
        if (stream.batch != request.batch()) return;
        var view = new View(player);
        for (long key : request.keys()) {
            if (stream.offered.remove(key) && (stream.directEpoch != 0
                    || inRange(stream, key, view, stream.radius))) {
                stream.requests.addLast(key);
            }
        }
        stream.offered.clear();
        stream.sentOffer = null;
    }

    private static LodChannel.Offer offer(Stream stream, long[] keys, int total, boolean reconcile, long batch,
                                          long epoch, View view) {
        long[] offered = new long[total];
        var versions = new TileVersion[total];
        int count = 0;
        for (int i = 0; i < total; i++) {
            if (stream.directEpoch != epoch) return null;
            long key = keys[i];
            TileVersion version = null;
            if (epoch == 0 || validDirectKey(stream, key, view)) {
                version = stream.dimension.storage().wireVersion(key);
                if (version == null) {
                    var tile = encodeTile(stream, key);
                    if (tile == null && epoch == 0 && (!reconcile || stream.dimension.storage().revision(key) != 0)) continue;
                    if (tile != null) version = tile.version();
                }
            }
            offered[count] = keys[i];
            versions[count++] = version;
        }
        return new LodChannel.Offer(stream.scope, batch, Arrays.copyOf(offered, count), Arrays.copyOf(versions, count));
    }

    private static ArrayDeque<LodChannel.Section> encodeSections(Stream stream, long[] keys, int count, long epoch,
                                                             View view) {
        var sections = new ArrayDeque<LodChannel.Section>(count);
        for (int index = 0; index < count; index++) {
            if (stream.directEpoch != epoch) break;
            long key = keys[index];
            WireTile tile = null;
            if (epoch == 0 || validDirectKey(stream, key, view)) {
                tile = stream.dimension.storage().wireTile(key);
                if (tile == null) tile = encodeTile(stream, key);
            }
            if (tile != null) sections.add(new LodChannel.Section(stream.scope, key, tile.version(), tile.data()));
            else if (epoch != 0) sections.add(unavailable(stream, key));
        }
        return sections;
    }

    private static LodChannel.Section unavailable(Stream stream, long key) {
        return new LodChannel.Section(stream.scope, key, null, EMPTY_PAYLOAD);
    }

    private static WireTile encodeTile(Stream stream, long key) {
        var stored = stream.dimension.storage().read(key);
        if (stored == null) return null;
        var palette = new RegistryLodPalette(stream.dimension.world().getMapper(), stream.level.registryAccess());
        try {
            var data = LodSectionCodec.encode(stored.section(), palette);
            var tile = new WireTile(new TileVersion(stored.number(), Hashing.sha256().hashBytes(data).asLong()), data);
            return stream.dimension.storage().cacheWireTile(key, tile) ? tile : null;
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    private <T> CompletableFuture<T> submit(java.util.function.Supplier<T> operation) {
        this.tasks.incrementAndGet();
        return CompletableFuture.supplyAsync(operation, this.worker)
                .whenComplete((value, error) -> this.tasks.decrementAndGet());
    }

    private static <T> T completed(CompletableFuture<T> future) {
        try {
            return future.join();
        } catch (RuntimeException ex) {
            Logger.warn("Voxy LOD stream job failed: " + ex);
            return null;
        }
    }
}
