// Include rt.glsl and bounce.glsl first. See "Stored lamp light" in docs/ray-tracing.md
// Define LAMP_POWER, what you multiply the light with, and LAMP_MIN, the light below which you trace no lamp
#ifdef ANGELICA_RT_STORED_LIGHT
#extension GL_ARB_shader_storage_buffer_object : enable
uniform ivec2 angelica_rtStored;

layout(buffer_reference, std430, buffer_reference_align = 16) buffer RtSpots {
    uint64_t keys, lights, places, seen, wanted, pad;
    uint buckets, picture, wantedMask, asked, done, pad2;
    float least;
};
layout(buffer_reference, std430, buffer_reference_align = 16) readonly buffer RtSpotKeys { uvec4 v[]; };
layout(buffer_reference, std430, buffer_reference_align = 4) buffer RtSpotWords { uint w[]; };
layout(buffer_reference, std430, buffer_reference_align = 16) writeonly buffer RtSpotPlaces { uvec4 v[]; };

const uint SPOT_NONE = 0xFFFFFFFFu, SPOT_NOWHERE = 0xFFFFFFFEu, SPOT_ASKED = 0xFFFFFFFDu;
const uint SPOT_MOVES = 0x80000000u; // for the engine

// Pixels a spot is wide, at least
#define LAMP_SPOT_PIXELS 4.0

// Index of a tile, -1 without one. ask: makes room for it
int spotTile(bool ask, RtSpots head, ivec3 tile, uint kind, uint way, vec3 corner, vec3 normal, float off) {
    uint x = uint(tile.x) * 0x9E3779B1u ^ uint(tile.y) * 0x85EBCA77u ^ uint(tile.z) * 0xC2B2AE3Du ^ (kind + way) * 0x27D4EB2Fu;
    x = (x ^ x >> 15) * 0x2C1B3C6Du;
    x ^= x >> 13;
    uint y = uint(tile.x) * 0xD1B54A35u + uint(tile.y) * 0x94D049BBu + uint(tile.z) * 0xBF58476Du + (kind ^ way) * 0x369DEA0Fu;
    y = (y ^ y >> 14) * 0x9FB21C65u;
    y = max(y ^ y >> 16, 1u);
    uint bucket = (x & head.buckets) * 8u, now = head.picture;
    uint64_t keys = head.keys;
    for (uint k = 0u; k < 2u; k++) {
        uvec4 four = RtSpotKeys(keys).v[bucket / 4u + k];
        bvec4 same = equal(four, uvec4(y));
        if (any(same)) {
            uint i = bucket + k * 4u + (same.x ? 0u : same.y ? 1u : same.z ? 2u : 3u);
            RtSpotWords seen = RtSpotWords(head.seen);
            uint last = seen.w[i];
            // now and then is enough to say that it is on the screen
            if (now - (last & ~SPOT_MOVES) >= 8u) seen.w[i] = now | last & SPOT_MOVES;
            return int(i);
        }
        if (any(equal(four, uvec4(0u)))) break;
    }
    for (uint i = bucket; ask && i < bucket + 8u; i++) {
        uint had = atomicCompSwap(RtSpotWords(keys).w[i], 0u, y);
        if (had == y) return int(i);
        if (had != 0u) continue;
        RtSpotPlaces(head.places).v[i * 2u] = uvec4(floatBitsToUint(corner), kind | packHalf2x16(vec2(off, 0.0)) << 16);
        RtSpotPlaces(head.places).v[i * 2u + 1u] = uvec4(floatBitsToUint(normal), now);
        RtSpotWords(head.seen).w[i] = now;
        head.least = LAMP_MIN / LAMP_POWER;
        return int(i);
    }
    return -1;
}

const int SPOT_UNKNOWN = 0, SPOT_KNOWN = 1, SPOT_NEVER = 2;

