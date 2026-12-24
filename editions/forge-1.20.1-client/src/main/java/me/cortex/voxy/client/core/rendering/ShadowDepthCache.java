package me.cortex.voxy.client.core.rendering;

import me.cortex.voxy.client.RenderStatistics;
import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.client.core.RenderProperties;
import me.cortex.voxy.client.core.gl.GlBuffer;
import me.cortex.voxy.client.core.gl.GlFramebuffer;
import me.cortex.voxy.client.core.gl.GlTexture;
import me.cortex.voxy.client.core.gl.shader.Shader;
import me.cortex.voxy.client.core.gl.shader.ShaderLoader;
import me.cortex.voxy.client.core.gl.shader.ShaderType;
import me.cortex.voxy.client.core.rendering.hierachical.HierarchicalOcclusionTraverser;
import me.cortex.voxy.client.core.rendering.hierachical.ShadowCasterChanges;
import me.cortex.voxy.client.core.rendering.post.FullscreenBlit;
import me.cortex.voxy.client.core.rendering.util.UploadStream;
import me.cortex.voxy.client.network.ClientLodStream;
import me.cortex.voxy.client.core.rendering.section.backend.mdic.MDICSectionRenderer;
import me.cortex.voxy.client.core.rendering.section.backend.mdic.MDICViewport;
import me.cortex.voxy.common.util.ExceptionCleanup;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Vector3f;

import static org.lwjgl.opengl.GL11C.*;
import static org.lwjgl.opengl.GL20C.glUniform1i;
import static org.lwjgl.opengl.GL20C.glUniform1f;
import static org.lwjgl.opengl.GL20C.glUniform3f;
import static org.lwjgl.opengl.GL20C.glUniform3i;
import static org.lwjgl.opengl.GL20C.glUniformMatrix4fv;
import static org.lwjgl.opengl.GL30C.*;
import static org.lwjgl.opengl.GL33C.glBindSampler;
import static org.lwjgl.opengl.GL42C.*;
import static org.lwjgl.opengl.GL43C.*;
import static org.lwjgl.opengl.GL45C.*;

public final class ShadowDepthCache implements AutoCloseable {
    // Moving and streaming change the distant casters on nearly every frame, far below what their shadows can show.
    private static final long HOLD = 150_000_000L;
    // Bliss's warped 1024 map has at least 0.0013 blocks per texel for each block of caster distance.
    private static final float LIGHT_TURN = 1.0f / 1024.0f;
    // The sun crosses this in three seconds. Only a time change turns the light further within the hold.
    private static final float MAX_LIGHT_TURN = 1.0f / 64.0f;
    // Oculus wraps the camera in single precision before snapping it. Nearby LOD casters have 0.15-block texels.
    private static final float LIGHT_SHIFT = 1.0f / 32.0f;
    // The held map has no casters in the strip that scrolls into view at its edge.
    private static final float MAX_LIGHT_SHIFT = 24.0f;

    private final RenderProperties properties;
    private final Matrix4f lightProjection = new Matrix4f();
    private final Matrix4f lightView = new Matrix4f();
    private final Vector3f lightShift = new Vector3f();
    private final float[] clear = {1.0f};
    private GlFramebuffer framebuffer;
    private GlTexture depth;
    private FullscreenBlit merge;
    private FullscreenBlit shiftedMerge;
    private FullscreenBlit clearTiles;
    private int target, size, format, curvature;
    private float casterRange;
    private double x, y, z;
    private long nearRevision = -1;
    private long atlasRevision = -1;
    private float lodRadius;
    private boolean streamed;
    private GlBuffer mask;
    private GlBuffer regions;
    private Shader markTiles;
    private final float[] transform = new float[16];
    private boolean cached;
    private long updated;
    private long traversalEpoch;
    private boolean shadowRequestsSettled;

    public ShadowDepthCache(RenderProperties properties) {
        this.properties = properties;
        if (properties.closerDepthCompare() == GL_GREATER) this.clear[0] = 0.0f;
    }

