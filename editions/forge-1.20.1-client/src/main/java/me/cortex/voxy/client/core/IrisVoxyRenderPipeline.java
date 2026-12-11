package me.cortex.voxy.client.core;

import me.cortex.voxy.client.core.gl.Capabilities;
import me.cortex.voxy.common.util.ExceptionCleanup;

import me.cortex.voxy.client.core.gl.GlBuffer;
import me.cortex.voxy.client.core.model.ModelBakerySubsystem;
import me.cortex.voxy.client.core.rendering.Viewport;
import me.cortex.voxy.client.core.rendering.hierachical.AsyncNodeManager;
import me.cortex.voxy.client.core.rendering.hierachical.HierarchicalOcclusionTraverser;
import me.cortex.voxy.client.core.rendering.hierachical.NodeCleaner;
import me.cortex.voxy.client.core.rendering.post.FullscreenBlit;
import me.cortex.voxy.client.core.rendering.section.backend.AbstractSectionRenderer;
import me.cortex.voxy.client.core.rendering.util.DepthFramebuffer;
import me.cortex.voxy.client.core.rendering.util.UploadStream;
import me.cortex.voxy.client.iris.IrisVoxyRenderPipelineData;
import net.irisshaders.iris.shaderpack.materialmap.WorldRenderingSettings;
import org.joml.Matrix4f;
import org.lwjgl.opengl.GL30;

import java.util.List;
import java.util.function.BooleanSupplier;

import static org.lwjgl.opengl.GL11.GL_DEPTH_BUFFER_BIT;
import static org.lwjgl.opengl.GL11C.GL_SCISSOR_TEST;
import static org.lwjgl.opengl.GL11C.GL_TEXTURE_2D;
import static org.lwjgl.opengl.GL11C.glIsEnabled;
import static org.lwjgl.opengl.GL30C.*;
import static org.lwjgl.opengl.GL31.GL_UNIFORM_BUFFER;
import static org.lwjgl.opengl.GL43C.glCopyImageSubData;
import static org.lwjgl.opengl.GL45C.*;

public class IrisVoxyRenderPipeline extends AbstractRenderPipeline {
    // Units 0..6 are renderer inputs, including the optional portal surface depth on unit 6.
    private static final int PACK_SAMPLER_BASE = 7;
    private final IrisVoxyRenderPipelineData data;
    private final FullscreenBlit depthBlit;
    public final DepthFramebuffer fbTranslucent;

    private final FullscreenBlit shaderDepthHackFixTransformBlit;
    private final boolean waterDepthTest;
    private final boolean terrainDepthTest;
    private int nearOpaqueDepth;

    private final GlBuffer shaderUniforms;

    public String shadowPositionPatch() {
        return this.data.shadowPositionPatch;
    }

    public boolean usesViewportDimensions() {
        return this.data.useViewportDims;
    }

    public boolean hasTerrainDepthTest() {
        return this.terrainDepthTest;
    }

    public IrisVoxyRenderPipeline(RenderProperties properties, IrisVoxyRenderPipelineData data, AsyncNodeManager nodeManager, NodeCleaner nodeCleaner, HierarchicalOcclusionTraverser traversal, BooleanSupplier frexSupplier) {
        this(properties, data, nodeManager, nodeCleaner, traversal, frexSupplier, true);
    }