int spotsAround(RtSpots head, bool ask, bool solid, int lod, vec3 p, vec3 normal, float off, out vec3 light) {
    light = vec3(0.0);
    vec3 b = abs(normal);
    int a = b.x > b.y && b.x > b.z ? 0 : b.y > b.z ? 1 : 2, u = a == 0 ? 2 : 0, v = a == 1 ? 2 : 1;
    float size = exp2(float(lod - 4));
    vec2 at = vec2(p[u], p[v]) / size - 0.5, f = fract(at);
    // half a spot more: 7 / 7 may come out below 1
    vec2 base = floor(at), corner2 = floor((base + 0.5) / 7.0);
    ivec2 inside = ivec2(base - corner2 * 7.0);
    bool near = off < 0.03;
    uint kind = uint(a) | uint(lod) << 3 | (near ? 1u : 0u) << 6 | (solid ? 0u : 1u) << 7, way = packSnorm4x8(vec4(normal, 0.0));
    ivec3 tile;
    tile[a] = int(floor((dot(p, normal) - off) * (near ? 64.0 : 16.0) + 0.5));
    tile[u] = int(corner2.x);
    tile[v] = int(corner2.y);
    vec3 corner = p;
    corner[u] = corner2.x * 7.0 * size;
    corner[v] = corner2.y * 7.0 * size;
    corner[a] -= (normal[u] * (corner[u] - p[u]) + normal[v] * (corner[v] - p[v])) / normal[a];
    int found = spotTile(ask, head, tile, kind, way, corner, normal, off);
    if (found < 0) return SPOT_UNKNOWN;
    RtSpotWords lights = RtSpotWords(head.lights);
    int first = found * 64 + inside.x + inside.y * 8;
    float all = 0.0;
    bool known = true;
    for (int i = 0; i < 4; i++) {
        int spot = first + (i & 1) + (i >> 1) * 8;
        uint l = lights.w[spot];
        if (l >= SPOT_ASKED) {
            if (ask && l == SPOT_NONE && atomicCompSwap(lights.w[spot], SPOT_NONE, SPOT_ASKED) == SPOT_NONE) {
                uint number = atomicAdd(head.asked, 1u);
                RtSpotWords(head.wanted).w[number & head.wantedMask] = uint(spot);
            }
            known = known && l == SPOT_NOWHERE;
            continue;
        }
        float w = ((i & 1) == 1 ? f.x : 1.0 - f.x) * (i > 1 ? f.y : 1.0 - f.y) + 1e-4;
        light += w * vec3(float(l & 511u), float(l >> 9 & 511u), float(l >> 18 & 511u)) * exp2(float(int(l >> 27) - 24));
        all += w;
    }
    light /= max(all, 1e-6);
    return !known ? SPOT_UNKNOWN : all > 0.0 ? SPOT_KNOWN : SPOT_NEVER;
}

int spotLod(float pixel, float slope) {
    return clamp(int(ceil(log2(LAMP_SPOT_PIXELS * pixel * 16.0) - 0.5 * log2(max(slope, 0.02)))), 0, 4);
}

// For the edge of a model, where the depth buffer mixes the normals of its sides. surface: p without off. eye: towards the camera
bool spotEdge(vec3 surface, vec3 normal, vec3 eye, float pixel, float off, out vec3 light) {
    light = vec3(0.0);
    if ((angelica_rtStored.x | angelica_rtStored.y) == 0) return false;
    RtSpots head = RtSpots(packUint2x32(uvec2(angelica_rtStored)));
    for (int i = 0; i < 2; i++) {
        vec3 b = abs(normal), side = vec3(0.0);
        int a = b.x > b.y && b.x > b.z ? 0 : b.y > b.z ? 1 : 2;
        side[a] = normal[a] < 0.0 ? -1.0 : 1.0;
        if (spotsAround(head, false, false, spotLod(pixel, dot(side, eye)), surface + side * off, side, off, light) == SPOT_KNOWN) return true;
        normal[a] = 0.0;
    }
    return false;
}

// Light of lamps of power 1, bounce light too. False where the pixel has to trace
// solid: false for models of blocks. off: how far p is in front of the surface. pixel: size of a screen pixel there. slope: cosine to the eye
bool spotLight(bool solid, vec3 p, vec3 normal, float pixel, float slope, float off, out vec3 light) {
    light = vec3(0.0);
    if ((angelica_rtStored.x | angelica_rtStored.y) == 0) return false;
    RtSpots head = RtSpots(packUint2x32(uvec2(angelica_rtStored)));
    int lod = spotLod(pixel, slope), got = spotsAround(head, true, solid, lod, p, normal, off, light);
    if (got == SPOT_KNOWN) return true;
    if (got == SPOT_NEVER) {
        if (!solid) return false;
        lod = 0;
        if (spotsAround(head, true, solid, lod, p, normal, off, light) == SPOT_KNOWN) return true;
    }
    for (int i = 0; i < 2; i++) {
        int other = lod + 1 - 2 * i;
        if (other >= 0 && other <= 4 && spotsAround(head, false, solid, other, p, normal, off, light) == SPOT_KNOWN) return true;
    }
#ifdef ANGELICA_RT_BOUNCE
    light = storedLight(p, normal);
    return bounceKnown(p, normal);
#else
    return false;
#endif
}
#endif
