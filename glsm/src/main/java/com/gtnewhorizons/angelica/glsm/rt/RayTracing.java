package com.gtnewhorizons.angelica.glsm.rt;

import org.embeddedt.embeddium.impl.render.chunk.compile.ChunkBuildOutput;

/** Shared by the game and the ray tracing engine. Loads without LWJGL3. */
public final class RayTracing {
    public static final String KEY = "angelica.vkrt";
    static {
        // JVM arguments win over the saved settings
        VkRtSettings.load();
    }
    private static final boolean REQUESTED = Boolean.getBoolean(KEY);
    public static final String DEBUG_KEY = KEY + ".debug", ENTITIES_KEY = KEY + ".entities", GLASS_KEY = KEY + ".glass";
    public static final String RANGE_KEY = KEY + ".lights.range", LIGHTS_MAX_KEY = KEY + ".lights.max",
        AREA_CELL_KEY = KEY + ".lights.area.cell", AREA_REACH_KEY = KEY + ".lights.area.colorreach", LIGHTS_PLACED_KEY = KEY + ".lights.placed",
        QUEUE_KEY = KEY + ".queue", AREA_BLOCKS_KEY = KEY + ".lights.area.reach", AREA_MOST_KEY = KEY + ".lights.area.reachmost",
        BOUNCE_RANGE_KEY = KEY + ".bounce.range", BOUNCE_SPEND_KEY = KEY + ".bounce.spend", BOUNCE_LAMPS_KEY = KEY + ".bounce.lamps",
        STORED_SPEND_KEY = KEY + ".stored.spend", STORED_AGAIN_KEY = KEY + ".stored.again",
        USED_BUFFERS_KEY = KEY + ".usedBuffers", BUILDERS_KEY = KEY + ".decodeOnBuilders";
    // ANGELICA_RT_VERSION. Goes up when a buffer or uniform packs already read changes its layout or meaning
    public static final int FORMAT_VERSION = 1;
    // BlockLight.at: the block tints light (tinted glass, ice)
    public static final int TINTS_LIGHT = 1 << 16;
    // What draws the world: game, plain pack, ray traced pack
    public static final int PACK_NONE = 0, PACK_PLAIN = 1, PACK_TRACES = 2;
    // What the pack asks for
    public static final int PACK_LIGHTS = 4, PACK_GLASS = 8, PACK_ENTITIES = 16;
    public static final int PACK_AREA = 32;
    // The pack asked for glass, even if the player turned it off: cutout faces are hit once
    public static final int PACK_CUTOUT_ONCE = 64;
    // Light that comes back from walls, needs the area lights
    public static final int PACK_BOUNCE = 128;
    // Light of the area lights stored on the surfaces, needs the area lights
    public static final int PACK_STORED = 256;
    // Lights that move
    public static final int PACK_DYNAMIC = 512;
    // Light and block id bits in the pulled vertex header
    public static final int PACK_LIGHT_SHIFT = 10, PACK_BLOCK_SHIFT = 15;

    private RayTracing() {}

    public static boolean requested() {
        return REQUESTED;
    }

    // What the pack asks for, minus what the player turned off
    public static int allowed(int mode) {
        if ((mode & PACK_TRACES) == 0) return mode;
        if (!on(ENTITIES_KEY)) mode &= ~PACK_ENTITIES;
        if (!on(GLASS_KEY)) mode &= ~PACK_GLASS;
        return mode;
    }

    // On unless told otherwise
    public static boolean on(String key) {
        final String text = System.getProperty(key);
        return text == null || !(text.equalsIgnoreCase("off") || text.equalsIgnoreCase("false") || text.trim().equals("0"));
    }

    public static int setting(String key, int def, int min, int max) {
        final String text = System.getProperty(key);
        if (text == null) return def;
        try {
            return Math.max(min, Math.min(max, Integer.parseInt(text.trim())));
        } catch (NumberFormatException e) {
            return def;
        }
    }

    // Blocks around the camera the light grids cover, read at launch
    public static final int LIGHT_CELL = 16, LIGHT_GRID_XZ = 2 * Math.round(setting(RANGE_KEY, 192, 64, 256) / (float) LIGHT_CELL),
        LIGHT_GRID_Y = 16;
    public static final int AREA_CELL = 8, AREA_GRID_XZ = LIGHT_GRID_XZ * LIGHT_CELL / AREA_CELL, AREA_GRID_Y = LIGHT_GRID_Y * LIGHT_CELL / AREA_CELL;

    // Moving lights a frame can have
    public static final int DYNAMIC_LIGHTS = 64;

    /** What the engine reads from the game. Client thread unless noted. */
    public interface BlockLight {
        int pack();

        // Bits 0-3: light given off, plus TINTS_LIGHT.
        int at(int x, int y, int z);

        // What prepareSection made of it, once
        Object takeGeometry(ChunkBuildOutput output);

        int[] emitters(ChunkBuildOutput output);

        // Same order as emitters, 0xFFFF without an id; null when there are none
        int[] emitterIds(ChunkBuildOutput output);

        // Glow of a quad. out: 0-3 uv bounds, 4 mean emission, 5-7 linear colour, 8 set when level lit it
        boolean emission(float u0, float v0, float u1, float v1, int level, float[] out);

        // Mean colour of the sprite at that place of the atlas, 0xRR | GG << 8 | BB << 16, gamma coded. Top byte: how much of it is there
        default int look(float u, float v) {
            return 0xFF9A9A9A;
        }

        // Which texels of the block atlas are cut out, null while nothing is known
        default AtlasHoles holes() {
            return null;
        }

        // From angelica.rt.lights.ids, 0 when not listed
        int listedLevel(int id);

        // Once a frame, true when the light grid is out of date
        boolean refreshLightColors();

        void startLightColors();

        // level | share << 4 | rgb << 8. share: how much of the light takes the colour, 0 = the game's tint
        int lightColor(int key);

        boolean lightColorsPending();

        // Fills world positions (x y z) and looks like lightColor, returns how many
        int dynamicLights(double[] at, int[] looks);
    }
}
