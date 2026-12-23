package me.cortex.voxy.client.core.rendering.section.backend.mdic;

import me.cortex.voxy.client.LodWorkTrace;
import me.cortex.voxy.common.util.ExceptionCleanup;


import me.cortex.voxy.client.RenderStatistics;
import me.cortex.voxy.client.VoxyClient;
import me.cortex.voxy.client.VoxyKeyBindings;
import me.cortex.voxy.client.compat.PlanetTerrainBatches;
import me.cortex.voxy.client.core.AbstractRenderPipeline;
import me.cortex.voxy.client.core.NormalRenderPipeline;
import me.cortex.voxy.client.core.IrisVoxyRenderPipeline;
import me.cortex.voxy.client.core.PortalLodDraw;
import me.cortex.voxy.client.core.rendering.hierachical.HierarchicalOcclusionTraverser;
import me.cortex.voxy.client.core.gl.Capabilities;
import me.cortex.voxy.client.core.gl.GlBuffer;
import me.cortex.voxy.client.core.gl.GlVertexArray;
import me.cortex.voxy.client.core.gl.shader.Shader;
import me.cortex.voxy.client.core.gl.shader.ShaderLoader;
import me.cortex.voxy.client.core.gl.shader.ShaderType;
import me.cortex.voxy.client.core.model.ModelStore;
import me.cortex.voxy.client.core.rendering.section.backend.AbstractSectionRenderer;
import me.cortex.voxy.client.core.rendering.section.geometry.BasicSectionGeometryData;
import me.cortex.voxy.client.core.rendering.util.DownloadStream;
import me.cortex.voxy.client.core.rendering.util.LightMapHelper;
import me.cortex.voxy.client.core.rendering.util.SharedIndexBuffer;
import me.cortex.voxy.client.core.rendering.util.UploadStream;
import me.cortex.voxy.client.core.util.GPUTiming;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.world.WorldEngine;
import net.minecraft.client.Minecraft;
import net.minecraft.core.Direction;
import org.joml.Matrix4f;
import org.lwjgl.system.MemoryUtil;

import java.util.List;

import static me.cortex.voxy.client.core.util.NativeUniforms.writeNative;
import static org.lwjgl.opengl.ARBIndirectParameters.GL_PARAMETER_BUFFER_ARB;
import static org.lwjgl.opengl.ARBIndirectParameters.glMultiDrawElementsIndirectCountARB;
import static org.lwjgl.opengl.GL11.*;
import static org.lwjgl.opengl.GL20C.glGetUniformLocation;
import static org.lwjgl.opengl.GL20C.glUniform1f;
import static org.lwjgl.opengl.GL30C.glUniform1ui;
import static org.lwjgl.opengl.GL15.GL_ELEMENT_ARRAY_BUFFER;
import static org.lwjgl.opengl.GL15.glBindBuffer;
import static org.lwjgl.opengl.GL30.glBindBufferBase;
import static org.lwjgl.opengl.GL30.glBindVertexArray;
import static org.lwjgl.opengl.GL30.glClearBufferiv;
import static org.lwjgl.opengl.GL31.GL_UNIFORM_BUFFER;
import static org.lwjgl.opengl.GL33.glBindSampler;
import static org.lwjgl.opengl.GL40C.GL_DRAW_INDIRECT_BUFFER;
import static org.lwjgl.opengl.GL42.glMemoryBarrier;
import static org.lwjgl.opengl.GL43.*;
import static org.lwjgl.opengl.GL45.glBindTextureUnit;
import static org.lwjgl.opengl.NVRepresentativeFragmentTest.GL_REPRESENTATIVE_FRAGMENT_TEST_NV;

/** 1.20.1 Forge 的 MDIC 区段渲染器；间接命令分区必须与 compute shader 对齐。 */
public class MDICSectionRenderer extends AbstractSectionRenderer<MDICViewport, BasicSectionGeometryData> {
    public static final Factory<MDICViewport, BasicSectionGeometryData> FACTORY = AbstractSectionRenderer.Factory.create(MDICSectionRenderer.class);

    // 三类间接命令的容量和偏移由 GPU 生成器共同约定。
    public static final int OPAQUE_DRAW_COUNT = 400_000;
    public static final int TRANSLUCENT_DRAW_COUNT = 100_000;
    public static final int TEMPORAL_DRAW_COUNT = 100_000;
    private static final int TRANSLUCENT_OFFSET = OPAQUE_DRAW_COUNT;
    private static final int TEMPORAL_OFFSET = TRANSLUCENT_OFFSET + TRANSLUCENT_DRAW_COUNT;
    private static final int TRANSLUCENT_DISTANCE_BUCKETS = 1024;
    private static final int STATISTICS_BUFFER_BINDING = 8;
    private static final int OPAQUE_COVERAGE_BIT = 4;
    private static final int DRAW_TRACE_BINDING = 10;
    private static final int DRAW_TRACE_CAPACITY = 8192;
    private static final int[] CLEAR_STENCIL = {0};
    private final Shader terrainShader;
    private final int opaqueLightmapAtlas;
    private final int translucentLightmapAtlas;
    private final boolean supportsPortalGbuffer;
    private final int portalId;
    private boolean portalUniformsBound;
    private final int portalTranslucentId;
    private final int portalDepthProjection;
    private boolean portalTranslucentUniformsBound;
    private final Shader shadowShader;
    private Shader portalShadowShader;
    private final Shader translucentTerrainShader;

