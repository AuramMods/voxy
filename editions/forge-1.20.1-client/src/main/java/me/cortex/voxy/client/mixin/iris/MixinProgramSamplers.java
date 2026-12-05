package me.cortex.voxy.client.mixin.iris;

import me.cortex.voxy.client.core.IGetVoxyRenderSystem;
import net.irisshaders.iris.gl.program.ProgramSamplers;
import net.irisshaders.iris.gl.texture.TextureType;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import static org.lwjgl.opengl.GL20C.glGetUniformLocation;
import static org.lwjgl.opengl.GL41C.glProgramUniform4i;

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
            glProgramUniform4i(programId, bounds, 0, 0, 0, 0);
            return 0;
        }, null, name);
    }
}
