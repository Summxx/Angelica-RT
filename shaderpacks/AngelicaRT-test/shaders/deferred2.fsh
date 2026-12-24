#version 330 compatibility

#include "/lib/settings.glsl"

uniform sampler2D colortex0; // the picture without its lamps
uniform sampler2D colortex1; // albedo
uniform sampler2D colortex2; // what shines, sky light, normal (gbuffers_textured_lit)
uniform sampler2D colortex3; // light of the lamps, and the plane it falls on (deferred)
uniform sampler2D colortex9; // the same for the pixels that have none in colortex3 (deferred1)
uniform sampler2D depthtex0;
uniform sampler2D colortex4; // the block atlas (shaders.properties)
uniform mat4 gbufferProjection;
uniform mat4 gbufferModelView;
uniform vec3 sunPosition;
uniform vec3 skyColor;

in vec2 texcoord;

#define RT_ANCHOR depthtex0
#define RT_ATLAS colortex4
#include "/lib/rt.glsl"
#include "/lib/lights.glsl"
#include "/lib/surface.glsl"
#include "/lib/lamps.glsl"
#ifdef TRACED_BOUNCE
#include "/lib/bounce.glsl"
#endif
#include "/lib/shine.glsl"
#include "/lib/shine_half.glsl"
#include "/lib/sides.glsl"

// Light that shiny blocks mirror, before their own colour, for every pixel (SHINE_FULL) or every second pixel of every second row. Each looks along another ray
// of the lobe and deferred3 takes the mean, so a rough surface is soft without noise. Alpha: the plane, below 0 when it isn't metal
// On metal the lamps are computed: a small lamp in a wide lobe would show as dots. Its rays leave them out, all others meet them
/*
const int colortex7Format = RGBA16F;
*/
/* DRAWBUFFERS:7 */
layout(location = 0) out vec4 outShine;

// 64: every pixel traces all rays of the mean, to every lamp: the reference for tools/bench/whole.py
#define SHINE_ALL 1

#ifdef TRACED_SHINE
// Light a mirrored lamp of level 15 sends. In truth it is pi x LAMP_POWER, 19 with the usual settings, but the lamp itself is never
// more than white on the screen: a mirror image of it that is far brighter bleaches all metal
const float SHINE_LAMP = float(RT_SHINE_LAMP) * float(RT_AREA_POWER) / 12.0;

// The lobe ends here: tangent of the half vector's angle, in roughnesses. It runs out to nothing on its own
const float SHINE_END = 3.0;

vec3 shineEye;    // from the surface to the eye
vec3 shineRay;    // the mirrored one
float shineAlpha; // roughness squared
float shineCone;  // tangent of the widest angle to shineRay the lobe reaches

// One ray of the lobe around the mirrored one (GGX, the normals the eye sees). spot: 0 to 1
vec3 lobeRay(vec3 eye, vec3 normal, float alpha, vec2 spot) {
    vec3 t = normalize(abs(normal.y) > 0.9 ? cross(normal, vec3(1.0, 0.0, 0.0)) : cross(normal, vec3(0.0, 1.0, 0.0))), b = cross(normal, t);
    vec3 v = normalize(vec3(alpha * dot(eye, t), alpha * dot(eye, b), dot(eye, normal)));
    // without the outer fifth of the lobe: it lies so wide that 64 rays show a bright spot there as dots
    float angle = 6.2831853 * spot.x, z = (1.0 - 0.8 * spot.y) * (1.0 + v.z) - v.z, r = sqrt(max(1.0 - z * z, 0.0));
    vec3 h = vec3(r * cos(angle), r * sin(angle), z) + v;
    h = normalize(vec3(alpha * h.xy, max(h.z, 0.0)));
    vec3 dir = reflect(-eye, h.x * t + h.y * b + h.z * normal);
    // under the surface: folded back above it
    return dir - normal * min(2.0 * dot(dir, normal), 0.0);
}

// How much of the lobe a small light fills that covers this solid angle around dir
float shineLobe(vec3 dir, vec3 normal, float solid) {
    vec3 h = normalize(dir + shineEye);
    float nl = dot(normal, dir), nh = max(dot(normal, h), 0.01), a2 = shineAlpha * shineAlpha;
    float off = (1.0 / (nh * nh) - 1.0) / (a2 * SHINE_END * SHINE_END);
    if (off >= 1.0 || nl <= 0.0) return 0.0;
    float nv = max(dot(normal, shineEye), 0.02), k = nh * nh * (a2 - 1.0) + 1.0;
    float fill = solid * nl * a2 / (3.14159265 * k * k) * 0.5 / (nl * (nv * (1.0 - shineAlpha) + shineAlpha) + nv * (nl * (1.0 - shineAlpha) + shineAlpha));
    fill *= (1.0 - off) * (1.0 - off);
    // a mirror is never brighter than the lamp in it
    return fill / (1.0 + fill);
}

