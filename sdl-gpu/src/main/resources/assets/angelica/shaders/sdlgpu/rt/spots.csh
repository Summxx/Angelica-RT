#version 460
#extension GL_EXT_ray_query : require
#extension GL_ARB_gpu_shader_int64 : require
#extension GL_EXT_buffer_reference : require

// Light of the area lights, stored for spots on the surfaces a pack draws. See "Stored lamp light" in docs/ray-tracing.md and VkRtSpots.
// The pack looks a spot up by where it is and asks for the ones that aren't there; a picture later they are. The jobs:
//   SWEEP: goes through the table: forgets what nobody has seen for long, lists what is on the screen and has to be done again
//   SHADE: finds the tiles on the screen where something that moves throws a shadow. Those are done in every picture
//   COUNT: how many spots TRACE does
//   TRACE: the light of a spot, a group each

#if defined SWEEP
layout(local_size_x = 64) in;
#elif defined COUNT
layout(local_size_x = 1) in;
#else
layout(local_size_x = 64) in;
#endif

layout(buffer_reference, std430, buffer_reference_align = 16) readonly buffer Vec4s { uvec4 v[]; };
layout(buffer_reference, std430, buffer_reference_align = 4) buffer Words { uint w[]; };
layout(buffer_reference, std430, buffer_reference_align = 8) readonly buffer Table { uint64_t quads[]; };
layout(buffer_reference, std430, buffer_reference_align = 4) readonly buffer Record { uint w[12]; };

// Shared with the pack (lib/spots.glsl)
layout(buffer_reference, std430, buffer_reference_align = 16) buffer Head {
    // 8 x 8 spots are a tile. Its last row and column are the first of the next one: a pixel finds the four around it in one tile
    uint64_t keys;   // a uint a tile, 8 tiles a bucket, 0: free
    uint64_t lights; // 64 uints a tile: light RGB9E5
    uint64_t places; // 2 uvec4 a tile: corner in TLAS space, axis | size << 3 | a model << 7 | how far that lies in front of the surface, half << 16;
                     // normal, picture its light is from. The spots are squares seen along that axis, the one the normal is closest to
    uint64_t seen;   // a uint a tile: picture that looked at it lately, bit 31: something that moves throws a shadow there
    uint64_t wanted; // spots the pack asks for, goes round
    uint64_t pad;
    uint buckets;    // less one
    uint picture;
    uint wantedMask;
    uint asked;      // written by the pack
    uint done;       // of those
    uint pad2;
    float least;     // taken off every lamp, for lamps of power 1. Written by the pack
};

layout(push_constant) uniform Push {
    uint64_t head;
    uint64_t scene;
    uint64_t todo;  // see below
    uint keep;      // SWEEP: pictures a spot stays unseen
    uint period;    // SWEEP: pictures until its light is worked out again
    uint fresh;     // COUNT: most new spots a picture, with the ones a change has made wrong
    uint again;     // COUNT: most of the others
    uint changes;   // SWEEP: changed boxes
    uint moving;    // 1: something moves
} push;

// Written by VkRtSpots, same order
layout(buffer_reference, std430, buffer_reference_align = 16) readonly buffer Scene {
    uint64_t tlas;
    uint64_t records;
    uint64_t areaLights;
    uint64_t areaCells;
    uint64_t areaIndices;
    uint64_t areaAggregates;
    uint64_t holes;  // a bit per texel of the block atlas, 1: something is there
    uint64_t bounce; // pages of VkRtBounce, 0 without them
    vec4 areaGrid;   // corner in TLAS space, size of a cell
    ivec4 areaSize;
    ivec2 atlas;     // its size
    ivec2 pad;
    vec4 changes[];  // two each: low corner, high corner. w of the first: how far the light of lamps in there goes, 0: something else changed
};

#define HEAD Head(push.head)
#define SCENE Scene(push.scene)
const uint NONE = 0xFFFFFFFFu, NOWHERE = 0xFFFFFFFEu, ASKED = 0xFFFFFFFDu;
const uint MOVES = 0x80000000u, PICTURE = 0x7FFFFFFFu;
const uint SPOTS = 64u, WIDE = 8u; // of a tile
const uint ON = 10u; // pictures since a tile on the screen was marked, at most: the pack does so every 8
// The todo buffer: indirect dispatch (3), new spots, first of them, listed because of a change, listed in turn, spots on the screen,
// tiles in the table, done because of a change, still open, indirect dispatch of SHADE (3), tiles in such a shadow. From LISTS on the two lists of spots, and one of
// the tiles on the screen
const uint LISTS = 16u, LIST = 65536u, ON_SCREEN = 32768u;
#define T_NEW 3
#define T_FIRST 4
#define T_CHANGED 5
#define T_TURN 6
#define T_SEEN 7
#define T_TILES 8
#define T_CHANGED_NOW 9
#define T_OPEN 10
#define T_SHADE 11
#define T_SHADED 14

