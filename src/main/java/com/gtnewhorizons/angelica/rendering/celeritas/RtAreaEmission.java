package com.gtnewhorizons.angelica.rendering.celeritas;

import com.gtnewhorizons.angelica.glsm.rt.AtlasHoles;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.coderbot.iris.texture.pbr.PBRSpriteHolder;
import net.coderbot.iris.texture.pbr.PBRTextureManager;
import net.coderbot.iris.texture.pbr.TextureAtlasSpriteExtension;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.renderer.texture.TextureMap;

import java.util.Collection;

/** What a quad's texture gives off: texels with LabPBR emission (specular alpha 1-254) and their colour. */
final class RtAreaEmission {
    // below this alpha the texel is cut out
    private static final int OPAQUE_ALPHA = 128;
    private static final float[] LINEAR = new float[256];

    static {
        for (int i = 0; i < 256; i++) {
            final float c = i / 255f;
            LINEAR[i] = c <= 0.04045f ? c / 12.92f : (float) Math.pow((c + 0.055f) / 1.055f, 2.4f);
        }
    }

    private static final class Sprite {
        final TextureAtlasSprite sprite;
        final float minU, minV, maxU, maxV;
        // read on first use: emission and albedo per texel
        boolean read;
        int mapWidth, mapHeight;
        byte[] emission;
        int albedoWidth, albedoHeight;
        int[] albedo;
        // mean colour, 0 until asked for
        int look;
        // by rectangle and level
        final Long2ObjectOpenHashMap<float[]> known = new Long2ObjectOpenHashMap<>();

        Sprite(TextureAtlasSprite sprite) {
            this.sprite = sprite;
            minU = sprite.getMinU();
            minV = sprite.getMinV();
            maxU = sprite.getMaxU();
            maxV = sprite.getMaxV();
        }
    }

    private static int atlas;
    private static int changes = Integer.MIN_VALUE;
    private static int gridX, gridY;
    private static int[] cellStart, cellSprites;
    private static Sprite[] sprites;
    private static final float[] NONE = new float[0];
    private static volatile AtlasHoles holes;

    private RtAreaEmission() {}

    // Chunk builder threads and the client thread
    static synchronized boolean emission(float u0, float v0, float u1, float v1, int level, float[] out) {
        refresh();
        if (sprites == null) return false;
        final float cu = (u0 + u1) * 0.5f, cv = (v0 + v1) * 0.5f;
        final Sprite s = spriteAt(cu, cv);
        if (s == null) return false;
        if (!s.read) read(s);
        if (s.emission == null && level <= 0) return false;
        final float width = s.maxU - s.minU, height = s.maxV - s.minV;
        if (width <= 0f || height <= 0f) return false;
        final int w = s.emission != null ? s.mapWidth : s.albedoWidth, h = s.emission != null ? s.mapHeight : s.albedoHeight;
        if (w <= 0 || h <= 0) return false;
        final int x0 = clamp((int) Math.floor((u0 - s.minU) / width * w + 1e-3f), w), x1 = clamp((int) Math.ceil((u1 - s.minU) / width * w - 1e-3f) - 1, w);
        final int y0 = clamp((int) Math.floor((v0 - s.minV) / height * h + 1e-3f), h), y1 = clamp((int) Math.ceil((v1 - s.minV) / height * h - 1e-3f) - 1, h);
        if (x1 < x0 || y1 < y0) return false;
        final long key = (long) x0 | (long) x1 << 12 | (long) y0 << 24 | (long) y1 << 36 | (long) Math.min(Math.max(level, 0), 15) << 48;
        float[] found = s.known.get(key);
        if (found == null) {
            found = measure(s, x0, x1, y0, y1, level, w, h);
            s.known.put(key, found);
        }
        if (found.length == 0) return false;
        // back to atlas uv
        out[0] = s.minU + found[0] / w * width;
        out[1] = s.minV + found[1] / h * height;
        out[2] = s.minU + found[2] / w * width;
        out[3] = s.minV + found[3] / h * height;
        System.arraycopy(found, 4, out, 4, 5);
        return true;
    }

    // See RayTracing.BlockLight.look
    static synchronized int look(float u, float v) {
        refresh();
        final Sprite s = sprites == null ? null : spriteAt(u, v);
        if (s == null) return 0xFF9A9A9A;
        if (s.look != 0) return s.look;
        if (!s.read) read(s);
        if (s.albedo == null) return s.look = 0xFF9A9A9A;
        double r = 0, g = 0, b = 0;
        int there = 0;
        final int n = s.albedoWidth * s.albedoHeight;
        for (int i = 0; i < n; i++) {
            final int argb = s.albedo[i];
            if (argb >>> 24 < 26) continue; // the alpha test of cutout blocks
            there++;
            r += LINEAR[argb >> 16 & 0xFF];
            g += LINEAR[argb >> 8 & 0xFF];
            b += LINEAR[argb & 0xFF];
        }
        final double scale = 1.0 / Math.max(there, 1);
        return s.look = gamma(r * scale) | gamma(g * scale) << 8 | gamma(b * scale) << 16 | Math.max(1, 255 * there / Math.max(n, 1)) << 24;
    }

