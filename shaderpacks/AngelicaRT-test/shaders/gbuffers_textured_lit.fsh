#version 120

#include "/lib/settings.glsl"
#include "/lib/shine.glsl"
#include "/lib/sides.glsl"

uniform sampler2D texture;
uniform sampler2D lightmap;
uniform vec4 entityColor;
uniform int fogMode;
uniform int renderStage;
uniform int isEyeInWater;
uniform float wetness;
uniform int biome_precipitation;

varying vec2 texcoord;
varying vec2 lmcoord;
varying vec4 tint;
varying float fogDistance;
varying float glow;
varying float block;
varying vec3 normal;
varying vec3 place;

/* DRAWBUFFERS:012 */
void main() {
    vec4 albedo = texture2D(texture, texcoord) * tint;
    albedo.rgb = mix(albedo.rgb, entityColor.rgb, entityColor.a);
    float fog = fogMode == 9729 ? (gl_Fog.end - fogDistance) * gl_Fog.scale
        : exp(-(fogMode == 2049 ? gl_Fog.density * fogDistance : 1.0) * gl_Fog.density * fogDistance);
    fog = clamp(fog, 0.0, 1.0);
    vec2 levels = lmcoord;
    // what the deferred pass lights: colour and the game's block light
    vec4 later = vec4(0.0);
#ifdef LIT_LATER
    // not the lamps themselves, nor what is drawn after that pass, nor the hand: it isn't where its depth says, the game lights it
    if (glow < 0.5 && renderStage < MC_RENDER_STAGE_TERRAIN_TRANSLUCENT && renderStage != MC_RENDER_STAGE_HAND_SOLID) {
        levels.x = 0.5 / 16.0;
        later = vec4(albedo.rgb * fog, (lmcoord.x * 16.0 - 0.5) / 15.0);
    }
#endif
    vec3 light = texture2D(lightmap, levels).rgb;
#ifdef LIT_LATER
    if (glow < 0.5 && renderStage >= MC_RENDER_STAGE_TERRAIN_SOLID && renderStage <= MC_RENDER_STAGE_TERRAIN_CUTOUT) light *= sideLight(normal);
#endif
    gl_FragData[0] = vec4(mix(gl_Fog.color.rgb, albedo.rgb * light, fog), albedo.a);
    gl_FragData[1] = later;
    // for the passes: how much it reflects seen from the front, its sky light and its normal
    float mirror = 0.0;
    float shine = 0.0;
    vec2 coded = vec2(0.0);
#ifdef LIT_LATER
    if (renderStage >= MC_RENDER_STAGE_TERRAIN_SOLID && renderStage <= MC_RENDER_STAGE_TERRAIN_CUTOUT || renderStage == MC_RENDER_STAGE_TERRAIN_TRANSLUCENT) {
        // octahedral, 128 is 0 so that block faces come back exact
        vec3 n = normal / (abs(normal.x) + abs(normal.y) + abs(normal.z));
        if (n.y < 0.0) n.xz = (1.0 - abs(n.zx)) * vec2(n.x < 0.0 ? -1.0 : 1.0, n.z < 0.0 ? -1.0 : 1.0);
        coded = (n.xz * 127.0 + 128.0) / 255.0;
#if RT_REFLECTIONS > 0
        if (abs(block - 10007.0) < 0.5 && isEyeInWater == 0) mirror = 0.05;
#endif
#if RT_REFLECTIONS == 2
        if (abs(block - 10008.0) < 0.5 || abs(block - 10009.0) < 0.5) mirror = 0.3;
#endif
#ifdef TRACED_SHINE
        // not water and glass, those are drawn after the passes for it
        if (renderStage < MC_RENDER_STAGE_TERRAIN_TRANSLUCENT && glow < 0.5 && isEyeInWater == 0) {
            float wet = 0.0;
#if RT_WET == 1
            if (biome_precipitation == 1) wet = wetness * rainOn(place, normal, clamp((lmcoord.y * 16.0 - 0.5) / 15.0, 0.0, 1.0));
#endif
            float code = shineOf(block, wet);
            if (code > 0.0 && fog > 0.0) shine = code;
        }
#endif
    }
#endif
#ifdef STORED_LAMPS
    // the model of a block: lib/spots.glsl may know its light
    if (renderStage == MC_RENDER_STAGE_BLOCK_ENTITIES) coded = vec2(0.0, 1.0);
#endif
    gl_FragData[2] = vec4(shine > 0.0 ? shine : mirror * fog, clamp((lmcoord.y * 16.0 - 0.5) / 15.0, 0.0, 1.0), coded);
}