#ifndef COUNT
const float BLEND = 2.0; // how far a spot looks into the next cell, blocks
const uint FOLD = 0x80000000u;
const vec3 LUMA = vec3(0.2126, 0.7152, 0.0722);

vec3 gammaColor(uint rgb) {
    return pow(unpackUnorm4x8(rgb).rgb, vec3(2.2));
}

float flux(float power, vec3 color) {
    return power / max(dot(color, LUMA), 0.05);
}

// The light of a lamp without its shadow, what lib/lamps.glsl of the test pack gives a pixel. For lamps of power 1
vec3 faceLight(uint index, vec3 p, vec3 normal) {
    uint i = Words(SCENE.areaIndices).w[index] * 3u;
    Vec4s list = Vec4s(SCENE.areaLights);
    uvec4 a = list.v[i];
    vec3 dir = uintBitsToFloat(a.xyz) - p;
    float far2 = dot(dir, dir), reach = float(a.w & 255u), level = dot(normal, dir);
    if (level <= 0.0 || far2 >= reach * reach) return vec3(0.0);
    uvec4 b = list.v[i + 1u], c = list.v[i + 2u];
    vec3 side = cross(uintBitsToFloat(b.xyz), uintBitsToFloat(c.xyz));
    float facing = -dot(side, dir);
    if ((b.w >> 25 & 1u) != 0u) facing = abs(facing);
    if (facing <= 0.0) return vec3(0.0);
    float end = far2 / (reach * reach);
    end = 1.0 - end * end;
    vec3 color = gammaColor(b.w);
    float weight = flux(uintBitsToFloat(c.w), color) * facing * level * inversesqrt(dot(side, side)) * end * end / (far2 * (far2 + 0.05)) - HEAD.least;
    return color * max(weight, 0.0);
}

// The same for lamps a full cell folded into one
vec3 foldLight(uint i, vec3 p, vec3 normal) {
    Vec4s list = Vec4s(SCENE.areaAggregates);
    uvec4 a = list.v[i * 4u], b = list.v[i * 4u + 1u], c = list.v[i * 4u + 2u];
    vec3 lo = uintBitsToFloat(b.xyz), hi = uintBitsToFloat(c.xyz), mean = uintBitsToFloat(list.v[i * 4u + 3u].xyz), color = gammaColor(b.w);
    float power = flux(uintBitsToFloat(a.w), color);
    vec3 extent = (hi - lo) * 0.5, dir = clamp(uintBitsToFloat(a.xyz), lo, hi) - p;
    float dist = max(length(dir), 1e-4);
    dir /= dist;
    float facing = max(-dot(mean, dir), 0.0) + 0.25 * max(1.0 - length(mean), 0.0);
    float weight = power * facing * max(dot(normal, dir), 0.0) / (dist * dist + dot(extent, extent) + 0.25);
    float reach = clamp(15.0 * sqrt(power / float(max(b.w >> 24, 1u))), 1.0, 31.0), end = dist * dist / (reach * reach);
    return color * (end < 1.0 ? weight * (1.0 - end * end) * (1.0 - end * end) : 0.0);
}

vec3 lampLight(uint id, vec3 p, vec3 normal) {
    return (id & FOLD) != 0u ? foldLight(id ^ FOLD, p, normal) : faceLight(id, p, normal);
}

// Where a ray to a lamp goes. at: the point of it to aim at, -1 to 1
vec3 aim(uint id, vec2 at, vec3 p) {
    if ((id & FOLD) != 0u) {
        uint i = (id ^ FOLD) * 4u;
        Vec4s list = Vec4s(SCENE.areaAggregates);
        vec3 centre = uintBitsToFloat(list.v[i].xyz), lo = uintBitsToFloat(list.v[i + 1u].xyz), hi = uintBitsToFloat(list.v[i + 2u].xyz);
        vec3 dir = clamp(centre + (hi - lo) * 0.35 * vec3(at, at.x * at.y), lo, hi) - p;
        // stop where the ray enters the box, the lamps are inside
        vec3 near = min((lo - p) / dir, (hi - p) / dir);
        return dir * clamp(max(max(near.x, near.y), near.z), 0.0, 1.0);
    }
    uint i = Words(SCENE.areaIndices).w[id] * 3u;
    Vec4s list = Vec4s(SCENE.areaLights);
    return uintBitsToFloat(list.v[i].xyz) + at.x * uintBitsToFloat(list.v[i + 1u].xyz) + at.y * uintBitsToFloat(list.v[i + 2u].xyz) - p;
}

