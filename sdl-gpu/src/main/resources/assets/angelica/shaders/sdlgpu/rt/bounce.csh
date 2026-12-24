#version 460
#extension GL_EXT_ray_query : require
#extension GL_ARB_gpu_shader_int64 : require
#extension GL_EXT_buffer_reference : require
#extension GL_EXT_control_flow_attributes : require

// Bounce light stored in the world, see "Bounce light" in docs/ray-tracing.md and VkRtBounce.
// It works on air blocks next to a surface, cells, or on one side of them. The jobs:
//   COPY:   a section got new cells: takes over the light of the ones it had before
//   DIRECT: light of the lamps on a side of a cell that has a surface, a mean over the side. From the page's list of sides: the threads
//           of a group look the same way, so they do the same work
//   BOUNCE: RAYS fixed rays. What they hit gives back its direct and bounce light: one more bounce each time.
//           There are PHASES sets of rays, all together they are one set as many times finer. Light goes round with the first set alone,
//           always the same rays, so it settles and stays. The others only make what is shown smoother
// A frame has time for a few hundred cells only. With a thread each the card would be nearly empty, and wait for hundreds of rays one
// after the other: WAYS threads share the rays of a cell or a side. 32 = a group for each, as VkRtBounce starts them
#ifndef RAYS
#define RAYS 64
#endif
#ifndef PHASES
#define PHASES 4
#endif
#ifndef SCATTER
#define SCATTER 8 // one ray in so many goes anywhere, the others go where the surfaces of the cell look
#endif
#ifndef NEAR
#define NEAR 1.2732 // 4 / pi: a quarter of a lamp's area times this
#endif

#ifdef COPY
layout(local_size_x = 32) in;
#else
#ifndef WAYS
#define WAYS 32
#endif
layout(local_size_x = 32) in;
const uint WAY_COUNT = uint(WAYS), EACH = 32u / WAY_COUNT; // cells or sides a group works on
#endif

// 0: place in the section (x, z << 4, y << 8), sides with a surface << 12 (+x -x +y -y +z -z), the game's sky light << 18
// 1: where in the block that surface is, 4 bits a side. 2: 1 when filled, sides the air goes on through << 1
// 3: share of the sky seen, 5 bits a side. Then light a side, RGB9E5: bounce and far light to show, direct light as far as a pixel
// traces it, bounce and far light of the first set of rays, far light: what lamps give past the reach a pixel traces them to
struct Cell {
    uint place, planes, head, sky;
    uint bounce[6];
    uint direct[6];
    uint settled[6];
    uint far[6];
};

layout(buffer_reference, std430, buffer_reference_align = 16) readonly buffer Vec4s { uvec4 v[]; };
layout(buffer_reference, std430, buffer_reference_align = 4) readonly buffer Words { uint w[]; };
layout(buffer_reference, std430, buffer_reference_align = 4) readonly buffer Record { uint w[12]; };
layout(buffer_reference, std430, buffer_reference_align = 8) readonly buffer Table { uint64_t quads[]; };
layout(buffer_reference, std430, buffer_reference_align = 8) buffer Cells { Cell c[]; };
layout(buffer_reference, std430, buffer_reference_align = 4) writeonly buffer Flags { uint w[]; };
// A section's page: number of the cell for each of its blocks, 0xFFFF without one, two to a word. Then the cells. Then the sides that
// have a surface, cell | side << 12, two to a word, all of one side together
layout(buffer_reference, std430, buffer_reference_align = 64) readonly buffer Page { uint w[2048]; };
// Pages around the camera, 16 x 16 x 16 sections, wrapped around in x and z. xy: address, 0 without one. z: section x and z, 16 bits each
layout(buffer_reference, std430, buffer_reference_align = 16) readonly buffer Pages { uvec4 page[4096]; };

