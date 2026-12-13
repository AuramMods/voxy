package me.cortex.voxy.server;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.commonImpl.mixin.minecraft.AccessorChunkMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.AABB;

import java.io.EOFException;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

/** Collects edits at column granularity and publishes them after their lighting has settled. */
final class ServerLodEdits {
    private static final int MAX_WRITES = 4;
    private static final int NEAR_RADIUS_CHUNKS = 8;
    private static final int NEAR_QUIET_TICKS = 5;
    private static final int NEAR_MAX_DELAY_TICKS = 20;
    private static final int DISTANT_QUIET_TICKS = 60;
    private static final int DISTANT_MAX_DELAY_TICKS = 200;
    private static final int DISTANT_WRITE_INTERVAL_TICKS = 4;
    private static final int RETRY_TICKS = 100;
    private static final int MAX_UNAVAILABLE_RETRY_TICKS = 1200;

    private record Column(ServerLevel level, long position) {}

    private record WriteResult(long[] changed, boolean unavailable) {
        private static final WriteResult SUPERSEDED = new WriteResult(null, false);
        private static final WriteResult UNAVAILABLE = new WriteResult(null, true);
    }

    static final class Pending {
        final AtomicBoolean relit = new AtomicBoolean();
        volatile long stamp;
        int firstAt;
        int lastAt;
        int retryAt;
        int unavailableDelay;
        boolean requireCachedColumn;
        boolean readingSaved;
        boolean waitingForFreshChunk;
        long writingStamp;
        CompletableFuture<WriteResult> write;

        Pending(int now) {
            this.firstAt = now;
            this.changed(now);
        }

        void changed(int now) {
            this.stamp++;
            this.lastAt = now;
        }

        boolean ready(int now, boolean near) {
            return this.canRetry(now) && (now - this.lastAt >= (near ? NEAR_QUIET_TICKS : DISTANT_QUIET_TICKS)
                    || now - this.firstAt >= (near ? NEAR_MAX_DELAY_TICKS : DISTANT_MAX_DELAY_TICKS));
        }

        boolean canRetry(int now) {
            return !this.waitingForFreshChunk && (this.retryAt == 0 || now - this.retryAt >= 0);
        }

        void deferUnavailable(int now) {
            if (this.writingStamp != this.stamp) return;
            this.unavailableDelay = Math.min(MAX_UNAVAILABLE_RETRY_TICKS,
                    Math.max(RETRY_TICKS, this.unavailableDelay * 2));
            this.retryAt = now + this.unavailableDelay;
        }

        void chunkAvailable() {
            // A load or save during a disk read can make that read obsolete.
            if (this.readingSaved || this.unavailableDelay != 0 || this.waitingForFreshChunk) this.stamp++;
            if (this.unavailableDelay != 0 || this.waitingForFreshChunk) {
                this.unavailableDelay = 0;
                this.retryAt = 0;
                this.waitingForFreshChunk = false;
            }
        }

        boolean deferTruncatedRead(Throwable failure) {
            if (!this.readingSaved) return false;
            // A newer load/save invalidates a failed read too.
            for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
                if (cause instanceof EOFException) {
                    if (this.writingStamp == this.stamp) this.waitingForFreshChunk = true;
                    return true;
                }
            }
            return false;
        }