const uint WORLD = 1u, STILL = 16u, MOVING = 32u; // STILL: chests and the like, in a structure of their own
const int ENTITY_BIT = 0x800000;

#define SLOT(q, c) rayQueryGetIntersectionInstanceCustomIndexEXT(q, c) & 0x3FFFFF, rayQueryGetIntersectionGeometryIndexEXT(q, c), rayQueryGetIntersectionPrimitiveIndexEXT(q, c)

layout(buffer_reference, std430, buffer_reference_align = 16) readonly buffer Boxes { vec4 v[]; };

// A part of a chest or the like. The ray doesn't meet the part it starts on
bool stops(int index, int primitive, vec3 from, vec3 way) {
    Table table = Table(SCENE.records);
    int slot = (index & 0x3FFFFF) * 2;
    uint part = Words(table.quads[slot]).w[primitive];
    Boxes boxes = Boxes(table.quads[slot + 1]);
    vec4 lo = boxes.v[part * 2u];
    vec3 hi = boxes.v[part * 2u + 1u].xyz;
    bool inside = all(greaterThan(from, lo.xyz - lo.w)) && all(lessThan(from, hi + lo.w));
    return !inside || dot(way, from - (lo.xyz + hi) * 0.5) <= 0.0;
}

Record recordOf(int instance, int geometry, int primitive) {
    return Record(Table(SCENE.records).quads[instance * 2 + geometry] + uint64_t((primitive >> 1) * 48));
}

vec2 cornerUv(Record r, int corner) {
    return vec2(float(r.w[corner] & 0xFFFFu), float(r.w[corner] >> 16)) / 65536.0;
}

// Alpha test of leaves, plants, grates
bool holds(Record r, int primitive, vec2 bary, vec3 dir) {
    if (dot(unpackSnorm4x8(r.w[10]).xyz, dir) >= 0.0) return false;
    ivec2 c = (primitive & 1) == 0 ? ivec2(1, 2) : ivec2(2, 3), size = SCENE.atlas;
    vec2 uv = cornerUv(r, 0) * (1.0 - bary.x - bary.y) + cornerUv(r, c.x) * bary.x + cornerUv(r, c.y) * bary.y;
    ivec2 t = clamp(ivec2(uv * vec2(size)), ivec2(0), size - 1);
    uint bit = uint(t.y) * uint(size.x) + uint(t.x);
    return (Words(SCENE.holes).w[bit >> 5] >> (bit & 31u) & 1u) != 0u;
}

// 1 when nothing of these is in the way
float seenBy(uint mask, vec3 from, vec3 way) {
    float far = length(way);
    uint64_t tlas = SCENE.tlas;
    rayQueryEXT q;
    rayQueryInitializeEXT(q, accelerationStructureEXT(tlas), gl_RayFlagsTerminateOnFirstHitEXT, mask, from, 0.0, way / far, max(far - 0.02, 0.0));
    while (rayQueryProceedEXT(q)) {
        int index = rayQueryGetIntersectionInstanceCustomIndexEXT(q, false);
        if ((index & ENTITY_BIT) != 0) {
            if (stops(index, rayQueryGetIntersectionPrimitiveIndexEXT(q, false), from, way)) rayQueryConfirmIntersectionEXT(q);
            continue;
        }
        if (holds(recordOf(SLOT(q, false)), rayQueryGetIntersectionPrimitiveIndexEXT(q, false), rayQueryGetIntersectionBarycentricsEXT(q, false), way)) rayQueryConfirmIntersectionEXT(q);
    }
    return rayQueryGetIntersectionTypeEXT(q, true) == gl_RayQueryCommittedIntersectionNoneEXT ? 1.0 : 0.0;
}

float seen(vec3 from, vec3 way) {
    return seenBy(WORLD | STILL, from, way);
}

vec2 spread(uint i) {
    return fract(0.5 + float(i) * vec2(0.7548776662, 0.5698402910));
}
#endif

#ifdef SWEEP
shared uint tiles, spots;

