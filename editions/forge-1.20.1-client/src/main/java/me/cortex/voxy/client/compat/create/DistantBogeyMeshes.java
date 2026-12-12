package me.cortex.voxy.client.compat.create;

import com.mojang.blaze3d.vertex.PoseStack;
import com.simibubi.create.AllBogeyStyles;
import me.cortex.voxy.client.compat.distant.DistantMesh;
import me.cortex.voxy.client.compat.distant.DistantVertexCapture;
import me.cortex.voxy.common.Logger;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceLocation;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

public final class DistantBogeyMeshes {
    private record Key(ResourceLocation style, ResourceLocation size, CompoundTag data) {}
    private static final Map<Key, DistantMesh> CACHE = new HashMap<>();
    private static final Set<Key> CAPTURING = new HashSet<>();
    private static boolean errored;
    private static int generation;

    private DistantBogeyMeshes() {}

    static DistantMesh get(ResourceLocation styleId, ResourceLocation sizeId, CompoundTag data) {
        var key = new Key(styleId, sizeId, data.copy());
        if (CACHE.containsKey(key)) return CACHE.get(key);
        // 样式回调可重入；临时空结果不能进入负缓存。
        if (!CAPTURING.add(key)) return null;
        int captureGeneration = generation;
        DistantMesh mesh = null;
        try {
            var builder = new DistantMesh.Builder();
            try {
                if (capture(styleId, sizeId, data, new DistantVertexCapture(builder, false))) {
                    mesh = builder.build();
                }
            } finally {
                builder.discard();
            }
        } catch (Throwable t) {
            if (captureGeneration == generation && !errored) {
                errored = true;
                Logger.error("Distant bogey capture failed for " + key, t);
            }
        } finally {
            CAPTURING.remove(key);
        }
        if (captureGeneration != generation) {
            if (mesh != null) mesh.free();
            return null;
        }
        CACHE.put(key, mesh);
        return mesh;
    }

    /** Uses Create's current style model with the caller's vertex format. */
    public static boolean capture(ResourceLocation styleId, ResourceLocation sizeId, CompoundTag data,
                                  MultiBufferSource output) {
        return capture(styleId, sizeId, data, 0.0F, output);
    }

    public static boolean capture(ResourceLocation styleId, ResourceLocation sizeId, CompoundTag data,
                                  float wheelAngle, MultiBufferSource output) {
        var style = AllBogeyStyles.BOGEY_STYLES.get(styleId);
        if (style == null) return false;
        var size = style.validSizes().stream().filter(candidate -> candidate.id().equals(sizeId))
                .findFirst().orElseGet(() -> style.validSizes().stream().findFirst().orElse(null));
        if (size == null) return false;
        style.render(size, wheelAngle, new PoseStack(), output, LightTexture.FULL_BRIGHT,
                OverlayTexture.NO_OVERLAY, 0.0F, data.copy(), true);
        return true;
    }

    static boolean isCapturing() {
        return !CAPTURING.isEmpty();
    }

    static int generation() {
        return generation;
    }

    static void clear() {
        // 保留进行中的门禁，直到旧样式回调退出。
        generation++;
        for (var mesh : CACHE.values()) {
            if (mesh != null) mesh.free();
        }
        CACHE.clear();
        errored = false;
    }
}
