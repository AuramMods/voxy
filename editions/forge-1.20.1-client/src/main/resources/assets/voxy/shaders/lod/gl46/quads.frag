#version 460 core
//Use quad shuffling to compute fragment mip
//#extension GL_KHR_shader_subgroup_quad: enable
#ifdef USE_SINGLE_TRI
#define USE_NV_BARRY
#endif

#ifdef USE_NV_BARRY
#extension GL_NV_fragment_shader_barycentric: require
#endif

layout(binding = 0) uniform sampler2D blockModelAtlas;

//#define DEBUG_RENDER

//TODO: need to fix when merged quads have discardAlpha set to false but they span multiple tiles
// however they are not a full block

layout(location = 0) in flat uvec4 interData;
#ifndef USE_NV_BARRY
layout(location = 1) in vec2 uv;
#endif
layout(location = 2) in float boundaryDistanceSquared;
layout(location = 3) in vec3 trackLocalPosition;
layout(location = 6) flat in ivec4 storageSection;
#ifdef VOXY_DIRECT_TARGETS
layout(binding = 7, std430) readonly buffer DirectCoverBuffer { uint coverWords[]; };
layout(location = 4) in vec3 coverLocalPosition;
layout(location = 5) flat in ivec2 coverMask;
#endif
layout(binding = 6, std430) readonly buffer NearTerrainSections {
    uvec4 nearTerrainHeader;
    ivec4 nearTerrainSections[];
};
layout(binding = 2, std430) readonly buffer TrackReplacementBlocks { ivec4 replacedTracks[]; };

#ifdef DEBUG_RENDER
layout(location = 7) in flat uint quadDebug;
#endif

#ifdef VOXY_SHADOW_EXACT_DEPTH
layout(location = 8) noperspective in vec3 shadowLinearPosition;
layout(location = 9) noperspective in vec3 shadowWarpedPosition;
vec4 voxyShadowPosition(vec4 position);

vec2 voxyWarpShadow(vec2 position, vec2 base, vec2 depthSlope) {
    vec4 warped = voxyShadowPosition(vec4(position, shadowLinearPosition.z + dot(depthSlope, position - base), 1.0));
    return warped.xy / warped.w;
}

// The pack warps shadow clip space at each vertex, but the rasterizer interpolates linearly between the
// warped corners. A merged LOD quad spans many blocks, so the middle of it lands at the wrong depth and
// position, worst near the player where the warp is strongest. Find the point of this fragment's plane
// that the warp sends to this texel and return how far, in pixels, the interpolants must move to reach it.
vec2 voxyShadowScreenCorrection() {
    mat2 linearPerPixel = mat2(dFdx(shadowLinearPosition.xy), dFdy(shadowLinearPosition.xy));
    vec2 depthPerPixel = vec2(dFdx(shadowLinearPosition.z), dFdy(shadowLinearPosition.z));
    if (!(abs(determinant(linearPerPixel)) > 1.0e-20)) return vec2(0.0);
    mat2 pixelPerLinear = inverse(linearPerPixel);
    vec2 depthSlope = depthPerPixel * pixelPerLinear;
    vec2 base = shadowLinearPosition.xy;
    vec2 target = shadowWarpedPosition.xy;

    // Shadow warps scale points about the shadow origin, so the scale at the interpolated point is a close
    // first guess. Damped Newton steps refine it; a step that does not reduce the error is halved.
    vec2 position = base;
    float warpedLength = length(voxyWarpShadow(base, base, depthSlope));
    if (warpedLength > 1.0e-9) position = target * (length(base) / warpedLength);
    vec2 error = voxyWarpShadow(position, base, depthSlope) - target;
    const float probe = 1.0 / 8192.0;
    for (int i = 0; i < 5; i++) {
        vec2 alongX = voxyWarpShadow(position + vec2(probe, 0.0), base, depthSlope) - target - error;
        vec2 alongY = voxyWarpShadow(position + vec2(0.0, probe), base, depthSlope) - target - error;
        mat2 jacobian = mat2(alongX, alongY) / probe;
        if (!(abs(determinant(jacobian)) > 1.0e-12)) break;
        vec2 newtonStep = inverse(jacobian) * error;
        #ifdef VOXY_SHADOW_EXPLICIT_DAMPING
        float score = dot(error, error);
        vec2 candidate = position - newtonStep;
        vec2 delta = voxyWarpShadow(candidate, base, depthSlope) - target;
        if (!(dot(delta, delta) < score)) {
            newtonStep *= 0.5;
            candidate = position - newtonStep;
            delta = voxyWarpShadow(candidate, base, depthSlope) - target;
            if (!(dot(delta, delta) < score)) {
                newtonStep *= 0.5;
                candidate = position - newtonStep;
                delta = voxyWarpShadow(candidate, base, depthSlope) - target;
                if (!(dot(delta, delta) < score)) break;
            }
        }
        position = candidate;
        error = delta;
        #else
        bool improved = false;
        for (int attempt = 0; attempt < 3 && !improved; attempt++) {
            vec2 candidate = position - newtonStep;
            vec2 candidateError = voxyWarpShadow(candidate, base, depthSlope) - target;
            if (dot(candidateError, candidateError) < dot(error, error)) {
                position = candidate;
                error = candidateError;
                improved = true;
            }
            newtonStep *= 0.5;
        }
        if (!improved) break;
        #endif
    }
    vec2 pixels = pixelPerLinear * (position - base);
    // A solve that went wrong must not throw the caster across the map.
    return all(lessThan(abs(pixels), vec2(4096.0))) ? pixels : vec2(0.0);
}
#endif

