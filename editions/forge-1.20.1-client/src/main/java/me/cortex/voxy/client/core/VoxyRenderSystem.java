package me.cortex.voxy.client.core;

import me.cortex.voxy.client.LodWorkTrace;
import me.cortex.voxy.common.util.ExceptionCleanup;

import com.mojang.blaze3d.platform.GlConst;
import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;

import me.cortex.voxy.client.TimingStatistics;
import me.cortex.voxy.client.VoxyClient;
import me.cortex.voxy.client.compat.MenuTerrainVisibility;
import me.cortex.voxy.client.compat.DynamicFpsCompat;
import me.cortex.voxy.client.VoxyKeyBindings;
import me.cortex.voxy.client.compat.JustZoomCompat;
import me.cortex.voxy.client.compat.PlanetTerrainBatches;
import me.cortex.voxy.client.core.rendering.DirectLodTerrain;
import me.cortex.voxy.client.core.rendering.SectionUpdateRouter;
import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.client.core.gl.Capabilities;
import me.cortex.voxy.client.core.gl.GlBuffer;
import me.cortex.voxy.client.core.gl.GlFramebuffer;
import me.cortex.voxy.client.core.gl.GlTexture;
import me.cortex.voxy.client.core.model.ModelBakerySubsystem;
import me.cortex.voxy.client.core.model.ModelStore;
import me.cortex.voxy.client.core.rendering.NearTerrainCoverage;
import me.cortex.voxy.client.core.rendering.RenderDistanceTracker;
import me.cortex.voxy.client.core.rendering.Viewport;
import me.cortex.voxy.client.core.rendering.ViewportSelector;
import me.cortex.voxy.client.core.rendering.building.RenderGenerationService;
import me.cortex.voxy.client.core.rendering.hierachical.AsyncNodeManager;
import me.cortex.voxy.client.core.rendering.hierachical.HierarchicalOcclusionTraverser;
import me.cortex.voxy.client.core.rendering.hierachical.NodeCleaner;
import me.cortex.voxy.client.core.rendering.section.IUsesMeshlets;
import me.cortex.voxy.client.core.rendering.section.backend.AbstractSectionRenderer;
import me.cortex.voxy.client.core.rendering.section.backend.mdic.MDICSectionRenderer;
import me.cortex.voxy.client.core.rendering.section.backend.mdic.MDICViewport;
import me.cortex.voxy.client.core.rendering.ShadowDepthCache;
import me.cortex.voxy.client.core.rendering.ShadowRenderState;
import me.cortex.voxy.client.core.rendering.section.geometry.BasicSectionGeometryData;
import me.cortex.voxy.client.core.rendering.section.geometry.IGeometryData;
import me.cortex.voxy.client.core.rendering.util.DownloadStream;
import me.cortex.voxy.client.core.rendering.util.PrintfDebugUtil;
import me.cortex.voxy.client.core.rendering.util.UploadStream;
import me.cortex.voxy.client.core.util.GPUTiming;
import me.cortex.voxy.client.core.util.IrisUtil;
import me.cortex.voxy.client.iris.IrisVoxyRenderPipelineData;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.thread.ServiceManager;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.service.VoxelIngestService;
import me.cortex.voxy.commonImpl.VoxyCommon;
import me.jellysquid.mods.sodium.client.render.SodiumWorldRenderer;
import me.jellysquid.mods.sodium.client.render.chunk.ChunkRenderMatrices;
import net.minecraft.client.Minecraft;
import net.minecraft.core.SectionPos;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.AABB;
import org.joml.Matrix4d;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Vector3d;
import org.lwjgl.opengl.GL11;

import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.UUID;

import static org.lwjgl.opengl.GL11.GL_VIEWPORT;
import static org.lwjgl.opengl.GL11.glEnable;
import static org.lwjgl.opengl.GL11.glFinish;
import static org.lwjgl.opengl.GL11.glGetIntegerv;
import static org.lwjgl.opengl.GL11.glViewport;
import static org.lwjgl.opengl.GL11C.*;
import static org.lwjgl.opengl.GL20C.glUseProgram;
import static org.lwjgl.opengl.GL30.glGetIntegeri;
import static org.lwjgl.opengl.GL30C.*;
import static org.lwjgl.opengl.GL32C.GL_DEPTH_CLAMP;
import static org.lwjgl.opengl.GL33.glBindSampler;
import static org.lwjgl.opengl.GL30C.glBeginConditionalRender;
import static org.lwjgl.opengl.GL30C.glEndConditionalRender;
import static org.lwjgl.opengl.GL43.GL_SHADER_STORAGE_BUFFER;
import static org.lwjgl.opengl.GL45C.glNamedFramebufferDrawBuffer;
import static org.lwjgl.opengl.GL45C.glNamedFramebufferReadBuffer;
import static org.lwjgl.opengl.GL45C.glNamedFramebufferTexture;
import static org.lwjgl.opengl.GL43C.GL_SHADER_STORAGE_BUFFER_BINDING;

public class VoxyRenderSystem {
    private static final long[] MODEL_BAKE_BUDGET_LOW_FPS = {75_000L, 150_000L, 250_000L, 450_000L, 900_000L};
    private static final long[] MODEL_BAKE_BUDGET_BUSY = {150_000L, 300_000L, 500_000L, 750_000L, 1_200_000L};
    private static final long[] MODEL_BAKE_BUDGET_IDLE = {300_000L, 550_000L, 900_000L, 1_350_000L, 2_000_000L};
    private static final int[] TOP_LEVEL_NODE_PROCESS_RATE = {4, 8, 12, 24, 40};
    private final WorldEngine worldIn;
    private final boolean destinationOnly;
    private NearTerrainCoverage portalNearCoverage;
    private long[] portalOpaqueSections;
    private NearTerrainCoverage portalTranslucentCoverage;
    private long[] portalTranslucentSections;
    private MDICViewport portalShadowViewport;
    private NearTerrainCoverage portalShadowCoverage;
    private long[] portalShadowSections;
    private int portalShadowSector;
    private int portalPreparedFrame = Integer.MIN_VALUE;

    private final ModelBakerySubsystem modelService;
    private final RenderGenerationService renderGen;
    private final IGeometryData geometryData;
    private final AsyncNodeManager nodeManager;
    private final NodeCleaner nodeCleaner;
    private final HierarchicalOcclusionTraverser traversal;

    private final RenderDistanceTracker renderDistanceTracker;
    private final DirectLodTerrain directTerrain;
    public final NearTerrainCoverage nearTerrainCoverage;
    private final Set<LevelChunk> ingestedNearChunks = Collections.newSetFromMap(new WeakHashMap<>());
    private NearTerrainCoverage shadowTerrainCoverage;
    private GlFramebuffer shadowFramebuffer;
    private int shadowDepthTexture;
    private MDICViewport shadowViewport;
    private ShadowDepthCache shadowDepthCache;

