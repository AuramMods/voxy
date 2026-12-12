#version 450

#import <voxy:util/depthutils.glsl>

layout(location = 0) in vec2 uv;
layout(binding = 0) uniform sampler2D depthTex;
layout(location = 1) uniform ivec2 resizedSeedShift = ivec2(-1);
#ifdef OUTPUT_COLOUR
layout(location=0) out vec4 colour;
#endif

float reduceGather(vec2 coord) {
    vec4 depths = textureGather(depthTex, coord, 0);
    return REDUCTION(REDUCTION(depths.x, depths.y), REDUCTION(depths.z, depths.w));
}

float reduceResizedSeed() {
    ivec2 sourceSize = textureSize(depthTex, 0);
    ivec2 pixel = ivec2(gl_FragCoord.xy);
    ivec2 first = (pixel * sourceSize) >> resizedSeedShift;
    ivec2 last = ((pixel + 1) * sourceSize - 1) >> resizedSeedShift;
    // The power-of-two seed shrinks each axis by less than two. A texel's
    // footprint can still overlap three source texels along an axis.
    float depth = reduceGather((vec2(first) + 1.0) / vec2(sourceSize));
    if (depth == FAR) return depth;

    if (last.x == first.x + 2) {
        depth = REDUCTION(depth, texelFetch(depthTex, ivec2(last.x, first.y), 0).r);
        depth = REDUCTION(depth, texelFetch(depthTex, ivec2(last.x, min(first.y + 1, last.y)), 0).r);
    }
    if (depth != FAR && last.y == first.y + 2) {
        for (int x = first.x; x <= last.x; x++) {
            depth = REDUCTION(depth, texelFetch(depthTex, ivec2(x, last.y), 0).r);
        }
    }
    return depth;
}

void main() {
    float res = resizedSeedShift.x >= 0 ? reduceResizedSeed() : reduceGather(uv);

    #ifdef OUTPUT_COLOUR
    colour = vec4(res);
    #else
    gl_FragDepth = res; // Write conservative depth.
    #endif
}
