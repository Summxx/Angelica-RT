// Light of the lamps, linear. Include rt.glsl, lights.glsl and surface.glsl first
// lampCell: the list for a TLAS space position, -1 where there is none. lamps: what they give a surface there, 0 without a list

#include "/lib/lamps_mean.glsl"

#ifdef TRACED_LAMPS
#ifdef ANGELICA_RT_DYNAMIC_LIGHTS
vec3 movingLamps(vec3 p, vec3 normal, float pixel) {
    vec3 light = vec3(0.0);
    for (int i = 0; i < angelica_rtDynLightCount; i++) {
        RtLight l = rtDynLight(i);
        vec3 dir = l.centre - p;
        float dist = length(dir);
        dir /= dist;
        float weight = pow(brightness((l.level - dist) / 15.0), 2.2) * max(dot(normal, dir), 0.0);
        // it sits in the head of its carrier, who would shade everything
        if (weight > 0.0) light += l.color * weight * visibleTo(RT_WORLD, p, dir, dist, pixel);
    }
    return light;
}
#endif

#if RT_LAMPS == 1
int lampCell(vec3 p) {
    return (angelica_rtLightCells.x | angelica_rtLightCells.y) == 0 ? -1 : rtCell(p, angelica_rtLightGrid, angelica_rtLightGridSize);
}

vec3 lamps(vec3 p, vec3 normal, float pixel) {
    vec3 light = vec3(0.0);
    int cell = lampCell(p);
    if (cell < 0) return light;
    uvec2 list = rtLightCell(cell);
    for (uint i = list.x; i < list.x + list.y; i++) {
        RtLight l = rtLight(i);
        vec3 dir = l.centre - p;
        float dist = length(dir);
        dir /= dist;
        float level = (l.level - max(dist - l.radius, 0.0)) / 15.0;
        float weight = l.power * pow(brightness(level), 2.2) * max(dot(normal, dir), 0.0);
        if (weight <= 0.0) continue;
        // stop at the faces of the lamp's block
        vec3 a = abs(dir);
        light += l.color * weight * visible(p, dir, dist - l.radius / max(max(a.x, a.y), a.z) - 0.01, pixel);
    }
    return light;
}
#else
int lampCell(vec3 p) {
    return (angelica_rtAreaCells.x | angelica_rtAreaCells.y) == 0 ? -1 : rtCell(p, angelica_rtAreaGrid, angelica_rtAreaGridSize);
}

// What a glowing block face gives at level 15, one block in front of it
const float LAMP_POWER = 0.5 * float(RT_AREA_POWER);

// Taken off every lamp, so the ones too weak to see need no ray and nothing jumps where they end
const float LAMP_MIN = float(RT_LAMP_MIN) / 2000.0;

// Set for the faces a full cell folded together, the rest of an id is its index
const uint LAMP_FOLD = 0x80000000u;

// How far a pixel may look into the next cell, in blocks
const float LAMP_BLEND = 2.0;

// Which of LAMP_TURNS this pixel is: every LAMP_SIDE x LAMP_SIDE pixels have each once, wherever they start
const uint LAMP_TURNS = uint(LAMP_SIDE * LAMP_SIDE);
uint lampTurnShift = 0u; // for more rays than one set
uint lampTurn() {
    uvec2 q = uvec2(gl_FragCoord.xy);
    uint x = q.x ^ q.y, turn = 0u;
    for (int side = 1; side < LAMP_SIDE; side *= 2) {
        turn = turn << 2 | (x & 1u) << 1 | (q.y & 1u);
        x >>= 1;
        q.y >>= 1;
    }
    return turn + lampTurnShift & LAMP_TURNS - 1u;
}

// Number turn of LAMP_TURNS points spread over a square, -1 to 1
vec2 lampSpot(uint turn) {
    turn &= LAMP_TURNS - 1u;
    return (vec2(float(turn), float(bitfieldReverse(turn)) / 4294967296.0 * float(LAMP_TURNS)) + 0.5) * (2.0 / float(LAMP_TURNS)) - 1.0;
}

