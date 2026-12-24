// Daylight on the sides of blocks, as the game has it without shaders: full on top, less on the sides. Works in every GLSL version
// Not oldLighting=true in shaders.properties: that goes into the colour of the block and would darken it under lamps too
float sideLight(vec3 normal) {
#if RT_SIDES == 1
    vec3 n = normal * normal;
    // plants stand at an angle, the game doesn't shade them
    if (max(n.x, max(n.y, n.z)) > 0.98) return 0.6 * n.x + 0.8 * n.z + (normal.y > 0.0 ? 1.0 : 0.5) * n.y;
#endif
    return 1.0;
}
