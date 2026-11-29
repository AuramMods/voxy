package me.cortex.voxy.client.mixin.minecraft;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import me.cortex.voxy.client.config.VoxyConfig;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GameRenderer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

@Mixin(value = {GameRenderer.class}, priority = 1100)
public class MixinGameRenderer {
    @Shadow @Final private Minecraft minecraft;

    @WrapMethod(method = "getDepthFar()F")
    public float getDepthFar(Operation<Float> original) {
        float far = original.call();
        var level = this.minecraft.level;
        if (VoxyConfig.CONFIG.isRenderingEnabled(level == null ? null : level.dimension().location())) {
            return Math.max(far, VoxyConfig.CONFIG.sectionRenderDistance * 32F * 4F);
        }
        return far;
    }
}