// Written by VkRtBounce, same order
layout(buffer_reference, std430, buffer_reference_align = 16) readonly buffer Scene {
    uint64_t tlas;
    uint64_t records;
    uint64_t areaLights;
    uint64_t areaCells;
    uint64_t areaIndices;
    uint64_t pad;
    uint64_t pages;
    uint64_t moved;  // BOUNCE: a word per page of the job, 1 when its light still changes
    vec4 areaGrid;   // corner in TLAS space, size of a cell
    ivec4 areaSize;
};

layout(push_constant) uniform Push {
    uint64_t scene;
    uint64_t page;
    ivec4 section; // of the page, TLAS space. w: cells
    uint64_t old;  // COPY: the page before, 0 without one
    uint64_t list; // COPY: place and planes of each cell
    uint phase;    // BOUNCE: which set of rays. DIRECT: end of the part of the list to do
    float share;   // BOUNCE: how much of the light to show is the new one
    uint number;   // BOUNCE: of the page in this job. DIRECT: start of the part of the list to do
} push;

#ifndef REACH
#define REACH 15.0
#define REACH_MOST 31.0
#endif
const uint WORLD = 1u;
// Steps nobody sees: a share of the light, and what is black
const float SETTLED = 0.01, BLACK = 1e-5;
const vec3 LUMA = vec3(0.2126, 0.7152, 0.0722);
#define SCENE Scene(push.scene)
#define CELLS Cells(push.page + 8192ul)

vec3 axis(uint d) {
    vec3 a = vec3(0.0);
    a[d >> 1] = (d & 1u) == 0u ? 1.0 : -1.0;
    return a;
}

uint pack9995(vec3 c) {
    c = clamp(c, vec3(0.0), vec3(65408.0));
    float top = max(c.r, max(c.g, c.b));
    int e = max(-16, findMSB(max(int(top * 65536.0), 1)) - 16) + 16;
    // largest exponent that keeps the brightest channel below 512
    float scale = exp2(float(24 - e));
    if (floor(top * scale + 0.5) >= 512.0) {
        e++;
        scale *= 0.5;
    }
    uvec3 m = uvec3(c * scale + 0.5);
    return m.r | m.g << 9 | m.b << 18 | uint(e) << 27;
}

vec3 unpack9995(uint w) {
    return vec3(float(w & 511u), float(w >> 9 & 511u), float(w >> 18 & 511u)) * exp2(float(int(w >> 27) - 24));
}

uint cellIn(uint64_t page, ivec3 p) {
    ivec3 q = p & 15;
    int k = q.x | q.z << 4 | q.y << 8;
    return Page(page).w[k >> 1] >> ((k & 1) * 16) & 0xFFFFu;
}

// Light of what a ray met: direct and bounce light on that side of that block
vec3 lightOn(ivec3 p, uint d) {
    ivec3 s = p >> 4;
    if (s.y < 0 || s.y > 15) return vec3(0.0);
    uvec4 at = Pages(SCENE.pages).page[s.x & 15 | (s.z & 15) << 4 | s.y << 8];
    if ((at.x | at.y) == 0u || at.z != (uint(s.x) & 0xFFFFu | uint(s.z) << 16)) return vec3(0.0);
    uint64_t page = packUint2x32(at.xy);
    uint cell = cellIn(page, p);
    if (cell == 0xFFFFu) return vec3(0.0);
    Cells cells = Cells(page + 8192ul);
    return unpack9995(cells.c[cell].direct[d]) + unpack9995(cells.c[cell].settled[d]);
}

ivec3 blockOf(uint place) {
    return push.section.xyz * 16 + ivec3(int(place & 15u), int(place >> 8 & 15u), int(place >> 4 & 15u));
}

Record recordOf(int instance, int geometry, int primitive) {
    return Record(Table(SCENE.records).quads[instance * 2 + geometry] + uint64_t((primitive >> 1) * 48));
}

#define SLOT(q, c) rayQueryGetIntersectionInstanceCustomIndexEXT(q, c) & 0x3FFFFF, rayQueryGetIntersectionGeometryIndexEXT(q, c), rayQueryGetIntersectionPrimitiveIndexEXT(q, c)