    private final Shader commandGenShader;

    private final Shader prepShader;

    private final Shader cullShader;

    private final Shader prefixSumShader;

    private final Shader translucentGenShader;

    private final GlBuffer uniform;
    private final GlBuffer distanceCountBuffer;

    // 调试统计只在开关开启时读取，但缓冲大小固定以保持 shader ABI。
    private final GlBuffer statisticsBuffer;
    private final GlBuffer drawTraceBuffer;

    private final AbstractRenderPipeline pipeline;
    private final float fluidDatumY;
    private final String shadowBoundsPatch;
    public MDICSectionRenderer(AbstractRenderPipeline pipeline, ModelStore modelStore, BasicSectionGeometryData geometryData) {
        super(pipeline.properties, modelStore, geometryData);
        try {
            String shadowPosition = pipeline instanceof IrisVoxyRenderPipeline iris ? iris.shadowPositionPatch() : null;
            this.shadowBoundsPatch = shadowPosition != null && shadowPosition.contains("vec4 voxyShadowBounds(")
                    && shadowPosition.contains("float voxyShadowReceiverEdge(")
                    ? shadowPosition : null;
            var commandBuilder = Shader.make()
                    .define("TRANSLUCENT_WRITE_BASE", TRANSLUCENT_DISTANCE_BUCKETS)
                    .define("TEMPORAL_OFFSET", TEMPORAL_OFFSET)
                    .define("SHARED_INDEX_QUAD_CAPACITY", SharedIndexBuffer.QUAD_INDEX_CAPACITY)
                    .defineIf("VOXY_DIRECT_TARGETS", pipeline.getDirectTerrain() != null)

                    .define("TRANSLUCENT_DISTANCE_BUFFER_BINDING", 7)

                    .defineIf("HAS_STATISTICS", RenderStatistics.enabled)
                    .defineIf("STATISTICS_BUFFER_BINDING", RenderStatistics.enabled, STATISTICS_BUFFER_BINDING)

                    .defineIf("VOXY_DRAW_TRACE", LodWorkTrace.ENABLED)
                    .defineIf("VOXY_DRAW_TRACE_BINDING", LodWorkTrace.ENABLED, DRAW_TRACE_BINDING)
                    .defineIf("VOXY_DRAW_TRACE_CAPACITY", LodWorkTrace.ENABLED, DRAW_TRACE_CAPACITY)
                    .defineIf("VOXY_SHADOW_BOUNDS", this.shadowBoundsPatch != null);
            var commandSource = ShaderLoader.parse("voxy:lod/gl46/cmdgen.comp");
            this.commandGenShader = commandBuilder.addSource(ShaderType.COMPUTE,
                    this.shadowBoundsPatch == null ? commandSource : commandSource + "\n" + this.shadowBoundsPatch).compile();
            this.prepShader = Shader.make()
                    .define("TRANSLUCENT_DISTANCE_BUCKETS", TRANSLUCENT_DISTANCE_BUCKETS)
                    .defineIf("VOXY_DRAW_TRACE_BINDING", LodWorkTrace.ENABLED, DRAW_TRACE_BINDING)
                    .add(ShaderType.COMPUTE, "voxy:lod/gl46/prep.comp")
                    .compile();
            this.prefixSumShader = Shader.make()
                    //Use subgroup prefix sum if possible otherwise use dodgy... slow prefix sum
                    .add(ShaderType.COMPUTE, Capabilities.INSTANCE.subgroup?"voxy:util/prefixsum/inital3.comp":"voxy:util/prefixsum/simple.comp")
                    .define("IO_BUFFER", 0)
                    .compile();
            this.translucentGenShader = Shader.make()
                    .add(ShaderType.COMPUTE, "voxy:lod/gl46/buildtranslucents.comp")
                    .define("TRANSLUCENT_WRITE_BASE", TRANSLUCENT_DISTANCE_BUCKETS)
                    .define("TRANSLUCENT_DISTANCE_BUFFER_BINDING", 5)
                    .define("TRANSLUCENT_OFFSET", TRANSLUCENT_OFFSET)

                    .compile();
            this.uniform = new GlBuffer(1024).zero();
            this.distanceCountBuffer = new GlBuffer(4L * (TRANSLUCENT_DISTANCE_BUCKETS + TRANSLUCENT_DRAW_COUNT)).zero();
            this.statisticsBuffer = new GlBuffer(1024).zero();
            this.drawTraceBuffer = LodWorkTrace.ENABLED ? new GlBuffer(8L + DRAW_TRACE_CAPACITY * 12L).zero() : null;
            this.pipeline = pipeline;
            this.supportsPortalGbuffer = pipeline instanceof IrisVoxyRenderPipeline iris && iris.supportsPortalGbuffer();
            var level = Minecraft.getInstance().level;
            this.fluidDatumY = level == null ? -1.0e9f : level.getSeaLevel() - (7.0f / 64.0f);
            //The pipeline can be used to transform the renderer in abstract ways

            String vertex = ShaderLoader.parse("voxy:lod/gl46/quads3.vert");
            if (shadowPosition != null) {
                this.shadowShader = this.buildShadowShader(vertex, shadowPosition, this.shadowBoundsPatch != null,
                                !Boolean.getBoolean("voxy.debug.disableExactShadowDepth"))
                        .name("Voxy sunlight casters");
            } else {
                this.shadowShader = null;
            }
            String taa = pipeline.taaFunction("taaShift");
            if (taa != null) {
                vertex += "\n"+taa;//inject it at the end
            }
            var builder = Shader.make()
                    .apply(this.properties::apply)
                    .defineIf("TAA_PATCH", taa != null)
                    .defineIf("VOXY_NATIVE_FACE_LIGHTMAP", pipeline instanceof NormalRenderPipeline)
                    .defineIf("VOXY_PORTAL_GBUFFER", this.supportsPortalGbuffer)
                    .defineIf("VOXY_DIRECT_TARGETS", pipeline.getDirectTerrain() != null)
                    .defineIf("DEBUG_RENDER", false)

                    //.defineIf("USE_NV_JANK", Capabilities.INSTANCE.isNvidia)//TODO: fix use capability to try compile the jank thing to see if it can be and use that

                    //.defineIf("USE_NV_BARRY", Capabilities.INSTANCE.nvBarryCoords)

                    .addSource(ShaderType.VERTEX, vertex);

            //Apply per face tinting
            addDirectionalFaceTint(builder, Minecraft.getInstance().level);

            String frag = ShaderLoader.parse("voxy:lod/gl46/quads.frag");

            String opaqueFrag = pipeline.patchOpaqueShader(this, frag);
            opaqueFrag = opaqueFrag==null?frag:opaqueFrag;

            //TODO: find a more robust/nicer way todo this
            this.terrainShader = tryCompilePatchedOrNormal(builder, opaqueFrag, frag);
            this.opaqueLightmapAtlas = glGetUniformLocation(this.terrainShader.id(), "voxyUseFaceLightmap");
            this.portalId = this.supportsPortalGbuffer ? glGetUniformLocation(this.terrainShader.id(), "voxyPortalId") : -1;

            String translucentFrag = pipeline.patchTranslucentShader(this, frag);
            translucentFrag = translucentFrag==null?frag:translucentFrag;

            this.translucentTerrainShader = tryCompilePatchedOrNormal(builder.define("TRANSLUCENT"), translucentFrag, frag);
            this.translucentLightmapAtlas = glGetUniformLocation(this.translucentTerrainShader.id(), "voxyUseFaceLightmap");
            this.portalTranslucentId = glGetUniformLocation(this.translucentTerrainShader.id(), "voxyPortalTranslucentId");
            this.portalDepthProjection = glGetUniformLocation(this.translucentTerrainShader.id(), "voxyPortalDepthProjection");

            if (this.pipeline.hasTAA()) {
                this.cullShader = Shader.make()
                        .apply(this.properties::apply)
                        .addSource(ShaderType.VERTEX, ShaderLoader.parse("voxy:lod/gl46/cull/raster.vert")+"\n\n\n\n"+pipeline.taaFunction("getTAA"))
                        .define("TAA")
                        .add(ShaderType.FRAGMENT, "voxy:lod/gl46/cull/raster.frag")
                        .compile();
            } else {
                this.cullShader = Shader.make()
                        .apply(this.properties::apply)
                        .add(ShaderType.VERTEX, "voxy:lod/gl46/cull/raster.vert")
                        .add(ShaderType.FRAGMENT, "voxy:lod/gl46/cull/raster.frag")
                        .compile();
            }
        } catch (RuntimeException | Error failure) {
            this.releaseResources(new ExceptionCleanup(failure));
            throw failure;
        }
    }

