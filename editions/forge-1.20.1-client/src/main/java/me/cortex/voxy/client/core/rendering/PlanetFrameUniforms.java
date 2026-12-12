package me.cortex.voxy.client.core.rendering;

import com.mojang.datafixers.util.Pair;
import java.util.List;
import me.cortex.voxy.client.compat.PlanetTerrainBatches;
import net.minecraft.client.Minecraft;
import net.minecraft.world.phys.AABB;
import org.joml.Matrix4d;
import org.joml.Matrix4dc;
import org.joml.Vector3d;
import org.lwjgl.system.MemoryUtil;

/** The same std140 tail is consumed by the traversal, command builder and terrain programs. */
public final class PlanetFrameUniforms {
    private static final int MAX_FACES = 7;
    private final float[] matrices = new float[16 * MAX_FACES];
    private final int[] origins = new int[4 * MAX_FACES];
    private final int[] bounds = new int[4 * MAX_FACES];
    private List<Pair<AABB, Matrix4dc>> previous;
    private double lastX, lastY, lastZ;
    private int count;

    public void update(double x, double y, double z) {
        var frames = PlanetTerrainBatches.frames(Minecraft.getInstance().level);
        if (frames == previous && x == lastX && y == lastY && z == lastZ) return;
        previous = frames;
        lastX = x;
        lastY = y;
        lastZ = z;
        count = 0;
        for (var camera : frames) {
            var region = camera.getFirst();
            if (x < region.minX || x >= region.maxX || z < region.minZ || z >= region.maxZ) continue;
            var cube = camera.getSecond().transformPosition(new Vector3d(x, y, z));
            var cameraFrame = camera.getSecond().invert(new Matrix4d());
            for (var face : frames) {
                var inverse = face.getSecond().invert(new Matrix4d());
                var eye = inverse.transformPosition(new Vector3d(cube));
                int bx = (int) Math.floor(eye.x), by = (int) Math.floor(eye.y), bz = (int) Math.floor(eye.z);
                int i = count * 4;
                origins[i] = bx;
                origins[i + 1] = by;
                origins[i + 2] = bz;
                origins[i + 3] = (int) Math.floor(inverse.m31());
                var b = face.getFirst();
                bounds[i] = (int) b.minX;
                bounds[i + 1] = (int) b.minZ;
                bounds[i + 2] = (int) b.maxX;
                bounds[i + 3] = (int) b.maxZ;
                var rotation = cameraFrame.mul(face.getSecond(), new Matrix4d()).setTranslation(0, 0, 0);
                rotation.translate(bx - eye.x, by - eye.y, bz - eye.z).get(matrices, count * 16);
                count++;
            }
            break;
        }
    }

    public void write(long uniform) {
        long ptr = uniform + 256;
        MemoryUtil.memPutInt(ptr, count);
        if (count == 0) return;
        MemoryUtil.memFloatBuffer(ptr + 16, count * 16).put(matrices, 0, count * 16);
        MemoryUtil.memIntBuffer(ptr + 464, count * 4).put(origins, 0, count * 4);
        MemoryUtil.memIntBuffer(ptr + 576, count * 4).put(bounds, 0, count * 4);
    }
}
