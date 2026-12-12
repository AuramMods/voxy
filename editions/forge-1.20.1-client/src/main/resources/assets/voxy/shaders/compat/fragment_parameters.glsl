struct VoxyFragmentParameters {
    vec4 sampledColour;
    vec2 tile;
    vec2 uv;
    uint face;
    uint modelId;
    vec2 lightMap;
    vec4 tinting;
    uint customId;
    uint modelFace;
    int lodLevel; // Dedicated distant models have no terrain mip.
    float horizontalDistanceSquared;
};

void voxy_emitFragment(VoxyFragmentParameters parameters);
