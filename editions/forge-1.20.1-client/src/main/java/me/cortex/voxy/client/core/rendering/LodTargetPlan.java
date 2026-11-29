package me.cortex.voxy.client.core.rendering;

import me.cortex.voxy.common.world.WorldEngine;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.BooleanSupplier;

/** The requested frontier of the LOD tree. Internal nodes are used only for spatial subdivision. */
public final class LodTargetPlan {
    private static final Comparator<Target> NEAREST_FIRST = Comparator.comparingDouble(Target::distanceSquared)
            .thenComparingLong(Target::key);

    public record Target(long key, double distanceSquared) {}
    private final List<List<Target>> stages;

    private LodTargetPlan(List<List<Target>> stages) {
        this.stages = stages;
    }

    /** Returns null when a newer view supersedes this selection. */
    public static LodTargetPlan select(LodDemandView view, BooleanSupplier superseded) {
        var targets = new ArrayList<List<Target>>(WorldEngine.MAX_LOD_LAYER + 1);
        for (int detail = 0; detail <= WorldEngine.MAX_LOD_LAYER; detail++) targets.add(new ArrayList<>());
        int detail = WorldEngine.MAX_LOD_LAYER;
        int size = LodDemandView.sectionSize(detail);
        int minX = firstSection(view.x() - view.radius(), size);
        int maxX = lastSection(view.x() + view.radius(), size);
        int minZ = firstSection(view.z() - view.radius(), size);
        int maxZ = lastSection(view.z() + view.radius(), size);
        int minY = Math.floorDiv(view.minY(), size);
        int maxY = Math.floorDiv(view.maxY() - 1, size);
        for (int z = minZ; z <= maxZ; z++) {
            for (int x = minX; x <= maxX; x++) {
                if (superseded.getAsBoolean()) return null;
                for (int y = minY; y <= maxY; y++) addVisible(view, targets, detail, x, y, z);
            }
        }
        var ordered = new ArrayList<List<Target>>(targets.size());
        for (var stage : targets) {
            if (superseded.getAsBoolean()) return null;
            stage.sort(NEAREST_FIRST);
            ordered.add(List.copyOf(stage));
        }
        return new LodTargetPlan(List.copyOf(ordered));
    }

    public List<Target> stage(int detail) {
        return this.stages.get(detail);
    }

    private static void addVisible(LodDemandView view, List<List<Target>> stages, int detail, int x, int y, int z) {
        double distanceSquared = view.visibleDistanceSquared(detail, x, y, z);
        if (!Double.isFinite(distanceSquared)) return;
        if (view.refines(detail, distanceSquared)) {
            for (int octant = 0; octant < 8; octant++) {
                addVisible(view, stages, detail - 1, x * 2 + (octant & 1),
                        y * 2 + (octant >> 2), z * 2 + ((octant >> 1) & 1));
            }
        } else {
            stages.get(detail).add(new Target(WorldEngine.getWorldSectionId(detail, x, y, z), distanceSquared));
        }
    }

    private static int firstSection(double min, int size) {
        // A section touching the radius on its positive edge still intersects it.
        return (int) Math.ceil(min / size) - 1;
    }

    private static int lastSection(double max, int size) {
        return (int) Math.floor(max / size);
    }
}
