package me.cortex.voxy.client.mixin.iris;

import me.cortex.voxy.client.core.IGetVoxyRenderSystem;
import me.cortex.voxy.client.core.util.IrisUtil;
import me.cortex.voxy.client.iris.IGetIrisVoxyPipelineData;
import me.cortex.voxy.client.iris.IrisDepthCopyUsage;
import me.cortex.voxy.client.iris.IGetVoxyPatchData;
import me.cortex.voxy.client.iris.IrisShaderPatch;
import me.cortex.voxy.client.iris.IrisVoxyRenderPipelineData;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.irisshaders.iris.gl.buffer.ShaderStorageBufferHolder;
import net.irisshaders.iris.gl.sampler.GlSampler;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.irisshaders.iris.shaderpack.programs.ProgramSet;
import net.irisshaders.iris.targets.RenderTargets;
import net.irisshaders.iris.uniforms.custom.CustomUniforms;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = IrisRenderingPipeline.class, remap = false)
public abstract class MixinIrisRenderingPipeline implements IGetVoxyPatchData, IGetIrisVoxyPipelineData {
    @Shadow @Final private CustomUniforms customUniforms;
    @Shadow private ShaderStorageBufferHolder shaderStorageBufferHolder;
    @Shadow protected abstract AbstractTexture getWhitePixel();
    @Unique IrisShaderPatch patchData;
    @Unique
    IrisVoxyRenderPipelineData pipeline;
    @Unique private GlSampler voxy$depthSampler;

    @Redirect(method = "<init>", at = @At(value = "INVOKE", target = "Lnet/irisshaders/iris/uniforms/custom/CustomUniforms;optimise()V"))
    private void voxy$optimiseCustomUniforms(CustomUniforms customUniforms, ProgramSet programSet) {
        IrisShaderPatch.beginUniformRetention(((IGetVoxyPatchData) programSet).voxy$getPatchData());
        try {
            customUniforms.optimise();
        } finally {
            IrisShaderPatch.endUniformRetention();
        }
    }

    @Inject(method = "<init>", at = @At("RETURN"))
    private void voxy$initializePipeline(ProgramSet programSet, CallbackInfo ci) {
        if (IrisUtil.SHADER_SUPPORT) {
            this.patchData = ((IGetVoxyPatchData) programSet).voxy$getPatchData();
        }
        if (this.patchData != null) {
            this.pipeline = IrisVoxyRenderPipelineData.buildPipeline((IrisRenderingPipeline)(Object)this, this.patchData, this.customUniforms, this.shaderStorageBufferHolder);
        }
    }

    @Redirect(method = "beginHand", at = @At(value = "INVOKE",
            target = "Lnet/irisshaders/iris/targets/RenderTargets;copyPreHandDepth()V"), require = 0)
    private void voxy$copyPreHandDepthWhenUsed(RenderTargets targets) {
        if (this.patchData == null || !this.patchData.skipUnusedPreHandDepth()
                || ((IrisDepthCopyUsage) targets).voxy$needsPreHandDepth()) {
            targets.copyPreHandDepth();
        }
    }

    @Inject(method = "beginLevelRendering", at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/systems/RenderSystem;activeTexture(I)V", shift = At.Shift.BEFORE), remap = false)
    private void voxy$injectViewportSetup(CallbackInfo ci) {
        var renderer = IGetVoxyRenderSystem.getNullable();
        if (renderer == null) return;
        renderer.refreshPipeline();
        var viewport = IrisUtil.CAPTURED_VIEWPORT_PARAMETERS;
        if (viewport != null) viewport.apply(renderer);
    }

    @Inject(method = "destroy", at = @At("HEAD"), remap = false)
    private void voxy$releaseRendererBeforeTargets(CallbackInfo ci) {
        var renderer = IGetVoxyRenderSystem.getNullable();
        if (renderer != null) renderer.releaseShaderPipeline(this.pipeline);
    }

    @Override
    public IrisShaderPatch voxy$getPatchData() {
        return this.patchData;
    }

    @Override
    public IrisVoxyRenderPipelineData voxy$getPipelineData() {
        return this.pipeline;
    }

    @Override
    public int voxy$getEmptyDepthTexture() {
        return this.getWhitePixel().getId();
    }

    @Override
    public GlSampler voxy$getDepthSampler() {
        if (this.voxy$depthSampler == null) {
            this.voxy$depthSampler = new GlSampler(false, true, false, false);
        }
        return this.voxy$depthSampler;
    }

    @Inject(method = "destroy", at = @At("TAIL"), remap = false)
    private void voxy$releaseDepthSampler(CallbackInfo ci) {
        if (this.voxy$depthSampler != null) {
            this.voxy$depthSampler.destroy();
            this.voxy$depthSampler = null;
        }
    }
}