// Is any of a ball that size inside the cone of the lobe?
bool shineNear(vec3 to, float size) {
    float ahead = dot(to, shineRay), side = shineCone * max(ahead, 0.0) + 1.3 * size;
    return dot(to, to) - ahead * ahead < side * side && ahead > -size;
}

// The highlight of a lamp, before its shadow
vec3 lampShine(uint id, vec3 p, vec3 normal) {
    if ((id & LAMP_FOLD) != 0u) {
        RtAggregate g = rtAggregate(id ^ LAMP_FOLD);
        vec3 extent = (g.boxMax - g.boxMin) * 0.5;
        if (!shineNear((g.boxMax + g.boxMin) * 0.5 - p, length(extent))) return vec3(0.0);
        vec3 to = clamp(p + shineRay * max(dot(g.centre - p, shineRay), 0.0), g.boxMin, g.boxMax) - p;
        float near2 = 1.0 / max(dot(to, to), 0.01), area = max(dot(extent.xyz, extent.yzx) * 2.0, 0.5);
        // the lamps fill only a part of the box
        return g.color * (min(0.25 * g.power / area, 1.0) * shineLobe(to * sqrt(near2), normal, area * near2));
    }
    uint i = RtUints(packUint2x32(uvec2(angelica_rtAreaIndices))).v[id] * 3u;
    RtUvec4s list = RtUvec4s(packUint2x32(uvec2(angelica_rtAreaLights)));
    uvec4 a = list.v[i];
    vec3 to = uintBitsToFloat(a.xyz) - p;
    float far2 = dot(to, to), reach = float(a.w & 255u);
    if (far2 >= reach * reach) return vec3(0.0);
    uvec4 b = list.v[i + 1u], c = list.v[i + 2u];
    vec3 u = uintBitsToFloat(b.xyz), v = uintBitsToFloat(c.xyz);
    float uu = dot(u, u), vv = dot(v, v);
    if (!shineNear(to, sqrt(uu + vv))) return vec3(0.0);
    vec3 side = cross(u, v);
    if ((b.w >> 25 & 1u) == 0u && dot(side, to) >= 0.0) return vec3(0.0);
    // from the point of it the mirrored ray passes closest
    float straight = dot(side, shineRay), along = dot(to, side) / (abs(straight) > 1e-5 ? straight : 1e-5), middle = sqrt(far2);
    vec3 at = shineRay * (along > 0.0 ? min(along, 4.0 * middle) : middle) - to;
    to += clamp(dot(at, u) / uu, -1.0, 1.0) * u + clamp(dot(at, v) / vv, -1.0, 1.0) * v;
    float near2 = 1.0 / max(dot(to, to), 1e-4), end = far2 / (reach * reach);
    end = 1.0 - end * end;
    vec3 dir = to * sqrt(near2);
    return rtLinear(b.w) * (float(a.w >> 8 & 255u) / 255.0 * end * end * shineLobe(dir, normal, 4.0 * abs(dot(side, dir)) * near2));
}

// Lamps mirrored in metal. A ray to the brightest and one to one of the others, by its strength: like lamps()
vec3 highlights(vec3 p, vec3 normal, uint turn, float pixel) {
    vec3 from = p + LAMP_BLEND * vec3(lampSpot(turn), lampSpot(turn * 5u + 3u).y) * (1.0 - abs(normal));
    int cell = lampCell(from);
    if (cell < 0) return vec3(0.0);
    uvec4 list = rtAreaCell(cell);
    uint n = list.y + list.w, first = 0u, other = 0u;
    vec3 light = vec3(0.0), firstLight = vec3(0.0), otherLight = vec3(0.0);
    float most = 0.0, best = 0.0, rest = 0.0;
    for (uint k = 0u; k < n; k++) {
        uint id = k < list.y ? list.x + k : list.z + k - list.y | LAMP_FOLD;
        vec3 one = lampShine(id, p, normal);
        float key = dot(one, vec3(0.2126, 0.7152, 0.0722));
        if (key <= 0.0) continue;
#if SHINE_ALL > 1
        light += one * lampSeen(id, lampAim(id, turn), p, pixel);
#else
        if (key > most) {
            uint i = first;
            vec3 l = firstLight;
            float m = most;
            first = id;
            firstLight = one;
            most = key;
            id = i;
            one = l;
            key = m;
        }
        if (key <= 0.0) continue;
        rest += key;
        uint number = lampNumber(id);
        float chance = key / -log2((float((turn * (number | 1u) + (number >> 4)) & (LAMP_TURNS - 1u)) + 0.5) / float(LAMP_TURNS));
        if (chance > best) {
            best = chance;
            other = id;
            otherLight = one;
        }
#endif
    }
    if (most > 0.0) light += firstLight * lampSeen(first, lampAim(first, turn), p, pixel);
    if (best > 0.0) light += otherLight * (rest / dot(otherLight, vec3(0.2126, 0.7152, 0.0722)) * lampSeen(other, lampAim(other, turn * 3u), p, pixel));
    return light * SHINE_LAMP;
}