    static AtlasHoles holes() {
        return holes;
    }

    private static int gamma(double linear) {
        return (int) Math.round(Math.pow(Math.min(linear, 1), 1 / 2.2) * 255);
    }

    // NONE when nothing glows
    private static float[] measure(Sprite s, int x0, int x1, int y0, int y1, int level, int w, int h) {
        if (s.emission != null) {
            int bx0 = Integer.MAX_VALUE, by0 = Integer.MAX_VALUE, bx1 = -1, by1 = -1;
            double sum = 0, r = 0, g = 0, b = 0;
            for (int y = y0; y <= y1; y++) {
                for (int x = x0; x <= x1; x++) {
                    final int e = s.emission[y * w + x] & 0xFF;
                    if (e == 0) continue;
                    final int argb = albedoAt(s, x, y, w, h);
                    if (argb >>> 24 < OPAQUE_ALPHA) continue;
                    final double weight = e / 254.0;
                    sum += weight;
                    r += weight * LINEAR[(argb >> 16) & 0xFF];
                    g += weight * LINEAR[(argb >> 8) & 0xFF];
                    b += weight * LINEAR[argb & 0xFF];
                    bx0 = Math.min(bx0, x);
                    by0 = Math.min(by0, y);
                    bx1 = Math.max(bx1, x);
                    by1 = Math.max(by1, y);
                }
            }
            if (sum > 0) {
                final float mean = (float) (sum / ((bx1 - bx0 + 1) * (by1 - by0 + 1)));
                return result(bx0, by0, bx1 + 1, by1 + 1, mean, r, g, b, 0f);
            }
        }
        if (level <= 0 || s.albedo == null) return NONE;
        // no emissive texel: the whole face glows, in the colour of its bright texels
        double sum = 0, r = 0, g = 0, b = 0;
        for (int y = y0; y <= y1; y++) {
            for (int x = x0; x <= x1; x++) {
                final int argb = albedoAt(s, x, y, w, h);
                if (argb >>> 24 < OPAQUE_ALPHA) continue;
                final float lr = LINEAR[(argb >> 16) & 0xFF], lg = LINEAR[(argb >> 8) & 0xFF], lb = LINEAR[argb & 0xFF];
                final double weight = Math.max(lr, Math.max(lg, lb));
                sum += weight;
                r += weight * lr;
                g += weight * lg;
                b += weight * lb;
            }
        }
        if (sum <= 0) return NONE;
        return result(x0, y0, x1 + 1, y1 + 1, Math.min(level, 15) / 15f, r, g, b, 1f);
    }

    private static float[] result(int x0, int y0, int x1, int y1, float mean, double r, double g, double b, float whole) {
        final double top = Math.max(r, Math.max(g, b));
        final float[] out = new float[9];
        out[0] = x0;
        out[1] = y0;
        out[2] = x1;
        out[3] = y1;
        out[4] = Math.min(mean, 1f);
        out[5] = top > 0 ? (float) (r / top) : 1f;
        out[6] = top > 0 ? (float) (g / top) : 1f;
        out[7] = top > 0 ? (float) (b / top) : 1f;
        out[8] = whole;
        return out;
    }

    // Nearest albedo texel, white when unknown
    private static int albedoAt(Sprite s, int x, int y, int w, int h) {
        if (s.albedo == null || s.albedoWidth <= 0 || s.albedoHeight <= 0) return 0xFFFFFFFF;
        final int ax = Math.min(s.albedoWidth - 1, x * s.albedoWidth / w), ay = Math.min(s.albedoHeight - 1, y * s.albedoHeight / h);
        return s.albedo[ay * s.albedoWidth + ax];
    }

    private static int clamp(int texel, int size) {
        return Math.max(0, Math.min(size - 1, texel));
    }

