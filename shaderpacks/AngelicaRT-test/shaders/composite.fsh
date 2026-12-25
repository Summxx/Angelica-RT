#version 330 compatibility

#include "/lib/settings.glsl"

uniform sampler2D colortex0;
uniform sampler2D colortex2; // reflection seen from the front, sky light, normal (gbuffers_textured_lit)
uniform sampler2D depthtex0;
uniform sampler2D colortex4; // the block atlas (shaders.properties)
uniform vec3 shadowLightPosition;
uniform vec3 sunPosition;
uniform vec3 skyColor;

in vec2 texcoord;

#define RT_ANCHOR depthtex0
#define RT_ATLAS colortex4
#include "/lib/rt.glsl"
#include "/lib/surface.glsl"
#include "/lib/sides.glsl"

const vec4 colortex2ClearColor = vec4(0.0, 0.0, 0.0, 0.0);

/* DRAWBUFFERS:0 */
layout(location = 0) out vec4 outColor;

#ifdef TRACED_REFLECTIONS
vec3 worldDir(vec3 viewDir) {
    return normalize(mat3(gbufferModelViewInverse) * viewDir);
}

// Light on what a ray met: its light levels, and the sun
vec3 lit(vec3 hit, vec3 normal, vec2 levels, float pixel) {
    float day = smoothstep(-0.1, 0.25, worldDir(sunPosition).y);
    vec3 light = max(vec3(1.0, 0.85, 0.65) * brightness(levels.x), vec3(brightness(levels.y) * mix(0.2, 1.0, day) * sideLight(normal)));
    if (levels.y > 0.0) light *= sunShadow(hit + normal * 0.004, normal, worldDir(shadowLightPosition), levels.y, pixel);
    return max(light, vec3(0.03));
}

// sky: sky light where the ray starts. walked: from the eye to there
vec3 reflected(vec3 origin, vec3 dir, float sky, float walked, ivec2 size) {
    uint mask = RT_WORLD;
#ifdef ANGELICA_RT_ENTITY_TEXTURES
    mask |= RT_ENTITIES;
#endif
    rayQueryEXT rq;
    rayQueryInitializeEXT(rq, RT_TLAS, gl_RayFlagsNoneEXT, mask, origin, 0.0, dir, 512.0);
    while (rayQueryProceedEXT(rq)) {
#ifdef ANGELICA_RT_ENTITY_TEXTURES
        int index = rayQueryGetIntersectionInstanceCustomIndexEXT(rq, false);
        if ((index & RT_ENTITY_BIT) != 0) {
            if (entityStops(index, rayQueryGetIntersectionPrimitiveIndexEXT(rq, false), rayQueryGetIntersectionBarycentricsEXT(rq, false), origin, dir)) {
                rayQueryConfirmIntersectionEXT(rq);
            }
            continue;
        }
#endif
        if (rtStops(RT_SLOT(rq, false), rayQueryGetIntersectionPrimitiveIndexEXT(rq, false), rayQueryGetIntersectionBarycentricsEXT(rq, false), dir, pixelAt(walked + rayQueryGetIntersectionTEXT(rq, false), size))) {
            rayQueryConfirmIntersectionEXT(rq);
        }
    }
    if (rayQueryGetIntersectionTypeEXT(rq, true) == gl_RayQueryCommittedIntersectionNoneEXT) {
        // under ground a ray can leave through caves the game never drew
        return mix(fogColor, skyColor, smoothstep(0.0, 0.4, dir.y)) * mix(0.1, 1.0, sky);
    }
    int primitive = rayQueryGetIntersectionPrimitiveIndexEXT(rq, true);
    vec2 bary = rayQueryGetIntersectionBarycentricsEXT(rq, true);
    float dist = rayQueryGetIntersectionTEXT(rq, true);
    vec3 hit = origin + dir * dist;
#ifdef ANGELICA_RT_ENTITY_TEXTURES
    int instance = rayQueryGetIntersectionInstanceCustomIndexEXT(rq, true);
    if ((instance & RT_ENTITY_BIT) != 0) {
        RtEntityHit entity = rtEntityHit(instance, primitive, bary);
        // models are drawn from both sides
        entity.normal = faceforward(entity.normal, dir, entity.normal);
        return mix(fogColor, entity.color.rgb * lit(hit, entity.normal, entity.light, pixelAt(walked + dist, size)), throughFog(walked + dist));
    }
#endif
    RtQuads q = rtQuads(RT_SLOT(rq, true));
    int base = (primitive >> 1) * 12;
    vec3 normal = normalize(unpackSnorm4x8(q.w[base + 10]).xyz);
    float fog = throughFog(walked + dist), pixel = pixelAt(walked + dist, size);

    // texture, tint and light levels from the hit record
    ivec3 c = RT_CORNERS[primitive & 1];
    vec3 weights = vec3(1.0 - bary.x - bary.y, bary);
    vec3 tint = vec3(0.0);
    vec2 levels = vec2(0.0);
    for (int i = 0; i < 3; i++) {
        tint += unpackUnorm4x8(q.w[base + 4 + c[i]]).rgb * weights[i];
        uint pair = q.w[base + 8 + (c[i] >> 1)] >> uint((c[i] & 1) * 16);
        levels += vec2(float(pair & 0xFFu), float(pair >> 8 & 0xFFu)) / 240.0 * weights[i];
    }
    vec3 color = rtTexel(q, primitive, bary, pixel).rgb * tint;
    // light sources are fully lit
    if (q.w[base + 10] >> 28 != 0u) return mix(fogColor, color, fog);
    return mix(fogColor, color * lit(hit, normal, levels, pixel), fog);
}
#endif

void main() {
    vec3 color = texture(colortex0, texcoord).rgb;
#ifdef TRACED_REFLECTIONS
#if RT_VIEW == 5
    color *= 0.1;
#endif
    ivec2 pixel = ivec2(gl_FragCoord.xy);
    ivec2 size = textureSize(depthtex0, 0);
    vec4 mirror = texelFetch(colortex2, pixel, 0);
    // from 0.5 on it is not a mirror: lib/shine.glsl
    if (mirror.r > 0.0 && mirror.r < 0.5 && texelFetch(depthtex0, pixel, 0).r < 1.0 && rtReady()) {
        vec3 pos = playerAt(pixel, size);
        vec3 normal = normalAt(pixel, size, pos, mirror.zw);
        vec3 dir = normalize(pos - gbufferModelViewInverse[3].xyz);
        vec3 seen = reflected(rtPosition(pos) + normal * (0.004 + 0.0005 * length(pos)), reflect(dir, normal), mirror.g, length(pos), size);
#if RT_VIEW == 5
        color = seen;
#else
        // stronger at a grazing angle
        color = mix(color, seen, mirror.r + (1.0 - mirror.r) * pow(1.0 - clamp(-dot(dir, normal), 0.0, 1.0), 5.0));
#endif
    }
#endif
    outColor = vec4(color, 1.0);
}