// The way from a tile to a lamp meets a box. The way is as wide as the tile on one end and as the lamp on the other
bool crosses(vec3 p, vec3 to, float wide, vec3 size, vec3 lo, vec3 hi) {
    vec3 side = mix(vec3(wide), size, clamp(dot((lo + hi) * 0.5 - p, to) / dot(to, to), 0.0, 1.0));
    vec3 a = (lo - side - p) / to, b = (hi + side - p) / to, near = min(a, b), far = max(a, b);
    return max(max(near.x, near.y), max(near.z, 0.0)) <= min(min(far.x, far.y), min(far.z, 1.0));
}

// Something changed there, or on the way to a lamp that counts
bool changed(vec3 p, vec3 normal, float wide) {
    for (uint c = 0u; c < push.changes; c++) {
        vec4 lo = SCENE.changes[c * 2u], hi = SCENE.changes[c * 2u + 1u];
        vec3 off = max(max(lo.xyz - p, p - hi.xyz), vec3(0.0));
        // right next to it the spots themselves may be others
        if (length(off) < max(lo.w, 1.5) + wide) return true;
    }
    ivec3 c = ivec3(floor((p - SCENE.areaGrid.xyz) / SCENE.areaGrid.w));
    if (any(lessThan(c, ivec3(0))) || any(greaterThanEqual(c, SCENE.areaSize.xyz))) return false;
    uvec4 list = Vec4s(SCENE.areaCells).v[c.x + SCENE.areaSize.x * (c.z + SCENE.areaSize.z * c.y)];
    for (uint k = 0u; k < list.y + list.w; k++) {
        vec3 to, size;
        uint id;
        if (k < list.y) {
            uint i = Words(SCENE.areaIndices).w[list.x + k] * 3u;
            Vec4s lamps = Vec4s(SCENE.areaLights);
            to = uintBitsToFloat(lamps.v[i].xyz) - p;
            size = abs(uintBitsToFloat(lamps.v[i + 1u].xyz)) + abs(uintBitsToFloat(lamps.v[i + 2u].xyz));
            id = list.x + k;
        } else {
            uint i = (list.z + k - list.y) * 4u;
            Vec4s lamps = Vec4s(SCENE.areaAggregates);
            vec3 lo = uintBitsToFloat(lamps.v[i + 1u].xyz), hi = uintBitsToFloat(lamps.v[i + 2u].xyz);
            to = clamp(uintBitsToFloat(lamps.v[i].xyz), lo, hi) - p;
            size = (hi - lo) * 0.5;
            id = list.z + k - list.y | FOLD;
        }
        if (dot(lampLight(id, p, normal), LUMA) < 0.0005) continue;
        for (uint m = 0u; m < push.changes; m++) {
            if (SCENE.changes[m * 2u].w == 0.0 && crosses(p, to, wide, size, SCENE.changes[m * 2u].xyz, SCENE.changes[m * 2u + 1u].xyz)) return true;
        }
    }
    return false;
}

void tile(uint i) {
    Words keys = Words(HEAD.keys), lights = Words(HEAD.lights), seen = Words(HEAD.seen), todo = Words(push.todo);
    if (keys.w[i] == 0u) return;
    uint now = HEAD.picture, age = now - (seen.w[i] & PICTURE);
    uvec4 place = Vec4s(HEAD.places).v[i * 2u], more = Vec4s(HEAD.places).v[i * 2u + 1u];
    if (age > push.keep) {
        for (uint k = 0u; k < SPOTS; k++) lights.w[i * SPOTS + k] = NONE;
        keys.w[i] = 0u;
        return;
    }
    atomicAdd(tiles, 1u);
    // what changes while nobody looks is done when somebody does: its light is old by then
    if (age > ON) return;
    if ((push.moving & 1u) != 0u) {
        uint at = atomicAdd(todo.w[T_SHADE], 1u);
        if (at < ON_SCREEN) todo.w[LISTS + 2u * LIST + at] = i;
    }
    // whatever moved is gone
    bool altered = (push.moving & 1u) == 0u && seen.w[i] >= MOVES;
    if (altered) seen.w[i] &= PICTURE;
    if (push.changes > 0u) {
        float size = exp2(float(place.w >> 3 & 7u) - 4.0);
        uint a = place.w & 3u, u = a == 0u ? 2u : 0u, v = a == 1u ? 2u : 1u;
        vec3 p = uintBitsToFloat(place.xyz), normal = uintBitsToFloat(more.xyz);
        p[u] += 4.0 * size;
        p[v] += 4.0 * size;
        p[a] -= 4.0 * size * (normal[u] + normal[v]) / normal[a];
        altered = changed(p, normal, 4.0 * size) || altered;
    }
    uvec2 some = uvec2(0u);
    for (uint k = 0u; k < SPOTS; k++) if (lights.w[i * SPOTS + k] != NONE) some[k >> 5] |= 1u << (k & 31u);
    uint n = uint(bitCount(some.x) + bitCount(some.y)), old = now - more.w;
    atomicAdd(spots, n);
    if (n == 0u) return;
    bool first = altered || old > push.period * 4u;
    if (!first && old < push.period) return;
    // there may be no time for all of them: old until it is done
    if (first) Words(HEAD.places).w[i * 8u + 7u] = now - 0x1000000u;
    uint at = atomicAdd(todo.w[first ? T_CHANGED : T_TURN], n);
    for (uint h = 0u; h < 2u; h++) {
        for (uint rest = some[h]; rest != 0u && at < LIST; rest &= rest - 1u) todo.w[LISTS + (first ? 0u : LIST) + at++] = i * SPOTS + h * 32u + uint(findLSB(rest));
    }
}

