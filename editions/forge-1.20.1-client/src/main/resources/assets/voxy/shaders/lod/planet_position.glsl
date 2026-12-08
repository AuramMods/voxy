int planetFaceAt(ivec2 storage) {
    for (int i = 0; i < planetFaceCount; i++) {
        if (all(greaterThanEqual(storage, planetRegion[i].xy)) && all(lessThan(storage, planetRegion[i].zw))) return i;
    }
    return -1;
}

// Subtract integer origins before converting the displacement to a float, including in space.
vec3 planetRelative(int face, ivec3 blockOrigin, vec3 local) {
    return (planetRotation[face] * vec4(vec3(blockOrigin - planetEye[face].xyz) + local, 1.0)).xyz;
}