// addLight without the gamma
vec3 fillLight(vec3 color, vec3 light) {
    float room = max(1.0 - max(color.r, max(color.g, color.b)), 0.0), most = max(light.r, max(light.g, light.b));
    return most > 0.0 ? color + light * (room * (1.0 - exp(-most / max(room, 1e-3))) / most) : color;
}

// Light on something the screen doesn't show: lamps and the sky. Without stored light the lamps its cell lists, where the game says that light gets there
void lightOffScreen(vec3 hit, vec3 normal, vec2 levels, out float sky, out vec3 light) {
    float day = smoothstep(-0.1, 0.25, normalize(mat3(gbufferModelViewInverse) * sunPosition).y);
    sky = linear(vec3(brightness(levels.y) * mix(0.2, 1.0, day) * sideLight(normal))).r;
#ifdef TRACED_BOUNCE
    // the world has it, with its shadows
    light = LAMP_POWER * storedLight(hit, normal);
#else
    light = vec3(0.0);
    int cell = levels.x > 0.05 ? lampCell(hit) : -1;
    if (cell < 0) return;
    uvec4 list = rtAreaCell(cell);
    for (uint k = 0u; k < list.y + list.w; k++) light += lampLight(k < list.y ? list.x + k : list.z + k - list.y | LAMP_FOLD, hit, normal);
    light *= smoothstep(0.05, 0.6, levels.x);
#endif
}

// Light on something the screen shows. The lamps come as they were traced, one of 64 parts in every pixel: four pixels, and the mean
// over all rays, make them whole
bool lightOnScreen(vec3 pos, ivec2 size, out float sky, out vec3 light) {
    vec4 clip = gbufferProjection * (gbufferModelView * vec4(pos, 1.0));
    if (clip.w < 0.1 || any(greaterThan(abs(clip.xy), vec2(clip.w)))) return false;
    vec2 spot = (clip.xy / clip.w * 0.5 + 0.5) * vec2(size);
    ivec2 at = min(ivec2(spot), size - 1), start = ivec2(floor(spot - 0.5));
    if (texelFetch(depthtex0, at, 0).r >= 1.0 || distance(playerAt(at, size), pos) > 0.05 + 0.004 * length(pos)) return false;
    float plane = abs(texelFetch(colortex3, at, 0).a), slack = 0.02 + 0.002 * plane, count = 0.0;
    vec3 haze = fogColor * (1.0 - throughFog(length(pos))), had = vec3(0.0), albedo = vec3(0.0);
    light = vec3(0.0);
    for (int i = 0; i < 4; i++) {
        ivec2 q = clamp(start + ivec2(i & 1, i >> 1), ivec2(0), size - 1);
        vec4 l = texelFetch(colortex3, q, 0);
        if (abs(abs(l.a) - plane) > slack) continue;
#ifdef STORED_LAMPS
        if (l.a > 0.0) l.rgb = texelFetch(colortex9, q, 0).rgb;
#endif
        light += l.rgb;
        had += texelFetch(colortex0, q, 0).rgb - haze;
        albedo += texelFetch(colortex1, q, 0).rgb;
        count += 1.0;
    }
    light /= max(count, 1.0);
    // the game multiplies the gamma coded colour by its light, which is never above 1
    sky = pow(clamp(dot(had, vec3(1.0)) / max(dot(albedo, vec3(1.0)), 1e-3), 0.0, 1.0), 2.2);
    return true;
}