vec3 fragTrackLocalPosition;
#ifdef VOXY_DIRECT_TARGETS
vec3 fragCoverLocalPosition;
#endif


#ifndef PATCHED_SHADER
#if defined VOXY_SHADOW_PASS && defined VOXY_SHADOW_BOUNDS
#import <voxy:lod/gl46/shadow_tiles.glsl>
layout(binding = 9, std430) readonly restrict buffer DirtyShadowTiles {
    uint dirtyShadowTiles[];
};
#endif

#ifndef VOXY_SHADOW_PASS
layout(location = 0) out vec4 outColour;
#endif
#else

//Bind the model buffer and import the model system as we need it
#define MODEL_BUFFER_BINDING 3
#import <voxy:lod/block_model.glsl>

#endif

#import <voxy:lod/gl46/bindings.glsl>
#import <voxy:lod/lighting.glsl>


#import <voxy:util/depthutils.glsl>


vec4 uint2vec4RGBA(uint colour) {
    return vec4((uvec4(colour)>>uvec4(24,16,8,0))&uvec4(0xFF))/255.0;
}

uint unpackAlpha8(float alpha) {
    return uint(round(clamp(alpha, 0.0, 1.0) * 255.0));
}

vec4 sampleBaseTexel(vec2 texturePos) {
    return texelFetch(blockModelAtlas, ivec2(texturePos * vec2(textureSize(blockModelAtlas, 0))), 0);
}

bool sampleTintMask(vec2 texturePos) {
    return (unpackAlpha8(sampleBaseTexel(texturePos).a) & 1u) != 0u;
}

vec4 clearTintMaskFromColour(vec4 colour) {
    colour.a = float(unpackAlpha8(colour.a) & 0xFEu) / 255.0;
    return colour;
}

//bool useMipmaps() {
//    return (interData.x&2u)==0u;
//}

uint tintingState() {
    return (interData.x>>2)&3u;
}

bool modelIsLeaf() {
    return ((interData.w >> 13u) & 1u) != 0u;
}

bool useDiscard() {
    return (interData.x&1u)==1u;
}

bool useBalancedLeafCutout() {
    return ((interData.x >> 1u) & 1u) == 1u;
}

bool useOriginalLeafHandoff() {
    return useBalancedLeafCutout() || modelIsLeaf();
}

bool useCoarseFluidProxy() {
    return ((interData.w >> 14u) & 1u) == 1u;
}

