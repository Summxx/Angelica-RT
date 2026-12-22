package com.gtnewhorizons.angelica.rendering.celeritas;

import net.minecraft.block.Block;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.IReloadableResourceManager;
import net.minecraft.util.IIcon;
import net.minecraft.util.ResourceLocation;
import net.minecraft.world.IBlockAccess;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/** Colour of light sources, from the bright texels of their sprites. -Dangelica.vkrt.lights.colors overrides it. */
public final class RtLightColors {
    private static final Logger LOG = LogManager.getLogger("Angelica-VKRT");
    private static final String OVERRIDES = "angelica.vkrt.lights.colors";
    // where the bright texels are the wrong colour
    private static final String DEFAULT_OVERRIDES = "minecraft:redstone_torch=ff2a14,ProjRed|Illumination:projectred.illumination.lamp:12=ff9654";
    private static final int MAX_KEYS = 0xFFFF;
    private static final float[] LINEAR = new float[256];

    static {
        for (int i = 0; i < 256; i++) {
            final float c = i / 255f;
            LINEAR[i] = c <= 0.04045f ? c / 12.92f : (float) Math.pow((c + 0.055f) / 1.055f, 2.4f);
        }
    }

    // What the chunk builder saw. glow: microblock lit only by its textures
    private record Look(Block block, int meta, int tint, IIcon down, IIcon up, IIcon north, IIcon south, IIcon west, IIcon east, boolean glow) {
        IIcon side(int side) {
            return switch (side) {
                case 0 -> down;
                case 1 -> up;
                case 2 -> north;
                case 3 -> south;
                case 4 -> west;
                default -> east;
            };
        }
    }

    private static final ConcurrentHashMap<Look, Integer> keys = new ConcurrentHashMap<>();
    private static final ArrayList<Look> looks = new ArrayList<>();

    private static int[] words = new int[256];
    private static final int UNKNOWN = -1;
    private static final IdentityHashMap<IIcon, float[]> sprites = new IdentityHashMap<>();
    // left for a later build
    private static final int LATER = Integer.MIN_VALUE;
    private static final float[] UNREADABLE = new float[0];
    // colour by meta, 16 for any meta, NONE to use the textures
    private static Map<Block, int[]> overrides;
    private static final int NONE = Integer.MIN_VALUE;
    private static String overridesText;
    // time a build may spend reading sprites, the rest waits
    private static final long BUDGET_NANOS = 2_000_000L;
    private static long spent;
    private static boolean pending;
    private static boolean listening;
    private static volatile boolean keysFull;
    private static boolean keysFullLogged;

    static {
        Arrays.fill(words, UNKNOWN);
        looks.add(null); // key 0: no colour
    }

    private RtLightColors() {}

    // 0 when unknown. Chunk builder thread, deferred blocks are read without the world
    static int key(Block block, IBlockAccess region, int x, int y, int z, boolean deferred) {
        try {
            final int meta = region.getBlockMetadata(x, y, z);
            final IIcon[] icons = new IIcon[6];
            final int tint;
            if (deferred) {
                for (int side = 0; side < 6; side++) icons[side] = block.getIcon(side, meta);
                tint = block.getRenderColor(meta);
            } else {
                for (int side = 0; side < 6; side++) icons[side] = block.getIcon(region, x, y, z, side);
                tint = block.colorMultiplier(region, x, y, z);
            }
            return intern(new Look(block, meta, tint & 0xFFFFFF, icons[0], icons[1], icons[2], icons[3], icons[4], icons[5], false));
        } catch (Throwable t) {
            return 0;
        }
    }

    // Icons and colour of the block it is cut from. Chunk builder thread
    static int keyOf(Block block, int meta, boolean glow) {
        try {
            final IIcon[] icons = new IIcon[6];
            for (int side = 0; side < 6; side++) icons[side] = block.getIcon(side, meta);
            return intern(new Look(block, meta, block.getRenderColor(meta) & 0xFFFFFF, icons[0], icons[1], icons[2], icons[3], icons[4], icons[5], glow));
        } catch (Throwable t) {
            return 0;
        }
    }

    private static int intern(Look look) {
        final Integer known = keys.get(look);
        if (known != null) return known;
        synchronized (looks) {
            final Integer again = keys.get(look);
            if (again != null) return again;
            if (looks.size() > MAX_KEYS) {
                keysFull = true;
                return 0;
            }
            looks.add(look);
            keys.put(look, looks.size() - 1);
            return looks.size() - 1;
        }
    }

