#version 330 compatibility

#include "/lib/settings.glsl"

uniform sampler2D colortex0;
uniform sampler2D colortex1; // albedo, block light (gbuffers_textured_lit)
uniform sampler2D colortex2; // zw: normal
uniform sampler2D depthtex0;
uniform sampler2D colortex4; // the block atlas (shaders.properties)
uniform vec3 shadowLightPosition;
uniform int frameCounter;

in vec2 texcoord;

#define RT_ANCHOR depthtex0
#define RT_ATLAS colortex4
#include "/lib/rt.glsl"
#include "/lib/lights.glsl"
#include "/lib/surface.glsl"
#include "/lib/lamps.glsl"

const vec4 colortex1ClearColor = vec4(0.0, 0.0, 0.0, 0.0);

/* DRAWBUFFERS:0 */
layout(location = 0) out vec4 outColor;

void main() {
    vec3 color = texture(colortex0, texcoord).rgb;
#if defined ANGELICA_RT && RT_VIEW != 4
    ivec2 pixel = ivec2(gl_FragCoord.xy);
    ivec2 size = textureSize(depthtex0, 0);
    float depth = texelFetch(depthtex0, pixel, 0).r;
#ifdef LIT_LATER
    // the game's block light where nothing is traced
    vec4 surface = texelFetch(colortex1, pixel, 0);
    vec3 light = linear(vec3(brightness(surface.a)));
#endif
    if (depth < 1.0 && rtReady()) {
        vec3 pos = playerAt(pixel, size);
        float dist = length(pos);
#ifdef LIT_LATER
        vec3 normal = normalAt(pixel, size, pos, texelFetch(colortex2, pixel, 0).zw);
        vec3 origin = rtPosition(pos) + normal * (0.004 + 0.0005 * dist);
        vec3 sun = normalize(mat3(gbufferModelViewInverse) * shadowLightPosition);
        float width = pixelAt(dist, size);
        // the fog is in front of the shadow
        vec3 haze = fogColor * (1.0 - throughFog(dist));
        color = haze + max(color - haze, 0.0) * sunShadow(origin, normal, sun, width);
#ifdef TRACED_LAMPS
        int cell = lampCell(origin);
        if (cell >= 0) light = lamps(origin, normal, cell, width);
#endif
#else
        // camera ray through the pixel, the eye sits a bit off the camera position
        vec3 eye = gbufferModelViewInverse[3].xyz;
        vec3 dir = normalize(pos - eye);
        dist = distance(pos, eye);
        rayQueryEXT rq;
        rayQueryInitializeEXT(rq, RT_TLAS, gl_RayFlagsNoneEXT, RT_WORLD, rtPosition(eye), 0.0, dir, dist + 4.0);
        while (rayQueryProceedEXT(rq)) {
            if (rtStops(RT_SLOT(rq, false), rayQueryGetIntersectionPrimitiveIndexEXT(rq, false), rayQueryGetIntersectionBarycentricsEXT(rq, false), dir, pixelAt(dist, size))) {
                rayQueryConfirmIntersectionEXT(rq);
            }
        }
        bool hit = rayQueryGetIntersectionTypeEXT(rq, true) != gl_RayQueryCommittedIntersectionNoneEXT;
        float gap = hit ? rayQueryGetIntersectionTEXT(rq, true) - dist : 4.0;
        float tolerance = 0.05 + 0.002 * dist;
#if RT_VIEW == 1
        // green: matches the depth buffer, red: something in front, blue: nothing there
        color = gap < -tolerance ? vec3(1.0, 0.25, 0.25) : gap > tolerance ? vec3(0.35, 0.35, 1.0) : vec3(0.6, 1.0, 0.6);
#else
        if (!hit) {
            color = vec3(1.0, 0.0, 1.0);
        } else {
            int primitive = rayQueryGetIntersectionPrimitiveIndexEXT(rq, true);
            RtQuads q = rtQuads(RT_SLOT(rq, true));
            int base = (primitive >> 1) * 12;
#if RT_VIEW == 2
            vec2 bary = rayQueryGetIntersectionBarycentricsEXT(rq, true);
            ivec3 c = RT_CORNERS[primitive & 1];
            vec3 tint = unpackUnorm4x8(q.w[base + 4 + c.x]).rgb * (1.0 - bary.x - bary.y) + unpackUnorm4x8(q.w[base + 4 + c.y]).rgb * bary.x + unpackUnorm4x8(q.w[base + 4 + c.z]).rgb * bary.y;
            color = textureLod(colortex4, rtUv(q, primitive, bary), 0.0).rgb * tint;
#else
            // a colour per block id, grey without one, brighter for light sources
            uint id = q.w[base + 11] & 0xFFFFu;
            vec3 hue = id == 0xFFFFu ? vec3(0.35) : fract(vec3(float(id) * 0.6180339887, float(id) * 0.4142135624, float(id) * 0.7320508076));
            color = hue * (0.6 + 0.4 * float(q.w[base + 10] >> 28) / 15.0);
#endif
        }
#endif
#endif
    }
#ifdef LIT_LATER
    color = addLight(color, linear(surface.rgb) * light);
#endif
#endif
    outColor = vec4(color, 1.0);
}
