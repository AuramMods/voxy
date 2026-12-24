package me.cortex.voxy.client.core;

import me.cortex.voxy.client.VoxyClientInstance;
import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.client.network.ClientLodStream;
import me.cortex.voxy.commonImpl.VoxyCommon;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.server.LocalLodTerrain;
import me.cortex.voxy.server.ServerLodService;
import net.minecraft.client.Minecraft;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import org.joml.Matrix3f;
import org.joml.Matrix3fc;
import org.joml.Matrix4fc;
import org.joml.Vector4ic;
import org.joml.Vector4fc;
import org.joml.Vector4f;
import org.lwjgl.system.MemoryStack;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static org.lwjgl.opengl.GL33C.*;
import static org.lwjgl.opengl.GL40C.GL_DRAW_INDIRECT_BUFFER;
import static org.lwjgl.opengl.GL40C.GL_DRAW_INDIRECT_BUFFER_BINDING;
import static org.lwjgl.opengl.GL43C.GL_SHADER_STORAGE_BUFFER;
import static org.lwjgl.opengl.GL43C.GL_SHADER_STORAGE_BUFFER_BINDING;
import static org.lwjgl.opengl.GL43C.GL_DISPATCH_INDIRECT_BUFFER;
import static org.lwjgl.opengl.GL43C.GL_DISPATCH_INDIRECT_BUFFER_BINDING;
import static org.lwjgl.opengl.GL44C.glClearTexImage;
import static org.lwjgl.opengl.GL45C.*;
import static org.lwjgl.opengl.ARBIndirectParameters.GL_PARAMETER_BUFFER_ARB;
import static org.lwjgl.opengl.ARBIndirectParameters.GL_PARAMETER_BUFFER_BINDING_ARB;

/** Entry point for the Optics Forge host. Holds one renderer per destination world and one viewport per path. */
public final class PortalLodRenderer implements AutoCloseable {
    private static final int IDLE_FRAMES = 40;
    private static final boolean DISTANCE_PROBE = Boolean.getBoolean("optics.portal.terrainProbe");
    private final Map<ResourceLocation, Destination> destinations = new HashMap<>();
    private final Map<UUID, UsedView> views = new HashMap<>();
    private final Map<Integer, UsedShadow> shadows = new HashMap<>();
    private long shadowRevision;
    private int framebuffer;
    private int depth;
    private int distance;
    private int width;
    private int height;
    private int[] drawTargets;
    private int lastStamp;

    private static final long[] NO_NEAR_SECTIONS = {};
    private java.util.function.Function<ResourceLocation, long[]> nearSections = dim -> NO_NEAR_SECTIONS;

    /** Immutable packed SectionPos snapshots. Include empty resident sections and replace the array on changes. */
    public void setNearSectionProvider(java.util.function.Function<ResourceLocation, long[]> provider) {
        nearSections = java.util.Objects.requireNonNull(provider);
    }

    public int render(UUID path, ResourceLocation dimension, int minY, int maxY, int frame, int stamp,
                      Matrix4fc projection, Matrix4fc cullingProjection, Matrix4fc view, double eyeX, double eyeY, double eyeZ,
                      Matrix4fc nearClip, Matrix3fc toSource, Vector4fc exitPlane, Vector4ic bounds,
                      int targetWidth, int targetHeight, int owners, int nearDepth, int owner, int query) {
        return render(path, dimension, minY, maxY, frame, stamp, projection, cullingProjection, view, eyeX, eyeY, eyeZ,
                nearClip, toSource, exitPlane, bounds, targetWidth, targetHeight, owners, nearDepth, owner, query, 0);
    }

    /** entryDepth holds per-pixel source surface depth in nearClip coordinates, or zero for a planar cut. */
    public int render(UUID path, ResourceLocation dimension, int minY, int maxY, int frame, int stamp,
                      Matrix4fc projection, Matrix4fc cullingProjection, Matrix4fc view, double eyeX, double eyeY, double eyeZ,
                      Matrix4fc nearClip, Matrix3fc toSource, Vector4fc exitPlane, Vector4ic bounds,
                      int targetWidth, int targetHeight, int owners, int nearDepth, int owner, int query, int entryDepth) {
        return draw(path, dimension, minY, maxY, frame, stamp, projection, cullingProjection, view, eyeX, eyeY, eyeZ,
                nearClip, toSource, exitPlane, bounds, targetWidth, targetHeight, owners, nearDepth, owner, query, entryDepth, null, null);
    }

