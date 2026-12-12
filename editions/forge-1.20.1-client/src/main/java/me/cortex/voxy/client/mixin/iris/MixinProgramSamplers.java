package me.cortex.voxy.client.mixin.iris;

import me.cortex.voxy.client.core.IGetVoxyRenderSystem;
import me.cortex.voxy.client.core.VoxyLpvVolume;
import net.irisshaders.iris.gl.program.ProgramSamplers;
import net.irisshaders.iris.gl.texture.TextureType;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import static org.lwjgl.opengl.GL20C.glGetUniformLocation;

@Mixin(value = ProgramSamplers.Builder.class, remap = false)
abstract class MixinProgramSamplers {
    @Shadow @Final private int program;

    @Inject(method = "build", at = @At("HEAD"))
    private void voxy$addLpvOccupancy(CallbackInfoReturnable<ProgramSamplers> ci) {
        var builder = (ProgramSamplers.Builder) (Object) this;
        String name = "voxyLpvOccupancy";
        if (!builder.hasSampler(name)) return;

        int programId = this.program;
        int bounds = glGetUniformLocation(programId, "voxyLpvBounds");
        builder.addDynamicSampler(TextureType.TEXTURE_3D, () -> {
            var renderer = IGetVoxyRenderSystem.getNullable();
            if (renderer != null) return renderer.getLpvVolume().bind(programId, bounds);
            return VoxyLpvVolume.bindEmpty(programId, bounds);
        }, null, name);
    }
}