    /**
     * Draw Voxy's depth separately so that held depths can be combined with fresh
     * vanilla terrain and moving casters. False means the caller draws normally.
     */
    public boolean draw(MDICViewport viewport, int target, GlFramebuffer destination, ShadowCasterChanges changes,
                        long nearRevision, long atlasRevision, MDICSectionRenderer renderer, String shadowSource,
                        HierarchicalOcclusionTraverser traversal) {
        if (glIsEnabled(GL_SCISSOR_TEST) || glIsEnabled(GL_POLYGON_OFFSET_FILL)
                || (this.properties.closerDepthCompare() != GL_LESS && this.properties.closerDepthCompare() != GL_GREATER)) {
            this.cached = false;
            changes.clear();
            return false;
        }

        int curvature = VoxyConfig.CONFIG.earthCurveRatio;
        boolean streamed = ClientLodStream.hasScope();
        float lodRadius = ClientLodStream.clampRadius(VoxyConfig.CONFIG.getLodRenderDistanceBlocks());
        boolean sameMap = target == this.target && viewport.width == this.size
                && viewport.shadowCasterRange == this.casterRange && this.curvature == curvature
                && this.streamed == streamed && this.lodRadius == lodRadius
                && this.lightProjection.equals(viewport.vanillaProjection);
        float turn = lightTurn(this.lightView, viewport.modelView);
        lightShift(this.lightView, this.x, this.y, this.z,
                viewport.modelView, viewport.cameraX, viewport.cameraY, viewport.cameraZ, this.lightShift);
        float shift = Math.max(Math.abs(this.lightShift.x), Math.max(Math.abs(this.lightShift.y), Math.abs(this.lightShift.z)));
        boolean shifted = shift > LIGHT_SHIFT;
        boolean usable = this.cached && sameMap && turn <= MAX_LIGHT_TURN
                && (!shifted || shift <= MAX_LIGHT_SHIFT && this.canShift(shadowSource));

        boolean moved = shifted || turn > LIGHT_TURN;
        boolean newCoverage = moved || this.nearRevision != nearRevision || this.atlasRevision != atlasRevision
                || changes.requiresFullRefresh();
        long now = System.nanoTime();
        boolean due = !usable || now - this.updated >= HOLD;
        boolean redraw = due && (!usable || newCoverage || changes.regionCount() != 0);
        if (redraw || RenderStatistics.enabled
                || due && (!this.shadowRequestsSettled || traversal.needsShadowVisibilityRefresh())) {
            if (due) this.updated = now;
            if (redraw) {
                // An earlier readback cannot prove this view and node state are settled.
                this.traversalEpoch++;
                this.shadowRequestsSettled = false;
            }
            long epoch = this.traversalEpoch;
            traversal.doTraversal(viewport, empty -> {
                if (epoch == this.traversalEpoch) this.shadowRequestsSettled = empty;
            });
        }
        if (redraw) {
            if (usable && !newCoverage && curvature == 0) {
                this.updateTiles(viewport, changes, renderer, shadowSource);
            } else {
                if (target != this.target || viewport.width != this.size) {
                    this.releaseDepth();
                    this.format = glGetTextureLevelParameteri(target, 0, GL_TEXTURE_INTERNAL_FORMAT);
                }
                this.target = target;
                this.size = viewport.width;
                this.streamed = streamed;
                this.lodRadius = lodRadius;
                this.nearRevision = nearRevision;
                this.atlasRevision = atlasRevision;
                this.curvature = curvature;
                this.casterRange = viewport.shadowCasterRange;
                this.x = viewport.cameraX;
                this.y = viewport.cameraY;
                this.z = viewport.cameraZ;
                this.lightProjection.set(viewport.vanillaProjection);
                this.lightView.set(viewport.modelView);
                shifted = false;
                if (this.format != GL_DEPTH_COMPONENT24 && this.format != GL_DEPTH_COMPONENT32F
                        && this.format != GL_DEPTH_COMPONENT32 && this.format != GL_DEPTH_COMPONENT16) {
                    changes.clear();
                    return false;
                }
                this.allocate();
                glBindFramebuffer(GL_DRAW_FRAMEBUFFER, this.framebuffer.id);
                glDepthMask(true);
                glClearNamedFramebufferfv(this.framebuffer.id, GL_DEPTH, 0, this.clear);
                this.renderWholeMap(viewport, renderer);
                this.cached = true;
            }
            changes.clear();
        }

        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, destination.id);
        glDepthMask(true);
        glEnable(GL_DEPTH_TEST);
        glDepthFunc(this.properties.closerDepthCompare());
        glDisable(GL_CULL_FACE);
        glMemoryBarrier(GL_FRAMEBUFFER_BARRIER_BIT | GL_TEXTURE_FETCH_BARRIER_BIT);
        glBindTextureUnit(0, this.depth.id);
        glBindSampler(0, 0);
        if (shifted) {
            this.shiftedMerge.bind();
            var projection = viewport.vanillaProjection;
            glUniform3f(0, this.lightShift.x * projection.m00(), this.lightShift.y * projection.m11(),
                    this.lightShift.z * projection.m22());
            this.shiftedMerge.blit();
        } else {
            this.merge.bind();
            this.merge.blit();
        }
        return true;
    }

    /** The pack has to supply the inverse of its warp before held depths can slide with the camera. */
    private boolean canShift(String shadowSource) {
        if (this.shiftedMerge == null && this.clear[0] == 1.0f && shadowSource.contains("vec2 voxyShadowUnwarp(")) {
            this.shiftedMerge = new FullscreenBlit(this.properties, "voxy:post/merge_shadow_depth.frag",
                    shader -> shader.define("SHIFTED").addSource(ShaderType.FRAGMENT,
                            ShaderLoader.parse("voxy:post/merge_shadow_depth.frag") + "\n" + shadowSource));
        }
        return this.shiftedMerge != null;
    }

    /** Largest change in any light axis component. */
    static float lightTurn(Matrix4fc from, Matrix4fc to) {
        float x = Math.max(Math.abs(to.m00() - from.m00()), Math.max(Math.abs(to.m10() - from.m10()), Math.abs(to.m20() - from.m20())));
        float y = Math.max(Math.abs(to.m01() - from.m01()), Math.max(Math.abs(to.m11() - from.m11()), Math.abs(to.m21() - from.m21())));
        float z = Math.max(Math.abs(to.m02() - from.m02()), Math.max(Math.abs(to.m12() - from.m12()), Math.abs(to.m22() - from.m22())));
        return Math.max(x, Math.max(y, z));
    }

    /**
     * How far a fixed world position moved in light view space. Oculus snaps its map to a world-space grid, so this is
     * zero until the camera crosses a grid cell, even though the camera and the view matrix change on every frame.
     */
    static void lightShift(Matrix4fc oldView, double oldX, double oldY, double oldZ,
                           Matrix4fc view, double x, double y, double z, Vector3f shift) {
        double dx = x - oldX, dy = y - oldY, dz = z - oldZ;
        shift.set((float) (view.m30() - oldView.m30() - (oldView.m00() * dx + oldView.m10() * dy + oldView.m20() * dz)),
                (float) (view.m31() - oldView.m31() - (oldView.m01() * dx + oldView.m11() * dy + oldView.m21() * dz)),
                (float) (view.m32() - oldView.m32() - (oldView.m02() * dx + oldView.m12() * dy + oldView.m22() * dz)));
    }

    private void updateTiles(MDICViewport viewport, ShadowCasterChanges changes, MDICSectionRenderer renderer,
                             String shadowSource) {
        if (this.markTiles == null) {
            String source = ShaderLoader.parse("voxy:lod/gl46/mark_shadow_tiles.comp") + "\n" + shadowSource;
            this.markTiles = Shader.make().addSource(ShaderType.COMPUTE, source).compile();
            this.clearTiles = new FullscreenBlit(this.properties, "voxy:post/clear_shadow_tiles.frag");
            this.mask = new GlBuffer(16L * 16 * 4).name("Voxy dirty shadow tiles");
            this.regions = new GlBuffer(ShadowCasterChanges.MAX_REGIONS * 16L).name("Voxy changed shadow sections");
        }
        this.mask.zero();
        int count = changes.regionCount();
        changes.writeRegions(UploadStream.INSTANCE.upload(this.regions, 0, count * 16));
        UploadStream.INSTANCE.commit();
        var light = viewport.vanillaProjection.mul(viewport.modelView, new Matrix4f());
        light.translate(-viewport.innerTranslation.x, -viewport.innerTranslation.y, -viewport.innerTranslation.z);
        this.markTiles.bind();
        glUniformMatrix4fv(0, false, light.get(this.transform));
        glUniform3i(4, viewport.section.x, viewport.section.y, viewport.section.z);
        glUniform1i(5, count);
        glUniform1i(6, this.size);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 9, this.mask.id);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 10, this.regions.id);
        glMemoryBarrier(GL_BUFFER_UPDATE_BARRIER_BIT | GL_SHADER_STORAGE_BARRIER_BIT);
        glDispatchCompute((count + 63) / 64, 1, 1);
        glMemoryBarrier(GL_SHADER_STORAGE_BARRIER_BIT);
        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, this.framebuffer.id);
        glEnable(GL_DEPTH_TEST);
        glDepthMask(true);
        glDepthFunc(GL_ALWAYS);
        glDisable(GL_CULL_FACE);
        this.clearTiles.bind();
        glUniform1i(0, this.size);
        glUniform1f(1, this.clear[0]);
        this.clearTiles.blit();

        viewport.shadowDirtyTiles = this.mask;
        try {
            this.renderWholeMap(viewport, renderer);
        } finally {
            viewport.shadowDirtyTiles = null;
        }
    }

    /** The map outlives this frame's view, so it cannot leave out casters that only other views would show. */
    private void renderWholeMap(MDICViewport viewport, MDICSectionRenderer renderer) {
        viewport.shadowFullReceiverCoverage = true;
        try {
            renderer.renderShadowCasters(viewport);
        } finally {
            viewport.shadowFullReceiverCoverage = false;
        }
    }

    private void allocate() {
        if (this.depth != null) return;
        if (this.merge == null) this.merge = new FullscreenBlit(this.properties, "voxy:post/merge_shadow_depth.frag");
        if (this.framebuffer == null) {
            this.framebuffer = new GlFramebuffer().name("Voxy static shadow depth");
            glNamedFramebufferDrawBuffer(this.framebuffer.id, GL_NONE);
            glNamedFramebufferReadBuffer(this.framebuffer.id, GL_NONE);
        }
        this.depth = new GlTexture().store(this.format, 1, this.size, this.size).name("Voxy cached shadow depth");
        glTextureParameteri(this.depth.id, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
        glTextureParameteri(this.depth.id, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
        glNamedFramebufferTexture(this.framebuffer.id, GL_DEPTH_ATTACHMENT, this.depth.id, 0);
        this.framebuffer.verify();
    }

    private void releaseDepth() {
        if (this.depth == null) return;
        glNamedFramebufferTexture(this.framebuffer.id, GL_DEPTH_ATTACHMENT, 0, 0);
        this.depth.free();
        this.depth = null;
    }

    @Override
    public void close() {
        var cleanup = new ExceptionCleanup(null);
        cleanup.run(this::releaseDepth);
        if (this.framebuffer != null) cleanup.run(this.framebuffer::free);
        if (this.merge != null) cleanup.run(this.merge::delete);
        if (this.shiftedMerge != null) cleanup.run(this.shiftedMerge::delete);
        if (this.clearTiles != null) cleanup.run(this.clearTiles::delete);
        if (this.mask != null) cleanup.run(this.mask::free);
        if (this.regions != null) cleanup.run(this.regions::free);
        if (this.markTiles != null) cleanup.run(this.markTiles::free);
        cleanup.rethrow();
    }
}