    /**
     * Draw opaque LODs into the caller's cropped G-buffer. Attachments 0..2 contain Bliss materials and 4 receives
     * RG32F distance/stamp. The caller owns the LOD depth attachment and supplies near depth in capture texels.
     * On submission, resolve receives the full-size portal framebuffer (including its distance attachment).
     * Traversal and the later translucent list retain the original view projection and output coordinates.
     */
    public int renderCropped(UUID path, ResourceLocation dimension, int minY, int maxY, int frame, int stamp,
                             Matrix4fc projection, Matrix4fc cullingProjection, Matrix4fc view, double eyeX, double eyeY, double eyeZ,
                             Matrix4fc nearClip, Matrix3fc toSource, Vector4fc exitPlane, Vector4ic bounds,
                             int targetWidth, int targetHeight, int owners, int nearDepth, int owner, int query, int entryDepth,
                             int captureFramebuffer, int captureNearDepth, int captureWidth, int captureHeight, java.util.function.IntConsumer resolve) {
        return draw(path, dimension, minY, maxY, frame, stamp, projection, cullingProjection, view, eyeX, eyeY, eyeZ,
                nearClip, toSource, exitPlane, bounds, targetWidth, targetHeight, owners, nearDepth, owner, query, entryDepth,
                new PortalLodDraw.Capture(captureFramebuffer, captureNearDepth, captureWidth, captureHeight), resolve);
    }

    private int draw(UUID path, ResourceLocation dimension, int minY, int maxY, int frame, int stamp,
                     Matrix4fc projection, Matrix4fc cullingProjection, Matrix4fc view, double eyeX, double eyeY, double eyeZ,
                     Matrix4fc nearClip, Matrix3fc toSource, Vector4fc exitPlane, Vector4ic bounds,
                     int targetWidth, int targetHeight, int owners, int nearDepth, int owner, int query, int entryDepth,
                     PortalLodDraw.Capture capture, java.util.function.IntConsumer resolve) {
        var shaderData = RenderPipelineFactory.currentShaderData();
        var game = Minecraft.getInstance();
        if (shaderData == null || !shaderData.opaqueFragPatch().contains("voxyPortalId") || game.level == null
                || !VoxyConfig.CONFIG.isRenderingEnabled(dimension)) return 0;
        try (var state = new DrawState()) {
            var renderer = renderer(game, dimension, minY, maxY);
            if (renderer == null) return 0;
            prepare(shaderData.opaqueDrawTargets, targetWidth, targetHeight);
            if (stamp < lastStamp) clearDistances();
            lastStamp = stamp;
            var draw = new PortalLodDraw(framebuffer, owners, nearDepth, entryDepth, owner, stamp, query,
                    bounds.x(), bounds.y(), bounds.z(), bounds.w(), targetWidth, targetHeight,
                    nearClip, toSource, exitPlane, cullingProjection);
            float radius = radius(dimension);
            var opaque = capture == null ? draw : draw.captured(capture);
            boolean submitted = renderer.renderPortal(path, opaque, frame, projection, view, eyeX, eyeY, eyeZ, radius, nearSections.apply(dimension));
            this.views.put(path, new UsedView(renderer, frame, submitted ? draw : null));
            if (submitted && resolve != null) resolve.accept(framebuffer);
            if (submitted && DISTANCE_PROBE && frame % 60 == 0) {
                probe(dimension, opaque, projection, renderer.portalListBuilds(path));
            }
            return submitted ? distance : 0;
        }
    }

