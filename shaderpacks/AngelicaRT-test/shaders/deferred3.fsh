#version 330 compatibility

#include "/lib/settings.glsl"

uniform sampler2D colortex2; // what shines (gbuffers_textured_lit)
uniform sampler2D colortex7; // the light it mirrors (deferred2)
uniform sampler2D depthtex0;

#ifdef TRACED_SHINE
#include "/lib/shine.glsl"
#include "/lib/shine_half.glsl"
#endif

/* DRAWBUFFERS:7 */
layout(location = 0) out vec4 outShine;

// The mean of the rays, over the pixels on the same plane
void main() {
    outShine = vec4(0.0);
#ifdef TRACED_SHINE
    ivec2 at = ivec2(gl_FragCoord.xy), last = textureSize(colortex7, 0) - 1;
    vec4 own = texelFetch(colortex7, at, 0);
    outShine = own;
    if (own.a == 0.0) return;
    int side = shineSide(shineDecode(texelFetch(colortex2, shinePixel(at, textureSize(depthtex0, 0)), 0).r));
    float slack = 0.02 + 0.002 * abs(own.a);
    vec4 sum = vec4(0.0);
    for (int i = 0; i < side * side; i++) {
        vec4 l = texelFetch(colortex7, clamp(at + ivec2(i % side, i / side) - (side / 2 - 1), ivec2(0), last), 0);
        if (abs(l.a - own.a) < slack) sum += vec4(l.rgb, 1.0);
    }
    outShine.rgb = sum.rgb / sum.a;
#endif
}
