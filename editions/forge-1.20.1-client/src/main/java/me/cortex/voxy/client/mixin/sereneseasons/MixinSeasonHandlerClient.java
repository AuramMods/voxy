package me.cortex.voxy.client.mixin.sereneseasons;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import me.cortex.voxy.client.core.IGetVoxyRenderSystem;
import net.minecraft.client.renderer.LevelRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

@Pseudo
@Mixin(targets = "sereneseasons.season.SeasonHandlerClient", remap = false)
public class MixinSeasonHandlerClient {
    @WrapOperation(method = "onClientTick", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/LevelRenderer;allChanged()V", remap = true))
    private static void voxy$refreshSeasonalTints(LevelRenderer renderer, Operation<Void> original) {
        original.call(renderer);
        var voxy = ((IGetVoxyRenderSystem) renderer).voxy$getRenderSystem();
        if (voxy != null) voxy.refreshSeasonalTints();
    }
}