    IrisVoxyRenderPipeline(RenderProperties properties, IrisVoxyRenderPipelineData data, AsyncNodeManager nodeManager,
            NodeCleaner nodeCleaner, HierarchicalOcclusionTraverser traversal, BooleanSupplier frexSupplier, boolean primary) {
        super(properties, nodeManager, nodeCleaner, traversal, frexSupplier, data.shouldDeferTranslucency());
        try {
            this.fbTranslucent = new DepthFramebuffer(this.fb.getFormat());
            this.data = data;
            if (primary) {
                if (this.data.thePipeline != null) throw new IllegalStateException("Pipeline data already bound");
                this.data.thePipeline = this;
            }

            //Bind the drawbuffers
            var oDT = this.data.opaqueDrawTargets;
            int[] binding = new int[oDT.length];
            for (int i = 0; i < oDT.length; i++) {
                binding[i] = GL30.GL_COLOR_ATTACHMENT0+i;
                glNamedFramebufferTexture(this.fb.framebuffer.id, GL30.GL_COLOR_ATTACHMENT0+i, oDT[i], 0);
            }
            glNamedFramebufferDrawBuffers(this.fb.framebuffer.id, binding);

            var tDT = this.data.translucentDrawTargets;
            binding = new int[tDT.length];
            for (int i = 0; i < tDT.length; i++) {
                binding[i] = GL30.GL_COLOR_ATTACHMENT0+i;
                glNamedFramebufferTexture(this.fbTranslucent.framebuffer.id, GL30.GL_COLOR_ATTACHMENT0+i, tDT[i], 0);
            }
            glNamedFramebufferDrawBuffers(this.fbTranslucent.framebuffer.id, binding);

            this.fb.framebuffer.verify();
            this.fbTranslucent.framebuffer.verify();

            if (data.getUniforms() != null) {
                this.shaderUniforms = new GlBuffer(data.getUniforms().size());
            } else {
                this.shaderUniforms = null;
            }

            if (!this.data.skipShaderDepthHackFix) {
                this.shaderDepthHackFixTransformBlit = primary ? new FullscreenBlit(properties, "voxy:post/fullscreen2.vert", "voxy:post/noop.frag") : null;
            } else {
                this.shaderDepthHackFixTransformBlit = null;
            }
            this.terrainDepthTest = data.terrainDepthTest && this.shaderDepthHackFixTransformBlit != null
                    && !data.renderToVanillaDepth && !properties.isZero2One() && !properties.isReverseZ();
            this.waterDepthTest = data.waterDepthTest && this.shaderDepthHackFixTransformBlit != null && !data.renderToVanillaDepth;

            this.depthBlit = new FullscreenBlit(properties, "voxy:post/blit_texture_depth_cutout.frag");
        } catch (RuntimeException | Error failure) {
            this.releaseResources(new ExceptionCleanup(failure));
            throw failure;
        }
    }

    @Override
    public void setupExtraModelBakeryData(ModelBakerySubsystem modelService) {
        modelService.factory.setCustomBlockStateMapping(WorldRenderingSettings.INSTANCE.getBlockStateIds());
    }

    @Override
    public void free() {
        this.assertNotFreed();
        var cleanup = new ExceptionCleanup(null);
        this.releaseResources(cleanup);
        cleanup.rethrow();
    }

    private void releaseResources(ExceptionCleanup cleanup) {
        if (this.data != null && this.data.thePipeline == this) this.data.thePipeline = null;
        if (this.depthBlit != null) cleanup.run(this.depthBlit::delete);
        if (this.shaderDepthHackFixTransformBlit != null) cleanup.run(this.shaderDepthHackFixTransformBlit::delete);
        if (this.shaderUniforms != null) cleanup.run(this.shaderUniforms::free);
        if (this.fbTranslucent != null) cleanup.run(this.fbTranslucent::free);
        cleanup.run(super::free0);
    }

    @Override
    public void preSetup(Viewport<?> viewport) {
        super.preSetup(viewport);
        if (this.shaderUniforms != null) {
            //Update the uniforms
            long ptr = UploadStream.INSTANCE.uploadTo(this.shaderUniforms);
            this.data.getUniforms().updater().accept(ptr);
            UploadStream.INSTANCE.commit();
        }
    }

    @Override
    protected int setup(Viewport<?> viewport, int sourceFramebuffer, int srcWidth, int srcHeight) {
        this.fb.resize(viewport.width, viewport.height);
        this.fbTranslucent.resize(viewport.width, viewport.height);

        if (false) {//TODO: only do this if shader specifies
            //Clear the colour component
            glBindFramebuffer(GL_FRAMEBUFFER, this.fb.framebuffer.id);
            glClearColor(0, 0, 0, 0);
            glClear(GL_COLOR_BUFFER_BIT);
        }

        if (!this.data.useViewportDims) {
            srcWidth = viewport.width;
            srcHeight = viewport.height;
        }
        this.nearOpaqueDepth = this.initDepthStencil(viewport, sourceFramebuffer, this.fb.framebuffer.id,
                srcWidth, srcHeight, viewport.width, viewport.height, this.terrainDepthTest);
        return this.fb.getDepthTex().id;
    }

