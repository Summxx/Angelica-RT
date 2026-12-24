// Light of the lamps, linear. Include rt.glsl, lights.glsl and surface.glsl first
// lampCell: the list for a TLAS space position, -1 where there is none. lamps: what they give a surface there

// The pictures and the game's light are gamma coded. Light adds up only when it is linear
vec3 linear(vec3 c) {
    return pow(max(c, vec3(0.0)), vec3(2.2));
}

// Adds light to a finished colour. It fills what is left up to white, so many lamps don't burn out and keep their hue
vec3 addLight(vec3 color, vec3 light) {
    color = linear(color);
    float room = max(1.0 - max(color.r, max(color.g, color.b)), 0.0);
    float most = max(light.r, max(light.g, light.b));
    if (most > 0.0) color += light * (room * (1.0 - exp(-most / max(room, 1e-3))) / most);
    return pow(color, vec3(1.0 / 2.2));
}

#ifdef TRACED_LAMPS
#if RT_LAMPS == 1
int lampCell(vec3 p) {
    return (angelica_rtLightCells.x | angelica_rtLightCells.y) == 0 ? -1 : rtCell(p, angelica_rtLightGrid, angelica_rtLightGridSize);
}

vec3 lamps(vec3 p, vec3 normal, int cell, float pixel) {
    vec3 light = vec3(0.0);
    uvec2 list = rtLightCell(cell);
    for (uint i = list.x; i < list.x + list.y; i++) {
        RtLight l = rtLight(i);
        vec3 dir = l.centre - p;
        float dist = length(dir);
        dir /= dist;
        float level = (l.level - max(dist - l.radius, 0.0)) / 15.0;
        float weight = l.power * pow(brightness(level), 2.2) * max(dot(normal, dir), 0.0);
        if (weight <= 0.0) continue;
        // stop at the faces of the lamp's block
        vec3 a = abs(dir);
        light += l.color * weight * visible(p, dir, dist - l.radius / max(max(a.x, a.y), a.z) - 0.01, pixel);
    }
    return light;
}
#else
int lampCell(vec3 p) {
    return (angelica_rtAreaCells.x | angelica_rtAreaCells.y) == 0 ? -1 : rtCell(p, angelica_rtAreaGrid, angelica_rtAreaGridSize);
}

// What a glowing block face gives at level 15, one block in front of it
const float LAMP_POWER = 0.5 * float(RT_AREA_POWER);

// Taken off every lamp, so the ones too weak to see need no ray and nothing jumps where they end
const float LAMP_MIN = float(RT_LAMP_MIN) / 2000.0;

#if RT_LAMP_SOFT == 1
uint lampHash(uint x) {
    x = x * 747796405u + 2891336453u;
    x = ((x >> ((x >> 28u) + 4u)) ^ x) * 277803737u;
    return (x >> 22u) ^ x;
}
#endif

// One of the listed faces. at: the point of it to aim at, -1 to 1 along its half edges
vec3 lampFace(RtArea l, vec2 at, vec3 p, vec3 normal, float pixel) {
    vec3 dir = l.centre + at.x * l.u + at.y * l.v - p;
    float dist = length(dir);
    dir /= dist;
    float facing = -dot(normalize(cross(l.u, l.v)), dir);
    if (l.twoSided) facing = abs(facing);
    // inverse square, down to nothing at the end of its reach: the lists have it no further
    float end = dist / l.reach;
    end = max(1.0 - end * end * end * end, 0.0);
    float weight = LAMP_POWER * l.power * max(facing, 0.0) * max(dot(normal, dir), 0.0) * end * end / (dist * dist + 0.05) - LAMP_MIN;
    return weight > 0.0 ? l.color * weight * visible(p, dir, dist - 0.02, pixel) : vec3(0.0);
}

// The faces a full cell folded together, seen as RT_FOLD_RAYS lamps spread over their box
vec3 lampFold(RtAggregate g, vec3 p, vec3 normal, float pixel) {
    vec3 light = vec3(0.0);
    vec3 extent = (g.boxMax - g.boxMin) * 0.5;
    float one = length(g.normal);
    float power = LAMP_POWER * g.power / float(RT_FOLD_RAYS);
    for (int i = 0; i < RT_FOLD_RAYS; i++) {
#if RT_FOLD_RAYS == 4
        vec3 at = g.centre + extent * vec3((i & 1) == 0 ? 0.5 : -0.5, (i & 2) == 0 ? 0.5 : -0.5, i == 0 || i == 3 ? 0.5 : -0.5);
#elif RT_FOLD_RAYS == 2
        vec3 at = g.centre + extent * (i == 0 ? 0.5 : -0.5);
#else
        vec3 at = g.centre;
#endif
        vec3 dir = clamp(at, g.boxMin, g.boxMax) - p;
        float dist = length(dir);
        dir /= dist;
        // the part that faces one way, and the rest: a shape shows a quarter of its surface to any side
        float facing = max(-dot(g.normal, dir), 0.0) + 0.25 * max(1.0 - one, 0.0);
        float weight = power * facing * max(dot(normal, dir), 0.0) / (dist * dist + dot(extent, extent) / float(RT_FOLD_RAYS) + 0.25);
        if (weight <= 0.0) continue;
        // stop where the ray enters the box, the lamps are inside
        vec3 near = min((g.boxMin - p) / dir, (g.boxMax - p) / dir);
        light += g.color * weight * visible(p, dir, min(max(max(near.x, near.y), near.z), dist) - 0.02, pixel);
    }
    return light;
}

vec3 lamps(vec3 p, vec3 normal, int cell, float pixel) {
    vec3 light = vec3(0.0);
    uvec4 list = rtAreaCell(cell);
#if RT_LAMP_SOFT == 1
    uint seed = lampHash(uint(gl_FragCoord.x) + 8192u * uint(gl_FragCoord.y) + lampHash(uint(frameCounter)));
#endif
    for (uint i = list.x; i < list.x + list.y; i++) {
        vec2 at = vec2(0.0);
#if RT_LAMP_SOFT == 1
        seed = lampHash(seed);
        at = vec2(seed & 0xFFFFu, seed >> 16) / 32767.5 - 1.0;
#endif
        light += lampFace(rtArea(i), at, p, normal, pixel);
    }
    for (uint i = list.z; i < list.z + list.w; i++) light += lampFold(rtAggregate(i), p, normal, pixel);
    return light;
}
#endif
#endif