#ifndef VOXY_SHADOW_PASS
#define VOXY_LOD_DEBUG_TINT
vec3 voxy_applyLodDebugTint(vec3 colour) {
    if (lodDebugTint == 0u) return colour;
    const vec3 palette[16] = vec3[16](
        vec3(0.05, 0.32, 1.0), vec3(0.06, 0.95, 0.22), vec3(1.0, 0.94, 0.06),
        vec3(1.0, 0.45, 0.04), vec3(1.0, 0.08, 0.08), vec3(0.60, 0.18, 1.0),
        vec3(0.04, 0.95, 0.95), vec3(1.0, 0.20, 0.65), vec3(0.68, 1.0, 0.15),
        vec3(0.08, 0.64, 0.60), vec3(0.98, 0.68, 0.45), vec3(0.37, 0.44, 0.89),
        vec3(0.67, 0.47, 0.20), vec3(0.92, 0.60, 0.93), vec3(0.59, 0.82, 0.98),
        vec3(0.90, 0.90, 0.90));
    const vec3 lumaWeights = vec3(0.2126, 0.7152, 0.0722);
    float luma = dot(colour, lumaWeights);
    vec3 hue = palette[(interData.w >> 8u) & 15u];
    vec3 chroma = hue - dot(hue, lumaWeights);

    // Fit the palette hue to the texel's brightness, allowing headroom for HDR reflections.
    float upper = max(1.0, max(colour.r, max(colour.g, colour.b)));
    float darkLimit = luma / max(0.00001, -min(chroma.r, min(chroma.g, chroma.b)));
    float lightLimit = (upper - luma) / max(0.00001, max(chroma.r, max(chroma.g, chroma.b)));
    vec3 tinted = vec3(luma) + chroma * min(darkLimit, lightLimit);
    return mix(colour, tinted, 0.5);
}
#endif

vec2 varyBalancedLeafUV(vec2 localUV, vec2 tile, out uint leafHash) {
    uvec2 tilePos = uvec2(max(tile, vec2(0.0f)));
    uint hash = interData.w >> 16u;
    hash ^= tilePos.x * 0x9e3779b9u;
    hash ^= tilePos.y * 0x85ebca6bu;
    hash ^= hash >> 16u;
    hash *= 0x7feb352du;
    hash ^= hash >> 15u;
    leafHash = hash;
    uint transform = hash & 7u;
    if ((transform & 1u) != 0u) localUV = localUV.yx;
    if ((transform & 2u) != 0u) localUV.x = 1.0f - localUV.x;
    if ((transform & 4u) != 0u) localUV.y = 1.0f - localUV.y;
    return fract(localUV + vec2((hash >> 3u) & 3u, (hash >> 5u) & 3u) / 16.0f);
}

bool sparseBalancedLeafHole(vec2 localUV, uint hash) {
    uvec2 pixel = uvec2(clamp(floor(localUV * 16.0f), vec2(0.0f), vec2(15.0f)));
    hash ^= pixel.x * 0x27d4eb2du;
    hash ^= pixel.y * 0x165667b1u;
    hash ^= hash >> 15u;
    hash *= 0x85ebca6bu;
    return (hash & 63u) == 0u;
}

uint getFace() {
    return (interData.x>>4)&7u;
}

uint faceTowardViewer(uint face) {
    // The index order points up on Y quads and toward the negative side on X/Z.
    return (face & ~1u) | uint(gl_FrontFacing != (face >= 2u));
}


uint getModelId() {
    return interData.x>>16;
}

vec2 getBaseUV() {
    uint face = getFace();
    uint modelId = interData.x>>16;
    vec2 modelUV = vec2(modelId&0xFFu, (modelId>>8)&0xFFu)*(1.0/(256.0));
    return modelUV + (vec2(face>>1, face&1u) * (1.0/(vec2(3.0, 2.0)*256.0)));
}


#ifdef PATCHED_SHADER
#import <voxy:compat/fragment_parameters.glsl>
#if defined TRANSLUCENT && defined VOXY_WATER_DEPTH_TEST
layout(binding = 3) uniform sampler2D nearOpaqueDepthTex;
bool voxy_inFrontOfNearDepth(float nearDepth);
#endif
#else

