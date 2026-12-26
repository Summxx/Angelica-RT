// The lights Angelica lists for ray traced packs. Include rt.glsl first. See "Lights" in docs/ray-tracing.md
#ifdef ANGELICA_RT
layout(buffer_reference, std430, buffer_reference_align = 16) readonly buffer RtUvec4s { uvec4 v[]; };
layout(buffer_reference, std430, buffer_reference_align = 4) readonly buffer RtUints { uint v[]; };

vec3 rtLinear(uint rgb) {
    return pow(unpackUnorm4x8(rgb).rgb, vec3(2.2));
}

// Index of the cell around a TLAS space position, -1 outside the grid
int rtCell(vec3 p, vec4 grid, ivec3 size) {
    ivec3 c = ivec3(floor((p - grid.xyz) / grid.w));
    if (any(lessThan(c, ivec3(0))) || any(greaterThanEqual(c, size))) return -1;
    return c.x + size.x * (c.z + size.z * c.y);
}

#ifdef ANGELICA_RT_LIGHTS
// Light grid: a point per block that gives off light
uniform ivec2 angelica_rtLights;
uniform ivec2 angelica_rtLightCells;
uniform ivec2 angelica_rtLightIds;
uniform vec4 angelica_rtLightGrid;
uniform ivec3 angelica_rtLightGridSize;

struct RtLight {
    vec3 centre;
    vec3 color;
    float level;
    float radius; // of the block, or of the lights folded into it
    float power;  // how many lights of that level it stands for
};

// First light and count of a cell, the folded ones included
uvec2 rtLightCell(int cell) {
    uint w = RtUints(packUint2x32(uvec2(angelica_rtLightCells))).v[cell];
    return uvec2(w >> 6, w & 63u);
}

// w: level | share << 4 | rgb << 8, share: how much of the light takes the colour
vec3 rtLightColor(uint w) {
    return mix(vec3(1.0, 0.70, 0.39), rtLinear(w >> 8), float(w >> 4 & 15u) / 15.0);
}

RtLight rtLight(uint i) {
    uvec4 w = RtUvec4s(packUint2x32(uvec2(angelica_rtLights))).v[i];
    uint id = RtUints(packUint2x32(uvec2(angelica_rtLightIds))).v[i];
    bool folded = (id >> 31) != 0u;
    return RtLight(uintBitsToFloat(w.xyz), rtLightColor(w.w), float(w.w & 15u), folded ? float(id >> 16 & 255u) / 8.0 : 0.5, folded ? unpackHalf2x16(id).x : 1.0);
}

#ifdef ANGELICA_RT_DYNAMIC_LIGHTS
// Held torches, burning mobs and the like, no cells
uniform ivec2 angelica_rtDynLights;
uniform int angelica_rtDynLightCount;

RtLight rtDynLight(int i) {
    uvec4 w = RtUvec4s(packUint2x32(uvec2(angelica_rtDynLights))).v[i];
    return RtLight(uintBitsToFloat(w.xyz), rtLightColor(w.w), float(w.w & 15u), 0.0, 1.0);
}
#endif
#endif

#ifdef ANGELICA_RT_AREA_LIGHTS
// Area lights: the glowing faces themselves
uniform ivec2 angelica_rtAreaLights;
uniform ivec2 angelica_rtAreaCells;
uniform ivec2 angelica_rtAreaIndices;
uniform ivec2 angelica_rtAreaAggregates;
uniform vec4 angelica_rtAreaGrid;
uniform ivec3 angelica_rtAreaGridSize;

// The engine weights power by how bright the colour looks, this takes it back out
float rtFlux(float power, vec3 color) {
    return power / max(dot(color, vec3(0.2126, 0.7152, 0.0722)), 0.05);
}

struct RtArea {
    vec3 centre;
    vec3 u; // half edges, cross(u, v) points out
    vec3 v;
    vec3 color;
    float intensity;
    float reach;
    float power; // area x intensity, of all the faces it stands for
    bool twoSided;
};

// Everything a full cell has no room for
struct RtAggregate {
    vec3 centre;
    float power; // like RtArea
    vec3 boxMin;
    vec3 boxMax;
    vec3 color;
    vec3 normal; // mean, short when the lights face every way
};

// First index, count, first aggregate, aggregate count
uvec4 rtAreaCell(int cell) {
    return RtUvec4s(packUint2x32(uvec2(angelica_rtAreaCells))).v[cell];
}

RtArea rtArea(uint index) {
    uint i = RtUints(packUint2x32(uvec2(angelica_rtAreaIndices))).v[index] * 3u;
    RtUvec4s list = RtUvec4s(packUint2x32(uvec2(angelica_rtAreaLights)));
    uvec4 a = list.v[i], b = list.v[i + 1u], c = list.v[i + 2u];
    return RtArea(uintBitsToFloat(a.xyz), uintBitsToFloat(b.xyz), uintBitsToFloat(c.xyz), rtLinear(b.w), float(a.w >> 8 & 255u) / 255.0, float(a.w & 255u), rtFlux(uintBitsToFloat(c.w), rtLinear(b.w)), (b.w >> 25 & 1u) != 0u);
}

RtAggregate rtAggregate(uint index) {
    RtUvec4s list = RtUvec4s(packUint2x32(uvec2(angelica_rtAreaAggregates)));
    uvec4 a = list.v[index * 4u], b = list.v[index * 4u + 1u], c = list.v[index * 4u + 2u], d = list.v[index * 4u + 3u];
    return RtAggregate(uintBitsToFloat(a.xyz), rtFlux(uintBitsToFloat(a.w), rtLinear(b.w)), uintBitsToFloat(b.xyz), uintBitsToFloat(c.xyz), rtLinear(b.w), uintBitsToFloat(d.xyz));
}
#endif
#endif