    /**
     * Render an unmasked opaque view into a caller-owned, single-color framebuffer with scratch depth.
     * The snapshot owns a cube around (center - eye). Only terrain outside that cube contributes.
     * No portal ownership, distance or main-world material attachments are modified.
     */
    public boolean renderBackground(UUID path, ResourceLocation dimension, int minY, int maxY, int frame,
                                    Matrix4fc projection, Matrix4fc view, double eyeX, double eyeY, double eyeZ,
                                    Vector4fc snapshot, float brightness, int target, int width, int height) {
        var shaderData = RenderPipelineFactory.currentShaderData();
        var game = Minecraft.getInstance();
        if (shaderData == null || !shaderData.opaqueFragPatch().contains("voxyPortalId") || game.level == null
                || !VoxyConfig.CONFIG.isRenderingEnabled(dimension)) return false;
        try (var state = new DrawState()) {
            var renderer = renderer(game, dimension, minY, maxY);
            if (renderer == null) return false;
            // Background draws reuse the portal distance output as an isolated RGBA color output.
            var draw = new PortalLodDraw(target, 0, 0, 0, PortalLodDraw.BACKGROUND, 0, 0,
                    0, 0, width, height, width, height, projection, new Matrix3f(), snapshot, projection, null, brightness);
            glNamedFramebufferDrawBuffers(target, new int[]{GL_NONE, GL_NONE, GL_NONE, GL_NONE, GL_COLOR_ATTACHMENT0});
            try {
                boolean submitted = renderer.renderPortal(path, draw, frame, projection, view, eyeX, eyeY, eyeZ,
                        radius(dimension), NO_NEAR_SECTIONS);
                views.put(path, new UsedView(renderer, frame, null));
                return submitted;
            } finally {
                glNamedFramebufferDrawBuffer(target, GL_COLOR_ATTACHMENT0);
            }
        }
    }

    private float radius(ResourceLocation dimension) {
        var destination = destinations.get(dimension);
        float configured = VoxyConfig.CONFIG.getLodRenderDistanceBlocks();
        return destination == null ? ClientLodStream.clampRadius(configured) : Math.min(configured, destination.radius());
    }

    /** Keeps the existing destination in memory while the aperture is covered, without starting a traversal. */
    public void keepResident(UUID path, int frame) {
        var view = views.get(path);
        if (view != null) views.put(path, new UsedView(view.renderer(), frame, null));
    }

    /** Reuses the draw list of this frame's opaque destination view after ownership has settled. */
    public void renderTranslucent(UUID path, int frame, int target, int opaqueDepth, int lodDistances, int contexts,
                                  float depthProjection, long[] nearSections) {
        renderTranslucentCropped(path, frame, target, opaqueDepth, lodDistances, contexts, depthProjection, nearSections, 0, 0);
    }

    /** Draws this frame's translucent list against the resolved full-size scene into a cropped optical buffer. */
    public void renderTranslucentCropped(UUID path, int frame, int target, int opaqueDepth, int lodDistances, int contexts,
                                         float depthProjection, long[] nearSections, int width, int height) {
        var view = views.get(path);
        if (view == null || view.frame() != frame || view.draw() == null) return;
        try (var state = new DrawState()) {
            var draw = view.draw();
            if (width > 0 && height > 0) {
                draw = draw.captured(new PortalLodDraw.Capture(target, opaqueDepth, width, height));
                draw.bindOpaqueViewport();
            }
            view.renderer().renderPortalTranslucent(path, draw, target, opaqueDepth, lodDistances,
                    contexts, depthProjection, nearSections);
        }
    }

    /** Requests casters for a visible light-space region and reports the current mesh/atlas revision. */
    public long prepareShadow(UUID path, int frame, int tile, Matrix4fc lightSpace, double x, double y, double z,
                              float radius, int resolution) {
        var view = this.views.get(path);
        if (view == null || view.frame() != frame) return 0;
        var renderer = view.renderer();
        var previous = this.shadows.get(tile);
        if (previous != null && previous.renderer() != renderer) previous.renderer().forgetPortalShadow(tile);
        renderer.capturePortalShadow(tile, lightSpace, x, y, z, radius);
        long geometry = renderer.portalShadowGeometryRevision();
        long textures = renderer.portalShadowTextureRevision();
        long revision = previous != null && previous.renderer() == renderer
                && geometry == previous.geometry() && textures == previous.textures() ? previous.revision() : ++this.shadowRevision;
        this.shadows.put(tile, new UsedShadow(renderer, frame, geometry, textures, revision, lightSpace, x, y, z, radius, resolution));
        return renderer.hasPortalShadowCasters() ? revision : 0;
    }

