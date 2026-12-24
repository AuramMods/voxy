#version 450 core

layout(binding = 0) uniform sampler2D casterDepth;

#ifdef SHIFTED
// Movement of the world since the map was drawn, in clip space before the pack's warp.
layout(location = 0) uniform vec3 shift;

vec4 voxyShadowPosition(vec4 position);
vec2 voxyShadowUnwarp(vec2 warped);

float depthAt(ivec2 texel) {
    return texelFetch(casterDepth, clamp(texel, ivec2(0), textureSize(casterDepth, 0) - 1), 0).r;
}

float slope(float before, float here, float after) {
    // One side can belong to another caster, so follow the flatter side.
    float down = here - before, up = after - here;
    return abs(down) < abs(up) ? down : up;
}

void main() {
    vec2 size = vec2(textureSize(casterDepth, 0));
    vec2 position = voxyShadowUnwarp(gl_FragCoord.xy / size * 2.0 - 1.0) - shift.xy;
    vec4 origin = voxyShadowPosition(vec4(position, 0.0, 1.0));
    vec2 held = (origin.xy * 0.5 + 0.5) * size;
    ivec2 texel = ivec2(floor(held));
    if (any(lessThan(texel, ivec2(0))) || any(greaterThanEqual(texel, ivec2(size)))) discard;
    float depth = depthAt(texel);
    if (depth == 1.0) discard;

    vec2 gradient = vec2(slope(depthAt(texel - ivec2(1, 0)), depth, depthAt(texel + ivec2(1, 0))),
                         slope(depthAt(texel - ivec2(0, 1)), depth, depthAt(texel + ivec2(0, 1))));
    float along = voxyShadowPosition(vec4(position, shift.z, 1.0)).z - origin.z;
    gl_FragDepth = clamp(depth + dot(gradient, held - vec2(texel) - 0.5) + along * 0.5, 0.0, 1.0);
}
#else
void main() {
    gl_FragDepth = texelFetch(casterDepth, ivec2(gl_FragCoord.xy), 0).r;
}
#endif
