package me.cortex.voxy.server;

import me.cortex.voxy.common.Logger;
import me.cortex.voxy.commonImpl.ChunkyTaskBudget;
import me.cortex.voxy.commonImpl.ChunkyTaskHooks;
import me.cortex.voxy.commonImpl.mixin.chunky.AccessorTaskLoader;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import org.popcraft.chunky.Chunky;
import org.popcraft.chunky.ChunkyProvider;
import org.popcraft.chunky.GenerationTask;
import org.popcraft.chunky.Selection;
import org.popcraft.chunky.iterator.PatternType;
import org.popcraft.chunky.shape.ShapeType;
import org.popcraft.chunky.util.Parameter;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;

/** Owns Chunky tasks for this server. All scheduling happens on the server tick thread. */
final class ChunkyIdleGeneration {
    private static final boolean TRACE = Boolean.getBoolean("voxy.traceServerLodJobs");

    enum Status { OWNED, COMPLETE, NATIVE, WAITING }

    private record Checkpoint(long count, long elapsed) {}
    record Target(ServerLevel level, int x, int z, int radius, int innerRadius, GenerationCoverage.Bounds bounds) {
        ResourceKey<Level> dimension() {
            return this.level.dimension();
        }

        boolean contains(long position) {
            int x = ChunkPos.getX(position);
            int z = ChunkPos.getZ(position);
            if (x < this.bounds.minX() || x > this.bounds.maxX() || z < this.bounds.minZ() || z > this.bounds.maxZ()) {
                return false;
            }
            long dx = (long) x - (this.x >> 4);
            long dz = (long) z - (this.z >> 4);
            return this.innerRadius == 0 || dx * dx + dz * dz > (long) this.innerRadius * this.innerRadius;
        }
    }

    private static final class CompletedChunks {
        final ArrayBlockingQueue<Long> positions = new ArrayBlockingQueue<>(512);
        final AtomicInteger count = new AtomicInteger();

        void add(long position) {
            this.count.incrementAndGet();
            // The final scan covers saved columns and work that outruns this bounded handoff.
            this.positions.offer(position);
        }
    }

    private static final class Run {
        final GenerationTask task;
        final ChunkyTaskBudget budget;
        volatile boolean returned;
        boolean failed;
        long elapsed;

        Run(GenerationTask task, int limit) {
            this.task = task;
            this.budget = new ChunkyTaskBudget(limit);
        }

        void run() {
            try {
                this.task.run();
            } catch (RuntimeException failure) {
                this.failed = true;
                Logger.warn("Chunky generation failed", failure);
            } finally {
                var active = this.task.getChunky().getGenerationTasks();
                active.remove(this.task.getSelection().world().getName(), this.task);
                this.elapsed = this.task.getTotalTime();
                this.returned = true;
            }
        }

        boolean complete() {
            return this.returned && this.task.getCount() >= this.task.getChunkIterator().total();
        }
    }

    private final Chunky chunky = ChunkyProvider.get();
    private final Map<Target, Checkpoint> checkpoints = new HashMap<>();
    private final Map<Target, Status> finished = new HashMap<>();
    private CompletedChunks completedChunks;
    private Target target;
    private Run run;
    private boolean paused;
    private boolean resetting;
    private boolean resetFailed;

    ChunkyIdleGeneration() {
        this.reset();
    }

    void reset() {
        this.resetting = true;
        this.resetFailed = false;
        this.chunky.getGenerationTasks().values().forEach(task -> task.stop(true));
        this.discard();
        this.finishReset();
    }

