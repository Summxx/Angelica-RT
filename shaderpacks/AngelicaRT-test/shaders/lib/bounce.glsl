// Light that comes back from walls, floors and ceilings: Angelica stores it for each block of air next to a surface.
// Include rt.glsl first. See "Bounce light" in docs/ray-tracing.md
// All for a surface at a TLAS space position, for lamps of power 1. Black where nothing is stored:
// bounceLight(p, normal): what comes back from other surfaces. Add it to the light you trace
// storedLight(p, normal): with what the lamps give directly, a mean per block. For what a ray hit, it needs no ray to a lamp
#ifdef ANGELICA_RT_BOUNCE
uniform ivec2 angelica_rtBounce; // address of the pages, 0 while there are none

struct RtBounceCell {
    uint place, planes;
    uint head; // 1: filled, then the sides the air goes on through: +x -x +y -y +z -z
    uint sky;  // share of the sky each side sees, 5 bits each
    uint bounce[6]; // RGB9E5
    uint direct[6];
    uint settled[6];
    uint far[6];
};
layout(buffer_reference, std430, buffer_reference_align = 8) readonly buffer RtBounceCells { RtBounceCell c[]; };
layout(buffer_reference, std430, buffer_reference_align = 64) readonly buffer RtBouncePage { uint w[2048]; };
layout(buffer_reference, std430, buffer_reference_align = 16) readonly buffer RtBouncePages { uvec4 page[4096]; };

vec3 rtUnpack9995(uint w) {
    return vec3(float(w & 511u), float(w >> 9 & 511u), float(w >> 18 & 511u)) * exp2(float(int(w >> 27) - 24));
}

// Address of the cell of a block, 0 without one
uint64_t bounceCell(ivec3 p) {
    ivec3 s = p >> 4, q = p & 15;
    if (s.y < 0 || s.y > 15) return uint64_t(0);
    uvec4 at = RtBouncePages(packUint2x32(uvec2(angelica_rtBounce))).page[s.x & 15 | (s.z & 15) << 4 | s.y << 8];
    if ((at.x | at.y) == 0u || at.z != (uint(s.x) & 0xFFFFu | uint(s.z) << 16)) return uint64_t(0);
    uint64_t page = packUint2x32(at.xy);
    int k = q.x | q.z << 4 | q.y << 8;
    uint cell = RtBouncePage(page).w[k >> 1] >> ((k & 1) * 16) & 0xFFFFu;
    return cell == 0xFFFFu ? uint64_t(0) : page + uint64_t(8192) + uint64_t(cell) * uint64_t(112);
}

uint bounceHead(uint64_t cell) {
    return cell == uint64_t(0) ? 0u : RtBounceCells(cell).c[0].head;
}

// Light on side d of a cell. direct: with what the lamps give it, black on sides without a surface
vec3 bounceOf(uint64_t cell, uint d, bool direct) {
    vec3 light = rtUnpack9995(RtBounceCells(cell).c[0].bounce[d]);
    return direct ? light + rtUnpack9995(RtBounceCells(cell).c[0].direct[d]) : light;
}

bool bounceHas(uint64_t cell, uint d) {
    return (RtBounceCells(cell).c[0].place >> (12u + d) & 1u) != 0u;
}

// Whether a cell counts for that side. A surface goes on with surfaces: only they have the light of far lamps
bool bounceCounts(uint64_t cell, uint head, uint d, bool surface) {
    return (head & 1u) != 0u && (!surface || bounceHas(cell, d));
}

// One side of a block, a mean of the four blocks around the spot in the layer of air on the surface. Only of those the air reaches
// from the surface's own block, so nothing comes through a wall
vec3 bounceSide(uint64_t own, uint head, ivec3 block, vec3 at, uint d, bool direct) {
    int a = int(d >> 1), u = a == 0 ? 2 : 0, v = a == 1 ? 2 : 1;
    vec2 f = vec2(at[u], at[v]) - 0.5;
    ivec3 du = ivec3(0), dv = ivec3(0);
    du[u] = f.x < 0.0 ? -1 : 1;
    dv[v] = f.y < 0.0 ? -1 : 1;
    f = abs(f);
    uint toU = 2u << uint(u * 2 + (du[u] < 0 ? 1 : 0)), toV = 2u << uint(v * 2 + (dv[v] < 0 ? 1 : 0));
    uint64_t c1 = (head & toU) != 0u ? bounceCell(block + du) : uint64_t(0), c2 = (head & toV) != 0u ? bounceCell(block + dv) : uint64_t(0);
    uint h1 = bounceHead(c1), h2 = bounceHead(c2);
    uint64_t c3 = (h1 & toV) != 0u || (h2 & toU) != 0u ? bounceCell(block + du + dv) : uint64_t(0);
    vec4 w = vec4((1.0 - f.x) * (1.0 - f.y), f.x * (1.0 - f.y), (1.0 - f.x) * f.y, f.x * f.y);
    bool surface = bounceHas(own, d);
    vec3 sum = w.x * bounceOf(own, d, direct);
    float all = w.x;
    if (bounceCounts(c1, h1, d, surface)) {
        sum += w.y * bounceOf(c1, d, direct);
        all += w.y;
    }
    if (bounceCounts(c2, h2, d, surface)) {
        sum += w.z * bounceOf(c2, d, direct);
        all += w.z;
    }
    if (bounceCounts(c3, bounceHead(c3), d, surface)) {
        sum += w.w * bounceOf(c3, d, direct);
        all += w.w;
    }
    return sum / all;
}

vec3 bounceRead(vec3 p, vec3 normal, bool direct) {
    if ((angelica_rtBounce.x | angelica_rtBounce.y) == 0) return vec3(0.0);
    p += normal * 0.02;
    ivec3 block = ivec3(floor(p));
    uint64_t own = bounceCell(block);
    uint head = bounceHead(own);
    // a mob's head, or whatever else hangs in the open: what is stored below it
    for (int i = 0; i < 2 && (head & 1u) == 0u; i++) {
        block.y--;
        own = bounceCell(block);
        head = bounceHead(own);
    }
    if ((head & 1u) == 0u) return vec3(0.0);
    vec3 at = clamp(p - vec3(block), 0.0, 1.0), share = normal * normal, light = vec3(0.0);
    for (uint a = 0u; a < 3u; a++) {
        if (share[a] > 0.001) light += share[a] * bounceSide(own, head, block, at, a * 2u + (normal[a] < 0.0 ? 1u : 0u), direct);
    }
    return light;
}

vec3 bounceLight(vec3 p, vec3 normal) {
    return bounceRead(p, normal, false);
}

// Whether anything is stored there. Black light is an answer too
bool bounceKnown(vec3 p, vec3 normal) {
    if ((angelica_rtBounce.x | angelica_rtBounce.y) == 0) return false;
    ivec3 block = ivec3(floor(p + normal * 0.02));
    for (int i = 0; i < 3; i++) {
        if ((bounceHead(bounceCell(block)) & 1u) != 0u) return true;
        block.y--;
    }
    return false;
}

vec3 storedLight(vec3 p, vec3 normal) {
    return bounceRead(p, normal, true);
}
#endif