void main() {
    if (gl_LocalInvocationID.x == 0u) tiles = spots = 0u;
    barrier();
    tile(gl_GlobalInvocationID.x);
    barrier();
    if (gl_LocalInvocationID.x != 0u || tiles == 0u) return;
    atomicAdd(Words(push.todo).w[T_TILES], tiles);
    atomicAdd(Words(push.todo).w[T_SEEN], spots);
}
#endif

#ifdef COUNT
void main() {
    Words todo = Words(push.todo);
    uint first = HEAD.done, open = HEAD.asked - first;
    // more than fit went round: those are found by the sweep
    if (open > HEAD.wantedMask + 1u) {
        first = HEAD.asked - HEAD.wantedMask - 1u;
        open = HEAD.wantedMask + 1u;
    }
    uint now = min(open, push.fresh), changed = min(min(todo.w[T_CHANGED], LIST), push.fresh - now), turn = min(min(todo.w[T_TURN], LIST), push.again);
    HEAD.done = first + now;
    todo.w[0] = now + changed + turn;
    todo.w[1] = todo.w[2] = 1u;
    todo.w[T_NEW] = now;
    todo.w[T_FIRST] = first;
    todo.w[T_CHANGED_NOW] = changed;
    todo.w[T_OPEN] = open - now;
}
#endif

#if defined TRACE || defined SHADE
const uint THREADS = 64u, MOST = 192u;
shared float strong[MOST];
shared uint ids[MOST];

// The lamps of the lists around a place, by how near their cells are, and how strong each is there. All threads of a group. Back: how many
uint lampsAround(uint lane, vec3 p, vec3 normal, uint u, uint v, float blend) {
    uint first[8], count[8], n = 0u;
    float share[4];
    for (int k = 0; k < 4; k++) {
        vec3 q = p;
        share[k] = 1.0;
        vec2 inCell = mod(vec2(p[u], p[v]) - vec2(SCENE.areaGrid[u], SCENE.areaGrid[v]), SCENE.areaGrid.w);
        for (int s = 0; s < 2; s++) {
            float low = max(0.5 - inCell[s] / (2.0 * blend), 0.0), high = max(0.5 - (SCENE.areaGrid.w - inCell[s]) / (2.0 * blend), 0.0), more = max(low, high);
            bool other = (k >> s & 1) != 0;
            share[k] *= other ? more : 1.0 - more;
            if (other) q[s == 0 ? u : v] += low > high ? -blend : blend;
        }
        first[k * 2] = first[k * 2 + 1] = count[k * 2] = count[k * 2 + 1] = 0u;
        ivec3 c = ivec3(floor((q - SCENE.areaGrid.xyz) / SCENE.areaGrid.w));
        if (share[k] <= 0.0 || any(lessThan(c, ivec3(0))) || any(greaterThanEqual(c, SCENE.areaSize.xyz))) continue;
        uvec4 list = Vec4s(SCENE.areaCells).v[c.x + SCENE.areaSize.x * (c.z + SCENE.areaSize.z * c.y)];
        first[k * 2] = list.x;
        count[k * 2] = min(list.y, MOST - n);
        n += count[k * 2];
        first[k * 2 + 1] = list.z;
        count[k * 2 + 1] = min(list.w, MOST - n);
        n += count[k * 2 + 1];
    }
    for (uint e = lane; e < n; e += THREADS) {
        uint k = 0u, i = e;
        while (i >= count[k]) i -= count[k++];
        uint id = first[k] + i | ((k & 1u) != 0u ? FOLD : 0u);
        ids[e] = id;
        strong[e] = share[k >> 1] * dot(lampLight(id, p, normal), LUMA);
    }
    return n;
}
#endif

