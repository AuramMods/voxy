layout(binding = DIRECT_COVER_BINDING, std430) readonly buffer DirectCoverBuffer { uint coverWords[]; };

int lookupCoverMask(uvec2 pos) {
    uint mask = coverWords[0];
    uint hash = pos.x ^ (pos.y * 0x9e3779b9u);
    hash = (hash ^ (hash >> 16u)) * 0x85ebca6bu;
    uint slot = (hash ^ (hash >> 13u)) & mask;
    for (uint probes = 0u; probes <= mask; probes++) {
        uint index = 4u + slot * 4u;
        int offset = int(coverWords[index + 2u]);
        if (offset == 0) return 0;
        if (all(equal(uvec2(coverWords[index], coverWords[index + 1u]), pos))) return offset;
        slot = (slot + 1u) & mask;
    }
    return 0;
}