// What the ray meets, linear. lamps: false when their highlights are computed
// spread: how far the rays of a lobe are apart, per block of way. A ray stands for that much of a texture, single texels would be noise
vec3 mirrored(vec3 origin, vec3 dir, float skyThere, float walked, ivec2 size, bool lamps, float spread) {
    uint mask = RT_WORLD;
#ifdef ANGELICA_RT_ENTITY_TEXTURES
    mask |= RT_ENTITIES;
#endif
    rayQueryEXT rq;
    rayQueryInitializeEXT(rq, RT_TLAS, gl_RayFlagsNoneEXT, mask, origin, 0.0, dir, 256.0);
    while (rayQueryProceedEXT(rq)) {
#ifdef ANGELICA_RT_ENTITY_TEXTURES
        int index = rayQueryGetIntersectionInstanceCustomIndexEXT(rq, false);
        if ((index & RT_ENTITY_BIT) != 0) {
            if (entityStops(index, rayQueryGetIntersectionPrimitiveIndexEXT(rq, false), rayQueryGetIntersectionBarycentricsEXT(rq, false), origin, dir)) rayQueryConfirmIntersectionEXT(rq);
            continue;
        }
#endif
        if (rtStops(RT_SLOT(rq, false), rayQueryGetIntersectionPrimitiveIndexEXT(rq, false), rayQueryGetIntersectionBarycentricsEXT(rq, false), dir, pixelAt(walked + rayQueryGetIntersectionTEXT(rq, false), size))) {
            rayQueryConfirmIntersectionEXT(rq);
        }
    }
    // no sky where the game says none gets in
    if (rayQueryGetIntersectionTypeEXT(rq, true) == gl_RayQueryCommittedIntersectionNoneEXT) {
        return linear(mix(fogColor, skyColor, smoothstep(0.0, 0.4, dir.y))) * skyThere * skyThere;
    }
    int primitive = rayQueryGetIntersectionPrimitiveIndexEXT(rq, true), instance = rayQueryGetIntersectionInstanceCustomIndexEXT(rq, true);
    vec2 bary = rayQueryGetIntersectionBarycentricsEXT(rq, true), levels;
    float dist = rayQueryGetIntersectionTEXT(rq, true), fog = throughFog(walked + dist), glow = 0.0, sky;
    vec3 hit = origin + dir * dist, normal, color, light;
#ifdef ANGELICA_RT_ENTITY_TEXTURES
    if ((instance & RT_ENTITY_BIT) != 0) {
        RtEntityHit entity = rtEntityHit(instance, primitive, bary);
        normal = faceforward(entity.normal, dir, entity.normal);
        color = entity.color.rgb;
        levels = entity.light;
    } else
#endif
    {
        RtQuads q = rtQuads(RT_SLOT(rq, true));
        int base = (primitive >> 1) * 12;
        normal = normalize(unpackSnorm4x8(q.w[base + 10]).xyz);
        glow = float(q.w[base + 10] >> 28) / 15.0;
        if (glow > 0.0 && !lamps) return vec3(0.0);
        color = rtTexel(q, primitive, bary, 2.0 * pixelAt(walked + dist, size) + spread * dist).rgb * unpackUnorm4x8(q.w[base + 4]).rgb;
        levels = vec2(float(q.w[base + 8] & 0xFFu), float(q.w[base + 8] >> 8 & 0xFFu)) / 240.0;
    }
    color = linear(color);
    vec3 haze = linear(fogColor) * (1.0 - fog);
    if (glow > 0.0) return haze + color * (SHINE_LAMP * glow * fog);
    if (!lightOnScreen(hit - angelica_rtCamera, size, sky, light)) lightOffScreen(hit, normal, levels, sky, light);
    return haze + fillLight(color * sky, color * light) * fog;
}
#endif

void main() {
    outShine = vec4(0.0);
#ifdef TRACED_SHINE
    ivec2 size = textureSize(depthtex0, 0), pixel = shinePixel(ivec2(gl_FragCoord.xy), size);
    if (pixel.x < 0 || !rtReady()) return;
    vec4 coded = texelFetch(colortex2, pixel, 0);
    Shine shine = shineDecode(coded.r);
    vec3 pos = playerAt(pixel, size), normal = normalAt(pixel, size, pos, coded.zw), sum = vec3(0.0);
    float dist = length(pos);
    vec3 origin = rtPosition(pos) + normal * (0.004 + 0.0005 * dist);
    shineEye = normalize(gbufferModelViewInverse[3].xyz - pos);
    shineRay = reflect(-shineEye, normal);
    shineAlpha = shine.rough * shine.rough;
    // the mirrored ray turns by twice the angle of the half vector
    shineCone = 2.0 * shineAlpha * SHINE_END / max(1.0 - shineAlpha * shineAlpha * SHINE_END * SHINE_END, 0.1);
    // the mean is over fewer pixels there: each of them has all the directions there are, or edges get ragged
    uint turn = lampTurn(), fewer = LAMP_TURNS / uint(shineSide(shine) * shineSide(shine));
    turn = turn / fewer * fewer;
    for (uint i = 0u; i < uint(SHINE_ALL); i++) {
        uint one = (turn + i) % LAMP_TURNS;
        sum += mirrored(origin, lobeRay(shineEye, normal, shineAlpha, lampSpot(one) * 0.5 + 0.5), coded.g, dist, size, !shine.metal, shineAlpha);
        if (shine.metal) sum += highlights(origin, normal, one, pixelAt(dist, size));
    }
    float plane = lampPlane(pos, normal);
    outShine = vec4(sum / float(SHINE_ALL), shine.metal ? plane : -plane);
#endif
}