    private void uploadUniformBuffer(MDICViewport viewport) {
        this.uploadUniformBuffer(viewport, false);
    }

    private void uploadUniformBuffer(MDICViewport viewport, boolean linearShadow) {
        long ptr = UploadStream.INSTANCE.upload(this.uniform, 0, 1024);
        viewport.planetFrames.write(ptr);

        var mat = viewport.isShadowPass()
                ? viewport.vanillaProjection.mul(viewport.modelView, new Matrix4f())
                : new Matrix4f(viewport.MVP);
        mat.translate(-viewport.innerTranslation.x, -viewport.innerTranslation.y, -viewport.innerTranslation.z);
        writeNative(ptr, mat); ptr += 4*4*4;

        writeNative(ptr, viewport.section); ptr += 4*3;

        if (viewport.frameId<0) {
            Logger.error("Frame ID negative, this will cause things to break, wrapping around");
            viewport.frameId &= 0x7fffffff;
        }
        MemoryUtil.memPutInt(ptr, viewport.frameId&0x7fffffff); ptr += 4;
        writeNative(ptr, viewport.innerTranslation); ptr += 4*3;
        MemoryUtil.memPutFloat(ptr, this.fluidDatumY); ptr += 4;
        float near = Math.max(16, Minecraft.getInstance().options.getEffectiveRenderDistance() * 16);
        float streamedRadius = me.cortex.voxy.client.network.ClientLodStream.clampRadius(
                me.cortex.voxy.client.config.VoxyConfig.CONFIG.getLodRenderDistanceBlocks());
        MemoryUtil.memPutFloat(ptr, me.cortex.voxy.client.network.ClientLodStream.hasScope()
                ? streamedRadius * streamedRadius : -1.0f); ptr += 4;
        MemoryUtil.memPutInt(ptr, viewport.isShadowPass() ? HierarchicalOcclusionTraverser.MAX_SHADOW_SECTIONS : 0); ptr += 4;
        MemoryUtil.memPutInt(ptr, linearShadow ? 1 : 0); ptr += 4;
        ptr += 4; // std140 aligns worldCurveData to 16 bytes.
        int curveRatio = me.cortex.voxy.client.config.VoxyConfig.CONFIG.earthCurveRatio;
        MemoryUtil.memPutFloat(ptr, curveRatio >= 50 ? 6371000.0f / curveRatio : 0.0f); ptr += 4;
        MemoryUtil.memPutFloat(ptr, Math.max(near - 16, 16)); ptr += 4;
        MemoryUtil.memPutFloat(ptr, 0.0f); ptr += 4;
        MemoryUtil.memPutFloat(ptr, 0.0f); ptr += 4;

        var config = me.cortex.voxy.client.config.VoxyConfig.CONFIG;
        float far = config.distantTrackMaxChunks == 0 ? config.getLodRenderDistanceBlocks() : config.distantTrackMaxChunks * 16;
        MemoryUtil.memPutFloat(ptr, me.cortex.voxy.client.compat.distant.TrackLodReplacement.enabled() ? 1 : 0); ptr += 4;
        MemoryUtil.memPutFloat(ptr, near * near); ptr += 4;
        MemoryUtil.memPutFloat(ptr, far * far); ptr += 4;
        MemoryUtil.memPutFloat(ptr, 0); ptr += 4;
        MemoryUtil.memPutInt(ptr, !viewport.isShadowPass() && VoxyKeyBindings.isLodTintHeld() ? 1 : 0);
        ptr += 16; // std140 aligns the next vector to 16 bytes.
        if (viewport.isShadowPass()) {
            if (viewport.shadowFullReceiverCoverage) MemoryUtil.memSet(ptr, 0, 64);
            else me.cortex.voxy.client.core.rendering.ShadowReceiverFrustum.write(viewport, ptr);
            ptr += 64;
            MemoryUtil.memPutInt(ptr, viewport.shadowDirtyTiles == null ? 0 : viewport.width);
        }
        UploadStream.INSTANCE.commit();
    }


