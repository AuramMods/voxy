package me.cortex.voxy.client.core.rendering;

import me.cortex.voxy.common.world.WorldEngine;
import java.util.ArrayList;
import java.util.List;
import me.cortex.voxy.client.compat.PlanetTerrainBatches;
import net.minecraft.client.Minecraft;
import net.minecraft.world.phys.AABB;
import org.joml.FrustumIntersection;
import org.joml.Matrix4d;
import org.joml.Matrix4f;
import org.joml.Vector3d;

/** A camera snapshot for selecting LODs independently of mesh or voxel residency. */
public record LodDemandView(double x, double y, double z, int minY, int maxY, float radius,
                            double detailScaleSquared, FrustumIntersection frustum, AABB bounds,
                            List<LodDemandView> faces) {
    public LodDemandView(double x, double y, double z, int minY, int maxY, float radius,
                         double detailScaleSquared, FrustumIntersection frustum) {
        this(x, y, z, minY, maxY, radius, detailScaleSquared, frustum, null, List.of());
    }

    static LodDemandView captureFolded(Viewport<?> viewport, int minY, int maxY, float radius, float subdivision) {
        var main = capture(viewport, minY, maxY, radius, subdivision);
        var frames = PlanetTerrainBatches.frames(Minecraft.getInstance().level);
        for (var camera : frames) {
            var bounds = camera.getFirst();
            if (main.x < bounds.minX || main.x >= bounds.maxX || main.z < bounds.minZ || main.z >= bounds.maxZ) continue;
            var cube = camera.getSecond().transformPosition(new Vector3d(main.x, main.y, main.z));
            var cubeToCamera = camera.getSecond().invert(new Matrix4d());
            var faces = new ArrayList<LodDemandView>();
            for (var frame : frames) {
                var local = frame.getSecond().invert(new Matrix4d()).transformPosition(new Vector3d(cube));
                var rotation = cubeToCamera.mul(frame.getSecond(), new Matrix4d()).setTranslation(0, 0, 0);
                var transform = viewport.MVP.mul(new Matrix4f(rotation), new Matrix4f());
                faces.add(new LodDemandView(local.x, local.y, local.z, minY, maxY, radius,
                        main.detailScaleSquared, new FrustumIntersection(transform), frame.getFirst(), List.of()));
            }
            return new LodDemandView(main.x, main.y, main.z, minY, maxY, radius, main.detailScaleSquared,
                    main.frustum, null, List.copyOf(faces));
        }
        return main;
    }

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
                this.detailScaleSquared, null, this.bounds, this.faces.stream().map(f -> f.omnidirectional(maxRadius)).toList());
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
        if (!this.faces.isEmpty()) {
            double nearest = Double.POSITIVE_INFINITY;
            for (var face : this.faces) nearest = Math.min(nearest, face.visibleDistanceSquared(detail, sectionX, sectionY, sectionZ, null));
            return nearest;
        }
        int size = sectionSize(detail);
        if (this.bounds != null && !this.bounds.intersects(sectionX * (double) size, sectionY * (double) size, sectionZ * (double) size,
                (sectionX + 1.0) * size, (sectionY + 1.0) * size, (sectionZ + 1.0) * size)) return Double.POSITIVE_INFINITY;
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
        if (!this.faces.isEmpty()) {
            for (var face : this.faces) if (face.inRetentionRange(key)) return true;
            return false;
        }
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