// Light of one of the listed faces, before its shadow. Reads the buffer itself: most lamps of a list are out after a few steps
vec3 faceLight(uint index, vec3 p, vec3 normal) {
    uint i = RtUints(packUint2x32(uvec2(angelica_rtAreaIndices))).v[index] * 3u;
    RtUvec4s list = RtUvec4s(packUint2x32(uvec2(angelica_rtAreaLights)));
    uvec4 a = list.v[i];
    vec3 dir = uintBitsToFloat(a.xyz) - p;
    float far2 = dot(dir, dir), reach = float(a.w & 255u), level = dot(normal, dir);
    if (level <= 0.0 || far2 >= reach * reach) return vec3(0.0);
    uvec4 b = list.v[i + 1u], c = list.v[i + 2u];
    vec3 side = cross(uintBitsToFloat(b.xyz), uintBitsToFloat(c.xyz));
    float facing = -dot(side, dir);
    if ((b.w >> 25 & 1u) != 0u) facing = abs(facing);
    if (facing <= 0.0) return vec3(0.0);
    // inverse square, down to nothing at the end of its reach: the lists have it no further
    float end = far2 / (reach * reach);
    end = 1.0 - end * end;
    vec3 color = rtLinear(b.w);
    float weight = LAMP_POWER * rtFlux(uintBitsToFloat(c.w), color) * facing * level * inversesqrt(dot(side, side)) * end * end / (far2 * (far2 + 0.05)) - LAMP_MIN;
    return color * max(weight, 0.0);
}

// The same for the faces a full cell folded together, as one lamp the size of their box
vec3 foldLight(uint i, vec3 p, vec3 normal) {
    RtAggregate g = rtAggregate(i);
    vec3 extent = (g.boxMax - g.boxMin) * 0.5;
    vec3 dir = clamp(g.centre, g.boxMin, g.boxMax) - p;
    float dist = length(dir);
    dir /= dist;
    // the part that faces one way, and the rest: a shape shows a quarter of its surface to any side
    float facing = max(-dot(g.normal, dir), 0.0) + 0.25 * max(1.0 - length(g.normal), 0.0);
    float weight = LAMP_POWER * g.power * facing * max(dot(normal, dir), 0.0) / (dist * dist + dot(extent, extent) + 0.25);
#ifdef TRACED_BOUNCE
    // ends where a lamp of their mean strength does: the light past that is stored in the world
    uint lamps = RtUvec4s(packUint2x32(uvec2(angelica_rtAreaAggregates))).v[i * 4u + 1u].w >> 24;
    float reach = clamp(15.0 * sqrt(g.power / float(max(lamps, 1u))), 1.0, 31.0), end = dist * dist / (reach * reach);
    weight *= end < 1.0 ? (1.0 - end * end) * (1.0 - end * end) : 0.0;
#endif
    return g.color * weight;
}

vec3 lampLight(uint id, vec3 p, vec3 normal) {
    return (id & LAMP_FOLD) != 0u ? foldLight(id ^ LAMP_FOLD, p, normal) : faceLight(id, p, normal);
}

// A number that stays with the lamp: it comes from where it is, its place in the lists changes with every rebuild
uint lampNumber(uint id) {
    uvec3 at;
    if ((id & LAMP_FOLD) != 0u) {
        at = uvec3(ivec3(floor(rtAggregate(id ^ LAMP_FOLD).centre)));
    } else {
        at = RtUvec4s(packUint2x32(uvec2(angelica_rtAreaLights))).v[RtUints(packUint2x32(uvec2(angelica_rtAreaIndices))).v[id] * 3u].xyz;
    }
    uint x = (at.x ^ at.x >> 15) * 0x9E3779B1u + (at.y ^ at.y >> 15) * 0x85EBCA77u + (at.z ^ at.z >> 15) * 0xC2B2AE3Du;
    return x ^ x >> 16;
}

// From there to a point of the lamp, at: which one, -1 to 1
vec3 lampWay(uint id, vec2 at, vec3 p) {
    if ((id & LAMP_FOLD) != 0u) {
        RtAggregate g = rtAggregate(id ^ LAMP_FOLD);
        vec3 way = clamp(g.centre + (g.boxMax - g.boxMin) * 0.35 * vec3(at, at.x * at.y), g.boxMin, g.boxMax) - p;
        // stop where the ray enters the box, the lamps are inside
        vec3 near = min((g.boxMin - p) / way, (g.boxMax - p) / way);
        return way * clamp(max(max(near.x, near.y), near.z), 1e-4, 1.0);
    }
    RtArea l = rtArea(id);
    return l.centre + at.x * l.u + at.y * l.v - p;
}

// 1 when that point of the lamp is seen
float lampSeen(uint id, vec2 at, vec3 p, float pixel) {
    vec3 way = lampWay(id, at, p);
    float dist = length(way);
    return visible(p, way / dist, dist - 0.02, pixel);
}

// The point of a lamp this pixel aims at. The next pass takes the mean over these pixels, that makes the shadow soft
vec2 lampAim(uint id, uint turn) {
#if RT_LAMP_SOFT == 1
    return lampSpot(turn + lampNumber(id));
#else
    return vec2(0.0);
#endif
}