        void retryAfterFailure(int now) {
            this.unavailableDelay = 0;
            this.retryAt = now + RETRY_TICKS;
        }
    }

    private final ServerLodService service;
    private final Executor worker;
    private final Map<Column, Pending> pending = new ConcurrentHashMap<>();
    private int inFlight;
    private int nextDistantWrite;

    ServerLodEdits(ServerLodService service, Executor worker) {
        this.service = service;
        this.worker = worker;
    }

    void blockChanged(ServerLevel level, ChunkPos position) {
        int now = level.getServer().getTickCount();
        for (int z = position.z - 1; z <= position.z + 1; z++) {
            for (int x = position.x - 1; x <= position.x + 1; x++) {
                if ((x != position.x || z != position.z) && level.getChunkSource().getChunkNow(x, z) == null) continue;
                this.markDirty(level, ChunkPos.asLong(x, z), now);
            }
        }
    }

    void chunksChanged(ServerLevel level, LongSet changed) {
        // Neighboring chunks can have lighting changes. Visit each unique candidate once.
        var affected = new LongOpenHashSet(changed.size());
        for (var it = changed.iterator(); it.hasNext();) {
            long position = it.nextLong();
            int centerX = ChunkPos.getX(position);
            int centerZ = ChunkPos.getZ(position);
            for (int z = centerZ - 1; z <= centerZ + 1; z++) {
                for (int x = centerX - 1; x <= centerX + 1; x++) {
                    affected.add(ChunkPos.asLong(x, z));
                }
            }
        }

        int now = level.getServer().getTickCount();
        var chunks = level.getChunkSource();
        for (var it = affected.iterator(); it.hasNext();) {
            long position = it.nextLong();
            if (changed.contains(position) || chunks.getChunkNow(ChunkPos.getX(position), ChunkPos.getZ(position)) != null) {
                this.markDirty(level, position, now);
            }
        }
    }

    void foldedNeighborChanged(ServerLevel level, long position, int now) {
        // A burst of block updates can invalidate the same remote column thousands of times in one tick.
        boolean unloaded = level.getChunkSource().getChunkNow(ChunkPos.getX(position), ChunkPos.getZ(position)) == null;
        this.markDirty(level, position, now, unloaded);
    }

    private void markDirty(ServerLevel level, long position, int now) {
        this.markDirty(level, position, now, false);
    }

    private void markDirty(ServerLevel level, long position, int now, boolean requireCachedColumn) {
        var column = new Column(level, position);
        var edit = this.pending.get(column);
        if (edit == null) {
            edit = new Pending(now);
            edit.requireCachedColumn = requireCachedColumn;
            this.pending.put(column, edit);
        } else {
            edit.requireCachedColumn &= requireCachedColumn;
            edit.changed(now);
        }
    }

    void lightChanged(ServerLevel level, long position) {
        var edit = this.pending.get(new Column(level, position));
        if (edit != null) edit.relit.set(true);
    }

    boolean isPending(ServerLevel level, long position) {
        return this.pending.containsKey(new Column(level, position));
    }

    void chunkAvailable(ServerLevel level, long position) {
        var edit = this.pending.get(new Column(level, position));
        if (edit != null) edit.chunkAvailable();
    }

    void tick(int now) {
        this.tick(now, false);
    }

    private void tick(int now, boolean flushing) {
        Map.Entry<Column, Pending> distant = null;
        LevelChunk distantChunk = null;
        for (var entry : this.pending.entrySet()) {
            var column = entry.getKey();
            var edit = entry.getValue();
            if (edit.relit.getAndSet(false)) edit.changed(now);
            if (edit.write != null) {
                if (!edit.write.isDone()) continue;
                this.inFlight--;
                try {
                    var result = edit.write.join();
                    if (result.unavailable()) edit.deferUnavailable(now);
                    var changed = result.changed();
                    if (changed != null) this.service.publish(column.level, changed);
                    if (changed != null && edit.writingStamp == edit.stamp) {
                        this.pending.remove(column, edit);
                        continue;
                    }
                } catch (RuntimeException failure) {
                    if (edit.deferTruncatedRead(failure)) {
                        if (edit.waitingForFreshChunk) {
                            Logger.warn("Voxy is retaining cached LODs for " + new ChunkPos(column.position) + " in "
                                    + column.level.dimension().location() + " until Minecraft reloads or saves the truncated chunk");
                        }
                    } else {
                        edit.retryAfterFailure(now);
                        Logger.warn("Voxy could not refresh an edited column at " + new ChunkPos(column.position)
                                + " in " + column.level.dimension().location() + ": " + failure);
                    }
                }
                edit.write = null;
                edit.readingSaved = false;
            }
            if (this.inFlight >= MAX_WRITES || !edit.canRetry(now) || (!flushing && !edit.ready(now, true))) continue;
            boolean near = flushing || isNearPlayer(column);
            // Keep one slot available for nearby edits and let them take precedence within this tick.
            if (!near && (now < this.nextDistantWrite || this.inFlight >= MAX_WRITES - 1
                    || !edit.ready(now, false) || (distant != null && edit.firstAt >= distant.getValue().firstAt))) continue;
            var position = new ChunkPos(column.position);
            var chunk = column.level.getChunkSource().getChunkNow(position.x, position.z);
            if (chunk != null && !chunk.isLightCorrect()) continue;
            if (near) {
                this.trySchedule(column, edit, chunk, now);
            } else {
                distant = entry;
                distantChunk = chunk;
            }
        }
        if (distant != null && this.inFlight < MAX_WRITES - 1
                && this.trySchedule(distant.getKey(), distant.getValue(), distantChunk, now)) {
            this.nextDistantWrite = now + DISTANT_WRITE_INTERVAL_TICKS;
        }
    }

    private static boolean isNearPlayer(Column column) {
        int x = ChunkPos.getX(column.position);
        int z = ChunkPos.getZ(column.position);
        var players = column.level.players();
        for (var player : players) {
            var center = player.chunkPosition();
            if (Math.abs(center.x - x) <= NEAR_RADIUS_CHUNKS && Math.abs(center.z - z) <= NEAR_RADIUS_CHUNKS) return true;
        }

        if (players.isEmpty()) return false;
        var foldedDistance = PlanetSectionSamples.streamDistance(column.level.getChunkSource().getGenerator());
        if (foldedDistance == null) return false;

        // Adjacent planet faces can be far apart in storage but share the player's visible terrain.
        var bounds = new AABB(x * 16.0, column.level.getMinBuildHeight(), z * 16.0,
                (x + 1) * 16.0, column.level.getMaxBuildHeight(), (z + 1) * 16.0);
        double range = NEAR_RADIUS_CHUNKS * 16.0;
        for (var player : players) {
            if (foldedDistance.applyAsDouble(player.position(), bounds) <= range * range) return true;
        }
        return false;
    }

    void flush(int now) {
        this.pending.values().forEach(edit -> edit.retryAt = 0);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!this.pending.isEmpty() && System.nanoTime() < deadline) {
            this.tick(now, true);
            var writes = this.pending.values().stream().map(edit -> edit.write)
                    .filter(java.util.Objects::nonNull).toArray(CompletableFuture[]::new);
            if (writes.length == 0) break;
            try {
                CompletableFuture.anyOf(writes).handle((value, failure) -> null)
                        .get(Math.max(1, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            } catch (TimeoutException timeout) {
                break;
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                break;
            } catch (java.util.concurrent.ExecutionException failure) {
                throw new IllegalStateException(failure.getCause());
            }
        }
        if (!this.pending.isEmpty()) Logger.warn("Voxy stopped with " + this.pending.size() + " pending LOD edits");
    }

    void unloading(ServerLevel level, LevelChunk chunk) {
        var column = new Column(level, chunk.getPos().toLong());
        var edit = this.pending.get(column);
        int now = level.getServer().getTickCount();
        if (edit == null || !chunk.isLightCorrect()) return;
        edit.chunkAvailable();
        if (edit.write != null || !edit.canRetry(now)) return;
        boolean near = isNearPlayer(column);
        // Prefer the final live snapshot when there is room in the regular write budget.
        if (near && this.inFlight < MAX_WRITES) this.trySchedule(column, edit, chunk, now);
        if (!near && this.inFlight < MAX_WRITES - 1 && now >= this.nextDistantWrite
                && this.trySchedule(column, edit, chunk, now)) {
            this.nextDistantWrite = now + DISTANT_WRITE_INTERVAL_TICKS;
        }
    }

    private boolean trySchedule(Column column, Pending edit, LevelChunk chunk, int now) {
        try {
            this.schedule(column, edit, chunk);
            edit.firstAt = now;
            edit.retryAt = 0;
            return true;
        } catch (RuntimeException failure) {
            edit.retryAfterFailure(now);
            Logger.warn("Voxy could not snapshot an edited column at " + new ChunkPos(column.position) + ": " + failure);
            return false;
        }
    }

    private void schedule(Column column, Pending edit, LevelChunk chunk) {
        var dimension = this.service.dimension(column.level);
        long stamp = edit.stamp;
        edit.writingStamp = stamp;
        edit.readingSaved = chunk == null;
        if (chunk != null) {
            var snapshot = ServerChunkSnapshot.fromLive(column.level, chunk);
            edit.unavailableDelay = 0;
            edit.write = this.writeSnapshot(dimension, edit, stamp, CompletableFuture.completedFuture(Optional.of(snapshot)));
        } else {
            var position = new ChunkPos(column.position);
            var map = (AccessorChunkMap) column.level.getChunkSource().chunkMap;
            var needed = edit.requireCachedColumn
                    ? CompletableFuture.supplyAsync(() -> dimension.storage().hasColumn(column.position), this.worker)
                    : CompletableFuture.completedFuture(true);
            edit.write = needed.thenCompose(refresh -> {
                if (!refresh) return CompletableFuture.completedFuture(new WriteResult(new long[0], false));
                var snapshot = map.voxy$readSavedChunk(position).thenApplyAsync(saved ->
                        saved.flatMap(tag -> ServerChunkSnapshot.fromSaved(column.level, position, tag)), this.worker);
                return this.writeSnapshot(dimension, edit, stamp, snapshot);
            });
        }
        this.inFlight++;
    }

    private CompletableFuture<WriteResult> writeSnapshot(ServerLodService.Dimension dimension, Pending edit, long stamp,
            CompletableFuture<Optional<ServerChunkSnapshot>> snapshot) {
        return snapshot.thenApplyAsync(data -> {
            if (edit.stamp != stamp || edit.relit.get()) return WriteResult.SUPERSEDED;
            if (data.isEmpty()) return WriteResult.UNAVAILABLE;
            try (var prepared = this.service.voxelize(data.orElseThrow(), dimension)) {
                var changed = dimension.writer().commit(prepared, false, () -> edit.stamp == stamp && !edit.relit.get());
                return changed == null ? WriteResult.SUPERSEDED : new WriteResult(changed, false);
            }
        }, this.worker);
    }
}