    @Override
    protected void postOpaquePreTranslucent(Viewport<?> viewport, int sourceFrameBuffer) {
        if (this.shaderDepthHackFixTransformBlit != null) {
            this.fb.bind();
            glEnable(GL_DEPTH_TEST);
            glColorMask(false, false, false, false);
            glDepthFunc(GL_ALWAYS);
            glStencilFunc(GL_EQUAL, 0, 0xFF);//set the depth to 1 where the mask is 0
            this.shaderDepthHackFixTransformBlit.blit();
            glStencilFunc(GL_EQUAL, 1, 0xFF);//revert the mask test
            glDepthFunc(this.properties.closerEqualDepthCompare());
            glColorMask(true, true, true, true);
        }

        glTextureBarrier();
        this.copyDepthStencil(viewport);
    }

    private void copyDepthStencil(Viewport<?> viewport) {
        if (Capabilities.INSTANCE.isGla && !glIsEnabled(GL_SCISSOR_TEST)) {
            // Both framebuffer attachments have the same format and were resized together.
            glCopyImageSubData(this.fb.getDepthTex().id, GL_TEXTURE_2D, 0, 0, 0, 0,
                    this.fbTranslucent.getDepthTex().id, GL_TEXTURE_2D, 0, 0, 0, 0,
                    viewport.width, viewport.height, 1);
        } else {
            glBlitNamedFramebuffer(this.fb.framebuffer.id, this.fbTranslucent.framebuffer.id,
                    0, 0, viewport.width, viewport.height, 0, 0, viewport.width, viewport.height,
                    GL_DEPTH_BUFFER_BIT | GL_STENCIL_BUFFER_BIT, GL_NEAREST);
        }
    }

    @Override
    protected void finish(Viewport<?> viewport, int sourceFrameBuffer, int srcWidth, int srcHeight) {
        if (this.data.renderToVanillaDepth && srcWidth == viewport.width  && srcHeight == viewport.height) {//We can only depthblit out if destination size is the same
            glColorMask(false, false, false, false);
            AbstractRenderPipeline.transformBlitDepth(this.depthBlit,
                    this.fbTranslucent.getDepthTex().id, sourceFrameBuffer,
                    viewport, new Matrix4f(viewport.vanillaProjection).mul(viewport.modelView));
            glColorMask(true, true, true, true);
        } else {
            // normally disabled by AbstractRenderPipeline but since we are skipping it we do it here
            glDisable(GL_STENCIL_TEST);
            glDisable(GL_DEPTH_TEST);
        }
    }


    @Override
    public void bindUniforms() {
        this.bindUniforms(UNIFORM_BINDING_POINT);
    }

    @Override
    public void bindUniforms(int bindingPoint) {
        if (this.shaderUniforms != null) {
            GL30.glBindBufferBase(GL_UNIFORM_BUFFER, bindingPoint, this.shaderUniforms.id);// todo: dont randomly select this to 5
        }
    }

