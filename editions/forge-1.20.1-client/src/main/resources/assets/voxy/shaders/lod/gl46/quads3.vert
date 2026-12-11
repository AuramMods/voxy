#version 460 core
#extension GL_ARB_gpu_shader_int64 : enable

#ifdef GL_ARB_gpu_shader_int64
#define QUAD_DATA_USE_64_BIT
#endif


#ifdef USE_NV_JANK
#extension GL_NV_gpu_shader5 : enable
#endif

#define QUAD_BUFFER_BINDING 1
#define MODEL_BUFFER_BINDING 3
#define MODEL_COLOUR_BUFFER_BINDING 4
#define POSITION_SCRATCH_BINDING 5
#define LIGHTING_SAMPLER_BINDING 1

#ifdef USE_SINGLE_TRI
#define USE_NV_BARRY
#endif

#import <voxy:lod/quad_format.glsl>
#import <voxy:lod/block_model.glsl>
#import <voxy:lod/gl46/bindings.glsl>
#import <voxy:lod/quad_util.glsl>

layout(location = 0) out flat uvec4 interData;
#ifndef USE_NV_BARRY
layout(location = 1) out vec2 uv;
#endif
layout(location = 2) out float boundaryDistanceSquared;
layout(location = 3) out vec3 trackLocalPosition;
layout(location = 6) flat out ivec4 storageSection;


#ifdef VOXY_DIRECT_TARGETS
#define DIRECT_COVER_BINDING 7
#import <voxy:lod/gl46/direct_cover.glsl>
layout(location = 4) out vec3 coverLocalPosition;
layout(location = 5) flat out ivec2 coverMask;
#endif

#ifdef USE_NV_JANK
#ifdef GL_NV_gpu_shader5
out gl_PerVertex {
    f16vec4 gl_Position;
};
#endif
#endif

#ifdef DEBUG_RENDER
layout(location = 7) out flat uint quadDebug;
#endif

vec2 taaShift();
#ifdef VOXY_PORTAL_GBUFFER
uniform uint voxyPortalId;
#endif
#ifdef VOXY_SHADOW_PASS
vec4 voxyShadowPosition(vec4 position);
#endif
#ifdef VOXY_SHADOW_EXACT_DEPTH
// Shadow clip position before and after the pack's warp, for quads.frag to correct the interpolation.
layout(location = 8) noperspective out vec3 shadowLinearPosition;
layout(location = 9) noperspective out vec3 shadowWarpedPosition;
#endif

//TODO: add a mechanism so that some quads can ignore backface culling
// this would help alot with stuff like crops as they would look kinda weird i think,
// same with flowers etc
void main() {
    #ifdef VOXY_PORTAL_GBUFFER
    taaOffset = voxyPortalId == 0u ? taaShift() : vec2(0.0);
    #else
    taaOffset = taaShift();
    #endif

    QuadData quad;
    uvec2 pos = positionBuffer[gl_BaseInstance];
    setupQuad(quad, quadData[uint(gl_VertexID)>>2], pos, (gl_VertexID&3) == 1);

    uint cornerId = gl_VertexID&3;

    trackLocalPosition = getQuadCornerPoint(quad, cornerId);
    ivec3 origin = (getLoDPosition(pos) << getLoDLevel(pos)) * 32;
    int face = planetFaceCount > 0 ? planetFaceAt(origin.xz + ivec2(extractPos(quadData[uint(gl_VertexID)>>2]).xz) * (1 << getLoDLevel(pos))) : -1;
    storageSection = ivec4(origin, face);
    #ifdef VOXY_DIRECT_TARGETS
    uint detail = getLoDLevel(pos);
    coverLocalPosition = planetFaceCount > 0 ? trackLocalPosition : trackLocalPosition - vec3(((getLoDPosition(pos) << detail) - baseSectionPos) * 32);
    coverMask = ivec2(lookupCoverMask(pos), 1 << detail);
    #endif
    vec3 boundaryOffset = face >= 0 ? planetRelative(face, origin, trackLocalPosition) : trackLocalPosition - cameraSubPos;
    boundaryDistanceSquared = dot(boundaryOffset, boundaryOffset);

    gl_Position =
    #ifdef USE_NV_JANK
    #ifdef GL_NV_gpu_shader5
    f16vec4
    #endif
    #endif
    (getQuadCornerPos(quad, cornerId));
    if (planetFaceCount > 0) {
        if (face < 0) {
            gl_Position = vec4(2, 2, 2, 1);
        } else {
            gl_Position = MVP * vec4(boundaryOffset + cameraSubPos, 1.0);
            gl_Position.xy += taaOffset * gl_Position.w;
        }
    }
    #ifdef VOXY_SHADOW_PASS
        #ifdef VOXY_SHADOW_EXACT_DEPTH
        shadowLinearPosition = gl_Position.xyz / gl_Position.w;
        #endif
        gl_Position = voxyShadowPosition(gl_Position);
        #ifdef VOXY_SHADOW_EXACT_DEPTH
        shadowWarpedPosition = gl_Position.xyz / gl_Position.w;
        #endif
    #endif


    #ifndef USE_NV_BARRY
    uv = getCornerUV(quad, cornerId);
    #endif

    //Note: other data is automatically discarded as it is undefiend and has not been generated
    interData = quad.attributeData;


    #ifdef DEBUG_RENDER
    //quadDebug = uint(extractDetail(pos));
    quadDebug = uint(gl_VertexID)>>2;
    #endif
}

#ifndef TAA_PATCH
vec2 taaShift() {return vec2(0.0);}
#endif