    private static void read(Sprite s) {
        s.read = true;
        try {
            final PBRSpriteHolder holder = ((TextureAtlasSpriteExtension) s.sprite).getPBRHolder();
            final TextureAtlasSprite map = holder == null ? null : holder.getSpecularSprite();
            if (map != null && map.getFrameCount() > 0) {
                final int[][] frame = map.getFrameTextureData(0);
                if (frame != null && frame.length > 0 && frame[0] != null) {
                    final int[] pixels = frame[0];
                    final int w = map.getIconWidth(), h = map.getIconHeight();
                    if (w > 0 && h > 0 && pixels.length >= w * h) {
                        final byte[] e = new byte[w * h];
                        boolean any = false;
                        for (int i = 0; i < w * h; i++) {
                            // LabPBR: 255 is no emission
                            final int a = pixels[i] >>> 24;
                            if (a != 0 && a != 255) {
                                e[i] = (byte) a;
                                any = true;
                            }
                        }
                        if (any) {
                            s.emission = e;
                            s.mapWidth = w;
                            s.mapHeight = h;
                        }
                    }
                }
            }
        } catch (Throwable t) {
            s.emission = null;
        }
        final int[] albedo = RtLightColors.pixels(s.sprite);
        if (albedo != null && albedo.length > 0) {
            // a resource pack's file can be larger than the sprite
            final int width = s.sprite.getIconWidth() > 0 && albedo.length % s.sprite.getIconWidth() == 0 && albedo.length / s.sprite.getIconWidth() >= s.sprite.getIconHeight()
                ? s.sprite.getIconWidth() : (int) Math.round(Math.sqrt(albedo.length));
            s.albedo = albedo;
            s.albedoWidth = width;
            s.albedoHeight = Math.min(albedo.length / Math.max(width, 1), width);
            final AtlasHoles all = holes;
            if (all != null) all.sprite(s.sprite.getOriginX(), s.sprite.getOriginY(), s.sprite.getIconWidth(), s.sprite.getIconHeight(), albedo, s.albedoWidth, s.albedoHeight);
        }
    }

    private static int powerOfTwo(float size) {
        return size > 0f && size < 65536f ? 1 << Math.round((float) (Math.log(size) / Math.log(2))) : 0;
    }

    private static Sprite spriteAt(float u, float v) {
        final int cell = cell(v, gridY) * gridX + cell(u, gridX);
        for (int i = cellStart[cell]; i < cellStart[cell + 1]; i++) {
            final Sprite s = sprites[cellSprites[i]];
            if (u >= s.minU && u < s.maxU && v >= s.minV && v < s.maxV) return s;
        }
        return null;
    }

    private static int cell(float uv, int cells) {
        return Math.max(0, Math.min(cells - 1, (int) (uv * cells)));
    }

    // Resource reload, read everything again
    @SuppressWarnings("unchecked")
    private static void refresh() {
        final TextureMap map = Minecraft.getMinecraft().getTextureMapBlocks();
        if (map == null) {
            sprites = null;
            return;
        }
        final int id = map.getGlTextureId();
        final int now = PBRTextureManager.INSTANCE.holderChanges();
        if (sprites != null && id == atlas && now == changes) return;
        final Collection<TextureAtlasSprite> all = map.mapUploadedSprites.values();
        final Sprite[] list = new Sprite[all.size()];
        int n = 0;
        for (final TextureAtlasSprite sprite : all) list[n++] = new Sprite(sprite);
        gridX = 64;
        gridY = 64;
        final int[] count = new int[gridX * gridY + 1];
        int[] filled = null;
        for (int pass = 0; pass < 2; pass++) {
            final int[] at = pass == 0 ? null : count.clone();
            for (int i = 0; i < n; i++) {
                final Sprite s = list[i];
                final int x0 = cell(s.minU, gridX), x1 = cell(s.maxU, gridX), y0 = cell(s.minV, gridY), y1 = cell(s.maxV, gridY);
                for (int y = y0; y <= y1; y++) {
                    for (int x = x0; x <= x1; x++) {
                        if (pass == 0) count[y * gridX + x + 1]++;
                        else filled[at[y * gridX + x]++] = i;
                    }
                }
            }
            if (pass == 0) {
                for (int i = 1; i < count.length; i++) count[i] += count[i - 1];
                filled = new int[count[count.length - 1]];
            }
        }
        cellStart = count;
        cellSprites = filled;
        sprites = list;
        int width = 0, height = 0;
        for (int i = 0; i < n && width == 0; i++) {
            final Sprite s = list[i];
            if (s.maxU <= s.minU || s.maxV <= s.minV || s.sprite.getIconWidth() <= 0) continue;
            // the sprite's edges lie a little inside of it with some mods
            width = powerOfTwo(s.sprite.getIconWidth() / (s.maxU - s.minU));
            height = powerOfTwo(s.sprite.getIconHeight() / (s.maxV - s.minV));
        }
        final AtlasHoles before = holes;
        if (width > 0 && height > 0 && (before == null || before.width != width || before.height != height)) holes = new AtlasHoles(width, height);
        // last: when something above fails the next caller tries again
        atlas = id;
        changes = now;
    }
}