vec4 computeColour(vec2 texturePos, vec4 colour) {
    //Conditional tinting, TODO: FIXME: this is better but still not great, try encode data into the top bit of alpha so its per pixel

    uint tintingFunction = tintingState();
    bool doTint = tintingFunction==2;//Always tint if function == 2
    if (tintingFunction == 1) {//partial tint
        doTint = modelIsLeaf() || sampleTintMask(texturePos);
    }
    if (doTint) {
        colour *= uint2vec4RGBA(interData.z).yzwx;
    }
    #ifndef VOXY_SHADOW_PASS
    colour.rgb = voxy_applyLodDebugTint(colour.rgb);
    #endif
    return (colour * uint2vec4RGBA(interData.y)) + vec4(0,0,0,float(interData.w&0xFFu)/255);
}

#endif


ivec3 fragmentBlock() {
    uint face = getFace();
    vec3 inside = fragTrackLocalPosition;
    uint axis = face < 2u ? 1u : (face < 4u ? 2u : 0u);
    inside[axis] += (face & 1u) == 0u ? 0.001 : -0.001;
    return ivec3(floor(inside)) + (planetFaceCount > 0 ? storageSection.xyz : baseSectionPos * 32);
}

bool hasNearSection() {
    ivec3 section = fragmentBlock() >> 4;
    uint mask = nearTerrainHeader.x;
    uint slot = (uint(section.x) * 73856093u ^ uint(section.y) * 19349663u ^ uint(section.z) * 83492791u) & mask;
    for (uint probes = 0u; probes <= mask; probes++) {
        ivec4 entry = nearTerrainSections[slot];
        if (entry.w == 0) return false;
        if (all(equal(entry.xyz, section))) return true;
        slot = (slot + 1u) & mask;
    }
    return false;
}

bool hasDedicatedTrack() {
    if (trackReplacement.x < 0.5 || ((interData.w >> 15u) & 1u) == 0u) return false;
    ivec3 block = fragmentBlock();
    vec3 origin = vec3((block >> 4) * 16 - baseSectionPos * 32) - cameraSubPos;
    float distanceSq = dot(origin, origin);
    if (distanceSq < trackReplacement.y || distanceSq > trackReplacement.z) return false;
    uint mask = uint(replacedTracks.length()) - 1u;
    uint slot = (uint(block.x) * 73856093u ^ uint(block.y) * 19349663u ^ uint(block.z) * 83492791u) & mask;
    for (uint i = 0u; i <= mask; i++) {
        ivec4 entry = replacedTracks[slot];
        if (entry.w == 0) return false;
        if (all(equal(entry.xyz, block))) return true;
        slot = (slot + 1u) & mask;
    }
    return false;
}

#if defined(PATCHED_SHADER) && ((defined(VOXY_PORTAL_GBUFFER) && !defined(TRANSLUCENT)) || defined(VOXY_PORTAL_TRANSLUCENCY))
layout(binding = 4) uniform usampler2D voxyPortalOwners;
layout(binding = 5) uniform sampler2D voxyPortalNearDepth;
layout(binding = 6) uniform sampler2D voxyPortalEntryDepth;
uniform bool voxyPortalClipToSurface;
uniform vec4 voxyPortalCrop; // xy = original bounds origin, zw = original pixels per capture texel
uniform float voxyPortalStamp;
uniform mat4 voxyPortalNearClip;
uniform vec4 voxyPortalExitPlane;
#ifdef TRANSLUCENT
layout(binding = 2) uniform sampler2D voxyPortalLodDistances;
float voxyPortalOpaqueDistance;
void voxy_emitPortalTranslucent(VoxyFragmentParameters parameters, uint owner, vec3 position,
                               float opaqueDistance);
#ifdef VOXY_PORTAL_ANCESTORS
float voxyPortalSegmentEnd(uint owner, uint winner, vec3 position, float distance);
bool voxyPortalAncestorSurface;
#endif
#else
layout(location = 4) out vec4 voxyPortalDistance;
const uint BACKGROUND_VIEW = 0xffffffffu;
uniform float voxyBackgroundBrightness;
uniform vec4 voxyBackgroundCube;
#endif
uint voxyPortalOwner();