// Leaves and plants: solid for as many of the rays as their texture is. pick: 0 to 1, fixed for the ray
bool holds(Record r, vec3 dir, float pick) {
    return dot(unpackSnorm4x8(r.w[10]).xyz, dir) < 0.0 && float(r.w[11] >> 28) > pick * 15.0;
}

float seen(vec3 from, vec3 dir, float far, float pick) {
    // a variable of its own: glslang crashes on a structure straight from a buffer
    uint64_t tlas = SCENE.tlas;
    rayQueryEXT q;
    rayQueryInitializeEXT(q, accelerationStructureEXT(tlas), gl_RayFlagsTerminateOnFirstHitEXT, WORLD, from, 0.0, dir, max(far, 0.0));
    while (rayQueryProceedEXT(q)) {
        if (holds(recordOf(SLOT(q, false)), dir, pick)) rayQueryConfirmIntersectionEXT(q);
    }
    return rayQueryGetIntersectionTypeEXT(q, true) == gl_RayQueryCommittedIntersectionNoneEXT ? 1.0 : 0.0;
}

// Points spread evenly over a cube, 0 to 1 (Roberts, R3)
vec3 spread(uint i) {
    return fract(0.5 + float(i) * vec3(0.8191725134, 0.6710436067, 0.5497004779));
}

#ifdef DIRECT
vec3 gammaColor(uint rgb) {
    return pow(unpackUnorm4x8(rgb).rgb, vec3(2.2));
}

float flux(float power, vec3 color) {
    return power / max(dot(color, LUMA), 0.05);
}

// Down to nothing at the end of its reach, like lib/lamps.glsl of the test pack
float window(float far2, float reach) {
    float end = far2 / (reach * reach);
    return end < 1.0 ? (1.0 - end * end) * (1.0 - end * end) : 0.0;
}

// As far as a pixel traces a light of that flux: VkRtAreaLights.word
float reachOf(float flux) {
    return clamp(floor(REACH * sqrt(flux) + 0.5), 1.0, REACH_MOST);
}

// Light of the listed lamps on a face, one in WAYS of them: at a point of the face and a point of the lamp each. far: what is past the
// reach of pixels
vec3 direct(vec3 corner, uint d, float plane, uint way, out vec3 far) {
    far = vec3(0.0);
    vec3 n = axis(d);
    ivec3 c = ivec3(floor((corner + 0.5 - SCENE.areaGrid.xyz) / SCENE.areaGrid.w));
    if (any(lessThan(c, ivec3(0))) || any(greaterThanEqual(c, SCENE.areaSize.xyz))) return vec3(0.0);
    uvec4 list = Vec4s(SCENE.areaCells).v[c.x + SCENE.areaSize.x * (c.z + SCENE.areaSize.z * c.y)];
    vec3 light = vec3(0.0);
    for (uint k = way; k < list.y; k += WAY_COUNT) {
        vec3 r = spread(k * 7u + d);
        vec3 p = corner + 0.05 + 0.9 * r;
        p[d >> 1] = corner[d >> 1] + plane + ((d & 1u) == 0u ? 0.004 : -0.004);
        vec2 at = fract(r.zx + r.yz) * 2.0 - 1.0;
        // VkRtFarGrid: the light, and how often it counts
        uint entry = Words(SCENE.areaIndices).w[list.x + k], i = (entry & 0xFFFFFu) * 3u;
        uvec4 a = Vec4s(SCENE.areaLights).v[i], u = Vec4s(SCENE.areaLights).v[i + 1u], v = Vec4s(SCENE.areaLights).v[i + 2u];
        vec3 lu = uintBitsToFloat(u.xyz), lv = uintBitsToFloat(v.xyz);
        vec3 dir = uintBitsToFloat(a.xyz) + at.x * lu + at.y * lv - p;
        float far2 = dot(dir, dir), level = dot(n, dir), wide = window(far2, float(a.w & 255u));
        if (level <= 0.0 || wide <= 0.0) continue;
        vec3 side = cross(lu, lv);
        float facing = -dot(side, dir);
        if ((u.w >> 25 & 1u) != 0u) facing = abs(facing);
        if (facing <= 0.0) continue;
        vec3 color = gammaColor(u.w);
        float strong = flux(uintBitsToFloat(v.w), color), near = window(far2, reachOf(strong)) / max(wide, 1e-6);
        // a disc as large as the lamp, seen from there: a point would be endlessly bright close up
        float half4 = sqrt(dot(side, side));
        vec3 one = color * (exp2(float(entry >> 20) / 256.0 - 4.0) * strong * facing * level * wide / (half4 * far2 * (far2 + half4 * NEAR)));
        if (max(one.r, max(one.g, one.b)) < 1e-5) continue;
        one *= seen(p, normalize(dir), sqrt(far2) - 0.02, r.x);
        light += one * near;
        far += one * (1.0 - near);
    }
    return light;
}

