package me.cortex.voxy.server;

import com.mojang.datafixers.util.Either;
import me.cortex.voxy.commonImpl.mixin.minecraft.AccessorServerChunkCache;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkStatus;
import net.minecraft.world.level.chunk.ImposterProtoChunk;
import net.minecraft.world.level.chunk.LevelChunk;

import java.util.Comparator;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** Main-thread lease. Lowering the ticket removes only the Voxy request. */
final class ServerChunkTicket implements AutoCloseable {
    private static final TicketType<ChunkPos> TYPE = TicketType.create("voxy_lod",
            Comparator.comparingLong(ChunkPos::toLong));
    private static final int STATUS_POLL_INTERVAL = 20;

    static final class TimedOut extends IllegalStateException {
        TimedOut(ChunkPos position, String stage) {
            super(position + " stalled at " + stage);
        }
    }

    static final class Deadline {
        private static final int STALL_TICKS = 600;
        private static final int MAX_TICKS = 3_600;
        private static final long MAX_NANOS = TimeUnit.MINUTES.toNanos(5);
        private final int startedTick;
        private final long startedNanos;
        private int lastProgress;
        private int highestStatus = -1;

        Deadline(int tick, long nanos) {
            this.startedTick = tick;
            this.startedNanos = nanos;
            this.lastProgress = tick;
        }

        void progress(int tick, int status) {
            if (status > this.highestStatus) {
                this.highestStatus = status;
                this.lastProgress = tick;
            }
        }

        boolean expired(int tick, long nanos) {
            return tick - this.lastProgress >= STALL_TICKS || tick - this.startedTick >= MAX_TICKS
                    || nanos - this.startedNanos >= MAX_NANOS;
        }
    }

    private final ServerChunkCache cache;
    private final ChunkPos position;
    private final Deadline deadline;
    private int lastStatusPoll;
    private ChunkStatus observedStatus;
    private CompletableFuture<Either<ChunkAccess, ChunkHolder.ChunkLoadingFailure>> future;
    private boolean closed;

    ServerChunkTicket(ServerChunkCache cache, ChunkPos position, int now) {
        this.cache = cache;
        this.position = position;
        this.deadline = new Deadline(now, System.nanoTime());
        this.lastStatusPoll = now - STATUS_POLL_INTERVAL;
        this.cache.addRegionTicket(TYPE, position, 0, position);
    }

    LevelChunk poll(int now) {
        if (this.closed) throw new IllegalStateException("Polling a released Voxy chunk ticket");
        if (this.future == null) {
            // Ticket propagation can take a tick. The public accessor waits when called on this thread.
            var pending = ((AccessorServerChunkCache) this.cache).voxy$pollChunk(
                    this.position.x, this.position.z, ChunkStatus.FULL, false);
            if (pending == ChunkHolder.UNLOADED_CHUNK_FUTURE) return this.waiting(now);
            this.future = pending;
        }
        var result = this.future.getNow(null);
        if (result == null) return this.waiting(now);
        var chunk = result.left().orElseThrow(() ->
                new IllegalStateException("Voxy could not load " + this.position + ": " + result.right().orElseThrow()));
        var levelChunk = chunk instanceof ImposterProtoChunk wrapped ? wrapped.getWrapped() : (LevelChunk) chunk;
        return levelChunk.isLightCorrect() ? levelChunk : this.waiting(now);
    }

    private LevelChunk waiting(int now) {
        if (now - this.lastStatusPoll >= STATUS_POLL_INTERVAL) {
            this.lastStatusPoll = now;
            var holder = ((AccessorServerChunkCache) this.cache).voxy$visibleChunk(this.position.toLong());
            this.observedStatus = holder == null ? null : holder.getLastAvailableStatus();
            if (this.observedStatus != null) this.deadline.progress(now, this.observedStatus.getIndex());
        }
        if (this.deadline.expired(now, System.nanoTime())) {
            String stage = this.future == null ? "ticket propagation"
                    : this.future.isDone() ? "FULL, waiting for lighting"
                    : this.observedStatus == null ? "initial chunk load" : this.observedStatus.toString();
            throw new TimedOut(this.position, stage);
        }
        return null;
    }

    @Override
    public void close() {
        if (!this.closed) {
            this.closed = true;
            this.cache.removeRegionTicket(TYPE, this.position, 0, this.position);
        }
    }
}
