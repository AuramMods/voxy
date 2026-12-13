package me.cortex.voxy.client.core.rendering.util;

import static org.lwjgl.opengl.GL33.glBindSampler;
import static org.lwjgl.opengl.GL45.glBindTextureUnit;

import net.minecraft.client.Minecraft;

public class LightMapHelper {
    public static void bind(int lightingIndex) {
        bind(lightingIndex, getLightmapTextureId());
    }

    public static void bind(int lightingIndex, int texture) {
        glBindSampler(lightingIndex, 0);
        glBindTextureUnit(lightingIndex, texture);
    }

    public static int getLightmapTextureId() {
        return Minecraft.getInstance().gameRenderer.lightTexture().lightTexture.getId();
    }
}