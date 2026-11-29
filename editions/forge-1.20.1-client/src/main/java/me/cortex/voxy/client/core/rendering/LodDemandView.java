package me.cortex.voxy.client.core.rendering;

import me.cortex.voxy.common.world.WorldEngine;
import org.joml.FrustumIntersection;

/** A camera snapshot for selecting LODs independently of mesh or voxel residency. */
public record LodDemandView(double x, double y, double z, int minY, int maxY, float radius,
                            double detailScaleSquared, FrustumIntersection frustum) {
    public static LodDemandView capture(Viewport<?> viewport, int minY, int maxY, float radius,
                                        float subdivisionSize) {
        return new LodDemandView(viewport.cameraX, viewport.cameraY, viewport.cameraZ, minY, maxY, radius,
                viewport.getLodDistanceScaleSquared(subdivisionSize), new FrustumIntersection(viewport.MVP));
    }

    public static int sectionSize(int detail) {
        return 32 << detail;
    }

    public boolean refines(int detail, double distanceSquared) {
        int size = sectionSize(detail);
        return detail > 0 && Math.max(1, distanceSquared) < this.detailScaleSquared * size * size;
    }

    /** Matches the GPU's radial nearest-point detail test. Frustum and radius only decide membership. */
    public double visibleDistanceSquared(int detail, int sectionX, int sectionY, int sectionZ) {
        int size = sectionSize(detail);
        double bottom = sectionY * (double) size;
        double top = Math.min(this.maxY, bottom + size);
        double clippedBottom = Math.max(this.minY, bottom);
        if (clippedBottom >= top) return Double.POSITIVE_INFINITY;
        double dx = sectionX * (double) size - this.x;
        double dz = sectionZ * (double) size - this.z;
        double horizontal = axisDistanceSquared(dx, size) + axisDistanceSquared(dz, size);
        if (horizontal > (double) this.radius * this.radius
                || !this.frustum.testAab((float) dx, (float) (clippedBottom - this.y), (float) dz,
                (float) (dx + size), (float) (top - this.y), (float) (dz + size))) {
            return Double.POSITIVE_INFINITY;
        }
        return horizontal + axisDistanceSquared(bottom - this.y, size);
    }

    public double visibleDistanceSquared(long key) {
        return this.visibleDistanceSquared(WorldEngine.getLevel(key),
                WorldEngine.getX(key), WorldEngine.getY(key), WorldEngine.getZ(key));
    }

    public boolean inRetentionRange(long key) {
        int size = sectionSize(WorldEngine.getLevel(key));
        double dx = WorldEngine.getX(key) * (double) size - this.x;
        double dz = WorldEngine.getZ(key) * (double) size - this.z;
        double retentionRadius = this.radius + 64.0;
        return axisDistanceSquared(dx, size) + axisDistanceSquared(dz, size) <= retentionRadius * retentionRadius;
    }

    private static double axisDistanceSquared(double min, int size) {
        double distance = Math.max(0, Math.max(min, -min - size));
        return distance * distance;
    }
}
