// What the passes share: positions from the depth buffer, shadow rays, the game's light. Include rt.glsl first
uniform mat4 gbufferProjectionInverse;
uniform mat4 gbufferModelViewInverse;
uniform vec3 fogColor;
uniform float fogStart;
uniform float fogEnd;
uniform float rainStrength;

vec3 playerAt(ivec2 pixel, ivec2 size) {
    ivec2 p = clamp(pixel, ivec2(0), size - 1);
    vec4 view = gbufferProjectionInverse * vec4((vec2(p) + 0.5) / vec2(size) * 2.0 - 1.0, texelFetch(depthtex0, p, 0).r * 2.0 - 1.0, 1.0);
    return (gbufferModelViewInverse * vec4(view.xyz / view.w, 1.0)).xyz;
}

// The smaller step stays on the same surface
vec3 shorter(vec3 a, vec3 b) {
    return dot(a, a) < dot(b, b) ? a : b;
}

// coded: what gbuffers_textured_lit wrote for the terrain. The depth buffer gives the others, it is too coarse far away
vec3 normalAt(ivec2 pixel, ivec2 size, vec3 pos, vec2 coded) {
    if (coded.x > 0.0) {
        vec2 p = (coded * 255.0 - 128.0) / 127.0;
        vec3 n = vec3(p.x, 1.0 - abs(p.x) - abs(p.y), p.y);
        if (n.y < 0.0) n.xz = (1.0 - abs(n.zx)) * vec2(n.x < 0.0 ? -1.0 : 1.0, n.z < 0.0 ? -1.0 : 1.0);
        n = normalize(n);
        return dot(n, pos) > 0.0 ? -n : n;
    }
    vec3 dx = shorter(pos - playerAt(pixel - ivec2(1, 0), size), playerAt(pixel + ivec2(1, 0), size) - pos);
    vec3 dy = shorter(pos - playerAt(pixel - ivec2(0, 1), size), playerAt(pixel + ivec2(0, 1), size) - pos);
    vec3 normal = normalize(cross(dx, dy));
    return dot(normal, pos) > 0.0 ? -normal : normal;
}

// Size of a screen pixel at that distance, in blocks
float pixelAt(float dist, ivec2 size) {
    return dist * 2.0 * gbufferProjectionInverse[1][1] / float(size.y);
}

// What the game's fog leaves at that distance
float throughFog(float dist) {
    return fogEnd > fogStart ? clamp((fogEnd - dist) / (fogEnd - fogStart), 0.0, 1.0) : 1.0;
}

#ifdef LIT_LATER
#if RT_CUTOUT == 0
#define RT_SHADOW_FLAGS (gl_RayFlagsTerminateOnFirstHitEXT | gl_RayFlagsCullNoOpaqueEXT)
#elif RT_CUTOUT == 2
#define RT_SHADOW_FLAGS (gl_RayFlagsTerminateOnFirstHitEXT | gl_RayFlagsOpaqueEXT)
#else
#define RT_SHADOW_FLAGS gl_RayFlagsTerminateOnFirstHitEXT
#endif

#ifdef ANGELICA_RT_ENTITY_TEXTURES
// The ray meets a mob or player here, and not in a see-through texel
bool entityStops(int index, int triangle, vec2 bary, vec3 origin, vec3 dir) {
    return rtEntityStops(index, triangle, origin, dir) && rtEntityHit(index, triangle, bary).color.a >= 0.1;
}
// One ray finds the world and the entities. RT_CUTOUT 0 and 2 would drop them or make them solid: two rays there
#if RT_CUTOUT == 1
#define RT_ONE_RAY
#endif
#endif

// 1 when nothing of these stands in the way. pixel: size of a screen pixel at the start
float visibleTo(uint mask, vec3 origin, vec3 dir, float far, float pixel) {
    rayQueryEXT rq;
    rayQueryInitializeEXT(rq, RT_TLAS, RT_SHADOW_FLAGS, mask, origin, 0.0, dir, max(far, 0.0));
    while (rayQueryProceedEXT(rq)) {
#ifdef RT_ONE_RAY
        int index = rayQueryGetIntersectionInstanceCustomIndexEXT(rq, false);
        if ((index & RT_ENTITY_BIT) != 0) {
            if (entityStops(index, rayQueryGetIntersectionPrimitiveIndexEXT(rq, false), rayQueryGetIntersectionBarycentricsEXT(rq, false), origin, dir)) {
                rayQueryConfirmIntersectionEXT(rq);
            }
            continue;
        }
#endif
        if (rtStops(RT_SLOT(rq, false), rayQueryGetIntersectionPrimitiveIndexEXT(rq, false), rayQueryGetIntersectionBarycentricsEXT(rq, false), dir, pixel)) {
            rayQueryConfirmIntersectionEXT(rq);
        }
    }
    return rayQueryGetIntersectionTypeEXT(rq, true) != gl_RayQueryCommittedIntersectionNoneEXT ? 0.0 : 1.0;
}

#ifdef ANGELICA_RT_ENTITY_TEXTURES
// True when one of these mobs, players or chests stands in the way
bool entitiesStop(uint mask, vec3 origin, vec3 dir, float far) {
    rayQueryEXT rq;
    rayQueryInitializeEXT(rq, RT_TLAS, gl_RayFlagsTerminateOnFirstHitEXT, mask, origin, 0.0, dir, max(far, 0.0));
    while (rayQueryProceedEXT(rq)) {
        if (entityStops(rayQueryGetIntersectionInstanceCustomIndexEXT(rq, false), rayQueryGetIntersectionPrimitiveIndexEXT(rq, false), rayQueryGetIntersectionBarycentricsEXT(rq, false), origin, dir)) {
            rayQueryConfirmIntersectionEXT(rq);
        }
    }
    return rayQueryGetIntersectionTypeEXT(rq, true) != gl_RayQueryCommittedIntersectionNoneEXT;
}
#endif

// 1 when nothing stands in the way
float visible(vec3 origin, vec3 dir, float far, float pixel) {
#ifdef RT_ONE_RAY
    return visibleTo(RT_WORLD | RT_ENTITIES, origin, dir, far, pixel);
#elif defined ANGELICA_RT_ENTITY_TEXTURES
    return visibleTo(RT_WORLD, origin, dir, far, pixel) > 0.0 && !entitiesStop(RT_ENTITIES, origin, dir, far) ? 1.0 : 0.0;
#else
    return visibleTo(RT_WORLD, origin, dir, far, pixel);
#endif
}

// Faces away from the sun are already dark. sky: sky light there, without any the sun can't reach it either
float sunShadow(vec3 origin, vec3 normal, vec3 sun, float sky, float pixel) {
    // no sun behind rain clouds, so no shadow
    float facing = RT_STRENGTH * (1.0 - rainStrength) * smoothstep(0.02, 0.2, dot(normal, sun));
    return facing > 0.0 ? 1.0 - facing * (sky > 0.0 ? 1.0 - visible(origin, sun, 512.0, pixel) : 1.0) : 1.0;
}

// What the game gives a block at that light level (0 to 1)
float brightness(float level) {
    level = clamp(level, 0.0, 1.0);
    return level / (4.0 - 3.0 * level);
}
#endif
