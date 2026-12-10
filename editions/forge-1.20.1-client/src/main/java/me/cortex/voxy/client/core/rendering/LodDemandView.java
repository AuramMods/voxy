package me.cortex.voxy.client.core.rendering;

import me.cortex.voxy.common.world.WorldEngine;
import org.joml.FrustumIntersection;
import org.joml.Matrix4f;

/** A camera snapshot for selecting LODs independently of mesh or voxel residency. */
public record LodDemandView(double x, double y, double z, int minY, int maxY, float radius,
                            double detailScaleSquared, FrustumIntersection frustum) {
    public static LodDemandView capture(Viewport<?> viewport, int minY, int maxY, float radius,
                                        float subdivisionSize) {
        return new LodDemandView(viewport.cameraX, viewport.cameraY, viewport.cameraZ, minY, maxY, radius,
                viewport.getLodDistanceScaleSquared(subdivisionSize),
                viewport.portalDraw == null ? new FrustumIntersection(viewport.MVP)
                        : new FrustumIntersection(viewport.portalDraw.traversalBounds().croppedProjection(
                                new Matrix4f(viewport.portalDraw.cullingProjection()).mul(viewport.modelView))));
    }

    LodDemandView omnidirectional(float maxRadius) {
        return new LodDemandView(this.x, this.y, this.z, this.minY, this.maxY, Math.min(this.radius, maxRadius),
                this.detailScaleSquared, null);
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
        return this.visibleDistanceSquared(detail, sectionX, sectionY, sectionZ, null);
    }

    double visibleDistanceSquared(int detail, int sectionX, int sectionY, int sectionZ,
                                  LodTargetPlan.FrustumRejections rejections) {
        int size = sectionSize(detail);
        double bottom = sectionY * (double) size;
        double top = Math.min(this.maxY, bottom + size);
        double clippedBottom = Math.max(this.minY, bottom);
        if (clippedBottom >= top) return Double.POSITIVE_INFINITY;
        double dx = sectionX * (double) size - this.x;
        double dz = sectionZ * (double) size - this.z;
        double horizontal = axisDistanceSquared(dx, size) + axisDistanceSquared(dz, size);
        if (horizontal > (double) this.radius * this.radius) return Double.POSITIVE_INFINITY;
        double distanceSquared = horizontal + axisDistanceSquared(bottom - this.y, size);
        if (this.frustum == null) return distanceSquared;
        float x0 = (float) dx;
        float y0 = (float) (clippedBottom - this.y);
        float z0 = (float) dz;
        float x1 = (float) (dx + size);
        float y1 = (float) (top - this.y);
        float z1 = (float) (dz + size);
        boolean visible = rejections == null ? this.frustum.testAab(x0, y0, z0, x1, y1, z1)
                : rejections.intersects(this.frustum, WorldEngine.getWorldSectionId(detail, sectionX, sectionY, sectionZ),
                x0, y0, z0, x1, y1, z1);
        if (!visible) return Double.POSITIVE_INFINITY;
        return distanceSquared;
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