    private ViewportSelector<?> viewportSelector;

    private AbstractRenderPipeline pipeline;
    private RenderProperties properties;
    private IrisVoxyRenderPipelineData shaderData;
    private IrisVoxyRenderPipelineData failedShaderData;


    public void refreshVanillaCoverage() {
        this.nearTerrainCoverage.invalidateDraws();
        if (this.shadowTerrainCoverage != null) this.shadowTerrainCoverage.invalidateDraws();
        LodWorkTrace.section("vanillaRendererRefreshed", 0, 0, 0);
    }

    public void refreshSeasonalTints() {
        this.modelService.refreshSeasonalTints();
    }

    public void reloadResources() {
        this.modelService.reloadResources();
    }

    public void ingestNewNearChunk(LevelChunk chunk) {
        // Embeddium replays onChunkAdded for the same loaded objects after a refresh.
        if (!this.ingestedNearChunks.contains(chunk) && VoxelIngestService.tryAutoIngestChunk(chunk)) {
            this.ingestedNearChunks.add(chunk);
        }
    }

    // Fog parameters captured before modification by MixinFogRenderer, for Voxy's own fog pass
    private float capturedFogStart;
    private float capturedFogEnd;
    private boolean capturedFogRequired;
    private final float[] capturedFogColor = new float[4];

    public void setCapturedFog(float fogStart, float fogEnd, float[] fogColor, boolean required) {
        this.capturedFogStart = fogStart;
        this.capturedFogEnd = fogEnd;
        this.capturedFogRequired = required;
        System.arraycopy(fogColor, 0, this.capturedFogColor, 0, 4);
    }

    public float getCapturedFogStart() { return this.capturedFogStart; }
    public float getCapturedFogEnd()   { return this.capturedFogEnd; }
    public boolean isCapturedFogRequired() { return this.capturedFogRequired; }
    public float[] getCapturedFogColor() { return this.capturedFogColor; }

    private static boolean visionEffectPresent() {
        var minecraft = Minecraft.getInstance();
        if (minecraft.gameRenderer == null) return false;
        return minecraft.gameRenderer.getMainCamera().getEntity()
                instanceof net.minecraft.world.entity.LivingEntity living
                && (living.hasEffect(net.minecraft.world.effect.MobEffects.BLINDNESS)
                || living.hasEffect(net.minecraft.world.effect.MobEffects.DARKNESS));
    }

    private volatile VoxyLpvVolume lpvVolume;

    private static AbstractSectionRenderer.Factory<?,? extends IGeometryData> getRenderBackendFactory() {
        //TODO: need todo a thing where selects optimal section render based on if supports the pipeline and geometry data type
        return MDICSectionRenderer.FACTORY;
    }

    public VoxyRenderSystem(WorldEngine world, ServiceManager sm) {
        this(world, sm, Minecraft.getInstance().level.getMinBuildHeight(),
                Minecraft.getInstance().level.getMaxBuildHeight(), false);
    }

    VoxyRenderSystem(WorldEngine world, ServiceManager sm, int minY, int maxY, boolean destinationOnly) {
        this.worldIn = world;
        this.destinationOnly = destinationOnly;
        Logger.info("Creating Voxy render system");
        LodWorkTrace.rendererStarted();

        if (!destinationOnly) System.gc();

        if (!destinationOnly && Minecraft.getInstance().options.renderDistance().get()<3) {
            String msg = "Voxy: Having a vanilla render distance of 2 can cause rare culling near the edge of your screen issues, please use 3 or more";
            Logger.warn(msg);
            Minecraft.getInstance().getChatListener().handleSystemMessage(Component.literal(msg), false);
        }

        //Fking HATE EVERYTHING AAAAAAAAAAAAAAAA
        int[] oldBufferBindings = new int[10];
        for (int i = 0; i < oldBufferBindings.length; i++) {
            oldBufferBindings[i] = glGetIntegeri(GL_SHADER_STORAGE_BUFFER_BINDING, i);
        }

        GlBuffer borrowedGeometry = null;
        world.acquireRef();
        try {

            //wait for opengl to be finished, this should hopefully ensure all memory allocations are free
            if (!destinationOnly) {
                glFinish();
                glFinish();
            }

            this.nearTerrainCoverage = new NearTerrainCoverage();
            var backendFactory = getRenderBackendFactory();
            {
                this.modelService = new ModelBakerySubsystem(world.getMapper());
                var sectionUpdates = new SectionUpdateRouter();
                this.renderGen = new RenderGenerationService(world, this.modelService, sm,
                        IUsesMeshlets.class.isAssignableFrom(backendFactory.clz()), sectionUpdates,
                        minY, maxY);

                if (destinationOnly) {
                    this.geometryData = new BasicSectionGeometryData(1 << 16, 128L << 20);
                } else {
                    borrowedGeometry = RenderResourceReuse.getOrCreateGeometryBuffer();
                    this.geometryData = new BasicSectionGeometryData(1 << 20, borrowedGeometry);
                }

                this.nodeManager = new AsyncNodeManager(destinationOnly ? 1 << 17 : 1 << 21,
                        this.geometryData, this.renderGen, sectionUpdates,
                        this.modelService.factory);
                this.modelService.factory.setTintRefreshListener(this.nodeManager::meshInputsChanged);
                this.modelService.factory.setModelRefreshListener(this.nodeManager::meshInputsChanged);
                this.nodeCleaner = new NodeCleaner(this.nodeManager);
                this.traversal = new HierarchicalOcclusionTraverser(this.nodeManager, this.nodeCleaner, this.renderGen);

                world.setDirtyCallback((section, flags, neighbors) -> {
                    this.nodeManager.worldEvent(section, flags, neighbors);
                    if (section.lvl == 0) this.invalidateLpv();
                });

                world.getMapper().setBiomeCallback(this.modelService::addBiome);

                var network = me.cortex.voxy.client.network.ClientLodStream.directSession(world);
                this.directTerrain = me.cortex.voxy.client.network.ClientLodStream.DIRECT_TARGETS_ENABLED
                        && (network != null || Minecraft.getInstance().hasSingleplayerServer())
                        ? new DirectLodTerrain(this.nodeManager, network, sectionUpdates, this.nearTerrainCoverage,
                                minY, maxY)
                        : null;
                this.nodeManager.start();
            }

            {
                int minSec = minY >> 9;
                int maxSec = (maxY - 1) >> 9;

                //Do some very cheeky stuff for MiB
                if (VoxyCommon.IS_MINE_IN_ABYSS) {//TODO: make this somehow configurable
                    minSec = -8;
                    maxSec = 7;
                }

                this.renderDistanceTracker = new RenderDistanceTracker(TOP_LEVEL_NODE_PROCESS_RATE[this.getBuildPressure()],
                        minSec,
                        maxSec,
                        this.nodeManager::addTopLevel,
                        this.nodeManager::removeTopLevel);

                this.setRenderDistance(VoxyConfig.CONFIG.sectionRenderDistance);
            }

            Logger.info("Voxy render system created with " + this.geometryData.getMaxCapacity() + " geometry capacity");

            this.restoreConstructorBindings(oldBufferBindings);
        } catch (RuntimeException | Error failure) {
            var cleanup = new ExceptionCleanup(failure);
            this.releaseResources(cleanup, borrowedGeometry);
            cleanup.run(() -> this.restoreConstructorBindings(oldBufferBindings));
            throw failure;
        }
    }