shared vec3 lights[32], fars[32];

void main() {
    uint self = gl_LocalInvocationID.x, way = self % WAY_COUNT, i = push.number + gl_WorkGroupID.x * EACH + self / WAY_COUNT;
    bool real = i < push.phase;
    uint side = real ? Words(push.page + 8192ul + uint64_t(push.section.w) * 112ul).w[i >> 1] >> ((i & 1u) * 16u) & 0xFFFFu : 0u, cell = side & 4095u, d = side >> 12;
    Cells cells = CELLS;
    vec3 light = vec3(0.0), far = vec3(0.0);
    if (real) light = direct(vec3(blockOf(cells.c[cell].place)), d, float(cells.c[cell].planes >> (d * 4u) & 15u) / 15.0, way, far);
    lights[self] = light;
    fars[self] = far;
    barrier();
    if (!real || way != 0u) return;
    for (uint w = 1u; w < WAY_COUNT; w++) {
        light += lights[self + w];
        far += fars[self + w];
    }
    cells.c[cell].direct[d] = pack9995(light);
    cells.c[cell].far[d] = pack9995(far);
}
#endif

#ifdef BOUNCE
// Next to the brightest channel: they share an exponent, a weak one has only a few bits
bool differs(vec3 a, vec3 b) {
    vec3 most = max(a, b), step = abs(a - b);
    return max(step.r, max(step.g, step.b)) > SETTLED * max(most.r, max(most.g, most.b)) + BLACK;
}

// Stores the light of one side. True when it still changes
bool keep(uint self, uint d, vec3 light) {
    Cells cells = CELLS;
    bool filled = cells.c[self].head != 0u, moved = false;
    light += unpack9995(cells.c[self].far[d]);
    vec3 shown = unpack9995(cells.c[self].bounce[d]);
    if (push.phase == 0u) {
        vec3 old = unpack9995(cells.c[self].settled[d]);
        cells.c[self].settled[d] = pack9995(light);
        moved = differs(light, old);
        // the smoother light moves along. Down as a share, so that it ends at black too
        shown = mix(shown + light - old, shown * light / max(old, vec3(1e-9)), lessThan(light, old));
    }
    cells.c[self].bounce[d] = pack9995(filled ? mix(shown, light, push.share) : light);
    return moved;
}

// Ray i of n: evenly over the sphere, or over the half that side d looks to, more of them the more they count there
vec3 scattered(uint i, uint n) {
    float a = 2.39996323 * float(i), y = 1.0 - (2.0 * float(i) + 1.0) / float(n), r = sqrt(1.0 - y * y);
    return vec3(r * cos(a), y, r * sin(a));
}

vec3 lookingTo(uint d, uint i, uint n) {
    float a = 2.39996323 * float(i), q = (float(i) + 0.5) / float(n), r = sqrt(q);
    vec3 dir;
    uint u = d >> 1;
    dir[u] = (d & 1u) == 0u ? sqrt(1.0 - q) : -sqrt(1.0 - q);
    dir[(u + 1u) % 3u] = r * cos(a);
    dir[(u + 2u) % 3u] = r * sin(a);
    return dir;
}

// What the rays of one thread found
struct Found {
    vec3 plus[3], minus[3];
    vec3 skyPlus, skyMinus, sumPlus, sumMinus;
    uint open;
};
shared Found found[32];