    private void doBindings() {
        this.bindUniforms();
        if (this.data.getSsboSet() != null) {
            this.data.getSsboSet().bindingFunction().accept(10);
        }
        if (this.data.getImageSet() != null) {
            this.data.getImageSet().bindingFunction().accept(PACK_SAMPLER_BASE);
        }
    }
    @Override
    public void setupAndBindOpaque(Viewport<?> viewport) {
        if (viewport.portalDraw != null) {
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, viewport.portalDraw.framebuffer());
            this.doBindings();
            return;
        }
        this.fb.bind();
        if (this.terrainDepthTest) {
            glStencilFunc(GL_ALWAYS, 1, 0xFF);
        }
        this.doBindings();
    }

    private void bindNearOpaqueDepth() {
        glBindTextureUnit(3, this.nearOpaqueDepth);
        glBindSampler(3, 0);
    }

    @Override
    public void setupAndBindTranslucent(Viewport<?> viewport) {
        this.fbTranslucent.bind();
        if (this.waterDepthTest) {
            // The water shader compares against the real opaque depth. The stencil
            // only records that an opaque surface exists somewhere on the ray.
            glStencilFunc(GL_ALWAYS, 1, 0xFF);
            this.bindNearOpaqueDepth();
        }
        this.doBindings();
        if (this.data.getBlender() != null) {
            this.data.getBlender().run();
        }
    }

    @Override
    public void addDebug(List<String> debug) {
        debug.add("Using: " + this.getClass().getSimpleName());
        super.addDebug(debug);
    }

    private static final int UNIFORM_BINDING_POINT = 7;//TODO make ths binding point... not randomly 5

    private StringBuilder buildGenericShaderHeader(AbstractSectionRenderer<?, ?> renderer, String input) {
        StringBuilder builder = new StringBuilder(input).append("\n\n\n");

        if (this.data.getUniforms() != null) {
            builder.append("layout(binding = "+UNIFORM_BINDING_POINT+", std140) uniform ShaderUniformBindings ")
                    .append(this.data.getUniforms().layout())
                    .append(";\n\n");
        }

        if (this.data.getSsboSet() != null) {
            builder.append("#define BUFFER_BINDING_INDEX_BASE 10\n");//TODO: DONT RANDOMLY MAKE THIS 10
            builder.append(this.data.getSsboSet().layout()).append("\n\n");
        }

        if (this.data.getImageSet() != null) {
            builder.append("#define BASE_SAMPLER_BINDING_INDEX ").append(PACK_SAMPLER_BASE).append('\n');
            builder.append(this.data.getImageSet().layout()).append("\n\n");
        }

        return builder.append("\n\n");
    }



    @Override
    public String patchOpaqueShader(AbstractSectionRenderer<?, ?> renderer, String input) {
        var builder = this.buildGenericShaderHeader(renderer, input);
        var patch = this.data.opaqueFragPatch();

        return finishFragmentPatch(builder, input, patch);
    }

    @Override
    public String patchTranslucentShader(AbstractSectionRenderer<?, ?> renderer, String input) {
        var patch = this.data.translucentFragPatch();
        if (patch == null) return null;

        var builder = this.buildGenericShaderHeader(renderer, input);
        if (patch.contains("voxyPortalTranslucentId")) {
            builder.insert(input.indexOf('\n') + 1, "#define VOXY_PORTAL_TRANSLUCENCY\n");
            if (patch.contains("voxyPortalSegmentEnd(")) {
                builder.insert(input.indexOf('\n') + 1, "#define VOXY_PORTAL_ANCESTORS\n");
            }
        }
        if (this.waterDepthTest) {
            builder.insert(input.indexOf('\n') + 1, "#define VOXY_WATER_DEPTH_TEST\n");
        }
        return finishFragmentPatch(builder, input, patch);
    }

    private static String finishFragmentPatch(StringBuilder builder, String input, String patch) {
        if (patch.contains("voxy_applyLodDebugTint(")) {
            builder.insert(input.indexOf('\n') + 1, "#define VOXY_PACK_APPLIES_LOD_DEBUG_TINT\n");
        }
        return builder.append(patch).toString();
    }

    public boolean supportsPortalGbuffer() {
        return this.data.opaqueFragPatch().contains("voxyPortalId");
    }

    @Override
    public boolean hasTAA() {
        return this.data.TAA != null;
    }

    @Override
    public String taaFunction(String functionName) {
        return this.taaFunction(UNIFORM_BINDING_POINT, functionName);
    }

    @Override
    public String taaFunction(int uboBindingPoint, String functionName) {
        if (this.data.TAA == null) {
            return null;
        }

        var builder = new StringBuilder();

        if (this.data.getUniforms() != null) {
            builder.append("layout(binding = "+uboBindingPoint+", std140) uniform ShaderUniformBindings ")
                    .append(this.data.getUniforms().layout())
                    .append(";\n\n");
        }

        builder.append("vec2 ").append(functionName).append("()\n");
        builder.append(this.data.TAA);
        builder.append("\n");
        return builder.toString();
    }

    @Override
    public float[] getRenderScalingFactor() {
        return this.data.resolutionScale;
    }
}