    // See RayTracing.BlockLight.lightColor
    static int word(int key) {
        if (key <= 0) return 0;
        if (overrides == null) refreshOverrides();
        if (key >= words.length) {
            final int old = words.length;
            words = Arrays.copyOf(words, Math.max(key + 1, old * 2));
            Arrays.fill(words, old, words.length, UNKNOWN);
        }
        if (words[key] == UNKNOWN) {
            if (spent >= BUDGET_NANOS) {
                pending = true;
                return 0;
            }
            final long start = System.nanoTime();
            final Look look;
            synchronized (looks) {
                look = key < looks.size() ? looks.get(key) : null;
            }
            final int word = look == null ? 0 : resolve(look);
            spent += System.nanoTime() - start;
            if (word == LATER) {
                pending = true;
                return 0;
            }
            words[key] = word;
        }
        return words[key];
    }

    // True when the overrides changed
    static boolean refresh() {
        if (!listening && Minecraft.getMinecraft().getResourceManager() instanceof IReloadableResourceManager manager) {
            // called once right away, skip that one
            manager.registerReloadListener(m -> {
                if (listening) forget();
            });
            listening = true;
        }
        if (keysFull && !keysFullLogged) {
            keysFullLogged = true;
            LOG.warn("lights: more than {} looks of light sources, the new ones keep the game's tint", MAX_KEYS);
        }
        return refreshOverrides();
    }

    static void startBuild() {
        spent = 0;
        pending = false;
    }

    static boolean pending() {
        return pending;
    }

    // Old keys keep their colour until their sections are gone
    private static void forget() {
        synchronized (looks) {
            keys.clear();
            for (int i = 0; i < looks.size(); i++) looks.set(i, null);
        }
        sprites.clear();
    }

    private static boolean refreshOverrides() {
        final String text = System.getProperty(OVERRIDES);
        if (overrides != null && Objects.equals(text, overridesText)) return false;
        overridesText = text;
        overrides = parse(DEFAULT_OVERRIDES + (text == null ? "" : "," + text));
        Arrays.fill(words, UNKNOWN);
        return true;
    }

    private static int resolve(Look look) {
        if (look.glow) {
            // its textures glow, the area lights take care of it
            return 0;
        }
        int word = fixed(look.block, look.meta);
        if (word == NONE) {
            word = 0;
            try {
                word = measure(look);
            } catch (Throwable t) {
                LOG.warn("lights: colour of {} left to the game's tint: {}", name(look.block), t.toString());
            }
        }
        return word;
    }

    private static int fixed(Block block, int meta) {
        final int[] set = overrides.get(block);
        if (set == null) return NONE;
        final int word = set[meta & 15];
        return word != NONE ? word : set[16];
    }

    private static int measure(Look look) {
        // by brightness: a lit furnace counts by its front
        float r = 0f, g = 0f, b = 0f, mass = 0f;
        for (int side = 0; side < 6; side++) {
            final float[] c = sprite(look.side(side));
            if (c == UNREADABLE) continue;
            r += c[0] * c[3];
            g += c[1] * c[3];
            b += c[2] * c[3];
            mass += c[3];
        }
        if (mass > 0f) {
            r /= mass;
            g /= mass;
            b /= mass;
        } else {
            // no texels to read, use the multiplier
            r = g = b = 1f;
        }
        r *= LINEAR[(look.tint >> 16) & 255];
        g *= LINEAR[(look.tint >> 8) & 255];
        b *= LINEAR[look.tint & 255];
        return colour(r, g, b);
    }

    // The share grows with the distance to a white or torch-like colour
    private static int colour(float r, float g, float b) {
        float er = (float) Math.pow(Math.max(r, 0f), 1 / 2.2), eg = (float) Math.pow(Math.max(g, 0f), 1 / 2.2), eb = (float) Math.pow(Math.max(b, 0f), 1 / 2.2);
        final float top = Math.max(er, Math.max(eg, eb));
        if (top <= 1e-4f) return 0;
        er /= top;
        eg /= top;
        eb /= top;
        float distance = Float.MAX_VALUE;
        for (int i = 0; i <= 20; i++) {
            final float t = i / 20f;
            distance = Math.min(distance, Math.max(Math.abs(er - 1f), Math.max(Math.abs(eg - (1f - 0.2f * t)), Math.abs(eb - (1f - 0.5f * t)))));
        }
        final float x = Math.max(0f, Math.min(1f, (distance - 0.06f) / 0.16f));
        final int share = Math.round(x * x * (3f - 2f * x) * 15f);
        return share == 0 ? 0 : pack(share, er, eg, eb);
    }

