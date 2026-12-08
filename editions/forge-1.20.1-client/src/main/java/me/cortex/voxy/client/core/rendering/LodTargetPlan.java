package me.cortex.voxy.client.core.rendering;

import it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap;
import me.cortex.voxy.common.world.WorldEngine;
import org.joml.FrustumIntersection;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.LongPredicate;

/** The requested frontier of the LOD tree. Internal nodes are used only for spatial subdivision. */
public final class LodTargetPlan {
    public record Target(long key, double distanceSquared) implements Comparable<Target> {
        @Override
        public int compareTo(Target other) {
            int distanceOrder = Double.compare(this.distanceSquared, other.distanceSquared);
            return distanceOrder == 0 ? Long.compare(this.key, other.key) : distanceOrder;
        }
    }

    private final List<List<Target>> stages;

    private LodTargetPlan(List<List<Target>> stages) {
        this.stages = stages;
    }

    /** Returns null when a newer view supersedes this selection. */
    public static LodTargetPlan select(LodDemandView view, BooleanSupplier superseded) {
        return select(view, superseded, null);
    }

    static LodTargetPlan select(LodDemandView view, BooleanSupplier superseded, FrustumRejections rejections) {
        if (rejections != null) rejections.begin(view);
        var targets = new ArrayList<List<Target>>(WorldEngine.MAX_LOD_LAYER + 1);
        for (int detail = 0; detail <= WorldEngine.MAX_LOD_LAYER; detail++) targets.add(new ArrayList<>());
        int detail = WorldEngine.MAX_LOD_LAYER;
        int size = LodDemandView.sectionSize(detail);
        var roots = view.faces().isEmpty() ? null : new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
        for (var face : view.faces().isEmpty() ? List.of(view) : view.faces()) {
            var bounds = face.bounds();
            double minBlockX = face.x() - face.radius(), maxBlockX = face.x() + face.radius();
            double minBlockZ = face.z() - face.radius(), maxBlockZ = face.z() + face.radius();
            if (bounds != null) {
                minBlockX = Math.max(minBlockX, bounds.minX);
                maxBlockX = Math.min(maxBlockX, bounds.maxX);
                minBlockZ = Math.max(minBlockZ, bounds.minZ);
                maxBlockZ = Math.min(maxBlockZ, bounds.maxZ);
                if (minBlockX > maxBlockX || minBlockZ > maxBlockZ) continue;
            }
            for (int z = firstSection(minBlockZ, size); z <= lastSection(maxBlockZ, size); z++) {
                for (int x = firstSection(minBlockX, size); x <= lastSection(maxBlockX, size); x++) {
                    if (superseded.getAsBoolean()) return null;
                    for (int y = Math.floorDiv(face.minY(), size); y <= Math.floorDiv(face.maxY() - 1, size); y++) {
                        if (roots == null || roots.add(WorldEngine.getWorldSectionId(detail, x, y, z))) {
                            addVisible(view, targets, detail, x, y, z, rejections);
                        }
                    }
                }
            }
        }
        var stages = new ArrayList<List<Target>>(targets.size());
        for (var stage : targets) {
            if (superseded.getAsBoolean()) return null;
            stages.add(List.copyOf(stage));
        }
        if (rejections != null) rejections.complete(view);
        return new LodTargetPlan(List.copyOf(stages));
    }

    /** Complete nearest-first order for diagnostics. Runtime admission orders only the next batch. */
    public List<Target> stage(int detail) {
        return this.stages.get(detail).stream().sorted().toList();
    }

    static long[] offscreen(LodDemandView view, float maxRadius, LongPredicate visible, BooleanSupplier superseded) {
        var radial = select(view.omnidirectional(maxRadius), superseded);
        if (radial == null) return null;
        var candidates = new ArrayList<Target>();
        for (var stage : radial.stages) {
            if (superseded.getAsBoolean()) return null;
            for (var target : stage) {
                if (!visible.test(target.key())) candidates.add(target);
            }
        }
        candidates.sort(null);
        return superseded.getAsBoolean() ? null : candidates.stream().mapToLong(Target::key).toArray();
    }

    List<Target> unorderedStage(int detail) {
        return this.stages.get(detail);
    }

    private static void addVisible(LodDemandView view, List<List<Target>> stages, int detail, int x, int y, int z,
                                   FrustumRejections rejections) {
        double distanceSquared = view.visibleDistanceSquared(detail, x, y, z, rejections);
        if (!Double.isFinite(distanceSquared)) return;
        if (view.refines(detail, distanceSquared)) {
            for (int octant = 0; octant < 8; octant++) {
                addVisible(view, stages, detail - 1, x * 2 + (octant & 1),
                        y * 2 + (octant >> 2), z * 2 + ((octant >> 1) & 1), null);
            }
        } else {
            stages.get(detail).add(new Target(WorldEngine.getWorldSectionId(detail, x, y, z), distanceSquared));
        }
    }

    /** The planner rechecks each root's last rejecting plane against the new camera. */
    static final class FrustumRejections {
        private static final int ALL_PLANES = 0b111111;
        private Long2ByteOpenHashMap previous = new Long2ByteOpenHashMap();
        private Long2ByteOpenHashMap next = new Long2ByteOpenHashMap();
        private LodDemandView completedView;
        private boolean nearby;

        private void begin(LodDemandView view) {
            this.next.clear();
            this.nearby = this.completedView != null
                    && Math.abs(view.x() - this.completedView.x()) <= 32
                    && Math.abs(view.y() - this.completedView.y()) <= 32
                    && Math.abs(view.z() - this.completedView.z()) <= 32;
        }

        private void complete(LodDemandView view) {
            var old = this.previous;
            this.previous = this.next;
            this.next = old;
            this.completedView = view;
        }

        boolean intersects(FrustumIntersection frustum, long key, float x0, float y0, float z0,
                           float x1, float y1, float z1) {
            int hint = this.nearby ? this.previous.getOrDefault(key, (byte) 0) : 0;
            int plane = frustum.intersectAab(x0, y0, z0, x1, y1, z1, ALL_PLANES, hint);
            if (plane < 0) return true;
            this.next.put(key, (byte) plane);
            return false;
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
