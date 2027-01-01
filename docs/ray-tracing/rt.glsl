// Ray queries on Angelica's terrain. Define RT_ANCHOR (any sampler the pass reads) and RT_ATLAS (block atlas) first.
#ifdef ANGELICA_RT
#extension GL_EXT_ray_query : require
#extension GL_ARB_gpu_shader_int64 : require
#extension GL_EXT_buffer_reference : require

uniform ivec2 angelica_rtTlas;
uniform ivec2 angelica_rtRecords;
uniform vec3 angelica_rtCamera;

// Without the sampler read glslang turns this into an unbound variable. Use it inside rayQueryInitializeEXT.
#define RT_TLAS accelerationStructureEXT(packUint2x32(uvec2(angelica_rtTlas)) + uint64_t(textureSize(RT_ANCHOR, 0).x & 0))

const uint RT_WORLD = 1u;

bool rtReady() {
    return (angelica_rtTlas.x | angelica_rtTlas.y) != 0;
}

// Camera relative position to TLAS space
vec3 rtPosition(vec3 playerPos) {
    return playerPos + angelica_rtCamera;
}

// See "Hit records" in docs/ray-tracing.md
layout(buffer_reference, std430, buffer_reference_align = 8) readonly buffer RtTable { uint64_t quads[]; };
layout(buffer_reference, std430, buffer_reference_align = 4) readonly buffer RtQuads { uint w[]; };

#define RT_SLOT(q, committed) ((rayQueryGetIntersectionInstanceCustomIndexEXT(q, committed) & 0x3FFFFF) * 2 + rayQueryGetIntersectionGeometryIndexEXT(q, committed))

// No constant arrays: AMD's driver on Windows can mix up two of them, see docs/ray-tracing.md

// w: word 10 of the record
float rtAlphaCutoff(uint w) {
    return dot(vec3(equal(uvec3((w >> 25) & 3u), uvec3(1u, 2u, 3u))), vec3(0.01, 0.1, 0.5));
}

ivec3 rtCorners(int primitive) {
    return ivec3(0, 1, 2) + ivec3(0, 1, 1) * (primitive & 1);
}

RtQuads rtQuads(int slot) {
    return RtQuads(RtTable(packUint2x32(uvec2(angelica_rtRecords))).quads[slot]);
}

vec2 rtCornerUv(RtQuads q, int base, int corner) {
    uint w = q.w[base + corner];
    return vec2(float(w & 0xFFFFu), float(w >> 16)) * (1.0 / 65536.0);
}

vec2 rtUv(RtQuads q, int primitive, vec2 bary) {
    int base = (primitive >> 1) * 12;
    ivec3 c = rtCorners(primitive);
    return rtCornerUv(q, base, c.x) * (1.0 - bary.x - bary.y) + rtCornerUv(q, base, c.y) * bary.x + rtCornerUv(q, base, c.z) * bary.y;
}

#ifdef RT_ATLAS
// Texel of a hit, from the mipmap the game would use. pixel: size of a screen pixel there, in blocks
vec4 rtTexel(RtQuads q, int primitive, vec2 bary, float pixel) {
    int base = (primitive >> 1) * 12;
    vec2 texels = abs(rtCornerUv(q, base, 2) - rtCornerUv(q, base, 0)) * vec2(textureSize(RT_ATLAS, 0));
    int lod = clamp(int(log2(max(max(texels.x, texels.y) * pixel, 1.0)) + 0.5), 0, textureQueryLevels(RT_ATLAS) - 1);
    return texelFetch(RT_ATLAS, ivec2(rtUv(q, primitive, bary) * vec2(textureSize(RT_ATLAS, lod))), lod);
}

// Alpha test. Back faces are skipped like in the game
bool rtStops(int slot, int primitive, vec2 bary, vec3 dir, float pixel) {
    RtQuads q = rtQuads(slot);
    uint face = q.w[(primitive >> 1) * 12 + 10];
    float cutoff = rtAlphaCutoff(face);
    return dot(unpackSnorm4x8(face).xyz, dir) < 0.0 && rtTexel(q, primitive, bary, pixel).a >= cutoff;
}
#endif
#endif