    private static int pack(int share, float r, float g, float b) {
        return share << 4 | Math.round(r * 255f) << 8 | Math.round(g * 255f) << 16 | Math.round(b * 255f) << 24;
    }

    // Bright texels only (weight: brightest channel to the 8th), and their mean weight
    private static float[] sprite(IIcon icon) {
        if (icon == null) return UNREADABLE;
        float[] c = sprites.get(icon);
        if (c != null) return c;
        c = UNREADABLE;
        final int[] argb = icon instanceof TextureAtlasSprite sprite ? pixels(sprite) : null;
        if (argb != null) {
            double r = 0, g = 0, b = 0, sum = 0;
            int n = 0;
            for (final int p : argb) {
                if (p >>> 24 < 128) continue;
                n++;
                final float lr = LINEAR[(p >> 16) & 255], lg = LINEAR[(p >> 8) & 255], lb = LINEAR[p & 255];
                double w = Math.max(lr, Math.max(lg, lb));
                w *= w;
                w *= w;
                w *= w;
                r += w * lr;
                g += w * lg;
                b += w * lb;
                sum += w;
            }
            if (n > 0 && sum > 0) c = new float[] { (float) (r / sum), (float) (g / sum), (float) (b / sum), (float) (sum / n) };
        }
        sprites.put(icon, c);
        return c;
    }

    // Animated sprites keep their pixels, the others are read from the resource packs
    static int[] pixels(TextureAtlasSprite sprite) {
        if (sprite.getFrameCount() > 0) {
            final int[][] frame = sprite.getFrameTextureData(0);
            if (frame != null && frame.length > 0 && frame[0] != null) return frame[0];
        }
        final ResourceLocation name = new ResourceLocation(sprite.getIconName());
        final ResourceLocation file = new ResourceLocation(name.getResourceDomain(), "textures/blocks/" + name.getResourcePath() + ".png");
        try (InputStream in = Minecraft.getMinecraft().getResourceManager().getResource(file).getInputStream()) {
            final BufferedImage image = ImageIO.read(in);
            if (image == null) return null;
            return image.getRGB(0, 0, image.getWidth(), image.getHeight(), null, 0, image.getWidth());
        } catch (Exception e) {
            return null;
        }
    }

    // block[:meta]=rrggbb|white, separated by commas
    private static Map<Block, int[]> parse(String text) {
        final Map<Block, int[]> map = new HashMap<>();
        for (final String entry : text.split(",")) {
            final int eq = entry.lastIndexOf('=');
            if (eq <= 0) continue;
            String id = entry.substring(0, eq).trim();
            final String value = entry.substring(eq + 1).trim().toLowerCase(Locale.ROOT);
            int meta = -1;
            final int colon = id.lastIndexOf(':');
            if (colon > 0 && id.indexOf(':') != colon) {
                try {
                    meta = Integer.parseInt(id.substring(colon + 1));
                    id = id.substring(0, colon);
                } catch (NumberFormatException ignored) {
                    // two colons, no meta
                }
            }
            final Object block = Block.blockRegistry.getObject(id);
            if (!(block instanceof Block found) || !Block.blockRegistry.containsKey(id)) {
                LOG.warn("lights: no block {} for a colour", id);
                continue;
            }
            int word = 0;
            if (!value.equals("white")) {
                try {
                    final int rgb = Integer.parseInt(value, 16);
                    word = colourFull((rgb >> 16) & 255, (rgb >> 8) & 255, rgb & 255);
                } catch (NumberFormatException e) {
                    LOG.warn("lights: bad colour {} for {}", value, id);
                    continue;
                }
            }
            final int[] set = map.computeIfAbsent(found, b -> {
                final int[] fresh = new int[17];
                Arrays.fill(fresh, NONE);
                return fresh;
            });
            set[meta < 0 ? 16 : meta & 15] = word;
        }
        return map;
    }

    private static int colourFull(int r, int g, int b) {
        final int top = Math.max(r, Math.max(g, b));
        if (top == 0) return 0;
        return pack(15, r / (float) top, g / (float) top, b / (float) top);
    }

    private static String name(Block block) {
        final Object name = Block.blockRegistry.getNameForObject(block);
        return name == null ? block.getClass().getName() : name.toString();
    }
}