    /** Draws into the caller's depth attachment and tile rectangle. */
    public boolean renderShadow(int frame, int tile, long[] nearSections) {
        var shadow = this.shadows.get(tile);
        return shadow != null && shadow.frame() == frame && shadow.renderer().renderPortalShadow(shadow.lightSpace(),
                shadow.x(), shadow.y(), shadow.z(), shadow.radius(), shadow.resolution(), nearSections);
    }

    private VoxyRenderSystem renderer(Minecraft game, ResourceLocation dimension, int minY, int maxY) {
        if (dimension.equals(game.level.dimension().location())) return IGetVoxyRenderSystem.getNullable();
        if (!(VoxyCommon.getInstance() instanceof VoxyClientInstance instance)) return null;
        var remote = ClientLodStream.portalWorld(dimension);
        var server = game.getSingleplayerServer();
        var existing = destinations.get(dimension);
        if (existing != null) {
            if (server != null && existing.scope() == 0 || remote != null && existing.scope() == remote.scope()) {
                return existing.renderer();
            }
            destinations.remove(dimension);
            release(existing);
        }
        if (remote != null) {
            var renderer = new VoxyRenderSystem(remote.engine(), instance.getServiceManager(), minY, maxY, true);
            destinations.put(dimension, new Destination(remote.scope(), null, renderer, remote.radius()));
            return renderer;
        }
        if (server == null) return null;
        var terrain = ServerLodService.openLocalTerrain(server, ResourceKey.create(Registries.DIMENSION, dimension));
        if (terrain == null) return null;
        try {
            var renderer = new VoxyRenderSystem(terrain.world(), instance.getServiceManager(), minY, maxY, true);
            destinations.put(dimension, new Destination(0, terrain, renderer,
                    ServerLodService.clampLocalRadius(server, Float.MAX_VALUE)));
            return renderer;
        } catch (RuntimeException | Error error) {
            terrain.close();
            throw error;
        }
    }

