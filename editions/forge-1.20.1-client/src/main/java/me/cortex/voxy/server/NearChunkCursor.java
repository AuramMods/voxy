package me.cortex.voxy.server;

import net.minecraft.world.level.ChunkPos;

import java.util.Comparator;
import java.util.PriorityQueue;

/** Merges sorted rows of a circle, keeping only one candidate per row. */
final class NearChunkCursor {
    record Candidate(ChunkPos position, long distanceSquared) {}

    private static final class Row {
        final int z;
        final int maxX;
        int x;

        Row(int z, int minAbsX, int maxX) {
            this.z = z;
            this.maxX = maxX;
            this.x = -minAbsX;
        }

        long distanceSquared() {
            return (long) this.x * this.x + (long) this.z * this.z;
        }

        boolean advance() {
            this.x = this.x < 0 ? -this.x : -this.x - 1;
            return Math.abs(this.x) <= this.maxX;
        }
    }

    private final ChunkPos center;
    private final int size;
    private final PriorityQueue<Row> rows = new PriorityQueue<>(Comparator
            .comparingLong(Row::distanceSquared).thenComparingInt(row -> row.x).thenComparingInt(row -> row.z));

    NearChunkCursor(ChunkPos center, int radius) {
        this(center, radius, 0);
    }

    NearChunkCursor(ChunkPos center, int radius, int innerRadius) {
        this.center = center;
        long squared = (long) radius * radius;
        long innerSquared = (long) innerRadius * innerRadius;
        int columns = 0;
        for (int z = -radius; z <= radius; z++) {
            long rowSquared = (long) z * z;
            int maxX = (int) Math.sqrt(squared - rowSquared);
            int minAbsX = innerRadius > 0 && rowSquared <= innerSquared
                    ? (int) Math.sqrt(innerSquared - rowSquared) + 1 : 0;
            if (minAbsX > maxX) continue;
            this.rows.add(new Row(z, minAbsX, maxX));
            columns += 2 * (maxX - minAbsX + 1) - (minAbsX == 0 ? 1 : 0);
        }
        this.size = columns;
    }

    int size() {
        return this.size;
    }

    Candidate peek() {
        Row row = this.rows.peek();
        return row == null ? null
                : new Candidate(new ChunkPos(this.center.x + row.x, this.center.z + row.z), row.distanceSquared());
    }

    void advance() {
        Row row = this.rows.remove();
        if (row.advance()) this.rows.add(row);
    }
}