void main() {
    uint lane = gl_LocalInvocationID.x, way = lane % WAY_COUNT, self = gl_WorkGroupID.x * EACH + lane / WAY_COUNT;
    bool real = self < uint(push.section.w);
    Cells cells = CELLS;
    uint place = real ? cells.c[self].place : 0u, planes = real ? cells.c[self].planes : 0u;
    vec3 corner = vec3(blockOf(place));
    uint64_t tlas = SCENE.tlas;
    // the open part of the block, when a slab or the like fills one side
    vec3 lo = vec3(0.0), hi = vec3(1.0);
    for (uint a = 0u; a < 3u; a++) {
        bool up = (place >> (12u + a * 2u) & 1u) != 0u, down = (place >> (13u + a * 2u) & 1u) != 0u;
        float u = up ? float(planes >> (a * 8u) & 15u) / 15.0 : 0.0, v = down ? float(planes >> (a * 8u + 4u) & 15u) / 15.0 : 1.0;
        if (u < v) {
            lo[a] = u;
            hi[a] = v;
        }
    }
    vec3 plus[3], minus[3];
    vec3 skyPlus = vec3(0.0), skyMinus = vec3(0.0), sumPlus = vec3(0.0), sumMinus = vec3(0.0);
    for (int a = 0; a < 3; a++) plus[a] = minus[a] = vec3(0.0);
    uint sides = place >> 12 & 63u, many = max(uint(bitCount(sides)), 1u);
    const uint loose = uint(RAYS / SCATTER);
    uint each = (uint(RAYS) - loose + many - 1u) / many;
    vec3 looksPlus = vec3(sides & 1u, sides >> 2 & 1u, sides >> 4 & 1u), looksMinus = vec3(sides >> 1 & 1u, sides >> 3 & 1u, sides >> 5 & 1u);
    for (uint i = way; real && i < uint(RAYS); i += WAY_COUNT) {
        uint number = i * uint(PHASES) + push.phase;
        vec3 dir, s = spread(number);
        if (i < loose) {
            dir = scattered(number, loose * uint(PHASES));
        } else {
            uint k = i - loose;
            int d = findLSB(sides);
            for (uint skip = k % many, rest = sides; skip > 0u; skip--) {
                rest &= rest - 1u;
                d = findLSB(rest);
            }
            dir = lookingTo(uint(d), k / many * uint(PHASES) + push.phase, each * uint(PHASES));
        }
        // how often a ray goes that way: what is rare counts more
        float often = float(loose) / float(RAYS) * 0.25 + (1.0 - float(loose) / float(RAYS)) / float(many) * (dot(max(dir, vec3(0.0)), looksPlus) + dot(max(-dir, vec3(0.0)), looksMinus));
        vec3 from = corner + mix(lo, hi, 0.02 + 0.96 * s);
        rayQueryEXT q;
        rayQueryInitializeEXT(q, accelerationStructureEXT(tlas), gl_RayFlagsNoneEXT, WORLD, from, 0.0, dir, 256.0);
        while (rayQueryProceedEXT(q)) {
            if (holds(recordOf(SLOT(q, false)), dir, fract(s.x + s.y))) rayQueryConfirmIntersectionEXT(q);
        }
        vec3 up = max(dir, vec3(0.0)) / often, down = max(-dir, vec3(0.0)) / often;
        if (rayQueryGetIntersectionTypeEXT(q, true) == gl_RayQueryCommittedIntersectionNoneEXT) {
            sumPlus += up;
            sumMinus += down;
            // under ground a ray can leave through caves the game never drew
            if (dir.y > 0.0 && (place >> 18 & 15u) != 0u) {
                skyPlus += up;
                skyMinus += down;
            }
            continue;
        }
        Record r = recordOf(SLOT(q, true));
        uint face = r.w[10];
        vec3 n = unpackSnorm4x8(face).xyz;
        // the ray started inside something
        if (dot(n, dir) >= 0.0) continue;
        sumPlus += up;
        sumMinus += down;
        // lamps are counted by DIRECT
        if (face >> 28 != 0u) continue;
        vec3 b = abs(n);
        uint d = b.x > b.y && b.x > b.z ? 0u : b.y > b.z ? 2u : 4u;
        if (n[d >> 1] < 0.0) d++;
        ivec3 p = ivec3(floor(from + dir * rayQueryGetIntersectionTEXT(q, true) + n * 0.01));
        vec3 light = lightOn(p, d);
        uint look = r.w[11];
        light *= pow(vec3(float(look >> 16 & 15u), float(look >> 20 & 15u), float(look >> 24 & 15u)) / 15.0, vec3(2.2));
        for (int a = 0; a < 3; a++) {
            plus[a] += light * up[a];
            minus[a] += light * down[a];
        }
    }
    // links: which of the six blocks around it the air goes on to. Four tries each, from points that are not inside something
    uint open = 0u;
    for (uint d = way; real && d < 6u; d += WAY_COUNT) {
        vec3 dir = axis(d);
        bool through = false;
        for (uint i = 0u; i < 4u && !through; i++) {
            vec3 from = corner + mix(lo, hi, 0.2 + 0.6 * spread(i + 1u));
            through = seen(from, dir, 1.0, 0.5) > 0.0;
        }
        if (through) open |= 1u << d;
    }
    found[lane] = Found(plus, minus, skyPlus, skyMinus, sumPlus, sumMinus, open);
    barrier();
    if (!real || way != 0u) return;
    for (uint w = 1u; w < WAY_COUNT; w++) {
        for (int a = 0; a < 3; a++) {
            plus[a] += found[lane + w].plus[a];
            minus[a] += found[lane + w].minus[a];
        }
        skyPlus += found[lane + w].skyPlus;
        skyMinus += found[lane + w].skyMinus;
        sumPlus += found[lane + w].sumPlus;
        sumMinus += found[lane + w].sumMinus;
        open |= found[lane + w].open;
    }
    uint sky = 0u;
    bool moved = false;
    for (uint a = 0u; a < 3u; a++) {
        moved = keep(self, a * 2u, plus[a] / max(sumPlus[a], 1e-3)) || moved;
        moved = keep(self, a * 2u + 1u, minus[a] / max(sumMinus[a], 1e-3)) || moved;
        sky |= uint(skyPlus[a] / max(sumPlus[a], 1e-3) * 31.0 + 0.5) << (a * 10u) | uint(skyMinus[a] / max(sumMinus[a], 1e-3) * 31.0 + 0.5) << (a * 10u + 5u);
    }
    cells.c[self].sky = sky;
    cells.c[self].head = 1u | open << 1;
    if (moved && SCENE.moved != 0ul) {
        Flags flags = Flags(SCENE.moved);
        flags.w[push.number] = 1u;
    }
}
#endif

#ifdef COPY
void main() {
    uint i = gl_GlobalInvocationID.x;
    if (i >= uint(push.section.w)) return;
    Cells cells = CELLS;
    uint place = Words(push.list).w[i * 2u];
    cells.c[i].place = place;
    cells.c[i].planes = Words(push.list).w[i * 2u + 1u];
    cells.c[i].head = cells.c[i].sky = 0u;
    for (uint d = 0u; d < 6u; d++) cells.c[i].bounce[d] = cells.c[i].direct[d] = cells.c[i].settled[d] = cells.c[i].far[d] = 0u;
    if (push.old == 0ul) return;
    uint before = cellIn(push.old, blockOf(place));
    if (before == 0xFFFFu) return;
    Cells was = Cells(push.old + 8192ul);
    cells.c[i].head = was.c[before].head;
    cells.c[i].sky = was.c[before].sky;
    for (uint d = 0u; d < 6u; d++) {
        cells.c[i].bounce[d] = was.c[before].bounce[d];
        cells.c[i].direct[d] = was.c[before].direct[d];
        cells.c[i].settled[d] = was.c[before].settled[d];
        cells.c[i].far[d] = was.c[before].far[d];
    }
}
#endif
