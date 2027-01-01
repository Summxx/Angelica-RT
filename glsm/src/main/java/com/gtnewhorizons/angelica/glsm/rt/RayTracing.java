package com.gtnewhorizons.angelica.glsm.rt;

import org.embeddedt.embeddium.impl.render.chunk.compile.ChunkBuildOutput;

public final class RayTracing {
    public static final String KEY = "angelica.vkrt";
    static {
        // Before anything below reads a property
        VkRtSettings.load();
    }
    private static final boolean REQUESTED = Boolean.getBoolean(KEY);
    public static final String DEBUG_KEY = KEY + ".debug", ENTITIES_KEY = KEY + ".entities", GLASS_KEY = KEY + ".glass";
    public static final String RANGE_KEY = KEY + ".lights.range", LIGHTS_MAX_KEY = KEY + ".lights.max",
        AREA_CELL_KEY = KEY + ".lights.area.cell", AREA_REACH_KEY = KEY + ".lights.area.colorreach",
        QUEUE_KEY = KEY + ".queue", AREA_BLOCKS_KEY = KEY + ".lights.area.reach", AREA_MOST_KEY = KEY + ".lights.area.reachmost",
        BOUNCE_RANGE_KEY = KEY + ".bounce.range", BOUNCE_SPEND_KEY = KEY + ".bounce.spend", BOUNCE_LAMPS_KEY = KEY + ".bounce.lamps",
        STORED_SPEND_KEY = KEY + ".stored.spend", STORED_AGAIN_KEY = KEY + ".stored.again",
        BUILDERS_KEY = KEY + ".decodeOnBuilders";
    // ANGELICA_RT_VERSION. Goes up when a buffer or uniform packs already read changes its layout or meaning
    public static final int FORMAT_VERSION = 1;
    public static final int TINTS_LIGHT = 1 << 16;
    public static final int PACK_NONE = 0, PACK_PLAIN = 1, PACK_TRACES = 2;
    public static final int PACK_LIGHTS = 4, PACK_GLASS = 8, PACK_ENTITIES = 16;
    public static final int PACK_AREA = 32;
    // The pack asked for glass, even if the player turned it off
    public static final int PACK_CUTOUT_ONCE = 64;
    public static final int PACK_BOUNCE = 128;
    public static final int PACK_STORED = 256;
    public static final int PACK_DYNAMIC = 512;
    public static final int PACK_LIGHT_SHIFT = 10, PACK_BLOCK_SHIFT = 15;

    private RayTracing() {}

    public static boolean requested() {
        return REQUESTED;
    }

    public static int allowed(int mode) {
        if ((mode & PACK_TRACES) == 0) return mode;
        if (!on(ENTITIES_KEY)) mode &= ~PACK_ENTITIES;
        if (!on(GLASS_KEY)) mode &= ~PACK_GLASS;
        return mode;
    }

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

    public static final int LIGHT_CELL = 16, LIGHT_GRID_XZ = 2 * Math.round(setting(RANGE_KEY, 192, 64, 256) / (float) LIGHT_CELL),
        LIGHT_GRID_Y = 16;
    public static final int AREA_CELL = 8, AREA_GRID_XZ = LIGHT_GRID_XZ * LIGHT_CELL / AREA_CELL, AREA_GRID_Y = LIGHT_GRID_Y * LIGHT_CELL / AREA_CELL;

    public static final int DYNAMIC_LIGHTS = 64;

    public interface BlockLight {
        int pack();

        int at(int x, int y, int z);

        Object takeGeometry(ChunkBuildOutput output);

        int[] emitters(ChunkBuildOutput output);

        int[] emitterIds(ChunkBuildOutput output);

        // out: uv bounds (4), mean emission, linear colour (3), 1 when the level lit it
        boolean emission(float u0, float v0, float u1, float v1, int level, float[] out);

        // 0xRR | GG << 8 | BB << 16, gamma coded. Top byte: how much of the sprite is there
        default int look(float u, float v) {
            return 0xFF9A9A9A;
        }

        default AtlasHoles holes() {
            return null;
        }

        int listedLevel(int id);

        boolean refreshLightColors();

        void startLightColors();

        // level | share << 4 | rgb << 8, share 0 keeps the game's tint
        int lightColor(int key);

        boolean lightColorsPending();

        int dynamicLights(double[] at, int[] looks);
    }
}
