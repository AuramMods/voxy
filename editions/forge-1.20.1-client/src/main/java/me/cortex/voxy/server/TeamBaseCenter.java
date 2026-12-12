package me.cortex.voxy.server;

import java.util.Comparator;
import java.util.HashMap;
import java.util.List;

/** Coordinates copied from FTB on the tick thread and safe to process on a worker. */
record TeamBaseCenter(String dimension, int x, int z) {
    private record Region(String dimension, int x, int z) {
        Region(TeamBaseCenter claim) {
            this(claim.dimension, Math.floorDiv(claim.x, 32), Math.floorDiv(claim.z, 32));
        }
    }

    private static final Comparator<Region> REGION_ORDER = Comparator.comparingInt(Region::x)
            .thenComparingInt(Region::z).thenComparing(Region::dimension);
    private static final Comparator<TeamBaseCenter> CHUNK_ORDER = Comparator.comparingInt(TeamBaseCenter::x)
            .thenComparingInt(TeamBaseCenter::z);

    private static final class Totals {
        int count;
        long sumX;
        long sumZ;

        void add(TeamBaseCenter claim) {
            this.count++;
            this.sumX += claim.x;
            this.sumZ += claim.z;
        }

        long distanceToAverage(TeamBaseCenter claim) {
            // Multiply by count to compare distances without rounding the centroid.
            long dx = (long) claim.x * this.count - this.sumX;
            long dz = (long) claim.z * this.count - this.sumZ;
            return dx * dx + dz * dz;
        }
    }

    static TeamBaseCenter select(List<TeamBaseCenter> claims) {
        var regions = new HashMap<Region, Totals>();
        for (var claim : claims) regions.computeIfAbsent(new Region(claim), ignored -> new Totals()).add(claim);
        Region best = null;
        Totals bestTotals = null;
        for (var entry : regions.entrySet()) {
            var totals = entry.getValue();
            if (bestTotals == null || totals.count > bestTotals.count
                    || (totals.count == bestTotals.count && REGION_ORDER.compare(entry.getKey(), best) < 0)) {
                best = entry.getKey();
                bestTotals = totals;
            }
        }
        if (best == null) return null;

        TeamBaseCenter center = null;
        long nearest = Long.MAX_VALUE;
        for (var claim : claims) {
            if (!best.equals(new Region(claim))) continue;
            long distance = bestTotals.distanceToAverage(claim);
            if (distance < nearest || (distance == nearest && CHUNK_ORDER.compare(claim, center) < 0)) {
                center = claim;
                nearest = distance;
            }
        }
        return center;
    }
}