    private void finishReset() {
        if (!this.resetting || !this.chunky.getGenerationTasks().isEmpty()) return;
        this.resetting = false;
        var loader = (AccessorTaskLoader) this.chunky.getTaskLoader();
        loader.voxy$getSavedTasks().clear();
        // Match the task loader's file format, including saved jobs for dimensions absent from this server.
        try (var files = Files.walk(loader.voxy$getSavePath())) {
            for (Path file : files.filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().endsWith(".properties")).toList()) {
                Files.deleteIfExists(file);
            }
        } catch (IOException failure) {
            this.resetFailed = true;
            Logger.warn("Could not clear saved Chunky jobs; using native Voxy distant generation", failure);
        }
    }

    void tick(boolean enabled, boolean playersOnline, BiConsumer<ResourceKey<Level>, Integer> report) {
        this.finishReset();
        if (this.completedChunks != null) {
            int completed = this.completedChunks.count.getAndSet(0);
            if (completed != 0) report.accept(this.target.dimension(), completed);
        }

        if (!enabled) {
            this.discard();
        } else if (playersOnline) {
            this.pause();
        }
    }

    void pause() {
        if (this.run == null || this.paused || this.run.complete()) return;
        this.paused = true;
        this.run.task.stop(false);
    }

    void pauseUnless(Target next) {
        if (!next.equals(this.target)) this.pause();
    }

    GenerationCoverage.Count progress(Target requested) {
        if (!requested.equals(this.target) || this.run == null) return null;
        long total = this.run.task.getChunkIterator().total();
        return total <= 0 ? null : new GenerationCoverage.Count(Math.min(this.run.task.getCount(), total), total, false);
    }

    Status generate(Target next, int limit) {
        if (this.resetting) return Status.WAITING;
        if (this.resetFailed) return Status.NATIVE;
        if (!next.equals(this.target)) {
            // Wait for the old task to save and leave Chunky's active map before starting another one.
            if (this.run != null) {
                this.pause();
                if (!this.run.returned) return Status.WAITING;
                this.rememberProgress();
            }
            this.clearActive();
            this.target = next;
            this.completedChunks = new CompletedChunks();
        }
        var result = this.finished.get(next);
        if (result != null) return result;
        if (this.run != null) {
            if (this.run.complete()) {
                this.rememberProgress();
                this.clearActive();
                return Status.COMPLETE;
            }
            if (!this.run.returned) {
                this.run.budget.setLimit(limit);
                return Status.OWNED;
            }
            if (!this.paused || this.run.failed) {
                // The iterator can finish submitting requests before its last world futures finish.
                if (!this.run.failed && !this.run.task.getChunkIterator().hasNext()
                        && this.run.task.getChunkIterator().total() > 0) return Status.OWNED;
                Logger.warn("Chunky stopped before completing " + next.dimension().location()
                        + "; using native Voxy distant generation for this area");
                this.finished.put(next, Status.NATIVE);
                this.checkpoints.remove(next);
                this.clearActive();
                return Status.NATIVE;
            }
            this.rememberProgress();
            this.run = null;
        }
        if (limit == 0 || !this.chunky.getGenerationTasks().isEmpty()) return Status.WAITING;
        var id = next.dimension().location().toString();
        var world = this.chunky.getServer().getWorld(id).orElse(null);
        if (world == null) return Status.NATIVE;

        double radius = next.radius() * 16.0;
        var selection = Selection.builder(this.chunky, world)
                .center(next.x(), next.z())
                .shape(ShapeType.CIRCLE)
                .radius(radius)
                .pattern(Parameter.of(PatternType.CONCENTRIC))
                .build();
        var previous = this.checkpoints.get(next);
        var task = previous == null ? new GenerationTask(this.chunky, selection)
                : new GenerationTask(this.chunky, selection, previous.count(), previous.elapsed(), false);
        var running = new Run(task, limit);
        ((ChunkyTaskHooks) task).voxy$ownTask(next::contains, this.completedChunks::add, running.budget);
        if (this.chunky.getGenerationTasks().putIfAbsent(world.getName(), task) == null) {
            this.run = running;
            this.paused = false;
            this.chunky.getScheduler().runTask(running::run);
            if (TRACE) {
                Logger.info("Voxy Chunky " + (previous == null ? "started" : "resumed")
                        + " in " + next.dimension().location() + " at blocks " + next.x() + ", " + next.z()
                        + " from " + (previous == null ? 0 : previous.count()) + " processed positions");
            }
        }
        return Status.OWNED;
    }

    private void rememberProgress() {
        if (this.run.complete()) {
            this.finished.put(this.target, Status.COMPLETE);
            this.checkpoints.remove(this.target);
        } else if (!this.run.failed) {
            this.checkpoints.put(this.target, new Checkpoint(this.run.task.getCount(), this.run.elapsed));
        }
    }

    Long pollCompletedChunk(Target requested) {
        return requested.equals(this.target) && this.completedChunks != null ? this.completedChunks.positions.poll() : null;
    }

    ResourceKey<Level> activeDimension() {
        return this.run != null && !this.paused && !this.run.complete() ? this.target.dimension() : null;
    }

    boolean hasOutstandingTask(ServerLevel level) {
        return this.run != null && this.target.level() == level && !this.run.complete()
                && (!this.run.returned || (!this.paused && !this.run.failed));
    }

    void forget(Target target) {
        this.checkpoints.remove(target);
        this.finished.remove(target);
        if (target.equals(this.target)) {
            if (this.run != null) this.run.task.stop(true);
            this.clearActive();
        }
    }

    void unload(ServerLevel level) {
        if (this.target != null && this.target.level() == level) this.forget(this.target);
        this.checkpoints.keySet().removeIf(target -> target.level() == level);
        this.finished.keySet().removeIf(target -> target.level() == level);
    }

    void discard() {
        if (this.run != null) this.run.task.stop(true);
        this.clearActive();
        this.checkpoints.clear();
        this.finished.clear();
    }

    private void clearActive() {
        this.run = null;
        this.target = null;
        this.paused = false;
        this.completedChunks = null;
    }
}
