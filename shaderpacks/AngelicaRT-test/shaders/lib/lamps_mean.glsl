// Adding up light, and the mean that makes the shadows of lamps soft. Needs nothing else

// Pixels that share out the points of a lamp, and the weaker lamps: this many squared
#define LAMP_SIDE 8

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

// Says which plane a surface lies on: the same number for the pixels of one flat face, never 0. pos: from the camera
float lampPlane(vec3 pos, vec3 normal) {
    return max(-dot(normal, pos), 0.0) + dot(normal, vec3(3.0, 5.0, 7.0)) + 10.0;
}

// Mean light of LAMP_SIDE x LAMP_SIDE pixels, the ones on the same plane. light: rgb and lampPlane. own: this pixel's
vec3 lampMean(sampler2D light, ivec2 pixel, vec4 own) {
    ivec2 last = textureSize(light, 0) - 1;
    float slack = 0.02 + 0.002 * own.a;
    vec4 sum = vec4(own.rgb, 1.0);
    for (int i = 0; i < LAMP_SIDE * LAMP_SIDE; i++) {
        ivec2 at = ivec2(i % LAMP_SIDE, i / LAMP_SIDE) - (LAMP_SIDE / 2 - 1);
        if (at == ivec2(0)) continue;
        vec4 l = texelFetch(light, clamp(pixel + at, ivec2(0), last), 0);
        if (abs(l.a - own.a) < slack) sum += vec4(l.rgb, 1.0);
    }
    return sum.rgb / sum.a;
}
