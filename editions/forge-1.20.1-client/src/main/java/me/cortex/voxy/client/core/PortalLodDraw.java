package me.cortex.voxy.client.core;

import me.cortex.voxy.client.core.gl.shader.Shader;
import org.joml.Matrix3fc;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Vector4fc;
import org.lwjgl.system.MemoryStack;

import static org.lwjgl.opengl.GL33C.*;
import static org.lwjgl.opengl.GL45C.glBindTextureUnit;

/** Render-thread inputs for a single Optics aperture in the main Bliss G-buffer. */
public record PortalLodDraw(int framebuffer, int owners, int nearDepth, int entryDepth, int owner, int stamp, int query,
                            int x, int y, int width, int height, int targetWidth, int targetHeight,
                            Matrix4fc nearClip, Matrix3fc toSource, Vector4fc exitPlane, Matrix4fc cullingProjection,
                            Capture capture, float brightness) {
    static final int BACKGROUND = -1; // 0xffffffffu in quads.frag

    public record Capture(int framebuffer, int nearDepth, int width, int height) {}

    public PortalLodDraw(int framebuffer, int owners, int nearDepth, int entryDepth, int owner, int stamp, int query,
                         int x, int y, int width, int height, int targetWidth, int targetHeight,
                         Matrix4fc nearClip, Matrix3fc toSource, Vector4fc exitPlane, Matrix4fc cullingProjection) {
        this(framebuffer, owners, nearDepth, entryDepth, owner, stamp, query, x, y, width, height, targetWidth,
                targetHeight, nearClip, toSource, exitPlane, cullingProjection, null, 1);
    }

    PortalLodDraw captured(Capture crop) {
        return new PortalLodDraw(crop.framebuffer(), owners, crop.nearDepth(), entryDepth, owner, stamp, query,
                x, y, width, height, targetWidth, targetHeight, nearClip, toSource, exitPlane, cullingProjection, crop, brightness);
    }

    void bindOpaqueViewport() {
        if (capture == null) {
            glViewport(0, 0, targetWidth, targetHeight);
            glScissor(x, y, width, height);
        } else {
            float rx = (float) capture.width() / width;
            float ry = (float) capture.height() / height;
            org.lwjgl.opengl.GL41C.glViewportIndexedf(0, -x * rx, -y * ry, targetWidth * rx, targetHeight * ry);
            glScissor(0, 0, capture.width(), capture.height());
        }
    }

    public TraversalBounds traversalBounds() {
        // A few conservative pixels keep the cull frustum stable through subpixel jitter.
        return new TraversalBounds(Math.max(0, (x - 2) & ~7), Math.max(0, (y - 2) & ~7),
                Math.min(targetWidth, (x + width + 9) & ~7), Math.min(targetHeight, (y + height + 9) & ~7),
                targetWidth, targetHeight);
    }

    public record TraversalBounds(int left, int bottom, int right, int top, int screenWidth, int screenHeight) {
        public Matrix4f croppedProjection(Matrix4fc projection) {
            int width = right - left;
            int height = top - bottom;
            return new Matrix4f().translation((screenWidth - 2.0f * left - width) / width,
                            (screenHeight - 2.0f * bottom - height) / height, 0)
                    .scale((float) screenWidth / width, (float) screenHeight / height, 1)
                    .mul(projection);
        }
    }

    public void bind(Shader shader, int portalId) {
        bind(shader, portalId, nearDepth);
    }

    public void bind(Shader shader, int portalId, int opaqueDepth) {
        int program = shader.id();
        glUniform1ui(portalId, owner);
        if (owner == BACKGROUND) {
            glUniform1f(glGetUniformLocation(program, "voxyBackgroundBrightness"), brightness);
            glUniform4f(glGetUniformLocation(program, "voxyBackgroundCube"), exitPlane.x(), exitPlane.y(), exitPlane.z(), exitPlane.w());
            return;
        }
        int crop = glGetUniformLocation(program, "voxyPortalCrop");
        if (crop >= 0) {
            if (capture == null) glUniform4f(crop, 0, 0, 0, 0);
            else glUniform4f(crop, x, y, (float) width / capture.width(), (float) height / capture.height());
        }
        glUniform1f(glGetUniformLocation(program, "voxyPortalStamp"), stamp);
        glBindTextureUnit(4, owners);
        glBindSampler(4, 0);
        glBindTextureUnit(5, opaqueDepth);
        glBindSampler(5, 0);
        glUniform1i(glGetUniformLocation(program, "voxyPortalClipToSurface"), entryDepth != 0 ? 1 : 0);
        if (entryDepth != 0) {
            glBindTextureUnit(6, entryDepth);
            glBindSampler(6, 0);
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            glUniformMatrix4fv(glGetUniformLocation(program, "voxyPortalNearClip"), false, nearClip.get(stack.mallocFloat(16)));
            glUniformMatrix3fv(glGetUniformLocation(program, "voxyPortalToSource"), false, toSource.get(stack.mallocFloat(9)));
            glUniform4f(glGetUniformLocation(program, "voxyPortalExitPlane"), exitPlane.x(), exitPlane.y(), exitPlane.z(), exitPlane.w());
        }
    }
}
