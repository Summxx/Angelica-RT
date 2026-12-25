#version 330 compatibility

#include "/lib/settings.glsl"

uniform sampler2D colortex2; // normal in zw
uniform sampler2D colortex3; // the light that is known (deferred)
uniform sampler2D depthtex0;
uniform sampler2D colortex4; // the block atlas (shaders.properties)

const bool colortex9Clear = false;
/*
const int colortex9Format = RGBA16F;
*/
/* DRAWBUFFERS:9 */
layout(location = 0) out vec4 outLamps; // their light, the plane it falls on

#ifdef STORED_LAMPS
#define RT_ANCHOR depthtex0
#define RT_ATLAS colortex4
#include "/lib/rt.glsl"
#include "/lib/lights.glsl"
#include "/lib/surface.glsl"
#include "/lib/lamps.glsl"
#ifdef TRACED_BOUNCE
#include "/lib/bounce.glsl"
#endif
#endif

// Light of the lamps for the pixels that have none yet, see lib/spots.glsl: surfaces that were not on the screen a moment ago, mobs and
// the models of machines. In a pass of its own: rays in deferred would slow every pixel down
void main() {
#ifdef STORED_LAMPS
    ivec2 pixel = ivec2(gl_FragCoord.xy), size = textureSize(depthtex0, 0);
    if (texelFetch(colortex3, pixel, 0).a <= 0.0) discard;
    vec3 pos = playerAt(pixel, size);
    float dist = length(pos);
    vec3 normal = normalAt(pixel, size, pos, texelFetch(colortex2, pixel, 0).zw);
    vec3 origin = rtPosition(pos) + normal * (0.004 + 0.0005 * dist);
    vec3 light = lamps(origin, normal, pixelAt(dist, size));
#ifdef TRACED_BOUNCE
    light += LAMP_POWER * bounceLight(origin, normal);
#endif
    outLamps = vec4(light, lampPlane(pos, normal));
#else
    outLamps = vec4(0.0);
#endif
}
