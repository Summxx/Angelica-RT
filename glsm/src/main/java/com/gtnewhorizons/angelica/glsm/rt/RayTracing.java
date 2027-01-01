package com.gtnewhorizons.angelica.glsm.rt;

import org.embeddedt.embeddium.impl.render.chunk.compile.ChunkBuildOutput;

public final class RayTracing {
    public static final String KEY = "angelica.vkrt";
    static {
        // Before anything below reads a property
        VkRtSettings.load();
    }
    private static final boolean REQUESTED = Boolean.getBoolean(KEY);
    public static final String DEBUG_KEY = KEY + ".debug", GLASS_KEY = KEY + ".glass";
    public static final String QUEUE_KEY = KEY + ".queue", BUILDERS_KEY = KEY + ".decodeOnBuilders";
    // ANGELICA_RT_VERSION. Goes up when a buffer or uniform packs already read changes its layout or meaning
    public static final int FORMAT_VERSION = 1;
    public static final int TINTS_LIGHT = 1 << 16;
    public static final int PACK_NONE = 0, PACK_PLAIN = 1, PACK_TRACES = 2;
    public static final int PACK_GLASS = 8;
    // The pack asked for glass, even if the player turned it off
    public static final int PACK_CUTOUT_ONCE = 64;
    public static final int PACK_LIGHT_SHIFT = 10, PACK_BLOCK_SHIFT = 15;

    private RayTracing() {}

    public static boolean requested() {
        return REQUESTED;
    }

    public static int allowed(int mode) {
        if ((mode & PACK_TRACES) == 0) return mode;
        if (!on(GLASS_KEY)) mode &= ~PACK_GLASS;
        return mode;
    }

    public static boolean on(String key) {
        final String text = System.getProperty(key);
        return text == null || !(text.equalsIgnoreCase("off") || text.equalsIgnoreCase("false") || text.trim().equals("0"));
    }

    public interface BlockLight {
        int pack();

        int at(int x, int y, int z);

        Object takeGeometry(ChunkBuildOutput output);
    }
}