#define VOXY_PORTAL_CROP_COORDS
ivec2 voxyPortalSourcePixel() {
    return voxyPortalCrop.z > 0.0 ? ivec2(voxyPortalCrop.xy + gl_FragCoord.xy * voxyPortalCrop.zw) : ivec2(gl_FragCoord.xy);
}

void testPortalSurface(uint owner) {
    ivec2 pixel = ivec2(gl_FragCoord.xy);
    bool captured = voxyPortalCrop.z > 0.0;
    ivec2 sourcePixel = voxyPortalSourcePixel();
#ifdef TRANSLUCENT
    pixel = sourcePixel; // Resolved depths, parent ownership and LOD stamps are in main viewport coordinates.
    uint winner = texelFetch(voxyPortalOwners, sourcePixel, 0).r;
#else
    uint winner = captured ? owner : texelFetch(voxyPortalOwners, sourcePixel, 0).r;
#endif
    vec3 position = fragTrackLocalPosition - cameraSubPos;
    if (dot(voxyPortalExitPlane, vec4(position, 1.0)) > 0.0001) discard;
#if defined(TRANSLUCENT) && defined(VOXY_PORTAL_ANCESTORS)
    voxyPortalAncestorSurface = winner != owner;
    if (voxyPortalAncestorSurface) {
        float distance = length(position);
        voxyPortalOpaqueDistance = voxyPortalSegmentEnd(owner, winner, position, distance);
        if (distance >= voxyPortalOpaqueDistance) discard;
        return;
    }
#else
    if (winner != owner) discard;
#endif
    vec4 nearClip = voxyPortalNearClip * vec4(position, 1.0);
    float z = nearClip.z / nearClip.w * 0.5 + 0.5;
    if (voxyPortalClipToSurface && z <= texelFetch(voxyPortalEntryDepth, sourcePixel, 0).r + 2.0 / 16777215.0) discard;
    float nearSurface = texelFetch(voxyPortalNearDepth, pixel, 0).r;
    if (nearSurface < 1.0 && z >= nearSurface - 0.0000002) discard;
#ifdef TRANSLUCENT
    vec2 lod = texelFetch(voxyPortalLodDistances, pixel, 0).rg;
    voxyPortalOpaqueDistance = lod.y == voxyPortalStamp ? lod.x : 0.0;
    if (voxyPortalOpaqueDistance > 0.0 && length(position) >= voxyPortalOpaqueDistance) discard;
#else
    voxyPortalDistance = vec4(length(position), voxyPortalStamp, z, 1.0);
#endif
}
#endif

