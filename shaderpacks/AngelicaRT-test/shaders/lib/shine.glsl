// Metal, polished and wet blocks (RT_SHINE). Needs nothing else, works in every GLSL version
// gbuffers_textured_lit writes shineCode into colortex2.r: what the block is, how wet it is. deferred2 to deferred4 read it.
// Below 0.5 it is one of composite's mirrors

// Metal reflects in its own colour. Polished blocks and water are a clear coat over theirs
const float SHINE_BLOCK = 0.0;    // blocks of metal
const float SHINE_CASING = 1.0;   // machines, casings, sheet metal
const float SHINE_FRAME = 2.0;    // frames, cast iron
const float SHINE_POLISHED = 3.0; // tiles, gems, polished stone
const float SHINE_CONCRETE = 4.0; // concrete, smooth stone
const float SHINE_GROUND = 5.0;   // everything else, shines only when wet

// Metal: a texel that mirrors half of the light has this brightness, squared. Higher: darker metal
#define SHINE_PAINT 0.03

struct Shine {
    float kind;  // below 0 where nothing shines
    float wet;   // 0 to 1
    float rough;
    bool metal;
};

// Ids of block.properties to a code, 0 for the others. wet: rain on this spot, 0 to 1
float shineOf(float block, float wet) {
    float id = floor(block + 0.5) - 10009.0, kind = SHINE_GROUND;
    if (id == 0.0 || id == 5.0) kind = SHINE_BLOCK;
    else if (id >= 1.0 && id <= 4.0) kind = id;
    // leaves, plants and composite's mirrors stay as they are
    else if (wet <= 0.03 || id == -6.0 || id == -3.0 || id == -2.0 || id == -1.0) return 0.0;
    return (128.0 + 16.0 * kind + floor(clamp(wet, 0.0, 1.0) * 15.0 + 0.5)) / 255.0;
}

Shine shineDecode(float code) {
    float c = floor(code * 255.0 + 0.5) - 128.0;
    if (c < 0.0) return Shine(-1.0, 0.0, 1.0, false);
    float kind = floor(c / 16.0), wet = (c - 16.0 * kind) / 15.0;
    float rough = kind == SHINE_BLOCK ? 0.22 : kind == SHINE_CASING ? 0.28 : kind == SHINE_FRAME ? 0.42 : kind == SHINE_POLISHED ? 0.05 : kind == SHINE_CONCRETE ? 0.2 : 0.3;
#if defined RT_SHINE_SHARP && RT_SHINE_SHARP == 1
    // a rough lobe smears what is far off into a few big blobs
    rough = min(rough * 0.15, 0.04);
#endif
    // a damp spot still shows its grain, a puddle is nearly a mirror
    return Shine(kind, wet, mix(rough, min(rough, 0.06), wet), kind <= SHINE_FRAME);
}

// A number per corner, 0 to 1. Only whole numbers that a float holds exactly, or the cells on both sides of a corner disagree
vec4 puddleHash(vec4 x) {
    return mod((34.0 * x + 1.0) * x, 289.0);
}

float puddleNoise(vec2 p) {
    vec2 i = floor(p), f = p - i;
    f = f * f * (3.0 - 2.0 * f);
    vec4 r = puddleHash(puddleHash(mod(i.x + vec4(0.0, 1.0, 0.0, 1.0), 289.0)) + mod(i.y + vec4(0.0, 0.0, 1.0, 1.0), 289.0)) / 289.0;
    return mix(mix(r.x, r.y, f.x), mix(r.z, r.w, f.x), f.y);
}

// How wet a spot gets when it rains: only what faces up under the open sky, more in puddles. place: in the world. sky: its sky light
float rainOn(vec3 place, vec3 normal, float sky) {
    if (normal.y < 0.9 || sky < 0.9) return 0.0;
    float puddle = smoothstep(0.45, 0.62, 0.65 * puddleNoise(place.xz * 0.31) + 0.35 * puddleNoise(place.xz * 1.1));
    return smoothstep(0.9, 1.0, sky) * mix(0.35, 1.0, puddle);
}
