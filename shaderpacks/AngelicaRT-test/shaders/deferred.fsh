#version 330 compatibility

#include "/lib/settings.glsl"

uniform sampler2D colortex0;
uniform sampler2D colortex1; // albedo, block light (gbuffers_textured_lit)
uniform sampler2D colortex2; // sky light in y, normal in zw
uniform sampler2D depthtex0;
uniform sampler2D colortex4; // the block atlas (shaders.properties)
uniform vec3 shadowLightPosition;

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
#ifdef STORED_LAMPS
#include "/lib/spots.glsl"
#endif

const vec4 colortex1ClearColor = vec4(0.0, 0.0, 0.0, 0.0);

#ifdef LAMPS_LATER
/*
const int colortex3Format = RGBA16F;
*/
/* DRAWBUFFERS:03 */
layout(location = 0) out vec4 outColor;
layout(location = 1) out vec4 outLamps; // their light, the plane it falls on. 0 where deferred4 has nothing to do, below 0 where it needs no mean
#else
/* DRAWBUFFERS:0 */
layout(location = 0) out vec4 outColor;
#endif

void main() {
    vec3 color = texture(colortex0, texcoord).rgb;
#ifdef LAMPS_LATER
    outLamps = vec4(0.0);
#endif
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
        vec4 coded = texelFetch(colortex2, pixel, 0);
        vec3 normal = normalAt(pixel, size, pos, coded.zw);
        vec3 origin = rtPosition(pos) + normal * (0.004 + 0.0005 * dist);
        vec3 sun = normalize(mat3(gbufferModelViewInverse) * shadowLightPosition);
        float width = pixelAt(dist, size);
        // the fog is in front of the shadow
        vec3 haze = fogColor * (1.0 - throughFog(dist));
        color = haze + max(color - haze, 0.0) * sunShadow(origin, normal, sun, coded.y, width);
#ifdef TRACED_LAMPS
        // lamps and the sky keep their colour, they have no albedo
        if (max(surface.r, max(surface.g, surface.b)) > 0.0 && lampCell(origin) >= 0) {
#ifdef STORED_LAMPS
            // not for mobs, they move. The models of blocks have no normal of their own: those of their sides that lie straight
            bool still = coded.z > 0.0;
            if (coded.w > 0.0 && !still) {
                vec3 most = step(vec3(0.9995), abs(normal));
                still = dot(most, vec3(1.0)) == 1.0;
                if (still) normal = most * sign(normal);
            }
            // for the rest deferred1 traces: rays in here would slow every pixel down
            vec3 eye = normalize(gbufferModelViewInverse[3].xyz - pos);
            float off = 0.004 + 0.0005 * dist;
            bool stored = still ? spotLight(coded.z > 0.0, origin, normal, width, dot(normal, eye), off, light)
                : coded.w > 0.0 && spotEdge(rtPosition(pos), normal, eye, width, off, light);
#ifdef TRACED_BOUNCE
            // Mobs and crooked models far away: a block is less than 16 pixels there, its mean will do. The few rays of a few pixels take
            // as long as a whole pass, the card waits for them
            if (!stored && width * 16.0 > 1.0) {
                light = storedLight(origin, normal);
                stored = bounceKnown(origin, normal);
            }
#endif
            light *= LAMP_POWER;
#else
            light = lamps(origin, normal, width);
#endif
#if defined TRACED_BOUNCE && !defined STORED_LAMPS
            light += LAMP_POWER * bounceLight(origin, normal);
#endif
#ifdef LAMPS_LATER
            outLamps = vec4(light, lampPlane(pos, normal));
#ifdef STORED_LAMPS
            // below 0: this is the mean already
            if (stored) outLamps.a = -outLamps.a;
#endif
            light = vec3(0.0);
#endif
        }
#ifdef ANGELICA_RT_DYNAMIC_LIGHTS
        if (max(surface.r, max(surface.g, surface.b)) > 0.0) light += movingLamps(origin, normal, width);
#endif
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
