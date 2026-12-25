// For the shine passes: colortex7 is half as wide and high as the screen, with SHINE_FULL as large. Include shine.glsl first, uses colortex2

// Mean over this many of its pixels squared. A rough surface mirrors a wide cone, a polished one shows edges
#define SHINE_SIDE 8
#define SHINE_SIDE_SMOOTH 4

// The screen pixel one of its pixels stands for: the first of the four that shines, x < 0 when none does
ivec2 shinePixel(ivec2 at, ivec2 size) {
#ifdef SHINE_FULL
    return texelFetch(colortex2, at, 0).r > 0.5 ? at : ivec2(-1);
#endif
    ivec2 p = at * 2;
    vec4 codes = textureGather(colortex2, (vec2(p) + 1.0) / vec2(size), 0);
    if (codes.w > 0.5) return p;
    if (codes.z > 0.5) return p + ivec2(1, 0);
    if (codes.x > 0.5) return p + ivec2(0, 1);
    return codes.y > 0.5 ? p + 1 : ivec2(-1);
}

int shineSide(Shine s) {
    return s.rough > 0.15 ? SHINE_SIDE : SHINE_SIDE_SMOOTH;
}
