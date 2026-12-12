package me.cortex.voxy.client.iris;

import me.cortex.voxy.client.core.IGetVoxyRenderSystem;
import net.irisshaders.iris.gl.sampler.SamplerHolder;
import net.irisshaders.iris.gl.texture.TextureType;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;

public class VoxySamplers {
    public static void addSamplers(IrisRenderingPipeline pipeline, SamplerHolder samplers) {
        // Oculus 在构造管线时注册 sampler，此时 Voxy 的 pipeline data 尚未建立。
        boolean opaque = samplers.hasSampler("vxDepthTexOpaque");
        boolean translucent = samplers.hasSampler("vxDepthTexTrans");
        if (!opaque && !translucent) return;
        var sampler = ((IGetIrisVoxyPipelineData) pipeline).voxy$getDepthSampler();
        if (opaque) {
            samplers.addDynamicSampler(TextureType.TEXTURE_2D, () -> depthTexture(pipeline, false),
                    sampler, "vxDepthTexOpaque");
        }
        if (translucent) {
            samplers.addDynamicSampler(TextureType.TEXTURE_2D, () -> depthTexture(pipeline, true),
                    sampler, "vxDepthTexTrans");
        }
    }

    private static int depthTexture(IrisRenderingPipeline pipeline, boolean translucent) {
        var iris = (IGetIrisVoxyPipelineData) pipeline;
        var data = iris.voxy$getPipelineData();
        if (IGetVoxyRenderSystem.getNullable() == null || data == null || data.thePipeline == null) {
            return iris.voxy$getEmptyDepthTexture();
        }
        var framebuffer = translucent ? data.thePipeline.fbTranslucent : data.thePipeline.fb;
        var depth = framebuffer.getDepthTex();
        return depth == null ? iris.voxy$getEmptyDepthTexture() : depth.id;
    }
}