    public void refreshPipeline() {
        var data = RenderPipelineFactory.currentShaderData();
        if ((this.pipeline != null && this.shaderData == data) || (data != null && this.failedShaderData == data)) return;
        this.releasePipeline();
        this.failedShaderData = null;
        this.properties = RenderProperties.getRenderProperties();
        try {
            this.pipeline = this.destinationOnly && data != null
                    ? new IrisVoxyRenderPipeline(this.properties, data, this.nodeManager, this.nodeCleaner,
                            this.traversal, () -> false, false)
                    : RenderPipelineFactory.createPipeline(this.properties, data, this.nodeManager,
                            this.nodeCleaner, this.traversal, this::frexStillHasWork);
            this.pipeline.setDirectTerrain(this.directTerrain);
            this.traversal.lateStageCompile(this.pipeline);
            var sectionRenderer = getRenderBackendFactory().create(this.pipeline, this.modelService.getStore(), this.geometryData);
            this.pipeline.setSectionRenderer(sectionRenderer);
            this.viewportSelector = new ViewportSelector<>(sectionRenderer::createViewport);
            if (!this.destinationOnly && this.pipeline instanceof IrisVoxyRenderPipeline iris && iris.shadowPositionPatch() != null) {
                this.shadowTerrainCoverage = new NearTerrainCoverage();
                if (sectionRenderer instanceof MDICSectionRenderer renderer && renderer.getShadowBoundsPatch() != null) {
                    this.nodeManager.trackShadowChanges();
                }
            }
            this.pipeline.setupExtraModelBakeryData(this.modelService);
            this.shaderData = data;
            Logger.info("Voxy bound " + this.pipeline.getClass().getSimpleName() + " to the terrain renderer");
        } catch (RuntimeException failure) {
            var cleanup = new ExceptionCleanup(failure);
            cleanup.run(this::releasePipeline);
            if (data == null || this.destinationOnly) throw failure;
            this.failedShaderData = data;
            Logger.error("Failed to bind the Voxy shader pipeline", failure);
            // Applying the fallback can reload Iris again. Defer it until Iris has
            // returned from its current reload or render callback.
            RenderSystem.recordRenderCall(() -> {
                if (RenderPipelineFactory.currentShaderData() == data) IrisUtil.disableIrisShaders();
            });
        }
    }

    public void releaseShaderPipeline(IrisVoxyRenderPipelineData data) {
        if (data != null && this.shaderData == data) this.releasePipeline();
        if (data != null && this.failedShaderData == data) this.failedShaderData = null;
    }

    private void releasePipeline() {
        var cleanup = new ExceptionCleanup(null);
        if (this.traversal != null) cleanup.run(this.traversal::releasePipelineProgram);
        if (this.shadowFramebuffer != null) cleanup.run(this.shadowFramebuffer::free);
        if (this.shadowViewport != null) cleanup.run(this.shadowViewport::delete);
        if (this.shadowDepthCache != null) cleanup.run(this.shadowDepthCache::close);
        if (this.shadowTerrainCoverage != null) cleanup.run(this.shadowTerrainCoverage::free);
        this.releasePortalShadows(cleanup);
        if (this.viewportSelector != null) cleanup.run(this.viewportSelector::free);
        if (this.pipeline != null) cleanup.run(this.pipeline::free);
        this.shadowFramebuffer = null;
        this.shadowDepthTexture = 0;
        this.shadowViewport = null;
        this.shadowDepthCache = null;
        this.shadowTerrainCoverage = null;
        this.viewportSelector = null;
        this.pipeline = null;
        this.shaderData = null;
        cleanup.rethrow();
    }

    private void restoreConstructorBindings(int[] bindings) {
        for (int i = 0; i < bindings.length; i++) {
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, i, bindings[i]);
        }