vec3 lamps(vec3 p, vec3 normal, float pixel) {
    vec3 light = vec3(0.0);
    uint turn = lampTurn();
    vec3 from = p;
#if RT_LAMP_SOFT == 1
    // cells list different lamps: near a border some of the pixels take the neighbour's list, so it doesn't show
    vec3 shift = vec3(lampSpot(turn), lampSpot(turn * 5u + 3u).y);
    shift = LAMP_BLEND * (shift - normal * dot(shift, normal));
    from += shift;
#endif
    int cell = lampCell(from);
    if (cell < 0) return light;
    uvec4 list = rtAreaCell(cell);
    uint n = list.y + list.w;
#if RT_LAMP_RAYS == 0
    for (uint k = 0u; k < n; k++) {
        uint id = k < list.y ? list.x + k : list.z + k - list.y | LAMP_FOLD;
        vec3 one = lampLight(id, p, normal);
        if (max(one.r, max(one.g, one.b)) > 0.0) light += one * lampSeen(id, lampAim(id, turn), p, pixel);
    }
#else
#if RT_LAMP_SOFT == 1
    // The strongest ones get a ray each. The last ray goes to one of the others, by its strength: the pixels around share them out.
    // Only a number and an id per lamp: moving whole lamps around is slower than tracing them
    const int own = RT_LAMP_RAYS - 1;
    float keys[own];
    uint ids[own];
    for (int i = 0; i < own; i++) {
        keys[i] = 0.0;
        ids[i] = 0u;
    }
    float rest = 0.0, best = 0.0;
    uint other = 0u;
    for (uint k = 0u; k < n; k++) {
        uint id = k < list.y ? list.x + k : list.z + k - list.y | LAMP_FOLD;
        vec3 one = lampLight(id, p, normal);
        float key = dot(one, vec3(0.2126, 0.7152, 0.0722));
        if (key <= 0.0) continue;
        for (int i = 0; i < own; i++) {
            bool up = key > keys[i];
            float a = keys[i];
            uint b = ids[i];
            keys[i] = up ? key : a;
            ids[i] = up ? id : b;
            key = up ? a : key;
            id = up ? b : id;
        }
        // what fell out of the list, or never got in
        if (key <= 0.0) continue;
        rest += key;
        // each lamp draws a fixed number per turn: a pick changes only where two lamps change places, so nothing flickers
        uint number = lampNumber(id);
        float chance = key / -log2((float((turn * (number | 1u) + (number >> 4)) & (LAMP_TURNS - 1u)) + 0.5) / float(LAMP_TURNS));
        if (chance > best) {
            best = chance;
            other = id;
        }
    }
    for (int i = 0; i < own; i++) {
        if (keys[i] <= 0.0) break;
        light += lampLight(ids[i], p, normal) * lampSeen(ids[i], lampAim(ids[i], turn), p, pixel);
    }
    // stands for all of the others, in its own colour
    if (best > 0.0) {
        vec3 one = lampLight(other, p, normal);
        light += one * (rest / dot(one, vec3(0.2126, 0.7152, 0.0722))) * lampSeen(other, lampAim(other, turn * 3u), p, pixel);
    }
#else
    // The strongest ones, strongest first, and the next one after them
    float keys[RT_LAMP_RAYS + 1];
    uint ids[RT_LAMP_RAYS + 1];
    for (int i = 0; i <= RT_LAMP_RAYS; i++) {
        keys[i] = 0.0;
        ids[i] = 0u;
    }
    vec3 rest = vec3(0.0);
    for (uint k = 0u; k < n; k++) {
        uint id = k < list.y ? list.x + k : list.z + k - list.y | LAMP_FOLD;
        vec3 one = lampLight(id, p, normal);
        float key = dot(one, vec3(0.2126, 0.7152, 0.0722));
        rest += one;
        if (key <= keys[RT_LAMP_RAYS]) continue;
        for (int i = 0; i <= RT_LAMP_RAYS; i++) {
            bool up = key > keys[i];
            float a = keys[i];
            uint b = ids[i];
            keys[i] = up ? key : a;
            ids[i] = up ? id : b;
            key = up ? a : key;
            id = up ? b : id;
        }
    }
    // What the next one gives is taken off each, so nothing jumps when two swap places. The rest is seen as much as these are
    float seen = 0.0, sum = 0.0;
    for (int i = 0; i < RT_LAMP_RAYS; i++) {
        float own = keys[i] - keys[RT_LAMP_RAYS];
        if (own <= 0.0) break;
        vec3 one = lampLight(ids[i], p, normal) * (own / keys[i]);
        float v = lampSeen(ids[i], lampAim(ids[i], turn), p, pixel);
        rest -= one;
        light += one * v;
        seen += own * v;
        sum += own;
    }
    light += max(rest, vec3(0.0)) * (sum > 0.0 ? seen / sum : 1.0);
#endif
#endif
    return light;
}
#endif
#endif