#ifdef SHADE
// Rays from a tile, and how many of them have to meet something that moves
#ifndef LOOKS
#define LOOKS 128
#endif
#ifndef HIDDEN
#define HIDDEN 1u
#endif
shared uint hidden;

void main() {
    if (gl_WorkGroupID.x >= ON_SCREEN) return;
    uint lane = gl_LocalInvocationID.x, i = Words(push.todo).w[LISTS + 2u * LIST + gl_WorkGroupID.x];
    uvec4 place = Vec4s(HEAD.places).v[i * 2u];
    vec3 normal = uintBitsToFloat(Vec4s(HEAD.places).v[i * 2u + 1u].xyz), corner = uintBitsToFloat(place.xyz);
    uint a = place.w & 3u, u = a == 0u ? 2u : 0u, v = a == 1u ? 2u : 1u;
    float size = exp2(float(place.w >> 3 & 7u) - 1.0);
    vec3 toU = vec3(0.0), toV = vec3(0.0);
    toU[u] = toV[v] = size;
    toU[a] = -size * normal[u] / normal[a];
    toV[a] = -size * normal[v] / normal[a];
    if (lane == 0u) hidden = 0u;
    uint n = lampsAround(lane, corner + 0.5 * (toU + toV), normal, u, v, 1e-3);
    barrier();
    float all = 0.0;
    for (uint e = 0u; e < n; e++) all += strong[e];
    if (all > 0.0) {
        // each ray stands for the same part of the light. One is enough: a tile that leaves out what its neighbours have shows on a smooth floor
        for (uint r = lane; r < uint(LOOKS) && hidden < HIDDEN; r += THREADS) {
            float at = (float(r) + 0.5) / float(LOOKS) * all, before = 0.0;
            uint e = 0u;
            while (e + 1u < n && before + strong[e] < at) before += strong[e++];
            // spread over the tile in another order than over the lamps
            vec2 spot = fract(spread(r * 37u % uint(LOOKS)));
            vec3 p = corner + spot.x * toU + spot.y * toV, way = aim(ids[e], fract(spread(r)) * 2.0 - 1.0, p);
            if (seenBy(MOVING, p, way) == 0.0 && seen(p, way) > 0.0) atomicAdd(hidden, 1u);
        }
    }
    barrier();
    if (lane != 0u) return;
    Words looked = Words(HEAD.seen), lights = Words(HEAD.lights), todo = Words(push.todo);
    bool now = hidden >= HIDDEN, last = looked.w[i] >= MOVES;
    if (!now && !last) return;
    looked.w[i] = looked.w[i] & PICTURE | (now ? MOVES : 0u);
    // once more without it when it has gone
    uint some = 0u;
    for (uint k = 0u; k < SPOTS; k++) if (lights.w[i * SPOTS + k] != NONE) some++;
    uint at = atomicAdd(todo.w[T_CHANGED], some);
    for (uint k = 0u; k < SPOTS && at < LIST; k++) if (lights.w[i * SPOTS + k] != NONE) todo.w[LISTS + at++] = i * SPOTS + k;
    atomicAdd(todo.w[T_SHADED], 1u);
}
#endif

#ifdef TRACE
#ifndef RAYS
#define RAYS 256 // a spot
#endif
#ifndef TRIES
#define TRIES 16 // places in a spot the rays start from
#endif
uint pack9995(vec3 c) {
    c = clamp(c, vec3(0.0), vec3(65000.0));
    float top = max(c.r, max(c.g, c.b));
    int e = max(-16, findMSB(max(int(top * 65536.0), 1)) - 16) + 16;
    float scale = exp2(float(24 - e));
    if (floor(top * scale + 0.5) >= 512.0) {
        e++;
        scale *= 0.5;
    }
    uvec3 m = uvec3(c * scale + 0.5);
    return m.r | m.g << 9 | m.b << 18 | uint(e) << 27;
}

// Is there a surface looking that way, and nothing solid around the place in front of it? The rays don't know every model
bool open(vec3 p, vec3 normal, float off, bool model) {
    uint64_t tlas = SCENE.tlas;
    rayQueryEXT q;
    rayQueryInitializeEXT(q, accelerationStructureEXT(tlas), gl_RayFlagsOpaqueEXT | gl_RayFlagsTerminateOnFirstHitEXT, WORLD | STILL, p + normal * 0.002, 0.0, -normal, 2.0 * off + 0.03);
    while (rayQueryProceedEXT(q)) {}
    if (rayQueryGetIntersectionTypeEXT(q, true) == gl_RayQueryCommittedIntersectionNoneEXT && !model) return false;
    rayQueryInitializeEXT(q, accelerationStructureEXT(tlas), gl_RayFlagsCullNoOpaqueEXT, WORLD, p, 0.0, normal, 1.0);
    while (rayQueryProceedEXT(q)) {}
    if (rayQueryGetIntersectionTypeEXT(q, true) == gl_RayQueryCommittedIntersectionNoneEXT) return true;
    // the inside of a block's face
    return dot(unpackSnorm4x8(recordOf(SLOT(q, true)).w[10]).xyz, normal) < 0.0;
}

