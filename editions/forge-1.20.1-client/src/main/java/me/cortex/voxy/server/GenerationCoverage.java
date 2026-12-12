package me.cortex.voxy.server;

import me.cortex.voxy.common.config.section.LodSectionStorage;
import me.cortex.voxy.common.config.section.LodSectionStorage.ColumnRange;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.phys.AABB;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.TreeMap;

/** Counts persisted LOD coverage across the union of a dimension's generation circles. */
final class GenerationCoverage {
    private static final long EXACT_SCAN_COLUMNS = 1_048_576;

    record Area(ChunkPos center, int radius, Bounds bounds, long verticalSquared) {
        Area(ChunkPos center, int radius) {
            this(center, radius, Bounds.UNBOUNDED, 0);
        }

        Area withRadius(int radius) {
            return this.radius == radius ? this : new Area(this.center, radius, this.bounds, this.verticalSquared);
        }

        long horizontalSquared(int radius) {
            return (long) radius * radius - this.verticalSquared;
        }

        long distance(ChunkPos position) {
            long dx = (long) this.center.x - position.x;
            long dz = (long) this.center.z - position.z;
            long horizontal = dx * dx + dz * dz;
            return horizontal <= this.horizontalSquared(this.radius) && this.bounds.contains(position)
                    ? horizontal + this.verticalSquared : Long.MAX_VALUE;
        }

        boolean projected() {
            return !this.bounds.equals(Bounds.UNBOUNDED);
        }
    }
    record Target(Bounds bounds, List<Area> areas) {}

    record Bounds(int minX, int maxX, int minZ, int maxZ) {
        private static final Bounds UNBOUNDED =
                new Bounds(Integer.MIN_VALUE, Integer.MAX_VALUE, Integer.MIN_VALUE, Integer.MAX_VALUE);

        boolean contains(ChunkPos position) {
            return position.x >= this.minX && position.x <= this.maxX
                    && position.z >= this.minZ && position.z <= this.maxZ;
        }

        Bounds intersect(Bounds other) {
            return new Bounds(Math.max(this.minX, other.minX), Math.min(this.maxX, other.maxX),
                    Math.max(this.minZ, other.minZ), Math.min(this.maxZ, other.maxZ));
        }

        static Bounds of(AABB storage) {
            return new Bounds((int) Math.floor(storage.minX / 16), lastChunk(storage.maxX),
                    (int) Math.floor(storage.minZ / 16), lastChunk(storage.maxZ));
        }

        boolean contains(Bounds other) {
            return this.minX <= other.minX && this.maxX >= other.maxX
                    && this.minZ <= other.minZ && this.maxZ >= other.maxZ;
        }

        static Bounds of(WorldBorder border) {
            // Match WorldBorder.isWithinBounds(ChunkPos), which uses the first and last block coordinates.
            return new Bounds(firstChunk(border.getMinX()), lastChunk(border.getMaxX()),
                    firstChunk(border.getMinZ()), lastChunk(border.getMaxZ()));
        }

        private static int firstChunk(double minBlock) {
            return (int) Math.floor((minBlock - 15) / 16) + 1;
        }

        private static int lastChunk(double maxBlock) {
            return (int) Math.ceil(maxBlock / 16) - 1;
        }
    }

    record Count(long covered, long total, boolean sampled) {
        Count plus(Count other) {
            return new Count(this.covered + other.covered, this.total + other.total, this.sampled || other.sampled);
        }
    }

    private record Span(int min, int max) {
        long length() {
            return (long) this.max - this.min + 1;
        }

        void addKeys(int z, List<ColumnRange> ranges) {
            // The low half of a packed key orders X as unsigned. A span crossing zero needs two ranges.
            if (this.min < 0 && this.max >= 0) {
                ranges.add(new ColumnRange(ChunkPos.asLong(this.min, z), ChunkPos.asLong(-1, z)));
                ranges.add(new ColumnRange(ChunkPos.asLong(0, z), ChunkPos.asLong(this.max, z)));
            } else {
                ranges.add(new ColumnRange(ChunkPos.asLong(this.min, z), ChunkPos.asLong(this.max, z)));
            }
        }
    }

    static Count read(Path storagePath, Bounds bounds, List<Area> areas) throws SQLException {
        var rows = new TreeMap<Integer, List<Span>>();
        for (var area : areas) {
            var center = area.center();
            long radiusSquared = area.horizontalSquared(area.radius());
            if (radiusSquared < 0) continue;
            int radius = (int) Math.sqrt(radiusSquared);
            var clipped = bounds.intersect(area.bounds());
            int firstZ = Math.max(clipped.minZ(), center.z - radius);
            int lastZ = Math.min(clipped.maxZ(), center.z + radius);
            for (int z = firstZ; z <= lastZ; z++) {
                long dz = (long) z - center.z;
                int halfWidth = (int) Math.sqrt(radiusSquared - dz * dz);
                int min = Math.max(clipped.minX(), center.x - halfWidth);
                int max = Math.min(clipped.maxX(), center.x + halfWidth);
                if (min <= max) rows.computeIfAbsent(z, ignored -> new ArrayList<>()).add(new Span(min, max));
            }
        }

        long total = 0;
        for (var spans : rows.values()) {
            merge(spans);
            for (var span : spans) total += span.length();
        }
        if (total == 0 || Files.notExists(storagePath)) return new Count(0, total, false);

        // Survey every row for ordinary radii. At large radii, spread indexed reads across the footprint.
        long stride = Math.min(rows.size(), (total - 1) / EXACT_SCAN_COLUMNS + 1);
        long sampledColumns = 0;
        int row = 0;
        var ranges = new ArrayList<ColumnRange>();
        for (var entry : rows.entrySet()) {
            if (row++ % stride != stride / 2) continue;
            for (var span : entry.getValue()) {
                span.addKeys(entry.getKey(), ranges);
                sampledColumns += span.length();
            }
        }
        try (var storage = LodSectionStorage.openReadOnly(storagePath)) {
            long covered = storage.countCompletedColumns(ranges);
            long estimate = stride == 1 ? covered : Math.round(covered * (double) total / sampledColumns);
            return new Count(estimate, total, stride != 1);
        }
    }

    private static void merge(List<Span> spans) {
        if (spans.size() == 1) return;
        spans.sort(Comparator.comparingInt(Span::min));
        int merged = 0;
        for (int i = 1; i < spans.size(); i++) {
            var previous = spans.get(merged);
            var next = spans.get(i);
            if (next.min() <= previous.max() + 1) {
                if (next.max() > previous.max()) spans.set(merged, new Span(previous.min(), next.max()));
            } else {
                spans.set(++merged, next);
            }
        }
        spans.subList(merged + 1, spans.size()).clear();
    }
}
