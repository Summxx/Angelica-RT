// Ray queries on Angelica's terrain. Define RT_ANCHOR (any sampler the pass reads) and RT_ATLAS (block atlas) first.
#ifdef ANGELICA_RT
#extension GL_EXT_ray_query : require
#extension GL_ARB_gpu_shader_int64 : require
#extension GL_EXT_buffer_reference : require

uniform ivec2 angelica_rtTlas;    // address of the TLAS, low word first; 0 while there is nothing to trace
uniform ivec2 angelica_rtRecords; // address of the table of hit records
uniform vec3 angelica_rtCamera;   // the camera in the space of the TLAS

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

// No constant arrays in here: with two of them in a shader, AMD's driver on Windows (26.12.1) can read one in place of the other

// 0, 0.01, 0.1 or 0.5, w: word 10 of the record
float rtAlphaCutoff(uint w) {
    return dot(vec3(equal(uvec3((w >> 25) & 3u), uvec3(1u, 2u, 3u))), vec3(0.01, 0.1, 0.5));
}

// Corners of a quad's two triangles: 0 1 2 and 0 2 3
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

// Entities aren't opaque: check each candidate with rtEntityStops
const uint RT_ENTITIES = 4u;
const int RT_ENTITY_BIT = 0x800000;
layout(buffer_reference, std430, buffer_reference_align = 4) readonly buffer RtEntityParts { uint part[]; };
layout(buffer_reference, std430, buffer_reference_align = 16) readonly buffer RtEntityBoxes { vec4 box[]; };

// False when the ray leaves the part it starts on
bool rtEntityStops(int index, int primitive, vec3 origin, vec3 normal) {
    RtTable table = RtTable(packUint2x32(uvec2(angelica_rtRecords)));
    int slot = (index & 0x3FFFFF) * 2;
    uint part = RtEntityParts(table.quads[slot]).part[primitive];
    RtEntityBoxes boxes = RtEntityBoxes(table.quads[slot + 1]);
    vec4 lo = boxes.box[part * 2u];
    vec3 hi = boxes.box[part * 2u + 1u].xyz;
    bool inside = all(greaterThan(origin, lo.xyz - lo.w)) && all(lessThan(origin, hi + lo.w));
    return !inside || dot(normal, origin - (lo.xyz + hi) * 0.5) <= 0.0;
}

#ifdef ANGELICA_RT_ENTITY_TEXTURES
uniform sampler2D angelica_rtEntityAtlas;
layout(buffer_reference, std430, buffer_reference_align = 16) readonly buffer RtEntityLooks { uvec4 w[]; };

struct RtEntityHit {
    vec4 color;
    vec3 normal;
    vec2 light; // block, sky, 0 to 1
};

RtEntityHit rtEntityHit(int index, int primitive, vec2 bary) {
    uint64_t records = RtTable(packUint2x32(uvec2(angelica_rtRecords))).quads[(index & 0x3FFFFF) * 2 + 1];
    // the looks come after the boxes of all the parts
    uint look = 2u * (uint(RtEntityBoxes(records).box[1].w) + uint(primitive >> 1));
    uvec4 uvs = RtEntityLooks(records).w[look], more = RtEntityLooks(records).w[look + 1u];
    RtEntityHit hit;
    hit.color = vec4(unpackUnorm4x8(more.x).rgb, 1.0);
    if ((more.y >> 16 & 1u) != 0u) {
        ivec3 c = rtCorners(primitive);
        vec3 weights = vec3(1.0 - bary.x - bary.y, bary);
        vec2 uv = vec2(0.0);
        for (int i = 0; i < 3; i++) uv += vec2(float(uvs[c[i]] & 0xFFFFu), float(uvs[c[i]] >> 16)) * weights[i];
        hit.color *= textureLod(angelica_rtEntityAtlas, uv / 65536.0, 0.0);
    }
    hit.normal = normalize(unpackSnorm4x8(more.z).xyz);
    hit.light = vec2(float(more.y & 0xFFu), float(more.y >> 8 & 0xFFu)) / 240.0;
    return hit;
}
#endif

#ifdef RT_ATLAS
// Texel of a hit, from the mipmap the game would use. pixel: size of a screen pixel there, in blocks
vec4 rtTexel(RtQuads q, int primitive, vec2 bary, float pixel) {
    int base = (primitive >> 1) * 12;
    vec2 texels = abs(rtCornerUv(q, base, 2) - rtCornerUv(q, base, 0)) * vec2(textureSize(RT_ATLAS, 0));
    int lod = clamp(int(log2(max(max(texels.x, texels.y) * pixel, 1.0)) + 0.5), 0, textureQueryLevels(RT_ATLAS) - 1);
    return texelFetch(RT_ATLAS, ivec2(rtUv(q, primitive, bary) * vec2(textureSize(RT_ATLAS, lod))), lod);
}

// Alpha test, like the game does. Back faces are skipped: it culls them, and plants have a mirrored texture there
bool rtStops(int slot, int primitive, vec2 bary, vec3 dir, float pixel) {
    RtQuads q = rtQuads(slot);
    uint face = q.w[(primitive >> 1) * 12 + 10];
    float cutoff = rtAlphaCutoff(face);
    return dot(unpackSnorm4x8(face).xyz, dir) < 0.0 && rtTexel(q, primitive, bary, pixel).a >= cutoff;
}
#endif
#endif