// Bounce light there, see lib/bounce.glsl of the test pack: a mean of the four blocks around the place that the air reaches
layout(buffer_reference, std430, buffer_reference_align = 64) readonly buffer Page { uint w[2048]; };
struct Cell {
    uint place, planes, head, sky;
    uint bounce[6];
    uint more[18];
};
layout(buffer_reference, std430, buffer_reference_align = 8) readonly buffer Cells { Cell c[]; };

vec3 unpack9995(uint w) {
    return vec3(float(w & 511u), float(w >> 9 & 511u), float(w >> 18 & 511u)) * exp2(float(int(w >> 27) - 24));
}

uint64_t cellAt(ivec3 p) {
    ivec3 s = p >> 4, q = p & 15;
    if (s.y < 0 || s.y > 15) return 0ul;
    uvec4 at = Vec4s(SCENE.bounce).v[s.x & 15 | (s.z & 15) << 4 | s.y << 8];
    if ((at.x | at.y) == 0u || at.z != (uint(s.x) & 0xFFFFu | uint(s.z) << 16)) return 0ul;
    uint64_t page = packUint2x32(at.xy);
    int k = q.x | q.z << 4 | q.y << 8;
    uint cell = Page(page).w[k >> 1] >> ((k & 1) * 16) & 0xFFFFu;
    return cell == 0xFFFFu ? 0ul : page + 8192ul + uint64_t(cell) * 112ul;
}

uint headOf(uint64_t cell) {
    return cell == 0ul ? 0u : Cells(cell).c[0].head;
}

vec3 bounceSide(vec3 p, uint d) {
    uint a = d >> 1;
    int u = a == 0u ? 2 : 0, v = a == 1u ? 2 : 1;
    ivec3 block = ivec3(floor(p));
    uint64_t own = cellAt(block);
    uint head = headOf(own);
    for (int i = 0; i < 2 && (head & 1u) == 0u; i++) {
        block.y--;
        own = cellAt(block);
        head = headOf(own);
    }
    if ((head & 1u) == 0u) return vec3(0.0);
    vec3 at = clamp(p - vec3(block), 0.0, 1.0);
    vec2 f = vec2(at[u], at[v]) - 0.5;
    ivec3 du = ivec3(0), dv = ivec3(0);
    du[u] = f.x < 0.0 ? -1 : 1;
    dv[v] = f.y < 0.0 ? -1 : 1;
    f = abs(f);
    uint toU = 2u << uint(u * 2 + (du[u] < 0 ? 1 : 0)), toV = 2u << uint(v * 2 + (dv[v] < 0 ? 1 : 0));
    uint64_t c[4] = uint64_t[4](own, (head & toU) != 0u ? cellAt(block + du) : 0ul, (head & toV) != 0u ? cellAt(block + dv) : 0ul, 0ul);
    if ((headOf(c[1]) & toV) != 0u || (headOf(c[2]) & toU) != 0u) c[3] = cellAt(block + du + dv);
    // a surface goes on with surfaces: only they have the light of far lamps
    bool surface = (Cells(own).c[0].place >> (12u + d) & 1u) != 0u;
    vec3 sum = vec3(0.0);
    float all = 0.0;
    for (int i = 0; i < 4; i++) {
        if (i > 0 && ((headOf(c[i]) & 1u) == 0u || surface && (Cells(c[i]).c[0].place >> (12u + d) & 1u) == 0u)) continue;
        float w = ((i & 1) != 0 ? f.x : 1.0 - f.x) * ((i & 2) != 0 ? f.y : 1.0 - f.y);
        sum += w * unpack9995(Cells(c[i]).c[0].bounce[d]);
        all += w;
    }
    return all > 0.0 ? sum / all : vec3(0.0);
}

vec3 bounceLight(vec3 p, vec3 normal) {
    vec3 light = vec3(0.0), share = normal * normal;
    if (SCENE.bounce == 0ul) return light;
    for (uint a = 0u; a < 3u; a++) {
        if (share[a] > 0.001) light += share[a] * bounceSide(p + normal * 0.02, a * 2u + (normal[a] < 0.0 ? 1u : 0u));
    }
    return light;
}


