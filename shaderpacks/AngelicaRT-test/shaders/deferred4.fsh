#version 330 compatibility

#include "/lib/settings.glsl"

uniform sampler2D colortex0;
uniform sampler2D colortex1; // albedo (gbuffers_textured_lit)
uniform sampler2D colortex3; // light of the lamps, and the plane it falls on (deferred)
#ifdef TRACED_SHINE
uniform sampler2D colortex2; // what shines, sky light, normal (gbuffers_textured_lit)
uniform sampler2D colortex7; // the light it mirrors (deferred3)
uniform sampler2D depthtex0;
uniform sampler2D colortex4; // the block atlas (shaders.properties)

#define RT_ANCHOR depthtex0
#define RT_ATLAS colortex4
#include "/lib/rt.glsl"
#include "/lib/surface.glsl"
#include "/lib/shine.glsl"
#endif
#include "/lib/lamps_mean.glsl"
#ifdef STORED_LAMPS
uniform sampler2D colortex9; // the same for the pixels that traced (deferred1)

// Mean around a pixel that traced (deferred1). The pixels next to it may have their light from the surfaces (deferred)
vec3 lampMeanHere(ivec2 pixel, float plane) {
    ivec2 last = textureSize(colortex3, 0) - 1;
    float slack = 0.02 + 0.002 * plane;
    vec4 sum = vec4(texelFetch(colortex9, pixel, 0).rgb, 1.0);
    for (int i = 0; i < LAMP_SIDE * LAMP_SIDE; i++) {
        ivec2 at = ivec2(i % LAMP_SIDE, i / LAMP_SIDE) - (LAMP_SIDE / 2 - 1);
        if (at == ivec2(0)) continue;
        at = clamp(pixel + at, ivec2(0), last);
        vec4 l = texelFetch(colortex3, at, 0);
        if (abs(abs(l.a) - plane) < slack) sum += vec4(l.a > 0.0 ? texelFetch(colortex9, at, 0).rgb : l.rgb, 1.0);
    }
    return sum.rgb / sum.a;
}
#endif

/* DRAWBUFFERS:0 */
layout(location = 0) out vec4 outColor;

#ifdef TRACED_SHINE
// The finished colour of a shiny block, from its colour without shine
vec3 shining(vec3 color, vec3 albedo, vec4 coded, ivec2 pixel) {
    ivec2 size = textureSize(depthtex0, 0), last = textureSize(colortex7, 0) - 1;
    Shine shine = shineDecode(coded.r);
    vec3 pos = playerAt(pixel, size), normal = normalAt(pixel, size, pos, coded.zw);
    float plane = lampPlane(pos, normal) * (shine.metal ? 1.0 : -1.0), slack = 0.02 + 0.002 * abs(plane);
    // between the four means around it. Their middle lies half a pixel further than they do
#ifdef SHINE_FULL
    vec2 spot = vec2(pixel), f = fract(spot);
#else
    vec2 spot = (vec2(pixel) - 1.0) * 0.5, f = fract(spot);
#endif
    vec4 light = vec4(0.0);
    for (int i = 0; i < 4; i++) {
        ivec2 q = ivec2(i & 1, i >> 1);
        vec4 l = texelFetch(colortex7, clamp(ivec2(floor(spot)) + q, ivec2(0), last), 0);
        float w = (q.x == 1 ? f.x : 1.0 - f.x) * (q.y == 1 ? f.y : 1.0 - f.y) + 0.01;
        // where nothing near lies on the same plane, any will do
        if (l.a != 0.0) light += vec4(l.rgb, 1.0) * (abs(l.a - plane) < slack ? w : w * 1e-3);
    }
    if (light.a == 0.0) return color;
    light.rgb /= light.a;

    float level = 1.0 - clamp(dot(normal, normalize(gbufferModelViewInverse[3].xyz - pos)), 0.0, 1.0), edge = level * level * level * level * level;
    vec3 share; // of the light it mirrors, that the eye gets
    float keep; // of its own colour
    if (shine.metal) {
        // The texture says where bare metal is: bright texels mirror, dark lines are gaps and dirt and stay dark. Light bounces in the
        // grain of metal more than once, that deepens its colour. No white at flat angles: it would wash all of that out
        float most = max(max(albedo.r, max(albedo.g, albedo.b)), 1e-4), bare = most * most;
        vec3 hue = albedo / most;
        share = hue * hue * (bare / (bare + SHINE_PAINT * (1.0 - 0.6 * edge)));
        keep = 0.7;
    } else {
        float front = shine.kind == SHINE_GROUND ? 0.03 : 0.05;
        share = vec3(front + (1.0 - shine.rough - front) * edge);
        if (shine.kind == SHINE_GROUND) share *= mix(0.4, 1.0, shine.wet);
        keep = (1.0 - share.r) * mix(1.0, 0.55, shine.wet);
    }
    return addLight(pow(linear(color) * keep, vec3(1.0 / 2.2)), light.rgb * share * throughFog(length(pos)));
}
#endif

// Lamps got their rays spread over 8x8 pixels: the mean is their soft shadow
void main() {
    ivec2 pixel = ivec2(gl_FragCoord.xy);
    vec3 color = texelFetch(colortex0, pixel, 0).rgb;
    vec3 albedo = linear(texelFetch(colortex1, pixel, 0).rgb);
    vec4 own = texelFetch(colortex3, pixel, 0);
#ifdef STORED_LAMPS
    // below 0: it was known, no mean
    if (own.a > 0.0) own.rgb = lampMeanHere(pixel, own.a);
    if (own.a != 0.0) color = addLight(color, albedo * own.rgb);
#else
    if (own.a != 0.0) color = addLight(color, albedo * lampMean(colortex3, pixel, own));
#endif
#ifdef TRACED_SHINE
    vec4 coded = texelFetch(colortex2, pixel, 0);
    if (coded.r > 0.5) color = shining(color, albedo, coded, pixel);
#endif
    outColor = vec4(color, 1.0);
}