    private void probe(ResourceLocation dimension, PortalLodDraw draw, Matrix4fc projection, long listBuilds) {
        int pack = glGetInteger(GL_PIXEL_PACK_BUFFER_BINDING);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            glBindFramebuffer(GL_READ_FRAMEBUFFER, framebuffer);
            glReadBuffer(GL_COLOR_ATTACHMENT4);
            glBindBuffer(GL_PIXEL_PACK_BUFFER, 0);
            var sample = stack.mallocFloat(2);
            var axis = projection.transform(new Vector4f(0, 0, -1, 1));
            int x = (int) ((axis.x() / axis.w() * 0.5f + 0.5f) * draw.targetWidth());
            int y = (int) ((axis.y() / axis.w() * 0.5f + 0.5f) * draw.targetHeight());
            x = Math.max(draw.x(), Math.min(draw.x() + draw.width() - 1, x));
            y = Math.max(draw.y(), Math.min(draw.y() + draw.height() - 1, y));
            glReadPixels(x, y, 1, 1, GL_RG, GL_FLOAT, sample);
            Logger.info("Optics Voxy portal probe " + dimension + " distance="
                    + (sample.get(1) == draw.stamp() ? sample.get(0) : 0.0f) + " gl=" + glGetError()
                    + " listBuilds=" + listBuilds
                    + (draw.capture() == null ? " direct" : " captured=" + draw.capture().width() + "x" + draw.capture().height()));
        } finally {
            glBindBuffer(GL_PIXEL_PACK_BUFFER, pack);
        }
    }

    private void prepare(int[] targets, int width, int height) {
        if (this.framebuffer != 0 && this.width == width && this.height == height && this.drawTargets == targets) return;
        releaseFramebuffer();
        this.framebuffer = glCreateFramebuffers();
        this.depth = glCreateTextures(GL_TEXTURE_2D);
        this.distance = glCreateTextures(GL_TEXTURE_2D);
        glTextureStorage2D(depth, 1, GL_DEPTH_COMPONENT32F, width, height);
        glTextureStorage2D(distance, 1, GL_RG32F, width, height);
        glTextureParameteri(distance, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
        glTextureParameteri(distance, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
        clearDistances();
        for (int target = 0; target < 3; target++) {
            glNamedFramebufferTexture(framebuffer, GL_COLOR_ATTACHMENT0 + target, targets[target], 0);
        }
        glNamedFramebufferTexture(framebuffer, GL_COLOR_ATTACHMENT4, distance, 0);
        glNamedFramebufferTexture(framebuffer, GL_DEPTH_ATTACHMENT, depth, 0);
        glNamedFramebufferDrawBuffers(framebuffer, new int[]{
                GL_COLOR_ATTACHMENT0, GL_COLOR_ATTACHMENT1, GL_COLOR_ATTACHMENT2, GL_NONE, GL_COLOR_ATTACHMENT4});
        int status = glCheckNamedFramebufferStatus(framebuffer, GL_FRAMEBUFFER);
        if (status != GL_FRAMEBUFFER_COMPLETE) {
            releaseFramebuffer();
            throw new IllegalStateException("Voxy portal framebuffer status 0x" + Integer.toHexString(status));
        }
        this.width = width;
        this.height = height;
        this.drawTargets = targets;
    }

    private void clearDistances() {
        glClearTexImage(distance, 0, GL_RG, GL_FLOAT, (java.nio.FloatBuffer) null);
    }

    public void finish(int frame) {
        this.shadows.entrySet().removeIf(entry -> {
            if (frame - entry.getValue().frame() < IDLE_FRAMES) return false;
            entry.getValue().renderer().forgetPortalShadow(entry.getKey());
            return true;
        });
        views.entrySet().removeIf(entry -> {
            var view = entry.getValue();
            if (frame - view.frame() < IDLE_FRAMES) return false;
            view.renderer().forgetPortal(entry.getKey());
            return true;
        });
        destinations.entrySet().removeIf(entry -> {
            var destination = entry.getValue();
            if (destination.scope() == 0 || ClientLodStream.isPortalScopeActive(destination.scope())) {
                if (views.values().stream().anyMatch(view -> view.renderer() == destination.renderer())) return false;
            }
            release(destination);
            return true;
        });
    }

    private void release(Destination destination) {
        this.shadows.entrySet().removeIf(entry -> {
            if (entry.getValue().renderer() != destination.renderer()) return false;
            entry.getValue().renderer().forgetPortalShadow(entry.getKey());
            return true;
        });
        views.entrySet().removeIf(entry -> {
            if (entry.getValue().renderer() != destination.renderer()) return false;
            destination.renderer().forgetPortal(entry.getKey());
            return true;
        });
        destination.close();
    }

    private void releaseFramebuffer() {
        glDeleteFramebuffers(framebuffer);
        glDeleteTextures(depth);
        glDeleteTextures(distance);
        framebuffer = depth = distance = 0;
    }

    @Override
    public void close() {
        this.shadows.forEach((tile, shadow) -> shadow.renderer().forgetPortalShadow(tile));
        this.shadows.clear();
        views.forEach((path, view) -> view.renderer().forgetPortal(path));
        views.clear();
        destinations.values().forEach(Destination::close);
        destinations.clear();
        releaseFramebuffer();
    }

    private record UsedView(VoxyRenderSystem renderer, int frame, PortalLodDraw draw) {}

    private record UsedShadow(VoxyRenderSystem renderer, int frame, long geometry, long textures, long revision,
                              Matrix4fc lightSpace, double x, double y, double z, float radius, int resolution) {}

    private record Destination(long scope, LocalLodTerrain terrain, VoxyRenderSystem renderer, float radius) {
        void close() {
            if (terrain != null) terrain.stopUpdates();
            try {
                renderer.shutdown();
            } finally {
                if (terrain != null) terrain.close();
            }
        }
    }

    private static final class DrawState implements AutoCloseable {
        private final MemoryStack stack = MemoryStack.stackPush();
        private final java.nio.IntBuffer viewport = stack.mallocInt(4), scissor = stack.mallocInt(4);
        private final int draw = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING), read = glGetInteger(GL_READ_FRAMEBUFFER_BINDING);
        private final int vao = glGetInteger(GL_VERTEX_ARRAY_BINDING), program = glGetInteger(GL_CURRENT_PROGRAM);
        private final int texture = glGetInteger(GL_ACTIVE_TEXTURE);
        private final int indirect = glGetInteger(GL_DRAW_INDIRECT_BUFFER_BINDING);
        private final int dispatch = glGetInteger(GL_DISPATCH_INDIRECT_BUFFER_BINDING);
        private final int parameters = glGetInteger(GL_PARAMETER_BUFFER_BINDING_ARB);
        private final int provoke = glGetInteger(GL_PROVOKING_VERTEX), depthFunc = glGetInteger(GL_DEPTH_FUNC);
        private final boolean depthMask = glGetBoolean(GL_DEPTH_WRITEMASK);
        private final int[] flags = {GL_DEPTH_TEST, GL_SCISSOR_TEST, GL_CULL_FACE, GL_STENCIL_TEST};
        private final boolean[] enabled = new boolean[flags.length];
        private final int[] textures = new int[12], samplers = new int[12], ssbos = new int[12];
        private final boolean[] blend = new boolean[5];
        private final int uniform0 = glGetIntegeri(GL_UNIFORM_BUFFER_BINDING, 0);
        private final int uniform7 = glGetIntegeri(GL_UNIFORM_BUFFER_BINDING, 7);

        DrawState() {
            glGetIntegerv(GL_VIEWPORT, viewport);
            glGetIntegerv(GL_SCISSOR_BOX, scissor);
            for (int i = 0; i < flags.length; i++) enabled[i] = glIsEnabled(flags[i]);
            for (int i = 0; i < blend.length; i++) blend[i] = glIsEnabledi(GL_BLEND, i);
            for (int i = 0; i < textures.length; i++) {
                glActiveTexture(GL_TEXTURE0 + i);
                textures[i] = glGetInteger(GL_TEXTURE_BINDING_2D);
                samplers[i] = glGetInteger(GL_SAMPLER_BINDING);
                ssbos[i] = glGetIntegeri(GL_SHADER_STORAGE_BUFFER_BINDING, i);
            }
            glActiveTexture(texture);
        }

        @Override
        public void close() {
            try {
                for (int i = 0; i < textures.length; i++) {
                    glActiveTexture(GL_TEXTURE0 + i);
                    glBindTexture(GL_TEXTURE_2D, textures[i]);
                    glBindSampler(i, samplers[i]);
                    glBindBufferBase(GL_SHADER_STORAGE_BUFFER, i, ssbos[i]);
                }
                glActiveTexture(texture);
                glBindBufferBase(GL_UNIFORM_BUFFER, 0, uniform0);
                glBindBufferBase(GL_UNIFORM_BUFFER, 7, uniform7);
                glBindBuffer(GL_DRAW_INDIRECT_BUFFER, indirect);
                glBindBuffer(GL_DISPATCH_INDIRECT_BUFFER, dispatch);
                glBindBuffer(GL_PARAMETER_BUFFER_ARB, parameters);
                glBindVertexArray(vao);
                glUseProgram(program);
                glBindFramebuffer(GL_DRAW_FRAMEBUFFER, draw);
                glBindFramebuffer(GL_READ_FRAMEBUFFER, read);
                glViewport(viewport.get(0), viewport.get(1), viewport.get(2), viewport.get(3));
                glScissor(scissor.get(0), scissor.get(1), scissor.get(2), scissor.get(3));
                glProvokingVertex(provoke);
                glDepthFunc(depthFunc);
                glDepthMask(depthMask);
                for (int i = 0; i < flags.length; i++) {
                    if (enabled[i]) glEnable(flags[i]); else glDisable(flags[i]);
                }
                for (int i = 0; i < blend.length; i++) {
                    if (blend[i]) glEnablei(GL_BLEND, i); else glDisablei(GL_BLEND, i);
                }
            } finally {
                stack.close();
            }
        }
    }
}
