package me.cortex.voxy.server;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import me.cortex.voxy.common.config.section.LodSectionStorage;
import me.cortex.voxy.common.world.LodSectionSnapshot;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.WorldSection;
import me.cortex.voxy.common.world.WorldUpdater;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadPoolExecutor;
import me.cortex.voxy.common.voxelization.VoxelizedSection;
import java.util.function.BiConsumer;
import java.util.function.LongConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.LongFunction;
import java.util.function.LongUnaryOperator;
import net.minecraft.core.SectionPos;

/** Serializes dimension writes and coalesces section snapshots shared by ready premesh columns. */
final class ServerColumnWriter {
    private static final int MAX_BATCH_COLUMNS = 8;

    private record Write(ServerChunkSnapshot.Prepared chunk, boolean missingOnly, BooleanSupplier stillCurrent) {}
    private record Queued(Write write, CompletableFuture<long[]> completion) {}

    private final WorldEngine world;
    private final LodSectionStorage storage;
    private final ThreadPoolExecutor compression;
    private final ArrayDeque<Queued> pending = new ArrayDeque<>();
    private boolean draining;
    private final LongFunction<LongUnaryOperator> sectionOwners;
    private final BiConsumer<Long, LongConsumer> paddedSections;
    private final VoxelizedSection paddedScratch;

    ServerColumnWriter(WorldEngine world, LodSectionStorage storage, ThreadPoolExecutor compression) {
        this(world, storage, compression, null, null);
    }

    ServerColumnWriter(WorldEngine world, LodSectionStorage storage, ThreadPoolExecutor compression,
                       LongFunction<LongUnaryOperator> sectionOwners, BiConsumer<Long, LongConsumer> paddedSections) {
        this.paddedSections = paddedSections;
        this.paddedScratch = paddedSections == null ? null : VoxelizedSection.createEmpty();
        this.sectionOwners = sectionOwners;
        this.world = world;
        this.storage = storage;
        this.compression = compression;
    }

    long[] commit(ServerChunkSnapshot.Prepared chunk, boolean missingOnly, BooleanSupplier stillCurrent) {
        var changed = this.commitBatch(List.of(new Write(chunk, missingOnly, stillCurrent)), false);
        return changed == null ? null : changed[0];
    }

    /** Takes ownership of the prepared buffers; the first ready producer drains without waiting for a full batch. */
    void premesh(ServerChunkSnapshot.Prepared chunk, BooleanSupplier stillCurrent, CompletableFuture<long[]> completion) {
        synchronized (this.pending) {
            this.pending.addLast(new Queued(new Write(chunk, true, stillCurrent), completion));
            if (this.draining) return;
            this.draining = true;
        }
        this.drain();
    }

    private void drain() {
        while (true) {
            var batch = new ArrayList<Queued>(MAX_BATCH_COLUMNS);
            synchronized (this.pending) {
                if (this.pending.isEmpty()) {
                    this.draining = false;
                    return;
                }
                while (batch.size() < MAX_BATCH_COLUMNS && !this.pending.isEmpty()) {
                    batch.add(this.pending.removeFirst());
                }
            }

            try {
                var changed = this.commitBatch(batch.stream().map(Queued::write).toList(), true);
                for (int index = 0; index < batch.size(); index++) {
                    var queued = batch.get(index);
                    if (changed != null) finish(queued, changed[index]);
                    else retryIndividually(queued);
                }
            } catch (RuntimeException | Error failure) {
                for (var queued : batch) {
                    queued.write().chunk().close();
                    queued.completion().completeExceptionally(failure);
                }
            }
        }
    }

    private void retryIndividually(Queued queued) {
        var write = queued.write();
        try {
            var changed = this.commitBatch(List.of(write), true);
            finish(queued, changed == null ? null : changed[0]);
        } catch (RuntimeException | Error failure) {
            write.chunk().close();
            queued.completion().completeExceptionally(failure);
        }
    }

    private static void finish(Queued queued, long[] changed) {
        queued.write().chunk().close();
        queued.completion().complete(changed);
    }

    /** Returns null for an invalidated batch, or null entries for columns skipped before mutation. */
    private synchronized long[][] commitBatch(List<Write> writes, boolean premesh) {
        var changed = new Long2ObjectOpenHashMap<WorldSection>();
        var changedForColumn = new long[writes.size()][];
        var columns = new LongArrayList(writes.size());
        boolean committed = false;
        try {
            for (int index = 0; index < writes.size(); index++) {
                var write = writes.get(index);
                long column = write.chunk().position().toLong();
                if (!write.stillCurrent().getAsBoolean() || (write.missingOnly() && this.storage.hasColumn(column))) continue;
                var keys = new LongOpenHashSet();
                this.world.setDirtyCallback((section, flags, neighbors) -> {
                    keys.add(section.key);
                    if (changed.putIfAbsent(section.key, section) == null) section.acquire();
                });
                if (this.sectionOwners == null) {
                    for (var section : write.chunk().sections()) WorldUpdater.insertUpdate(this.world, section);
                } else {
                    this.writeFoldedColumn(write.chunk());
                }
                changedForColumn[index] = keys.toLongArray();
                columns.add(column);
            }
            if (columns.isEmpty()) return changedForColumn;
            var snapshots = changed.values().stream().map(LodSectionSnapshot::capture).toList();
            BooleanSupplier stillCurrent = () -> {
                for (int index = 0; index < writes.size(); index++) {
                    if (changedForColumn[index] != null && !writes.get(index).stillCurrent().getAsBoolean()) return false;
                }
                return true;
            };
            committed = premesh
                    ? this.storage.commitPremeshedColumns(columns.toLongArray(), snapshots, stillCurrent, this.compression)
                    : this.storage.commitColumns(columns.toLongArray(), snapshots, stillCurrent);
            return committed ? changedForColumn : null;
        } finally {
            this.world.setDirtyCallback(null);
            for (var section : changed.values()) {
                section.setNotDirty();
                section.release(committed ? 0 : WorldSection.RELEASE_HINT_DONT_CACHE);
            }
        }
    }

    private void writeFoldedColumn(ServerChunkSnapshot.Prepared chunk) {
        try (var samples = new PlanetSectionSamples.Samples(this.world, chunk)) {
            var dependents = new LongOpenHashSet();
            for (var section : chunk.sections()) {
                long key = SectionPos.asLong(section.x, section.y, section.z);
                PlanetSectionSamples.fill(samples, section, this.sectionOwners.apply(key));
                WorldUpdater.insertUpdate(this.world, section);
                if (this.paddedSections != null) this.paddedSections.accept(key, dependents::add);
            }
            // All heights of the source column are now available to the same cache transaction.
            for (var it = dependents.iterator(); it.hasNext();) {
                long target = it.nextLong();
                if (SectionPos.x(target) == chunk.position().x && SectionPos.z(target) == chunk.position().z) continue;
                PlanetSectionSamples.refresh(samples, target, this.sectionOwners.apply(target), this.paddedScratch);
            }
        }
    }
}