void main() {
    fragTrackLocalPosition = trackLocalPosition;
    #ifdef VOXY_DIRECT_TARGETS
    fragCoverLocalPosition = coverLocalPosition;
    #endif
    #ifdef VOXY_SHADOW_EXACT_DEPTH
    // Every interpolant is affine across the triangle, so moving them all by the same pixel offset
    // reaches the solved point exactly.
    vec2 shadowShift = voxyShadowScreenCorrection();
    fragTrackLocalPosition += dFdx(trackLocalPosition) * shadowShift.x + dFdy(trackLocalPosition) * shadowShift.y;
    #ifdef VOXY_DIRECT_TARGETS
    fragCoverLocalPosition += dFdx(coverLocalPosition) * shadowShift.x + dFdy(coverLocalPosition) * shadowShift.y;
    #endif
    #ifndef USE_NV_BARRY
    vec2 shadowUvShift = dFdx(uv) * shadowShift.x + dFdy(uv) * shadowShift.y;
    #endif
    gl_FragDepth = gl_FragCoord.z + dFdx(gl_FragCoord.z) * shadowShift.x + dFdy(gl_FragCoord.z) * shadowShift.y;
    #endif
#if defined(PATCHED_SHADER) && ((defined(VOXY_PORTAL_GBUFFER) && !defined(TRANSLUCENT)) || defined(VOXY_PORTAL_TRANSLUCENCY))
    uint owner = voxyPortalOwner();
    #ifndef TRANSLUCENT
    if (owner == BACKGROUND_VIEW) {
        vec3 offset = fragTrackLocalPosition - cameraSubPos - voxyBackgroundCube.xyz;
        if (all(lessThan(abs(offset), vec3(voxyBackgroundCube.w)))) discard;
    } else
    #endif
    if (owner != 0u) testPortalSurface(owner);
#endif
    if (hasDedicatedTrack()) discard;
//vec2 uv = vec2(0);
    //Tile is the tile we are in
    vec2 tile;
    #ifdef USE_NV_BARRY
    #ifdef USE_SINGLE_TRI
    if (gl_BaryCoordNV.x>=0.5||gl_BaryCoordNV.y>=0.5) discard;
    vec2 uv = gl_BaryCoordNV.yx*(vec2((interData.x>>8)&0xFu, (interData.x>>12)&0xFu)+1)*2;
    #else
    vec2 uv = mix(gl_BaryCoordNV.yx, 1-gl_BaryCoordNV.xz, gl_PrimitiveID&1)*(vec2((interData.x>>8)&0xFu, (interData.x>>12)&0xFu)+1);
    #endif
    #endif

    int strip = storageSection.w;
    if (planetFaceCount > 0 && strip >= 0 && strip < 6) {
        ivec3 block = fragmentBlock();
        ivec4 region = planetRegion[strip];
        int x = abs(block.x - (region.x + region.z) / 2);
        int z = abs(block.z);
        int y = block.y - planetEye[strip].w;
        // For equal components canonical ownership prefers vertical faces, then east/west.
        bool vertical = strip == 0 || strip == 2;
        bool eastWest = strip == 1 || strip == 3;
        if (y < max(x,z) || (!vertical && y == x) || (!vertical && !eastWest && y == z)) discard;
    }
    uint leafHash = 0u;
    #if defined(VOXY_SHADOW_EXACT_DEPTH) && !defined(USE_NV_BARRY)
    vec2 localUV = modf(uv + shadowUvShift, tile);
    #else
    vec2 localUV = modf(uv, tile);
    #endif
    if (useBalancedLeafCutout()) {
        localUV = varyBalancedLeafUV(localUV, tile, leafHash);
    }

    const vec2 faceScale = 1.0 / (vec2(3.0, 2.0) * 256.0);
    const float faceSize = 16.0;
    vec2 baseUV = getBaseUV();
    vec2 dx = dFdx(uv) * faceSize;
    vec2 dy = dFdy(uv) * faceSize;

    #ifdef VOXY_DIRECT_TARGETS
    if (coverMask.x < 0) discard;
    if (coverMask.x > 0) {
        uint face = getFace();
        vec3 inside = fragCoverLocalPosition;
        uint axis = face < 2u ? 1u : (face < 4u ? 2u : 0u);
        inside[axis] += (face & 1u) == 0u ? 0.001 : -0.001;
        int side = coverMask.y;
        ivec3 cell = clamp(ivec3(floor(inside / 32.0)), ivec3(0), ivec3(side - 1));
        int bit = cell.x + side * (cell.z + side * cell.y);
        if ((coverWords[coverMask.x + (bit >> 5)] & (1u << (bit & 31))) == 0u) discard;
    }
    #endif

    #ifdef TRANSLUCENT
    #ifdef VOXY_PORTAL_TRANSLUCENCY
    if (owner == 0u)
    #endif
    if ((interData.x & (1u << 7u)) != 0u && getFace() != faceTowardViewer(getFace())) discard;
    #endif

    if (hasNearSection()) discard;
    #ifdef VOXY_SHADOW_PASS
    #ifdef VOXY_SHADOW_BOUNDS
    if (shadowTileResolution != 0
            && dirtyShadowTiles[shadowTileIndex(ivec2(gl_FragCoord.xy), shadowTileResolution)] == 0u) discard;
    #endif
    #elif defined(TRANSLUCENT) && defined(VOXY_WATER_DEPTH_TEST)
    #ifdef VOXY_PORTAL_TRANSLUCENCY
    if (owner == 0u)
    #endif
    {
        float nearDepth = texelFetch(nearOpaqueDepthTex, ivec2(gl_FragCoord.xy), 0).r;
        if (!voxy_inFrontOfNearDepth(nearDepth)) discard;
    }
    #endif

    vec2 texPos = baseUV + clamp(localUV, 0.5 / faceSize, 1.0 - 0.5 / faceSize) * faceScale;
    #ifdef VOXY_SHADOW_PASS
    // Only balanced leaf cutouts use filtered alpha when writing depth.
    bool needsFilteredColour = useDiscard() && useBalancedLeafCutout();
    #else
    const bool needsFilteredColour = true;
    #endif
    float lod = 0.0;
    vec4 colour = vec4(0.0);
    if (needsFilteredColour) {
        lod = 0.5 * log2(max(1.0, max(dot(dx, dx), dot(dy, dy))));
        lod = min(lod, log2(faceSize));
        // Keep both trilinear levels inside this face. Adjacent tiles are unrelated models.
        float inset = 0.5 * exp2(ceil(lod)) / faceSize;
        vec2 filteredUV = clamp(localUV, inset, 1.0 - inset);
        colour = clearTintMaskFromColour(textureLod(blockModelAtlas, baseUV + filteredUV * faceScale, lod));
        if (useCoarseFluidProxy() && colour.a == 0.0f) {
            colour = clearTintMaskFromColour(sampleBaseTexel(baseUV + 0.5 * faceScale));
        }
    }

    //If we are in shaders and are a helper invocation, just exit, as it enables extra performance gains for small sized
    // fragments, we do this here after derivative computation
    //Trying it with all shaders
    //#ifdef PATCHED_SHADER
    #ifndef PATCHED_SHADER_ALLOW_DERIVATIVES
    if (gl_HelperInvocation) {
        return;
    }
    #endif
    //#endif

    if (any(notEqual(clamp(tile, vec2(0), vec2((interData.x>>8)&0xFu, (interData.x>>12)&0xFu)), tile))) {
        discard;
        return;
    }

    if (streamedTerrainRadiusSquared > 0.0) {
        vec2 offset = strip >= 0 ? (vec2(storageSection.xz - planetEye[strip].xz) + fragTrackLocalPosition.xz)
                                 : fragTrackLocalPosition.xz - cameraSubPos.xz;
        if (dot(offset, offset) > streamedTerrainRadiusSquared) discard;
    }

    #ifdef VOXY_SHADOW_PASS
    if (!useDiscard()) return;
    #endif

    //Also, small quad is really fking over the mipping level somehow
    #ifndef TRANSLUCENT
    float cutoutAlpha = useBalancedLeafCutout() ? colour.a : sampleBaseTexel(texPos).a;
    if (useBalancedLeafCutout() && lod < 1.0 && sparseBalancedLeafHole(localUV, leafHash)) {
        cutoutAlpha *= smoothstep(0.0, 1.0, lod);
    }
    float cutoutThreshold = useBalancedLeafCutout() ? 0.42f : 0.1f;
    colour.a = 1.0f;
    if (useDiscard() && cutoutAlpha <= cutoutThreshold) {
    //if (useDiscard() && (colour.a <= 0.1f)) {
    #else
    if (sampleBaseTexel(texPos).a == 0.0f) {
    #endif
        //This is stupidly stupidly bad for divergence
        //TODO: FIXME, basicly what this do is sample the exact pixel (no lod) for discarding, this stops mipmapping fucking it over
        #ifndef DEBUG_RENDER
        discard;
        return;
        #endif
    }

    #ifndef PATCHED_SHADER_ALLOW_DERIVATIVES
    if (gl_HelperInvocation) {
        return;
    }
    #endif

    #ifdef VOXY_SHADOW_PASS
    return;
    #elif !defined PATCHED_SHADER
    colour = computeColour(texPos, colour);
    outColour = colour;

    #ifdef DEBUG_RENDER
    uint hash = quadDebug*1231421+123141;
    hash ^= hash>>16;
    hash = hash*1231421+123141;
    hash ^= hash>>16;
    hash = hash * 1827364925 + 123325621;
    outColour = vec4(float(hash&15u)/15, float((hash>>4)&15u)/15, float((hash>>8)&15u)/15, 0);
    #endif

    #else
    uint modelId = getModelId();
    BlockModel model = modelData[modelId];
    uint tintingFunction = tintingState();
    bool doTint = tintingFunction==2;//Always tint if function == 2
    if (tintingFunction==1) {//Partial tint
        doTint = modelIsLeaf(model) || sampleTintMask(texPos);
    }
    vec4 tint = vec4(1);
    if (doTint) {
        tint = uint2vec4RGBA(interData.z).yzwx;
    }
    #ifndef VOXY_PACK_APPLIES_LOD_DEBUG_TINT
    if (lodDebugTint != 0u) {
        colour.rgb = voxy_applyLodDebugTint(colour.rgb * tint.rgb);
        tint.rgb = vec3(1.0);
    }
    #endif

    vec3 cameraOffset = fragTrackLocalPosition - cameraSubPos;
    if (strip >= 0) {
        // Horizontal distance belongs to the model's face, including across a fold.
        cameraOffset = transpose(mat3(planetRotation[strip])) * planetRelative(strip, storageSection.xyz, fragTrackLocalPosition);
    }
    uint modelFace = getFace();
    VoxyFragmentParameters parameters = VoxyFragmentParameters(colour, tile, texPos, modelFace, modelId,
        getLightmapUv(interData.y), tint, model.customId, modelFace, int((interData.w >> 8u) & 15u),
        dot(cameraOffset.xz, cameraOffset.xz));

    #ifdef VOXY_PORTAL_TRANSLUCENCY
    if (owner != 0u) {
        voxy_emitPortalTranslucent(parameters,
            owner, fragTrackLocalPosition - cameraSubPos, voxyPortalOpaqueDistance);
        return;
    }
    #endif
    uint face = faceTowardViewer(modelFace);
    if (strip >= 0) {
        vec3 normal = vec3(face >= 4u, face < 2u, face >= 2u && face < 4u) * ((face & 1u) == 0u ? -1.0 : 1.0);
        normal = mat3(planetRotation[strip]) * normal;
        face = (abs(normal.y) > 0.5 ? 0u : abs(normal.z) > 0.5 ? 2u : 4u) + uint(normal.x + normal.y + normal.z > 0.0);
    }
    #if defined(VOXY_PORTAL_GBUFFER) && !defined(TRANSLUCENT)
    if (owner == BACKGROUND_VIEW) {
        float shade = face == 1u ? 1.0 : face == 0u ? 0.52 : face < 4u ? 0.84 : 0.69;
        voxyPortalDistance = vec4(colour.rgb * tint.rgb * shade * voxyBackgroundBrightness, 1.0);
        return;
    }
    #endif
    parameters.face = face;
    voxy_emitFragment(parameters);

    #endif
}



//#ifdef GL_KHR_shader_subgroup_quad
/*
uint hash = (uint(tile.x)*(1<<16))^uint(tile.y);
uint horiz = subgroupQuadSwapHorizontal(hash);
bool sameTile = horiz==hash;
uint sv = mix(uint(-1), hash, sameTile);
uint vert = subgroupQuadSwapVertical(sv);
sameTile = sameTile&&vert==hash;
mipBias = sameTile?0:-5.0;
*/
/*
vec2 uvSmol = uv*(1.0/(vec2(3.0,2.0)*256.0));
float lDx = subgroupQuadSwapHorizontal(uvSmol.x)-uvSmol.x;
float lDy = subgroupQuadSwapVertical(uvSmol.y)-uvSmol.y;
float dDx = subgroupQuadSwapDiagonal(lDx);
float dDy = subgroupQuadSwapDiagonal(lDy);
vec2 dx = vec2(lDx, dDx);
vec2 dy = vec2(lDy, dDy);
colour = textureGrad(blockModelAtlas, texPos, dx, dy);
*/
//#else
//colour = texture(blockModelAtlas, texPos);
//#endif

//Undefine the depth stuff
#import <voxy:util/depthutils.glsl>