        if (this.destinationOnly) return;
        for (int i = 0; i < 12; i++) {
            GlStateManager._activeTexture(GlConst.GL_TEXTURE0+i);
            GlStateManager._bindTexture(0);
            glBindSampler(i, 0);
        }
    }

    public Viewport<?> setupViewport(Matrix4fc vanillaProjection, Matrix4fc modelView, double cameraX, double cameraY, double cameraZ) {
        this.refreshPipeline();
        var viewport = this.getViewport();
        if (viewport == null) {
            return null;
        }

        double nearCameraX = cameraX, nearCameraY = cameraY, nearCameraZ = cameraZ;
        //Do some very cheeky stuff for MiB
        if (VoxyCommon.IS_MINE_IN_ABYSS) {
            int sector = (((int)Math.floor(cameraX)>>4)+512)>>10;
            cameraX -= sector<<14;//10+4
            cameraY += (16+(256-32-sector*30))*16;
        }

        //cameraY += 100;
        voxyNearPlane = computeVoxyNearPlane(vanillaProjection, nearCameraX, nearCameraY, nearCameraZ);
        var voxyProjection = computeProjectionMat(this.properties, vanillaProjection);

        int[] dims = new int[4];
        glGetIntegerv(GL_VIEWPORT, dims);

        int width = dims[2];
        int height = dims[3];

        {//Apply render scaling factor
            var factor = this.pipeline.getRenderScalingFactor();
            if (factor != null) {
                float scaledWidth = width * factor[0];
                float scaledHeight = height * factor[1];
                if (this.pipeline instanceof IrisVoxyRenderPipeline iris && iris.usesViewportDimensions()
                        && width > 0 && height > 0) {
                    width = Math.max(1, (int) Math.ceil(scaledWidth - 0.5f));
                    height = Math.max(1, (int) Math.ceil(scaledHeight - 0.5f));
                    // Bliss scales clip coordinates around the lower-left framebuffer corner.
                    // Map that fractional extent into our integer viewport at the same pixel centers.
                    float xScale = scaledWidth / width;
                    float yScale = scaledHeight / height;
                    voxyProjection.scaleLocal(xScale, yScale, 1).translateLocal(xScale - 1, yScale - 1, 0);
                } else {
                    width = (int) scaledWidth;
                    height = (int) scaledHeight;
                }
            }
        }
        if (width <= 0 || height <= 0) {
            // Oculus briefly exposes a zero-sized target while rebuilding it.
            return null;
        }

        viewport
                .setVanillaProjection(vanillaProjection)
                .setProjection(voxyProjection)
                .setModelView(new Matrix4f(modelView))
                .setCamera(cameraX, cameraY, cameraZ)
                .setScreenSize(width, height)
                .update();

        if (VoxyClient.getOcclusionDebugState()==0) {
            viewport.frameId++;
        }

        return viewport;
    }

    boolean renderPortal(UUID path, PortalLodDraw draw, int frame, Matrix4fc projection,
                         Matrix4fc view, double eyeX, double eyeY, double eyeZ, float radius, long[] nearSections) {
        this.refreshPipeline();
        if (!(this.pipeline instanceof IrisVoxyRenderPipeline iris) || !iris.supportsPortalGbuffer()
                || this.directTerrain == null) return false;
        int sector = portalSector(eyeX);
        eyeX -= sector << 14;
        eyeY += portalSectorHeight(sector);
        var renderer = (MDICSectionRenderer) iris.sectionRenderer;
        if (!renderer.supportsPortalDraw()) return false;
        var viewport = (MDICViewport) this.viewportSelector.getPortal(path);
        var traversalBounds = draw.traversalBounds();
        var changes = this.nodeManager.trackShadowChanges();
        viewport.portalDraw = draw;
        viewport.setProjection(new Matrix4f(projection));
        viewport.setModelView(view);
        viewport.setCamera(eyeX, eyeY, eyeZ);
        viewport.setScreenSize(draw.targetWidth(), draw.targetHeight());
        viewport.update();
        viewport.frustum.set(traversalBounds.croppedProjection(new Matrix4f(draw.cullingProjection()).mul(view)));
        viewport.frameId++;

        if (this.portalNearCoverage == null) this.portalNearCoverage = new NearTerrainCoverage();
        if (this.portalOpaqueSections != nearSections) {
            for (long section : nearSections) {
                this.portalNearCoverage.submit(SectionPos.x(section), SectionPos.y(section), SectionPos.z(section));
            }
            this.portalNearCoverage.upload(viewport, true);
            this.portalOpaqueSections = nearSections;
        } else {
            this.portalNearCoverage.bind(viewport);
        }
        this.directTerrain.capturePortal(path, viewport, radius, VoxyConfig.CONFIG.subDivisionSize);
        if (this.destinationOnly && this.portalPreparedFrame != frame) {
            this.portalPreparedFrame = frame;
            this.modelService.drainBlendPalette();
            DownloadStream.INSTANCE.tick();
            this.nodeManager.tick(this.traversal.getNodeBuffer(), this.nodeCleaner);
            this.directTerrain.update();
            UploadStream.INSTANCE.tick();
            this.modelService.tick(this.getModelBakeBudgetNanos(this.getBuildPressure()));
            this.nodeManager.allowMeshRefreshes(eyeX, eyeY, eyeZ);
            this.renderGen.releaseReadyModels();
        }
        if (this.geometryData.getSectionCount() == 0) return false;

        iris.preSetup(viewport);
        if (viewport.needsPortalTraversal(traversalBounds, changes.revision())) {
            this.traversal.doTraversal(viewport);
            renderer.buildDrawCalls(viewport);
        }
        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, draw.framebuffer());
        glEnable(GL_SCISSOR_TEST);
        draw.bindOpaqueViewport();
        glDisable(GL_STENCIL_TEST);
        glDepthMask(true);
        if (draw.owner() != PortalLodDraw.BACKGROUND) glBeginConditionalRender(draw.query(), GL_QUERY_WAIT);
        try (var stack = org.lwjgl.system.MemoryStack.stackPush()) {
            glClearBufferfv(GL_DEPTH, 0, stack.floats(this.properties.clearDepth()));
            if (draw.capture() != null) glClearBufferfv(GL_COLOR, 4, stack.floats(0, 0, 0, 0));
            renderer.renderOpaque(viewport);
        } finally {
            if (draw.owner() != PortalLodDraw.BACKGROUND) glEndConditionalRender();
        }
        return true;
    }

    long portalListBuilds(UUID path) {
        return ((MDICViewport) this.viewportSelector.getPortal(path)).portalListBuilds();
    }

    void renderPortalTranslucent(UUID path, PortalLodDraw draw, int target, int opaqueDepth, int lodDistances,
                                 int contexts, float depthProjection, long[] nearSections) {
        var renderer = (MDICSectionRenderer) this.pipeline.sectionRenderer;
        if (!renderer.supportsPortalTranslucency()) return;
        var viewport = (MDICViewport) this.viewportSelector.getPortal(path);
        if (this.portalTranslucentCoverage == null) this.portalTranslucentCoverage = new NearTerrainCoverage();
        if (this.portalTranslucentSections != nearSections) {
            for (long section : nearSections) {
                this.portalTranslucentCoverage.submit(
                        SectionPos.x(section), SectionPos.y(section), SectionPos.z(section));
            }
            this.portalTranslucentCoverage.upload(viewport, true);
            this.portalTranslucentSections = nearSections;
        } else {
            this.portalTranslucentCoverage.bind(viewport);
        }

        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, target);
        glBeginConditionalRender(draw.query(), GL_QUERY_WAIT);
        try {
            renderer.renderPortalTranslucent(viewport, draw, opaqueDepth, lodDistances, contexts, depthProjection);
        } finally {
            glEndConditionalRender();
        }
    }

    void forgetPortal(UUID path) {
        if (this.viewportSelector != null) this.viewportSelector.forgetPortal(path);
        if (this.directTerrain != null) this.directTerrain.forgetPortal(path);
    }

    void capturePortalShadow(int tile, Matrix4fc lightSpace, double x, double y, double z, float radius) {
        if (this.directTerrain == null) return;
        int sector = portalSector(x);
        this.directTerrain.capturePortalShadow(tile, lightSpace, x - (sector << 14), y + portalSectorHeight(sector), z, radius);
    }

    void forgetPortalShadow(int tile) {
        if (this.directTerrain != null && this.directTerrain.forgetPortalShadow(tile)) {
            var cleanup = new ExceptionCleanup(null);
            this.releasePortalShadows(cleanup);
            cleanup.rethrow();
        }
    }

    private void releasePortalShadows(ExceptionCleanup cleanup) {
        if (this.portalShadowViewport != null) cleanup.run(this.portalShadowViewport::delete);
        if (this.portalShadowCoverage != null) cleanup.run(this.portalShadowCoverage::free);
        this.portalShadowViewport = null;
        this.portalShadowCoverage = null;
        this.portalShadowSections = null;
    }

    long portalShadowGeometryRevision() {
        return this.nodeManager.trackShadowChanges().revision();
    }

    long portalShadowTextureRevision() {
        return this.modelService.factory.getAtlasRevision();
    }

    boolean hasPortalShadowCasters() {
        return this.pipeline != null && this.pipeline.sectionRenderer instanceof MDICSectionRenderer renderer
                && renderer.supportsPortalDraw() && this.geometryData.getSectionCount() != 0;
    }

    boolean renderPortalShadow(Matrix4fc lightSpace, double x, double y, double z, float radius, int resolution,
                               long[] nearSections) {
        if (!this.hasPortalShadowCasters()) return false;
        var renderer = (MDICSectionRenderer) this.pipeline.sectionRenderer;
        int sector = portalSector(x);
        int height = portalSectorHeight(sector);
        ShadowRenderState.run(() -> {
            if (this.portalShadowViewport == null) {
                this.portalShadowViewport = renderer.createShadowViewport();
                this.portalShadowCoverage = new NearTerrainCoverage();
            }
            var viewport = this.portalShadowViewport;
            viewport.shadowCasterRange = radius;
            viewport.setVanillaProjection(lightSpace).setProjection(new Matrix4f(lightSpace))
                    .setCamera(x - (sector << 14), y + height, z).setScreenSize(resolution, resolution).update();
            if (this.portalShadowSections != nearSections || this.portalShadowSector != sector) {
                for (long section : nearSections) {
                    this.portalShadowCoverage.submit(SectionPos.x(section) - (sector << 10),
                            SectionPos.y(section) + (height >> 4), SectionPos.z(section));
                }
                this.portalShadowCoverage.upload(viewport, true);
                this.portalShadowSections = nearSections;
                this.portalShadowSector = sector;
            } else {
                this.portalShadowCoverage.bind(viewport);
            }
            this.traversal.doTraversal(viewport);
            renderer.renderPortalShadowCasters(viewport);
        });
        return true;
    }

    private static int portalSector(double x) {
        return VoxyCommon.IS_MINE_IN_ABYSS ? (((int) Math.floor(x) >> 4) + 512) >> 10 : 0;
    }

    private static int portalSectorHeight(int sector) {
        return VoxyCommon.IS_MINE_IN_ABYSS ? (16 + (256 - 32 - sector * 30)) * 16 : 0;
    }

    public NearTerrainCoverage getShadowTerrainCoverage() {
        return this.shadowTerrainCoverage;
    }

    public void renderShadowCasters(Matrix4fc projection, Matrix4fc modelView, double cameraX, double cameraY,
                                    double cameraZ, float shadowDistance, int depthTexture, int resolution) {
        if (this.shadowTerrainCoverage == null) return;
        if (MenuTerrainVisibility.isHidden() || visionEffectPresent()) return;
        if (!(this.pipeline.sectionRenderer instanceof MDICSectionRenderer renderer)) return;

        ShadowRenderState.run(() -> {
            this.pipeline.prepareDirectTerrainForShadow();
            if (this.shadowViewport == null) this.shadowViewport = renderer.createShadowViewport();
            var viewport = this.shadowViewport;
            // Bliss's nonlinear warp admits casters beyond the undistorted XY frustum.
            // The separate Z scale matches the shadow map's clip-space depth compression.
            // Include distant casters that can project into the visible shadow range.
            viewport.shadowCasterRange = Math.max(768.0f, shadowDistance * 2.0f);
            viewport.setVanillaProjection(projection).setModelView(modelView)
                    .setCamera(cameraX, cameraY, cameraZ).setScreenSize(resolution, resolution);
            viewport.projection.set(projection).scaleLocal(0.25f, 0.25f, 1.0f / 6.0f);
            viewport.update();

            if (this.shadowFramebuffer == null) {
                this.shadowFramebuffer = new GlFramebuffer().name("Voxy Oculus shadow depth");
                glNamedFramebufferDrawBuffer(this.shadowFramebuffer.id, GL_NONE);
                glNamedFramebufferReadBuffer(this.shadowFramebuffer.id, GL_NONE);
            }
            if (this.shadowDepthTexture != depthTexture) {
                glNamedFramebufferTexture(this.shadowFramebuffer.id, GL_DEPTH_ATTACHMENT, depthTexture, 0);
                this.shadowFramebuffer.verify();
                this.shadowDepthTexture = depthTexture;
            }
            this.shadowTerrainCoverage.upload(viewport, true);
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, this.shadowFramebuffer.id);
            glViewport(0, 0, resolution, resolution);
            if (renderer.getShadowBoundsPatch() != null
                    && !Boolean.getBoolean("voxy.debug.disableShadowCache")) {
                if (this.shadowDepthCache == null) this.shadowDepthCache = new ShadowDepthCache(this.properties);
                if (this.shadowDepthCache.draw(viewport, depthTexture, this.shadowFramebuffer,
                        this.nodeManager.trackShadowChanges(), this.shadowTerrainCoverage.getRevision(),
                        this.modelService.factory.getAtlasRevision(), renderer, renderer.getShadowBoundsPatch(), this.traversal)) return;
            }
            this.traversal.doTraversal(viewport);
            renderer.renderShadowCasters(viewport);
        });
    }

    public void renderOpaque(Viewport<?> viewport) {
        // Blindness and darkness deliberately remove distant terrain. Rendering
        // LOD behind vanilla's collapsed fog makes both effects ineffective.
        if (visionEffectPresent()) {
            return;
        }
        if (viewport == null) {
            return;
        }
        if (viewport.width <= 0 || viewport.height <= 0) {
            return;//Only render on valid viewport
        }
        boolean zooming = JustZoomCompat.isZooming();
        this.renderGen.setInteractiveBypass(zooming || VoxyKeyBindings.isLodTintHeld());
        if (this.directTerrain == null) {
            this.traversal.updateRefinementView(viewport, zooming);
            me.cortex.voxy.client.network.ClientLodStream.prioritize(viewport);
        } else {
            float radius = me.cortex.voxy.client.network.ClientLodStream.clampRadius(VoxyConfig.CONFIG.getLodRenderDistanceBlocks());
            this.directTerrain.capture(viewport, radius, VoxyConfig.CONFIG.subDivisionSize);
        }

        TimingStatistics.resetSamplers();

        TimingStatistics.all.start();
        GPUTiming.INSTANCE.marker();//Start marker
        TimingStatistics.main.start();

        //TODO: optimize
        int[] oldBufferBindings = new int[10];
        for (int i = 0; i < oldBufferBindings.length; i++) {
            oldBufferBindings[i] = glGetIntegeri(GL_SHADER_STORAGE_BUFFER_BINDING, i);
        }

        int oldFB = GL11.glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
        int boundFB = oldFB;

        int[] dims = new int[4];
        glGetIntegerv(GL_VIEWPORT, dims);

        glViewport(0,0, viewport.width, viewport.height);

        //var target = DefaultTerrainRenderPasses.CUTOUT.getTarget();
        //boundFB = ((net.minecraft.client.texture.GlTexture) target.getColorAttachment()).getOrCreateFramebuffer(((GlBackend) RenderSystem.getDevice()).getFramebufferManager(), target.getDepthAttachment());
        if (boundFB == 0) {
            throw new IllegalStateException("Cannot use the default framebuffer as cannot source from it");
        }

        //this.autoBalanceSubDivSize();

        this.pipeline.preSetup(viewport);

        GlStateManager._depthMask(true);
        TimingStatistics.E.start();
        this.nearTerrainCoverage.upload(viewport, !VoxyClient.disableSodiumChunkRender());
        TimingStatistics.E.stop();

        GPUTiming.INSTANCE.marker();
        //The entire rendering pipeline (excluding the chunkbound thing)
        this.modelService.drainBlendPalette();
        boolean depthClamp = glIsEnabled(GL_DEPTH_CLAMP);
        if (depthClamp) glDisable(GL_DEPTH_CLAMP);
        try {
            this.pipeline.runPipeline(viewport, boundFB, dims[2], dims[3]);
        } finally {
            if (depthClamp) glEnable(GL_DEPTH_CLAMP);
        }
        GPUTiming.INSTANCE.marker();

        TimingStatistics.main.stop();
        TimingStatistics.postDynamic.start();

        PrintfDebugUtil.tick();

        //As much dynamic runtime stuff here
        {
            //Tick upload stream (this is ok to do here as upload ticking is just memory management)
            UploadStream.INSTANCE.tick();

            if (me.cortex.voxy.client.network.ClientLodStream.isReadingLocalTerrain()) {
                this.setRenderDistance(VoxyConfig.CONFIG.sectionRenderDistance);
            }
            int pressure = this.getBuildPressure();
            if (this.directTerrain == null) {
                this.renderDistanceTracker.setProcessRate(TOP_LEVEL_NODE_PROCESS_RATE[pressure]);
                while (this.renderDistanceTracker.setCenterAndProcess(viewport.cameraX, viewport.cameraZ)
                        && VoxyClient.isFrexActive());
            }
            TimingStatistics.H.start();
            //Done here as is allows less gl state resetup
            do { this.modelService.tick(this.getModelBakeBudgetNanos(pressure)); } while (VoxyClient.isFrexActive() && !this.modelService.areQueuesEmpty());
            this.nodeManager.allowMeshRefreshes(viewport.cameraX, viewport.cameraY, viewport.cameraZ);
            this.renderGen.releaseReadyModels();
            TimingStatistics.H.stop();
        }
        GPUTiming.INSTANCE.marker();
        TimingStatistics.postDynamic.stop();

        GPUTiming.INSTANCE.tick();

        glBindFramebuffer(GlConst.GL_FRAMEBUFFER, oldFB);
        glViewport(dims[0], dims[1], dims[2], dims[3]);

        {//Reset state manager stuffs
            glUseProgram(0);
            glEnable(GL_DEPTH_TEST);
            glDisable(GL_STENCIL_TEST);

            GlStateManager._glBindVertexArray(0);//Clear binding

            GlStateManager._activeTexture(GlConst.GL_TEXTURE1);
            for (int i = 0; i < 12; i++) {
                GlStateManager._activeTexture(GlConst.GL_TEXTURE0+i);
                GlStateManager._bindTexture(0);
                glBindSampler(i, 0);
            }

            IrisUtil.clearIrisSamplers();//Thanks iris (sigh)

            //TODO: should/needto actually restore all of these, not just clear them
            //Clear all the bindings
            for (int i = 0; i < oldBufferBindings.length; i++) {
                glBindBufferBase(GL_SHADER_STORAGE_BUFFER, i, oldBufferBindings[i]);
            }

            //((SodiumShader) Iris.getPipelineManager().getPipelineNullable().getSodiumPrograms().getProgram(DefaultTerrainRenderPasses.CUTOUT).getInterface()).setupState(DefaultTerrainRenderPasses.CUTOUT, fogParameters);
        }

        TimingStatistics.all.stop();

        //TimingStatistics.I.start();
        //glFlush();
        //TimingStatistics.I.stop();
    }

    private int getBuildPressure() {
        return VoxyConfig.CONFIG.getRenderPressureLevel(this.isMeshPacingBypassed());
    }

    private long getModelBakeBudgetNanos(int pressure) {
        int fps = Minecraft.getInstance().getFps();
        if (fps <= 0) fps = 60;
        int renderTasks = this.renderGen.getTaskCount();
        if (fps < 40 || renderTasks > 1_000) return MODEL_BAKE_BUDGET_LOW_FPS[pressure];
        if (fps < 55 || renderTasks > 400) return MODEL_BAKE_BUDGET_BUSY[pressure];
        return MODEL_BAKE_BUDGET_IDLE[pressure];
    }

    private void autoBalanceSubDivSize() {
        //only increase quality while there are very few mesh queues, this stops,
        // e.g. while flying and is rendering alot of low quality chunks
        boolean canDecreaseSize = this.renderGen.getTaskCount() < 300;
        int MIN_FPS = 55;
        int MAX_FPS = 65;
        float INCREASE_PER_SECOND = 60;
        float DECREASE_PER_SECOND = 30;
        //Auto fps targeting
        if (Minecraft.getInstance().getFps() < MIN_FPS) {
            VoxyConfig.CONFIG.subDivisionSize = Math.min(VoxyConfig.CONFIG.subDivisionSize + INCREASE_PER_SECOND / Math.max(1f, Minecraft.getInstance().getFps()), VoxyConfig.MAX_SUBDIVISION_SIZE);
        }

        if (MAX_FPS < Minecraft.getInstance().getFps() && canDecreaseSize) {
            VoxyConfig.CONFIG.subDivisionSize = Math.max(VoxyConfig.CONFIG.subDivisionSize - DECREASE_PER_SECOND / Math.max(1f, Minecraft.getInstance().getFps()), VoxyConfig.MIN_SUBDIVISION_SIZE);
        }
    }

    public static float getRenderDistance() {
        return Minecraft.getInstance().options.getEffectiveRenderDistance()*16;
    }

    // Vanilla's own near plane, used while Voxy has to draw right up to the camera.
    private static final float MIN_VOXY_NEAR_PLANE = 0.05f;
    private static float voxyNearPlane = 16;

    public static float getVoxyNearPlane() {
        return voxyNearPlane;
    }

    private static float defaultVoxyNearPlane() {
        return VoxyClient.disableSodiumChunkRender() ? 0.1f : (getRenderDistance() <= 32 ? 8 : 16);
    }

    /**
     * The distant near plane assumes Embeddium terrain covers everything in front of it. A section
     * near the camera that Embeddium has not built leaves Voxy's terrain to fill it, so pull the
     * plane in front of that section instead of clipping the terrain.
     */
    private static float computeVoxyNearPlane(Matrix4fc vanillaProjection, double x, double y, double z) {
        float near = defaultVoxyNearPlane();
        var renderer = SodiumWorldRenderer.instanceNullable();
        var level = Minecraft.getInstance().level;
        if (near <= MIN_VOXY_NEAR_PLANE || renderer == null || level == null) {
            return near;
        }
        // In the corners of the view a point just past the near plane lies furthest from the camera.
        float tanX = 1.0f / Math.abs(vanillaProjection.m00());
        float tanY = 1.0f / Math.abs(vanillaProjection.m11());
        double cornerCos = 1.0 / Math.sqrt(1.0 + tanX * tanX + tanY * tanY);
        if (!(cornerCos > 0.0)) {
            return MIN_VOXY_NEAR_PLANE;
        }
        double radius = near / cornerCos;
        double closestSquared = radius * radius;
        var frames = PlanetTerrainBatches.frames(level);
        var camera = new Vector3d(x, y, z);
        var cameraFrame = frames.stream().filter(frame -> {
            var bounds = frame.getFirst();
            return x >= bounds.minX && x < bounds.maxX && z >= bounds.minZ && z < bounds.maxZ;
        }).findFirst();
        if (cameraFrame.isEmpty()) {
            closestSquared = closestUnbuiltSection(renderer, camera, closestSquared,
                    level.getMinBuildHeight(), level.getMaxBuildHeight(), null, 0);
        } else {
            var cube = cameraFrame.get().getSecond().transformPosition(camera);
            // Cubism publishes its six terrain faces first, followed by the space camera frame.
            for (int i = 0; i < 6; i++) {
                var face = frames.get(i);
                var fromCube = face.getSecond().invert(new Matrix4d());
                var eye = fromCube.transformPosition(cube, new Vector3d());
                var bounds = face.getFirst();
                closestSquared = closestUnbuiltSection(renderer, eye, closestSquared, (int) bounds.minY,
                        (int) bounds.maxY, bounds, (int) Math.floor(fromCube.m31()));
                if (closestSquared == 0.0) break;
            }
        }
        return (float) Math.max(MIN_VOXY_NEAR_PLANE, Math.min(near, Math.sqrt(closestSquared) * cornerCos));
    }

    private static double closestUnbuiltSection(SodiumWorldRenderer renderer, Vector3d eye, double closestSquared,
                                                int bottom, int top, AABB face, int centerY) {
        double radius = Math.sqrt(closestSquared);
        int minX = SectionPos.blockToSectionCoord(eye.x - radius), maxX = SectionPos.blockToSectionCoord(eye.x + radius);
        int minZ = SectionPos.blockToSectionCoord(eye.z - radius), maxZ = SectionPos.blockToSectionCoord(eye.z + radius);
        if (face != null) {
            minX = Math.max(minX, SectionPos.blockToSectionCoord(face.minX));
            maxX = Math.min(maxX, SectionPos.blockToSectionCoord(face.maxX - 1));
            minZ = Math.max(minZ, SectionPos.blockToSectionCoord(face.minZ));
            maxZ = Math.min(maxZ, SectionPos.blockToSectionCoord(face.maxZ - 1));
        }
        int minY = SectionPos.blockToSectionCoord(Math.max(bottom, eye.y - radius));
        int maxY = SectionPos.blockToSectionCoord(Math.min(top - 1, eye.y + radius));
        int centerX = face == null ? 0 : (int) ((face.minX + face.maxX) / 2);
        for (int sx = minX; sx <= maxX; sx++) {
            double dx = axisDistance(eye.x, sx);
            for (int sz = minZ; sz <= maxZ; sz++) {
                double dz = axisDistance(eye.z, sz);
                int firstY = minY;
                if (face != null) {
                    // Sections wholly outside the owning wedge cannot supply a folded terrain draw.
                    int wedgeY = centerY + (int) Math.max(axisDistance(centerX, sx), axisDistance(0, sz));
                    firstY = Math.max(firstY, SectionPos.blockToSectionCoord(wedgeY));
                }
                for (int sy = firstY; sy <= maxY; sy++) {
                    double dy = axisDistance(eye.y, sy);
                    double distanceSquared = dx * dx + dy * dy + dz * dz;
                    if (distanceSquared < closestSquared && !renderer.isSectionReady(sx, sy, sz)) {
                        if (distanceSquared == 0.0) return 0.0;
                        closestSquared = distanceSquared;
                    }
                }
            }
        }
        return closestSquared;
    }

    private static double axisDistance(double position, int section) {
        double min = section * 16.0;
        return Math.max(0.0, Math.max(min - position, position - (min + 16.0)));
    }

    public static final float VOXY_FAR_PLANE = 48_000;

    /*
    private static float getGameFoV() {
        var client = Minecraft.getInstance();
        var gameRenderer = client.gameRenderer;
        return gameRenderer.getMainCamera().getFov();
    }

    private static Matrix4f makeProjectionMatrix(float near, float far) {
        //TODO: use the existing projection matrix use mulLocal by the inverse of the projection and then mulLocal our projection

        var projection = new Matrix4f();
        var client = Minecraft.getInstance();
        projection.setPerspective(getGameFoV() * 0.01745329238474369f,
                (float) client.getWindow().getWidth() / (float)client.getWindow().getHeight(),
                near, far);
        return projection;
    }

    //TODO: Make a reverse z buffer
    private static Matrix4f computeProjectionMat(Matrix4fc base) {
        //THis is a wild and insane problem to have
        // at short render distances the vanilla terrain doesnt end up covering the 16f near plane voxy uses
        // meaning that it explodes (due to near plane clipping).. _badly_ with the rastered culling being wrong in rare cases for the immediate
        // sections rendered after the vanilla render distance
        float nearVoxy = getRenderDistance()<=32.0f?8f:16f;
        nearVoxy = VoxyClient.disableSodiumChunkRender()?0.1f:nearVoxy;

        return base.mulLocal(
                Minecraft.getInstance().gameRenderer.getGameRenderState().levelRenderState.cameraRenderState.projectionMatrix.invert(new Matrix4f()),
                new Matrix4f()
        ).mulLocal(makeProjectionMatrix(nearVoxy, 16*3000));
    }*/

    private static Matrix4f computeProjectionMat(RenderProperties properties, Matrix4fc base) {

        //this jank is to capture the extra crap they inject like viewbobbing
        var rawMCProj = RenderSystem.getProjectionMatrix();
        var extraProjection = rawMCProj.invert(new Matrix4f()).mul(base);

        float near = getVoxyNearPlane();
        float far = VOXY_FAR_PLANE;

        /* jank way of just modifying the base raw
        if (true) {
            return new Matrix4f(base)
                    .m22((far + near) / (near - far))
                    .m32((far+far) * near / (near - far));
        }*/

        //Flip near and far on reverse depth
        if (properties.isReverseZ()) {
            float tmp = near;
            near = far;
            far = tmp;
        }

        return extraProjection.mulLocal(
                new Matrix4f(rawMCProj)
                .m22((properties.isZero2One()?far:(far+near)) / (near - far))
                .m32((properties.isZero2One()?far:(far+far)) * near / (near - far))
        );
    }

    private boolean frexStillHasWork() {
        if (!VoxyClient.isFrexActive()) {
            return false;
        }
        //If frex is running we must tick everything to ensure correctness
        UploadStream.INSTANCE.tick();
        //Done here as is allows less gl state resetup
        this.modelService.tick(100_000_000);
        this.renderGen.releaseReadyModels();
        GL11.glFinish();
        return this.nodeManager.hasWork() || this.renderGen.getSchedulableTaskCount()!=0 || !this.modelService.areQueuesEmpty();
    }

    public void setRenderDistance(float renderDistance) {
        float blocks = me.cortex.voxy.client.network.ClientLodStream.clampRadius(renderDistance * 512);
        this.renderDistanceTracker.setRenderDistance((int) Math.ceil(blocks / 512 + 1));
    }

    public Viewport<?> getViewport() {
        if (this.viewportSelector == null || IrisUtil.irisShadowActive()) {
            return null;
        }
        return this.viewportSelector.getViewport();
    }

    public int getQueuedMeshJobs() {
        return this.renderGen.getQueuedMeshJobs();
    }

    public void updateMeshJobLimit() {
        var client = Minecraft.getInstance();
        boolean cursorInScreen = client.screen != null && !client.mouseHandler.isMouseGrabbed();
        boolean sleeping = client.player != null && client.player.isSleeping();
        this.renderGen.setInteractiveBypass(JustZoomCompat.isZooming() || VoxyKeyBindings.isLodTintHeld());
        this.renderGen.updateMeshJobLimit(VoxyConfig.CONFIG.meshJobsPerSecond, VoxyConfig.CONFIG.meshWarmupSeconds,
                cursorInScreen || sleeping || DynamicFpsCompat.isIdleLimited(client.options.framerateLimit().get()));
    }

    public void boostMeshJobsAfterTeleport() {
        this.renderGen.boostMeshJobsAfterTeleport();
    }

    public boolean isMeshPacingBypassed() {
        return this.renderGen.isMeshPacingBypassed();
    }

    public void frameRendered() {
        if (this.pipeline != null) this.pipeline.finishFrame();
        this.renderGen.frameRendered();
    }

    public void addDebugInfo(List<String> debug) {
        debug.add("Buf/Tex [#/Mb]: [" + GlBuffer.getCount() + "/" + (GlBuffer.getTotalSize()/1_000_000) + "],[" + GlTexture.getCount() + "/" + (GlTexture.getEstimatedTotalSize()/1_000_000)+"]");
        {
            this.modelService.addDebugData(debug);
            this.renderGen.addDebugData(debug);
            this.nodeManager.addDebug(debug);
            if (this.directTerrain != null) this.directTerrain.addDebug(debug);
            if (this.pipeline != null) this.pipeline.addDebug(debug);
        }
        {
            TimingStatistics.update();
            debug.add("Voxy frame runtime (millis): " + TimingStatistics.dynamic.pVal() + ", " + TimingStatistics.main.pVal()+ ", " + TimingStatistics.postDynamic.pVal()+ ", " + TimingStatistics.all.pVal());
            debug.add("Extra time: " + TimingStatistics.A.pVal() + ", " + TimingStatistics.B.pVal() + ", " + TimingStatistics.C.pVal() + ", " + TimingStatistics.D.pVal());
            debug.add("Extra 2 time: " + TimingStatistics.E.pVal() + ", " + TimingStatistics.F.pVal() + ", " + TimingStatistics.G.pVal() + ", " + TimingStatistics.H.pVal() + ", " + TimingStatistics.I.pVal());
        }
        debug.add(GPUTiming.INSTANCE.getDebug());
        PrintfDebugUtil.addToOut(debug);
    }

    public void shutdown() {
        Logger.info("Shutting down rendering");
        var cleanup = new ExceptionCleanup(null);
        var geometry = (BasicSectionGeometryData)this.geometryData;
        this.releaseResources(cleanup, geometry.isExternalGeometryBuffer ? geometry.getGeometryBuffer() : null);
        try {
            cleanup.rethrow();
        } catch (RuntimeException | Error failure) {
            Logger.error("Error shutting down renderer components", failure);
        }
        Logger.info("Render shutdown completed");
    }

    private void releaseResources(ExceptionCleanup cleanup, GlBuffer borrowedGeometry) {
        boolean interrupted = Thread.interrupted();
        try {
            if (this.lpvVolume != null) cleanup.run(this.lpvVolume::close);
            cleanup.run(() -> this.worldIn.setDirtyCallback(null));
            cleanup.run(() -> this.worldIn.getMapper().setBiomeCallback(null));
            cleanup.run(() -> this.worldIn.getMapper().setStateCallback(null));
            cleanup.run(() -> DownloadStream.INSTANCE.flushWaitClear());
            if (this.nodeManager != null) {
                cleanup.run(() -> this.nodeManager.stop(this.renderGen::shutdown));
            } else if (this.renderGen != null) {
                cleanup.run(this.renderGen::shutdown);
            }
            interrupted |= Thread.interrupted();
            if (this.modelService != null) cleanup.run(this.modelService::shutdown);
            interrupted |= Thread.interrupted();
            cleanup.run(() -> DownloadStream.INSTANCE.flushWaitClear());
            cleanup.run(this::releasePipeline);
            if (this.nearTerrainCoverage != null) cleanup.run(this.nearTerrainCoverage::free);
            if (this.portalNearCoverage != null) cleanup.run(this.portalNearCoverage::free);
            if (this.portalTranslucentCoverage != null) cleanup.run(this.portalTranslucentCoverage::free);
            if (this.directTerrain != null) cleanup.run(this.directTerrain::close);
            if (this.traversal != null) cleanup.run(this.traversal::free);
            if (this.nodeCleaner != null) cleanup.run(this.nodeCleaner::free);
            if (this.geometryData != null) cleanup.run(this.geometryData::free);
            if (borrowedGeometry != null) cleanup.run(() -> RenderResourceReuse.giveBackGeometryBuffer(borrowedGeometry));
            cleanup.run(this.worldIn::releaseRef);
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    public void invalidateLpv() {
        var volume = this.lpvVolume;
        if (volume != null) volume.invalidate();
    }

    public void editLpv(BlockPos pos) {
        var volume = this.lpvVolume;
        if (volume != null) volume.edit(pos);
    }

    public VoxyLpvVolume getLpvVolume() {
        if (this.lpvVolume == null) this.lpvVolume = new VoxyLpvVolume(this.worldIn);
        return this.lpvVolume;
    }

    public WorldEngine getEngine() {
        return this.worldIn;
    }
}