shared vec3 sums[THREADS];
shared uint good;

void main() {
    uint lane = gl_LocalInvocationID.x, number = gl_WorkGroupID.x;
    Words todo = Words(push.todo);
    uint fresh = todo.w[T_NEW], changed = todo.w[T_CHANGED_NOW], spot;
    if (number < fresh) spot = Words(HEAD.wanted).w[todo.w[T_FIRST] + number & HEAD.wantedMask];
    // when they are too many each gets its turn
    else if (number < fresh + changed) spot = todo.w[LISTS + (number - fresh + HEAD.picture * changed) % min(todo.w[T_CHANGED], LIST)];
    else spot = todo.w[LISTS + LIST + number - fresh - changed];
    uvec4 place = Vec4s(HEAD.places).v[spot / SPOTS * 2u];
    vec3 normal = uintBitsToFloat(Vec4s(HEAD.places).v[spot / SPOTS * 2u + 1u].xyz);
    uint a = place.w & 3u, u = a == 0u ? 2u : 0u, v = a == 1u ? 2u : 1u;
    // a step along the surface for one along each of the other two axes
    vec3 toU = vec3(0.0), toV = vec3(0.0);
    toU[u] = toV[v] = 1.0;
    toU[a] = -normal[u] / normal[a];
    toV[a] = -normal[v] / normal[a];
    float size = exp2(float(place.w >> 3 & 7u) - 4.0), off = unpackHalf2x16(place.w >> 16).x;
    vec3 p = uintBitsToFloat(place.xyz) + size * ((float(spot % WIDE) + 0.5) * toU + (float(spot / WIDE % WIDE) + 0.5) * toV);
    uint mask = WORLD | STILL | (Words(HEAD.seen).w[spot / SPOTS] >= MOVES ? MOVING : 0u);
    // those are done in every picture
    uint rays = (mask & MOVING) != 0u ? uint(RAYS) / 2u : uint(RAYS);
    if (lane == 0u) good = 0u;
    barrier();

    uint n = lampsAround(lane, p, normal, u, v, BLEND);
    if (lane < uint(TRIES)) {
        vec2 s = (spread(lane) - 0.5) * size;
        vec3 q = p + s.x * toU + s.y * toV;
        if (open(q, normal, off, (place.w >> 7 & 1u) != 0u)) atomicOr(good, 1u << lane);
    }
    barrier();

    vec3 light = vec3(0.0);
    float all = 0.0;
    for (uint e = 0u; e < n; e++) all += strong[e];
    uint starts = bitCount(good);
    if (starts > 0u && all > 0.0) {
        // each ray stands for the same light: strong lamps get many
        uint e = 0u, from = 0u;
        float before = 0.0;
        // the same for a spot that two tiles have
        uint shift = (uint(int(floor(p[u] * 64.0 + 0.25))) ^ uint(int(floor(p[v] * 64.0 + 0.25))) * 0x9E3779B1u) * 0x85EBCA77u;
        for (uint r = lane; r < rays; r += THREADS) {
            float at = (float(r) + 0.5) / float(rays) * all;
            while (e + 1u < n && before + strong[e] < at) before += strong[e++];
            // which of the lamp's rays this is
            uint m = r - uint(max(ceil(before / all * float(rays) - 0.5), 0.0));
            uint pick = (m * 5u + (shift >> 20)) % starts, bits = good;
            for (; pick > 0u; pick--) bits &= bits - 1u;
            vec2 s = (spread(uint(findLSB(bits))) - 0.5) * size;
            vec3 q = p + s.x * toU + s.y * toV;
            vec3 one = lampLight(ids[e], p, normal);
            float key = dot(one, LUMA);
            if (key <= 0.0) continue;
            vec2 onLamp = fract(spread(m) + vec2(float(shift >> 8 & 1023u), float(shift >> 18 & 1023u)) / 1024.0) * 2.0 - 1.0;
            light += one / key * seenBy(mask, q, aim(ids[e], onLamp, q));
        }
        light *= all / float(rays);
    }
    sums[lane] = light;
    barrier();
    if (lane != 0u) return;
    Words(HEAD.places).w[spot / SPOTS * 8u + 7u] = HEAD.picture;
    for (uint i = 1u; i < THREADS; i++) light += sums[i];
    Words(HEAD.lights).w[spot] = starts == 0u ? NOWHERE : pack9995(light + bounceLight(p, normal));
}
#endif
