package me.cortex.voxy.server;

import net.minecraft.world.level.ChunkPos;

import java.util.Comparator;
import java.util.PriorityQueue;

/** Merges sorted rows of a circle, keeping only one candidate per row. */
final class NearChunkCursor {
    record Candidate(ChunkPos position, long distanceSquared) {}

    private static final class Row {
        final int z;
        final int endX;
        final int step;
        int x;

        Row(int z, int startX, int endX, int step) {
            this.z = z;
            this.x = startX;
            this.endX = endX;
            this.step = step;
        }

        long distanceSquared() {
            return (long) this.x * this.x + (long) this.z * this.z;
        }

        boolean advance() {
            if (this.x == this.endX) return false;
            this.x += this.step;
            return true;
        }
    }

    private final ChunkPos center;
    private final long verticalSquared;
    private final int size;
    private final PriorityQueue<Row> rows = new PriorityQueue<>(Comparator
            .comparingLong(Row::distanceSquared).thenComparingInt(row -> row.x).thenComparingInt(row -> row.z));

    NearChunkCursor(ChunkPos center, int radius) {
        this(center, radius, 0);
    }

    NearChunkCursor(ChunkPos center, int radius, int innerRadius) {
        this(new GenerationCoverage.Area(center, radius), innerRadius);
    }

    NearChunkCursor(GenerationCoverage.Area area, int innerRadius) {
        this.center = area.center();
        this.verticalSquared = area.verticalSquared();
        long squared = area.horizontalSquared(area.radius());
        if (squared < 0) {
            this.size = 0;
            return;
        }
        long innerSquared = innerRadius == 0 ? -1 : area.horizontalSquared(innerRadius);
        int radius = (int) Math.sqrt(squared);
        var bounds = area.bounds();
        int firstZ = (int) Math.max(-radius, (long) bounds.minZ() - this.center.z);
        int lastZ = (int) Math.min(radius, (long) bounds.maxZ() - this.center.z);
        long firstX = (long) bounds.minX() - this.center.x;
        long lastX = (long) bounds.maxX() - this.center.x;
        int columns = 0;
        for (int z = firstZ; z <= lastZ; z++) {
            long rowSquared = (long) z * z;
            int maxX = (int) Math.sqrt(squared - rowSquared);
            int minAbsX = rowSquared <= innerSquared
                    ? (int) Math.sqrt(innerSquared - rowSquared) + 1 : 0;
            columns += this.addSpan(z, Math.max(firstX, minAbsX), Math.min(lastX, maxX), 1);
            columns += this.addSpan(z, Math.max(firstX, -maxX), Math.min(lastX, -Math.max(minAbsX, 1)), -1);
        }
        this.size = columns;
    }

    private int addSpan(int z, long first, long last, int step) {
        if (first > last) return 0;
        this.rows.add(new Row(z, (int) (step > 0 ? first : last), (int) (step > 0 ? last : first), step));
        return (int) (last - first + 1);
    }

    int size() {
        return this.size;
    }

    Candidate peek() {
        Row row = this.rows.peek();
        return row == null ? null
                : new Candidate(new ChunkPos(this.center.x + row.x, this.center.z + row.z),
                        row.distanceSquared() + this.verticalSquared);
    }

    void advance() {
        Row row = this.rows.remove();
        if (row.advance()) this.rows.add(row);
    }
}