    private void bindRenderingBuffers(MDICViewport viewport, int lightmapAtlasUniform) {
        glBindBufferBase(GL_UNIFORM_BUFFER, 0, this.uniform.id);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 1, this.geometryManager.getGeometryBuffer().id);
        me.cortex.voxy.client.compat.distant.TrackLodReplacement.bind();
        this.modelStore.bind(3, 4, 0);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 5, viewport.positionScratchBuffer.id);
        int atlas = lightmapAtlasUniform < 0 || viewport.portalDraw != null ? 0
                : PlanetTerrainBatches.nativeLightmapAtlas(Minecraft.getInstance().level);
        if (lightmapAtlasUniform >= 0) glUniform1i(lightmapAtlasUniform, atlas == 0 ? 0 : 1);
        if (atlas == 0) LightMapHelper.bind(1);
        else LightMapHelper.bind(1, atlas);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 6, viewport.nearTerrainSections.id);
        if (this.pipeline.getDirectTerrain() != null) this.pipeline.getDirectTerrain().bind();

        glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, SharedIndexBuffer.INSTANCE.id());
        glBindBuffer(GL_DRAW_INDIRECT_BUFFER, viewport.drawCallBuffer.id);
        glBindBuffer(GL_PARAMETER_BUFFER_ARB, viewport.drawCountCallBuffer.id);
    }

    private void renderTerrain(MDICViewport viewport, long indirectOffset, long drawCountOffset, int maxDrawCount,
                               boolean temporal) {
        //RenderLayer.getCutoutMipped().startDrawing();


        glDisable(GL_CULL_FACE);
        glDisable(GL_BLEND);
        glEnable(GL_DEPTH_TEST);
        boolean testNearDepth = viewport.portalDraw == null
                && this.pipeline instanceof IrisVoxyRenderPipeline iris && iris.hasTerrainDepthTest();
        glDepthFunc(testNearDepth ? this.properties.closerDepthCompare() : this.properties.closerEqualDepthCompare());
        this.terrainShader.bind();
        if (viewport.portalDraw != null && this.portalId >= 0) {
            viewport.portalDraw.bind(this.terrainShader, this.portalId);
            this.portalUniformsBound = true;
        } else if (this.portalUniformsBound) {
            glUniform1ui(this.portalId, 0);
            this.portalUniformsBound = false;
        }
        glBindVertexArray(GlVertexArray.STATIC_VAO);//Needs to be before binding
        this.pipeline.setupAndBindOpaque(viewport);
        int nearMask = testNearDepth ? 0 : 1;
        if (temporal) {
            // Fill newly visible pixels without replacing part of the previous
            // mesh on the same frame. The next frame draws the new selection.
            glStencilFunc(GL_EQUAL, 1, nearMask | OPAQUE_COVERAGE_BIT);
        } else {
            glStencilMask(OPAQUE_COVERAGE_BIT);
            glStencilFunc(GL_EQUAL, 1 | OPAQUE_COVERAGE_BIT, nearMask);
            glStencilOp(GL_KEEP, GL_KEEP, GL_REPLACE);
        }
        this.bindRenderingBuffers(viewport, this.opaqueLightmapAtlas);

        glMemoryBarrier(GL_COMMAND_BARRIER_BIT|GL_SHADER_STORAGE_BARRIER_BIT);//Barrier everything is needed
        glProvokingVertex(GL_FIRST_VERTEX_CONVENTION);

        if (VoxyClient.getOcclusionDebugState()==3) {
            glPolygonMode(GL_FRONT_AND_BACK, GL_LINE);
        }
        glMultiDrawElementsIndirectCountARB(GL_TRIANGLES, GL_UNSIGNED_SHORT, indirectOffset, drawCountOffset, maxDrawCount, 0);
        if (!temporal) {
            glStencilOp(GL_KEEP, GL_KEEP, GL_KEEP);
            glStencilMask(0xFF);
        }
        if (VoxyClient.getOcclusionDebugState()==3) {
            glPolygonMode(GL_FRONT_AND_BACK, GL_FILL);
        }

        glEnable(GL_CULL_FACE);
        glBindVertexArray(0);
        glBindSampler(0, 0);
        glBindTextureUnit(0, 0);
        glBindSampler(1, 0);
        glBindTextureUnit(1, 0);

        //RenderLayer.getCutoutMipped().endDrawing();
    }

    public boolean supportsPortalDraw() {
        return this.portalId >= 0;
    }

    @Override
    // ---- 绘制与 GPU 缓冲绑定 ------------------------------------------

    public void renderOpaque(MDICViewport viewport) {
        if (this.geometryManager.getSectionCount() == 0) return;

        this.uploadUniformBuffer(viewport);

        this.renderTerrain(viewport, 0, 4*3,
                Math.min((int)(this.geometryManager.getSectionCount()*4.4+128), OPAQUE_DRAW_COUNT), false);
    }

    @Override
    public void renderTranslucent(MDICViewport viewport) {
        if (this.geometryManager.getSectionCount() == 0) return;

        glEnable(GL_BLEND);
        glBlendFuncSeparate(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA, GL_ONE, GL_ONE_MINUS_SRC_ALPHA);

        glDisable(GL_CULL_FACE);
        glEnable(GL_DEPTH_TEST);
        glDepthFunc(this.properties.closerEqualDepthCompare());
        this.translucentTerrainShader.bind();
        if (this.portalTranslucentUniformsBound) {
            glUniform1ui(this.portalTranslucentId, 0);
            this.portalTranslucentUniformsBound = false;
        }
        glBindVertexArray(GlVertexArray.STATIC_VAO);//Needs to be before binding
        this.pipeline.setupAndBindTranslucent(viewport);
        this.drawTranslucentList(viewport);

        glEnable(GL_CULL_FACE);
        glBindVertexArray(0);
        glBindSampler(0, 0);
        glBindTextureUnit(0, 0);
        glBindSampler(1, 0);
        glBindTextureUnit(1, 0);

        glDisable(GL_BLEND);
    }

    public boolean supportsPortalTranslucency() {
        return this.portalTranslucentId >= 0;
    }

    public void renderPortalTranslucent(MDICViewport viewport, PortalLodDraw draw, int opaqueDepth, int lodDistances,
                                        int contexts, float depthProjection) {
        this.uploadUniformBuffer(viewport);
        this.translucentTerrainShader.bind();
        draw.bind(this.translucentTerrainShader, this.portalTranslucentId, opaqueDepth);
        this.portalTranslucentUniformsBound = true;
        glUniform1f(this.portalDepthProjection, depthProjection);
        glBindTextureUnit(2, lodDistances);
        glBindSampler(2, 0);
        glBindTextureUnit(3, contexts);
        glBindSampler(3, 0);
        glBindVertexArray(GlVertexArray.STATIC_VAO);
        this.drawTranslucentList(viewport);
    }

    private void drawTranslucentList(MDICViewport viewport) {
        this.bindRenderingBuffers(viewport, this.translucentLightmapAtlas);
        glMemoryBarrier(GL_COMMAND_BARRIER_BIT | GL_SHADER_STORAGE_BARRIER_BIT);
        glProvokingVertex(GL_FIRST_VERTEX_CONVENTION);
        glMultiDrawElementsIndirectCountARB(GL_TRIANGLES, GL_UNSIGNED_SHORT, TRANSLUCENT_OFFSET * 5L * 4,
                4 * 4, Math.min(this.geometryManager.getSectionCount(), TRANSLUCENT_DRAW_COUNT), 0);
    }

    @Override
    // ---- Compute 建令与时序同步 ---------------------------------------

    public void buildDrawCalls(MDICViewport viewport) {
        if (this.geometryManager.getSectionCount() == 0) return;
        this.uploadUniformBuffer(viewport);
        this.prepareDrawCalls(viewport);

        GPUTiming.INSTANCE.marker("OT");
        if (this.pipeline.getDirectTerrain() == null) {
            // The legacy opaque and temporal passes share visibility history.
            // Direct targets use the traversal's current frustum and Hi-Z result.
            this.cullShader.bind();
            if (this.pipeline.hasTAA()) this.pipeline.bindUniforms();//Used for shader TAA
            if (Capabilities.INSTANCE.repFragTest) {
                glEnable(GL_REPRESENTATIVE_FRAGMENT_TEST_NV);
            }
            glBindVertexArray(GlVertexArray.STATIC_VAO);
            glBindBufferBase(GL_UNIFORM_BUFFER, 0, this.uniform.id);
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 1, this.geometryManager.getMetadataBuffer().id);
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 2, viewport.visibilityBuffer.id);
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 3, viewport.indirectLookupBuffer.id);
            glBindBuffer(GL_DRAW_INDIRECT_BUFFER, viewport.drawCountCallBuffer.id);
            glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, SharedIndexBuffer.INSTANCE.id());
            glEnable(GL_DEPTH_TEST);
            glDepthFunc(this.properties.closerEqualDepthCompare());
            glColorMask(false, false, false, false);
            glDepthMask(false);
            glMemoryBarrier(GL_SHADER_STORAGE_BARRIER_BIT|GL_COMMAND_BARRIER_BIT);
            glDrawElementsIndirect(GL_TRIANGLES, GL_UNSIGNED_BYTE, 6*4);
            glDepthMask(true);
            glColorMask(true, true, true, true);
            glDisable(GL_DEPTH_TEST);
            if (Capabilities.INSTANCE.repFragTest) {
                glDisable(GL_REPRESENTATIVE_FRAGMENT_TEST_NV);
            }
        }

        GPUTiming.INSTANCE.marker("CG");

        this.generateDrawCalls(viewport);

        GPUTiming.INSTANCE.marker("TS");
        this.buildTranslucentDrawCalls(viewport);
    }

    private void prepareDrawCalls(MDICViewport viewport) {
        this.prepShader.bind();
        glBindBufferBase(GL_UNIFORM_BUFFER, 0, this.uniform.id);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 1, viewport.drawCountCallBuffer.id);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 2, viewport.getRenderList().id);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 7, this.distanceCountBuffer.id);
        if (this.drawTraceBuffer != null) {
            this.drawTraceBuffer.zero();
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, DRAW_TRACE_BINDING, this.drawTraceBuffer.id);
        }
        glMemoryBarrier(GL_SHADER_STORAGE_BARRIER_BIT);
        glDispatchCompute(1, 1, 1);
        glMemoryBarrier(GL_SHADER_STORAGE_BARRIER_BIT | GL_COMMAND_BARRIER_BIT);
    }

    private void generateDrawCalls(MDICViewport viewport) {
        this.commandGenShader.bind();
        glBindBufferBase(GL_UNIFORM_BUFFER, 0, this.uniform.id);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 1, viewport.drawCallBuffer.id);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 2, viewport.drawCountCallBuffer.id);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 3, this.geometryManager.getMetadataBuffer().id);
        var directTerrain = this.pipeline.getDirectTerrain();
        if (directTerrain == null) glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 4, viewport.visibilityBuffer.id);
        else directTerrain.bind(4);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 5, viewport.indirectLookupBuffer.id);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 6, viewport.positionScratchBuffer.id);

        if (RenderStatistics.enabled) {
            this.statisticsBuffer.zero();
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, STATISTICS_BUFFER_BINDING, this.statisticsBuffer.id);
        }

        glBindBuffer(GL_DISPATCH_INDIRECT_BUFFER, viewport.drawCountCallBuffer.id);
        glMemoryBarrier(GL_SHADER_STORAGE_BARRIER_BIT);
        if (this.drawTraceBuffer != null) {
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, DRAW_TRACE_BINDING, this.drawTraceBuffer.id);
        }
        glDispatchComputeIndirect(0);
        glMemoryBarrier(GL_COMMAND_BARRIER_BIT|GL_SHADER_STORAGE_BARRIER_BIT);

        if (this.drawTraceBuffer != null && !viewport.isShadowPass()) {
            int renderer = LodWorkTrace.renderer();
            long submitted = System.nanoTime();
            DownloadStream.INSTANCE.download(this.drawTraceBuffer, data -> {
                int count = MemoryUtil.memGetInt(data.address);
                int inputCount = MemoryUtil.memGetInt(data.address + 4);
                int rows = Math.min(count, DRAW_TRACE_CAPACITY);
                LodWorkTrace.drawFrame(renderer, submitted, inputCount, count, rows, data.address + 8);
            });
        }

        if (RenderStatistics.enabled && !viewport.isShadowPass()) {
            DownloadStream.INSTANCE.download(this.statisticsBuffer, down->{
                final int LAYERS = WorldEngine.MAX_LOD_LAYER+1;
                for (int i = 0; i < LAYERS; i++) {
                    RenderStatistics.visibleSections[i] = MemoryUtil.memGetInt(down.address+i*4L);
                }

                for (int i = 0; i < LAYERS; i++) {
                    RenderStatistics.quadCount[i] = MemoryUtil.memGetInt(down.address+LAYERS*4L+i*4L);
                }
            });
        }
    }

    private void buildTranslucentDrawCalls(MDICViewport viewport) {
        this.prefixSumShader.bind();
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 0, this.distanceCountBuffer.id);
        glMemoryBarrier(GL_SHADER_STORAGE_BARRIER_BIT);//Am unsure if is needed
        glDispatchCompute(1,1,1);
        glMemoryBarrier(GL_SHADER_STORAGE_BARRIER_BIT);

        this.translucentGenShader.bind();
        glBindBufferBase(GL_UNIFORM_BUFFER, 0, this.uniform.id);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 1, viewport.drawCallBuffer.id);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 2, viewport.drawCountCallBuffer.id);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 3, this.geometryManager.getMetadataBuffer().id);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 4, viewport.indirectLookupBuffer.id);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 5, this.distanceCountBuffer.id);

        glBindBuffer(GL_DISPATCH_INDIRECT_BUFFER, viewport.drawCountCallBuffer.id);//This isnt great but its a nice trick to bound it, even if its inefficent ;-;
        glMemoryBarrier(GL_COMMAND_BARRIER_BIT|GL_SHADER_STORAGE_BARRIER_BIT|GL_UNIFORM_BARRIER_BIT);
        glDispatchComputeIndirect(0);
        glMemoryBarrier(GL_COMMAND_BARRIER_BIT|GL_SHADER_STORAGE_BARRIER_BIT);
    }

    public String getShadowBoundsPatch() {
        return this.shadowBoundsPatch;
    }

    public void renderShadowCasters(MDICViewport viewport) {
        if (this.shadowShader != null) this.renderShadowCasters(viewport, this.shadowShader, false);
    }

    public void renderPortalShadowCasters(MDICViewport viewport) {
        if (this.portalShadowShader == null) {
            this.portalShadowShader = this.buildShadowShader(ShaderLoader.parse("voxy:lod/gl46/quads3.vert"),
                    "vec4 voxyShadowPosition(vec4 position) { return position; }", false, false)
                    .name("Voxy portal sunlight casters");
        }
        this.renderShadowCasters(viewport, this.portalShadowShader, true);
    }

    /** With exactDepth the fragment shader also gets the pack's transform, to place each caster fragment where
     * the pack's nonlinear warp actually puts that point of the quad (see quads.frag). */
    private Shader buildShadowShader(String vertex, String transform, boolean shadowBounds, boolean exactDepth) {
        String fragment = ShaderLoader.parse("voxy:lod/gl46/quads.frag");
        var builder = Shader.make()
                .apply(this.properties::apply)
                .define("VOXY_SHADOW_PASS")
                .defineIf("VOXY_DIRECT_TARGETS", this.pipeline.getDirectTerrain() != null)
                .defineIf("VOXY_SHADOW_BOUNDS", shadowBounds)
                .defineIf("VOXY_SHADOW_EXACT_DEPTH", exactDepth)
                .defineIf("VOXY_SHADOW_EXPLICIT_DAMPING", exactDepth && shadowBounds && Capabilities.INSTANCE.isGla
                        && this.pipeline.getDirectTerrain() != null)
                .addSource(ShaderType.VERTEX, vertex + "\n" + transform)
                .addSource(ShaderType.FRAGMENT, exactDepth ? fragment + "\n" + transform : fragment);
        addDirectionalFaceTint(builder, Minecraft.getInstance().level);
        return builder.compile();
    }

    private void renderShadowCasters(MDICViewport viewport, Shader shader, boolean linearShadow) {
        if (this.geometryManager.getSectionCount() == 0) return;
        if (this.shadowBoundsPatch != null) {
            var tiles = viewport.shadowDirtyTiles == null ? this.distanceCountBuffer : viewport.shadowDirtyTiles;
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 9, tiles.id);
        }
        this.uploadUniformBuffer(viewport, linearShadow);
        this.prepareDrawCalls(viewport);
        this.generateDrawCalls(viewport);

        shader.bind();
        glEnable(GL_DEPTH_TEST);
        glDepthMask(true);
        glDepthFunc(this.properties.closerDepthCompare());
        glDisable(GL_CULL_FACE);
        glBindVertexArray(GlVertexArray.STATIC_VAO);
        glBindBufferBase(GL_UNIFORM_BUFFER, 0, this.uniform.id);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 1, this.geometryManager.getGeometryBuffer().id);
        this.modelStore.bind(3, 4, 0);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 5, viewport.positionScratchBuffer.id);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 6, viewport.nearTerrainSections.id);
        if (this.pipeline.getDirectTerrain() != null) this.pipeline.getDirectTerrain().bind();
        glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, SharedIndexBuffer.INSTANCE.id());
        glBindBuffer(GL_DRAW_INDIRECT_BUFFER, viewport.drawCallBuffer.id);
        glBindBuffer(GL_PARAMETER_BUFFER_ARB, viewport.drawCountCallBuffer.id);
        glProvokingVertex(GL_FIRST_VERTEX_CONVENTION);
        glMultiDrawElementsIndirectCountARB(GL_TRIANGLES, GL_UNSIGNED_SHORT, 0L, 12L,
                HierarchicalOcclusionTraverser.MAX_SHADOW_SECTIONS * 7, 0);
    }

    @Override
    public void renderTemporal(MDICViewport viewport) {
        if (this.pipeline.getDirectTerrain() == null && this.geometryManager.getSectionCount() != 0) {
            this.renderTerrain(viewport, TEMPORAL_OFFSET*5*4, 4*5,
                    Math.min(this.geometryManager.getSectionCount(), TEMPORAL_DRAW_COUNT), true);
        }
        // Keep the near-terrain stencil intact for translucent terrain and other renderers.
        glStencilMask(OPAQUE_COVERAGE_BIT);
        glClearBufferiv(GL_STENCIL, 0, CLEAR_STENCIL);
        glStencilMask(0xFF);
        glStencilFunc(GL_EQUAL, 1, 0xFF);
    }

    @Override
    public void addDebug(List<String> lines) {
        super.addDebug(lines);
        //lines.add("SC/GS: " + this.geometryManager.getSectionCount() + "/" + (this.geometryManager.getGeometryUsed()/(1024*1024)));//section count/geometry size (MB)
    }

    @Override
    public MDICViewport createViewport() {
        return new MDICViewport(this.properties, this.geometryManager.getMaxSectionCount());
    }

    public MDICViewport createShadowViewport() {
        return new MDICViewport(this.properties, this.geometryManager.getMaxSectionCount(), true);
    }

    @Override
    // ---- 生命周期 ------------------------------------------------------

    public void free() {
        var cleanup = new ExceptionCleanup(null);
        this.releaseResources(cleanup);
        cleanup.rethrow();
    }

    private void releaseResources(ExceptionCleanup cleanup) {
        if (this.portalShadowShader != null) cleanup.run(this.portalShadowShader::free);
        if (this.shadowShader != null) cleanup.run(this.shadowShader::free);
        if (this.cullShader != null) cleanup.run(this.cullShader::free);
        if (this.translucentTerrainShader != null) cleanup.run(this.translucentTerrainShader::free);
        if (this.terrainShader != null) cleanup.run(this.terrainShader::free);
        if (this.drawTraceBuffer != null) cleanup.run(this.drawTraceBuffer::free);
        if (this.statisticsBuffer != null) cleanup.run(this.statisticsBuffer::free);
        if (this.distanceCountBuffer != null) cleanup.run(this.distanceCountBuffer::free);
        if (this.uniform != null) cleanup.run(this.uniform::free);
        if (this.translucentGenShader != null) cleanup.run(this.translucentGenShader::free);
        if (this.prefixSumShader != null) cleanup.run(this.prefixSumShader::free);
        if (this.prepShader != null) cleanup.run(this.prepShader::free);
        if (this.commandGenShader != null) cleanup.run(this.commandGenShader::free);
    }
}
