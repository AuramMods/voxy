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
public record PortalLodDraw(int framebuffer, int owners, int nearDepth, int owner, int stamp, int query,
                            int x, int y, int width, int height, int targetWidth, int targetHeight,
                            Matrix4fc nearClip, Matrix3fc toSource, Vector4fc exitPlane) {
    public Matrix4f croppedProjection(Matrix4fc projection) {
        return new Matrix4f().translation((targetWidth - 2.0f * x - width) / width,
                        (targetHeight - 2.0f * y - height) / height, 0)
                .scale((float) targetWidth / width, (float) targetHeight / height, 1)
                .mul(projection);
    }

    public void bind(Shader shader, int portalId) {
        bind(shader, portalId, nearDepth);
    }

    public void bind(Shader shader, int portalId, int opaqueDepth) {
        int program = shader.id();
        glUniform1ui(portalId, owner);
        glUniform1f(glGetUniformLocation(program, "voxyPortalStamp"), stamp);
        glBindTextureUnit(4, owners);
        glBindSampler(4, 0);
        glBindTextureUnit(5, opaqueDepth);
        glBindSampler(5, 0);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            glUniformMatrix4fv(glGetUniformLocation(program, "voxyPortalNearClip"), false, nearClip.get(stack.mallocFloat(16)));
            glUniformMatrix3fv(glGetUniformLocation(program, "voxyPortalToSource"), false, toSource.get(stack.mallocFloat(9)));
            glUniform4f(glGetUniformLocation(program, "voxyPortalExitPlane"), exitPlane.x(), exitPlane.y(), exitPlane.z(), exitPlane.w());
        }
    }
}
