package com.gtnewhorizons.angelica.sdlgpu.rt;

import com.gtnewhorizons.angelica.glsm.rt.RayTracing;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import org.embeddedt.embeddium.impl.render.chunk.RenderSection;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VkBufferCopy;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkCommandBufferAllocateInfo;
import org.lwjgl.vulkan.VkCommandBufferBeginInfo;
import org.lwjgl.vulkan.VkCommandPoolCreateInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkFenceCreateInfo;
import org.lwjgl.vulkan.VkSubmitInfo;

import java.nio.LongBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.lwjgl.vulkan.VK10.*;

/** Area lights of a pack: glowing quads merged per section, then listed per 8 block cell on a worker thread. */
final class VkRtAreaLights {
    // same span as the point light grid
    static final int CELL = RayTracing.AREA_CELL;
    static final int GRID_XZ = RayTracing.AREA_GRID_XZ;
    static final int GRID_Y = RayTracing.AREA_GRID_Y;
    private static final int CELLS = GRID_XZ * GRID_Y * GRID_XZ;
    // 32 blocks
    private static final int MOVE = 32 / CELL;
    // most lights a cell lists, the rest is folded
    static final int PER_CELL = 32;
    private static int lastPerCell = PER_CELL;
    // lights a section keeps, near and past FAR blocks. The grid is built again after 32 blocks of walking: what changes at FAR has to
    // be too far away to be seen doing it
    static final int NEAR_LIGHTS = 128, FAR_LIGHTS = 16;
    static final float FAR = 128f;
    // past this many lights the farthest sections only give folds
    static final int ENTRY_BUDGET = 65536;
    // centre xyz, reach | intensity | id, half edge U, colour | flags, half edge V, power
    static final int LIGHT_INTS = 12;
    // lit by the block's level, not by its texture
    static final int FLAG_LEVEL = 1;
    // two sided (crossed plants, tilted torches)
    static final int FLAG_OMNI = 2;
    // blocks a glowing block face is listed for, and the most for any light
    private static final int REACH = RayTracing.setting(RayTracing.AREA_BLOCKS_KEY, 15, 4, 64), REACH_MOST = RayTracing.setting(RayTracing.AREA_MOST_KEY, 31, 8, 64);
    private static final long REBUILD_NANOS = 100_000_000L;
    private static final float[] LINEAR = new float[256];
    private static final boolean COLOR_REACH = RayTracing.on(RayTracing.AREA_REACH_KEY);

    static {
        for (int i = 0; i < 256; i++) {
            final float c = i / 255f;
            LINEAR[i] = c <= 0.04045f ? c / 12.92f : (float) Math.pow((c + 0.055f) / 1.055f, 2.4f);
        }
    }

    // f: centre, half edges U and V, power. i: reach | intensity << 8 | id << 16, rgb | flags << 24. g: folded lights
    private record Lights(float[] f, int[] i, float[] g) {
        int count() {
            return i.length / 2;
        }

        int folds() {
            return g.length / VkRtAreaGrid.FOLD;
        }
    }

    private static final float[] NO_FOLDS = new float[0];

    // near, far and folds only
    record SectionArea(RenderSection render, int x, int y, int z, Lights near, Lights far, Lights coarse) {}

    // Offsets of the cell headers, indices and aggregates; lights are at 0
    record Grid(VkRtBuffer buffer, int minX, int minZ, int originX, int originZ, int lights, long cells, long indices, long aggregates, int aggregateCount, Far far) {}

    // Lists of VkRtFarGrid in the same buffer: offsets, and the corner of its cells
    static final int FAR_GRID_XZ = GRID_XZ * CELL / VkRtFarGrid.CELL, FAR_GRID_Y = GRID_Y * CELL / VkRtFarGrid.CELL;

    // counts: lights each cell lists
    record Far(long lights, long cells, long indices, int minX, int minZ, char[] counts) {
        // Section coordinates, a cell is as large
        int count(int x, int y, int z) {
            final int cx = x - (minX >> 4), cz = z - (minZ >> 4);
            return cx < 0 || cz < 0 || cx >= FAR_GRID_XZ || cz >= FAR_GRID_XZ || y < 0 || y >= FAR_GRID_Y ? 0 : counts[cx + FAR_GRID_XZ * (cz + FAR_GRID_XZ * y)];
        }
    }

    private record Dead(VkRtBuffer buffer, long dieAt) {}

    // A finished build waiting for its upload
    private record Built(VkRtAreaGrid.Output out, VkRtFarGrid.Output far, int minX, int minZ, int originX, int originZ, int epoch, int entries, int coarse, double ms) {}

    private static final Long2ObjectOpenHashMap<SectionArea> sections = new Long2ObjectOpenHashMap<>();
    private static final ArrayDeque<Dead> graveyard = new ArrayDeque<>();
    // buffers the GPU is done with
    private static final ArrayDeque<VkRtBuffer> spare = new ArrayDeque<>();
    private static final int SPARE_BUFFERS = 2;
    private static final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        final Thread t = new Thread(r, "Angelica-VKRT-area-lights");
        t.setDaemon(true);
        return t;
    });

    private static VkRtContext ctx;
    private static VkDevice vk;
    private static long commandPool;
    private static VkCommandBuffer commands;
    private static long fence;
    private static VkRtBuffer staging;

    private static Grid published;
    private static Grid job;
    private static boolean jobInFlight;
    private static int jobEpoch;
    private static Future<Built> building;
    private static int epoch;
    private static boolean dirty;
    private static boolean failed;
    private static long tick;
    private static long lastBuild;
    private static int builtCenterX = Integer.MIN_VALUE, builtCenterZ;
    private static int builtOriginX, builtOriginZ;

    private static Built lastBuilt;

    // quads on an axis, merged at the end of the section. part: smaller than a block face
    private static int count;
    private static boolean[] part = new boolean[64];
    private static int[] axis = new int[64], intensity = new int[64], color = new int[64], ids = new int[64], flags = new int[64];
    private static float[] plane = new float[64], u0 = new float[64], u1 = new float[64], v0 = new float[64], v1 = new float[64];
    // luminance of the linear colour
    private static float[] lum = new float[64];
    // other quads: centre, half edges, power; word, colour
    private static int loose;
    private static float[] looseF = new float[64 * 10];
    private static int[] looseI = new int[64 * 2];
    private static final float[] emit = new float[9];

    private VkRtAreaLights() {}

    static void beginSection() {
        count = 0;
        loose = 0;
    }

    // One decoded quad: section relative corners, atlas uv, colours. block = id | light << 16
    static void quad(float[] quad, float[] uv, int[] rgba, int block, boolean cutout, RayTracing.BlockLight game) {
        if (game == null) return;
        final float e1x = quad[3] - quad[0], e1y = quad[4] - quad[1], e1z = quad[5] - quad[2];
        final float e3x = quad[9] - quad[0], e3y = quad[10] - quad[1], e3z = quad[11] - quad[2];
        final float nx = e1y * e3z - e1z * e3y, ny = e1z * e3x - e1x * e3z, nz = e1x * e3y - e1y * e3x;
        final float len = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
        if (len < 1e-7f) return;
        final float minU = Math.min(Math.min(uv[0], uv[2]), Math.min(uv[4], uv[6])), maxU = Math.max(Math.max(uv[0], uv[2]), Math.max(uv[4], uv[6]));
        final float minV = Math.min(Math.min(uv[1], uv[3]), Math.min(uv[5], uv[7])), maxV = Math.max(Math.max(uv[1], uv[3]), Math.max(uv[5], uv[7]));
        final int id = block & 0xFFFF;
        int level = (block >>> 16) & 15;
        if (level == 0 && id != 0xFFFF) level = game.listedLevel(id);
        if (!game.emission(minU, minV, maxU, maxV, level, emit)) return;

        // glowing texels as positions along the quad's edges
        float s0 = 0f, s1 = 1f, t0 = 0f, t1 = 1f;
        final float du1 = uv[2] - uv[0], dv1 = uv[3] - uv[1], du3 = uv[6] - uv[0], dv3 = uv[7] - uv[1];
        final float det = du1 * dv3 - du3 * dv1;
        if (Math.abs(det) > 1e-12f) {
            s0 = t0 = Float.MAX_VALUE;
            s1 = t1 = -Float.MAX_VALUE;
            for (int c = 0; c < 4; c++) {
                final float du = ((c & 1) == 0 ? emit[0] : emit[2]) - uv[0], dv = ((c & 2) == 0 ? emit[1] : emit[3]) - uv[1];
                final float s = (du * dv3 - du3 * dv) / det, t = (du1 * dv - du * dv1) / det;
                s0 = Math.min(s0, s);
                s1 = Math.max(s1, s);
                t0 = Math.min(t0, t);
                t1 = Math.max(t1, t);
            }
            s0 = Math.max(s0, 0f);
            t0 = Math.max(t0, 0f);
            s1 = Math.min(s1, 1f);
            t1 = Math.min(t1, 1f);
        }
        if (s1 - s0 < 1e-4f || t1 - t0 < 1e-4f) return;

        // hue of the vertex colour, without shading
        float tr = 0, tg = 0, tb = 0;
        for (int c = 0; c < 4; c++) {
            tr += LINEAR[rgba[c] & 0xFF];
            tg += LINEAR[(rgba[c] >>> 8) & 0xFF];
            tb += LINEAR[(rgba[c] >>> 16) & 0xFF];
        }
        final float tint = Math.max(tr, Math.max(tg, tb));
        float r = emit[5], g = emit[6], b = emit[7];
        if (tint > 0f) {
            r *= tr / tint;
            g *= tg / tint;
            b *= tb / tint;
        }
        final float top = Math.max(r, Math.max(g, b));
        if (top <= 0f) return;
        r /= top;
        g /= top;
        b /= top;
        final float lookLum = 0.2126f * r + 0.7152f * g + 0.0722f * b;
        final int lookIntensity = Math.max(1, Math.min(255, Math.round(emit[4] * 255f)));
        // gamma, dark blues need the precision
        final int lookColor = gamma(r) | gamma(g) << 8 | gamma(b) << 16;
        int lookFlags = emit[8] > 0.5f ? FLAG_LEVEL : 0;

        // whole block face, merged at the end of the section
        final int dim = Math.abs(nx) > 0.999f * len ? 0 : Math.abs(ny) > 0.999f * len ? 1 : Math.abs(nz) > 0.999f * len ? 2 : -1;
        if (dim >= 0 && s0 < 1e-3f && t0 < 1e-3f && s1 > 0.999f && t1 > 0.999f) {
            final int tu = dim == 0 ? 2 : 0, tv = dim == 1 ? 2 : 1;
            float lo0 = Float.MAX_VALUE, hi0 = -Float.MAX_VALUE, lo1 = Float.MAX_VALUE, hi1 = -Float.MAX_VALUE;
            for (int c = 0; c < 4; c++) {
                lo0 = Math.min(lo0, quad[c * 3 + tu]);
                hi0 = Math.max(hi0, quad[c * 3 + tu]);
                lo1 = Math.min(lo1, quad[c * 3 + tv]);
                hi1 = Math.max(hi1, quad[c * 3 + tv]);
            }
            final float at = (quad[dim] + quad[3 + dim] + quad[6 + dim] + quad[9 + dim]) * 0.25f;
            // overlays sit a little off the face and stay on their own
            if (whole(lo0) && whole(lo1) && Math.abs(at - Math.round(at)) < 1e-6f && Math.abs(hi0 - lo0 - 1f) < 1e-3f && Math.abs(hi1 - lo1 - 1f) < 1e-3f
                && lo0 > -0.5f && lo0 < 15.5f && lo1 > -0.5f && lo1 < 15.5f) {
                if (count == axis.length) grow();
                axis[count] = dim * 2 + ((dim == 0 ? nx : dim == 1 ? ny : nz) < 0 ? 1 : 0);
                plane[count] = at;
                u0[count] = lo0;
                u1[count] = hi0;
                v0[count] = lo1;
                v1[count] = hi1;
                intensity[count] = lookIntensity;
                color[count] = lookColor;
                ids[count] = id;
                flags[count] = lookFlags;
                lum[count] = lookLum;
                part[count] = false;
                count++;
                return;
            }
        }

        // two corners on one spot is a triangle, half the area
        final boolean triangle = near(quad, 1, 2) || near(quad, 2, 3) || near(quad, 0, 3) || near(quad, 0, 1);
        // axis aligned part of a face, merged at the end of the section
        if (dim >= 0 && !triangle && straight(e1x, e1y, e1z) && straight(e3x, e3y, e3z)) {
            final int tu = dim == 0 ? 2 : 0, tv = dim == 1 ? 2 : 1;
            float lo0 = Float.MAX_VALUE, hi0 = -Float.MAX_VALUE, lo1 = Float.MAX_VALUE, hi1 = -Float.MAX_VALUE;
            for (int c = 0; c < 4; c++) {
                final float s = (c & 1) == 0 ? s0 : s1, t = (c & 2) == 0 ? t0 : t1;
                final float pu = quad[tu] + s * (tu == 0 ? e1x : e1z) + t * (tu == 0 ? e3x : e3z);
                final float pv = quad[tv] + s * (tv == 1 ? e1y : e1z) + t * (tv == 1 ? e3y : e3z);
                lo0 = Math.min(lo0, pu);
                hi0 = Math.max(hi0, pu);
                lo1 = Math.min(lo1, pv);
                hi1 = Math.max(hi1, pv);
            }
            if (count == axis.length) grow();
            axis[count] = dim * 2 + ((dim == 0 ? nx : dim == 1 ? ny : nz) < 0 ? 1 : 0);
            plane[count] = (quad[dim] + quad[3 + dim] + quad[6 + dim] + quad[9 + dim]) * 0.25f;
            u0[count] = lo0;
            u1[count] = hi0;
            v0[count] = lo1;
            v1[count] = hi1;
            intensity[count] = lookIntensity;
            color[count] = lookColor;
            ids[count] = id;
            flags[count] = lookFlags;
            lum[count] = lookLum;
            part[count] = true;
            count++;
            return;
        }

        // anything else, cut down to what glows
        final float sc = (s0 + s1) * 0.5f, tc = (t0 + t1) * 0.5f, hs = (s1 - s0) * 0.5f, ht = (t1 - t0) * 0.5f;
        if (loose * 10 == looseF.length) {
            looseF = Arrays.copyOf(looseF, looseF.length * 2);
            looseI = Arrays.copyOf(looseI, looseI.length * 2);
        }
        final int f = loose * 10;
        looseF[f] = quad[0] + sc * e1x + tc * e3x;
        looseF[f + 1] = quad[1] + sc * e1y + tc * e3y;
        looseF[f + 2] = quad[2] + sc * e1z + tc * e3z;
        looseF[f + 3] = hs * e1x;
        looseF[f + 4] = hs * e1y;
        looseF[f + 5] = hs * e1z;
        looseF[f + 6] = ht * e3x;
        looseF[f + 7] = ht * e3y;
        looseF[f + 8] = ht * e3z;
        final float area = 4f * hs * ht * len * (triangle ? 0.5f : 1f);
        // two sided, like the game draws it
        if (dim < 0 && cutout) lookFlags |= FLAG_OMNI;
        looseF[f + 9] = power(area, lookIntensity, lookLum);
        looseI[loose * 2] = word(looseF[f + 9], lookLum, lookIntensity, id);
        looseI[loose * 2 + 1] = lookColor | lookFlags << 24;
        loose++;
    }

    private static boolean straight(float x, float y, float z) {
        final int along = (Math.abs(x) > 1e-5f ? 1 : 0) + (Math.abs(y) > 1e-5f ? 1 : 0) + (Math.abs(z) > 1e-5f ? 1 : 0);
        return along == 1;
    }

    private static boolean near(float[] q, int a, int b) {
        final float dx = q[a * 3] - q[b * 3], dy = q[a * 3 + 1] - q[b * 3 + 1], dz = q[a * 3 + 2] - q[b * 3 + 2];
        return dx * dx + dy * dy + dz * dz < 1e-8f;
    }

    // area x intensity x luminance
    private static float power(float area, int intensity, float luminance) {
        return area * intensity / 255f * luminance;
    }

    private static int gamma(float linear) {
        return Math.max(0, Math.min(255, Math.round((float) Math.pow(Math.max(linear, 0f), 1 / 2.2) * 255f)));
    }

    // reach | intensity << 8 | id << 16. A blue lamp looks darker than a white one but its light goes as far
    private static int word(float power, float luminance, int intensity, int id) {
        final float light = COLOR_REACH ? power / Math.max(luminance, 0.05f) : power;
        final int reach = Math.max(1, Math.min(REACH_MOST, Math.round(REACH * (float) Math.sqrt(light))));
        return reach | intensity << 8 | id << 16;
    }

    // End of the section: merges its faces. Whichever thread decodes. Null without lights
    static SectionArea endSection(RenderSection render) {
        if (count == 0 && loose == 0) return null;
        final float[] f = new float[(count + loose) * 10];
        final int[] packed = new int[(count + loose) * 2];
        System.arraycopy(looseF, 0, f, 0, loose * 10);
        System.arraycopy(looseI, 0, packed, 0, loose * 2);
        int n = loose;
        // whole faces: greedy rectangles over the 16 x 16 cells
        final Long2ObjectOpenHashMap<IntArrayList> groups = new Long2ObjectOpenHashMap<>();
        final HashMap<PartKey, IntArrayList> parts = new HashMap<>();
        final boolean[] inside = insideFaces();
        for (int a = 0; a < count; a++) {
            if (part[a]) {
                if (!inside[a]) parts.computeIfAbsent(partKey(a), k -> new IntArrayList()).add(a);
            } else {
                groups.computeIfAbsent(lookKey(a), k -> new IntArrayList()).add(a);
            }
        }
        final boolean[] cells = new boolean[256];
        for (final IntArrayList group : groups.values()) {
            Arrays.fill(cells, false);
            for (int j = 0; j < group.size(); j++) {
                final int b = group.getInt(j);
                cells[cell(v0[b]) * 16 + cell(u0[b])] = true;
            }
            final int a = group.getInt(0);
            for (int cv = 0; cv < 16; cv++) {
                for (int cu = 0; cu < 16; cu++) {
                    if (!cells[cv * 16 + cu]) continue;
                    int width = 1;
                    while (cu + width < 16 && cells[cv * 16 + cu + width]) width++;
                    int height = 1;
                    outer:
                    while (cv + height < 16) {
                        for (int k = 0; k < width; k++) if (!cells[(cv + height) * 16 + cu + k]) break outer;
                        height++;
                    }
                    for (int dv = 0; dv < height; dv++) for (int k = 0; k < width; k++) cells[(cv + dv) * 16 + cu + k] = false;
                    n = put(f, packed, n, a, cu, cu + width, cv, cv + height);
                }
            }
        }
        // parts of faces: merged when they share a full edge
        for (final IntArrayList group : parts.values()) {
            merge(group);
            for (int j = 0; j < group.size(); j++) {
                final int a = group.getInt(j);
                if (u1[a] <= u0[a]) continue;
                n = put(f, packed, n, a, u0[a], u1[a], v0[a], v1[a]);
            }
        }
        final Lights all = perBlock(new Lights(n * 10 == f.length ? f : Arrays.copyOf(f, n * 10), n * 2 == packed.length ? packed : Arrays.copyOf(packed, n * 2), NO_FOLDS));
        final Lights near = keep(all, NEAR_LIGHTS), far = all.count() <= FAR_LIGHTS ? near : keep(all, FAR_LIGHTS), coarse = keep(all, 0);
        return new SectionArea(render, render.getChunkX(), render.getChunkY(), render.getChunkZ(), near, far, coarse);
    }

    // Client thread: replaces the section's lights
    static void publishSection(RenderSection render, SectionArea area) {
        final long key = key(render.getChunkX(), render.getChunkY(), render.getChunkZ());
        if (area == null) {
            final SectionArea gone = sections.remove(key);
            if (gone != null) changed(gone.x, gone.y, gone.z, gone, null);
            return;
        }
        final Lights near = area.near;
        final SectionArea old = sections.put(key, area);
        if (old == null || !Arrays.equals(old.near.f, near.f) || !Arrays.equals(old.near.i, near.i) || !Arrays.equals(old.near.g, near.g)) {
            changed(area.x, area.y, area.z, old, area);
        }
    }

    // before, now: null without lights
    private static void changed(int x, int y, int z, SectionArea before, SectionArea now) {
        dirty = true;
        if (VkRt.packBounce()) VkRtBounce.lampsChanged(x, y, z, VkRtFarGrid.reach(furthest(before == null ? null : before.near, now == null ? null : now.near)));
    }

    // Reach of the light that goes furthest among those only one of them has: what both have changes nothing
    private static int furthest(Lights before, Lights now) {
        // a light, how often there are more of it before than now
        final HashMap<IntArrayList, int[]> more = new HashMap<>();
        for (int s = 0; s < 2; s++) {
            final Lights lights = s == 0 ? before : now;
            if (lights == null) continue;
            for (int k = 0; k < lights.count(); k++) {
                final int[] light = new int[12];
                for (int a = 0; a < 10; a++) light[a] = Float.floatToRawIntBits(lights.f[k * 10 + a]);
                light[10] = lights.i[k * 2];
                light[11] = lights.i[k * 2 + 1];
                more.computeIfAbsent(IntArrayList.wrap(light), x -> new int[1])[0] += s == 0 ? 1 : -1;
            }
        }
        int reach = 0;
        for (final Map.Entry<IntArrayList, int[]> light : more.entrySet()) {
            if (light.getValue()[0] != 0) reach = Math.max(reach, light.getKey().getInt(10) & 0xFF);
        }
        if (!Arrays.equals(before == null ? NO_FOLDS : before.g, now == null ? NO_FOLDS : now.g)) {
            for (final Lights lights : new Lights[] { before, now }) {
                for (int k = 0; lights != null && k < lights.folds(); k++) reach = Math.max(reach, VkRtAreaGrid.reach(lights.g[k * VkRtAreaGrid.FOLD]));
            }
        }
        return reach;
    }

    /** The lights of a section, equal when they are */
    private record State(Lights lights) {
        @Override
        public boolean equals(Object o) {
            return o instanceof State other && Arrays.equals(lights.f, other.lights.f) && Arrays.equals(lights.i, other.lights.i) && Arrays.equals(lights.g, other.lights.g);
        }

        @Override
        public int hashCode() {
            return Arrays.hashCode(lights.i);
        }
    }

    // For VkRtBounce, null without lights
    static Object lampsOf(int x, int y, int z) {
        final SectionArea area = sections.get(key(x, y, z));
        return area == null ? null : new State(area.near);
    }

    // Small lights inside one block that look alike and face the same way become one
    private static Lights perBlock(Lights in) {
        final int n = in.count();
        final Long2ObjectOpenHashMap<IntArrayList> groups = new Long2ObjectOpenHashMap<>();
        final boolean[] grouped = new boolean[n];
        final float[] normal = new float[3];
        for (int k = 0; k < n; k++) {
            final int f = k * 10, flags = in.i[k * 2 + 1] >>> 24;
            final float hx = Math.abs(in.f[f + 3]) + Math.abs(in.f[f + 6]), hy = Math.abs(in.f[f + 4]) + Math.abs(in.f[f + 7]), hz = Math.abs(in.f[f + 5]) + Math.abs(in.f[f + 8]);
            if (hx > 0.5f || hy > 0.5f || hz > 0.5f) continue;
            // a face on a block's border belongs to the block it covers
            unitNormal(in.f, f, normal);
            final int bx = (int) Math.floor(in.f[f] - normal[0] * 1e-3f), by = (int) Math.floor(in.f[f + 1] - normal[1] * 1e-3f), bz = (int) Math.floor(in.f[f + 2] - normal[2] * 1e-3f);
            if (in.f[f] - hx < bx - 1e-3f || in.f[f] + hx > bx + 1 + 1e-3f || in.f[f + 1] - hy < by - 1e-3f || in.f[f + 1] + hy > by + 1 + 1e-3f
                || in.f[f + 2] - hz < bz - 1e-3f || in.f[f + 2] + hz > bz + 1 + 1e-3f) continue;
            final long key = (long) (bx & 31) | (long) (by & 31) << 5 | (long) (bz & 31) << 10 | (long) (in.i[k * 2 + 1] & 0xFFFFFF) << 15 | (long) (in.i[k * 2] >>> 16) << 39
                | (long) (flags & FLAG_LEVEL) << 55;
            groups.computeIfAbsent(key, x -> new IntArrayList()).add(k);
            grouped[k] = true;
        }
        // only when they mostly face one way
        final float[] fold = new float[VkRtAreaGrid.FOLD];
        int made = 0;
        for (final IntArrayList group : groups.values()) {
            boolean one = group.size() >= 2;
            if (one) {
                VkRtAreaGrid.clear(fold, 0);
                for (int j = 0; j < group.size(); j++) VkRtAreaGrid.foldLight(fold, 0, in.f, in.i, group.getInt(j), 0f, 0f, 0f);
                final float p = fold[0];
                one = p > 0f && (fold[5] * fold[5] + fold[6] * fold[6] + fold[7] * fold[7]) >= 0.25f * p * p;
            }
            if (one) {
                made++;
            } else {
                for (int j = 0; j < group.size(); j++) grouped[group.getInt(j)] = false;
                group.clear();
            }
        }
        if (made == 0) return in;
        int out = made;
        for (int k = 0; k < n; k++) if (!grouped[k]) out++;
        final float[] f = new float[out * 10];
        final int[] i = new int[out * 2];
        int at = 0;
        for (int k = 0; k < n; k++) {
            if (grouped[k]) continue;
            System.arraycopy(in.f, k * 10, f, at * 10, 10);
            System.arraycopy(in.i, k * 2, i, at * 2, 2);
            at++;
        }
        for (final IntArrayList group : groups.values()) {
            if (group.isEmpty()) continue;
            VkRtAreaGrid.clear(fold, 0);
            int strongest = group.getInt(0);
            for (int j = 0; j < group.size(); j++) {
                final int k = group.getInt(j);
                VkRtAreaGrid.foldLight(fold, 0, in.f, in.i, k, 0f, 0f, 0f);
                if (in.f[k * 10 + 9] > in.f[strongest * 10 + 9]) strongest = k;
            }
            System.arraycopy(in.f, strongest * 10, f, at * 10, 10);
            f[at * 10 + 9] = fold[0];
            final float r = fold[8], g = fold[9], b = fold[10], top = Math.max(r, Math.max(g, b));
            final int color = top > 0f ? gamma(r / top) | gamma(g / top) << 8 | gamma(b / top) << 16 : in.i[strongest * 2 + 1] & 0xFFFFFF;
            final int intensity = in.i[strongest * 2] >>> 8 & 0xFF, id = in.i[strongest * 2] >>> 16;
            i[at * 2] = word(fold[0], top > 0f ? fold[0] / top : 1f, intensity, id);
            i[at * 2 + 1] = color | (in.i[strongest * 2 + 1] & 0xFF000000);
            at++;
        }
        return new Lights(f, i, NO_FOLDS);
    }

    // Keeps the strongest lights, folds the others per eighth of the section
    private static Lights keep(Lights in, int own) {
        final int n = in.count();
        if (n <= own) return in;
        final Integer[] order = new Integer[n];
        for (int k = 0; k < n; k++) order[k] = k;
        Arrays.sort(order, (a, b) -> Float.compare(in.f[b * 10 + 9], in.f[a * 10 + 9]));
        final float[] eighths = new float[8 * VkRtAreaGrid.FOLD];
        int usedEighths = 0;
        for (int r = own; r < n; r++) {
            final int k = order[r], f = k * 10;
            final int e = (in.f[f] >= 8f ? 1 : 0) | (in.f[f + 1] >= 8f ? 2 : 0) | (in.f[f + 2] >= 8f ? 4 : 0);
            if ((usedEighths & 1 << e) == 0) {
                VkRtAreaGrid.clear(eighths, e * VkRtAreaGrid.FOLD);
                usedEighths |= 1 << e;
            }
            VkRtAreaGrid.foldLight(eighths, e * VkRtAreaGrid.FOLD, in.f, in.i, k, 0f, 0f, 0f);
        }
        final float[] f = new float[own * 10];
        final int[] i = new int[own * 2];
        for (int r = 0; r < own; r++) {
            System.arraycopy(in.f, order[r] * 10, f, r * 10, 10);
            System.arraycopy(in.i, order[r] * 2, i, r * 2, 2);
        }
        final float[] g = new float[Integer.bitCount(usedEighths) * VkRtAreaGrid.FOLD];
        int at = 0;
        for (int e = 0; e < 8; e++) {
            if ((usedEighths & 1 << e) == 0) continue;
            System.arraycopy(eighths, e * VkRtAreaGrid.FOLD, g, at * VkRtAreaGrid.FOLD, VkRtAreaGrid.FOLD);
            at++;
        }
        return new Lights(f, i, g);
    }

    private static void unitNormal(float[] lights, int f, float[] out) {
        final float ux = lights[f + 3], uy = lights[f + 4], uz = lights[f + 5], vx = lights[f + 6], vy = lights[f + 7], vz = lights[f + 8];
        final float nx = uy * vz - uz * vy, ny = uz * vx - ux * vz, nz = ux * vy - uy * vx;
        final float len = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
        out[0] = len > 0f ? nx / len : 0f;
        out[1] = len > 0f ? ny / len : 0f;
        out[2] = len > 0f ? nz / len : 0f;
    }

    private static boolean whole(float x) {
        return Math.abs(x - Math.round(x)) < 1e-3f;
    }

    private static int cell(float x) {
        return Math.max(0, Math.min(15, Math.round(x)));
    }

    // Two parts back to back can't be seen, drop both
    private record Rect(int axis, int plane, int u0, int u1, int v0, int v1) {}

    private static boolean[] insideFaces() {
        final boolean[] inside = new boolean[count];
        HashMap<Rect, int[]> sides = null;
        for (int a = 0; a < count; a++) {
            if (!part[a]) continue;
            if (sides == null) sides = new HashMap<>();
            final int[] seen = sides.computeIfAbsent(rect(a), k -> new int[2]);
            seen[axis[a] & 1]++;
        }
        if (sides == null) return inside;
        for (int a = 0; a < count; a++) {
            if (!part[a]) continue;
            final int[] seen = sides.get(rect(a));
            if (seen[0] > 0 && seen[1] > 0) inside[a] = true;
        }
        return inside;
    }

    private static Rect rect(int a) {
        return new Rect(axis[a] >> 1, Math.round(plane[a] * 2048f), Math.round(u0[a] * 2048f), Math.round(u1[a] * 2048f), Math.round(v0[a] * 2048f),
            Math.round(v1[a] * 2048f));
    }

    // Merges rectangles that share a full edge until none does. A merged one is left with u1 <= u0
    private static void merge(IntArrayList group) {
        final int n = group.size();
        if (n < 2 || n > 0xFFFF) return;
        final int[] at = group.toIntArray();
        final long[] keys = new long[n];
        boolean changed = true;
        for (int round = 0; changed && round < 8; round++) {
            changed = false;
            for (int along = 0; along < 2; along++) {
                // along u, then along v with the axes swapped
                final float[] a0 = along == 0 ? u0 : v0, a1 = along == 0 ? u1 : v1, b0 = along == 0 ? v0 : u0, b1 = along == 0 ? v1 : u1;
                // key: b0, b1, a0 in 15 + 16 + 16 bits, then the index
                for (int k = 0; k < n; k++) {
                    final int r = at[k];
                    keys[k] = (long) sortKey(b0[r], 1024f, 0x7FFF) << 48 | (long) sortKey(b1[r], 2048f, 0xFFFF) << 32 | (long) sortKey(a0[r], 2048f, 0xFFFF) << 16 | k;
                }
                Arrays.sort(keys);
                int keep = -1;
                for (int k = 0; k < n; k++) {
                    final int r = at[(int) (keys[k] & 0xFFFF)];
                    if (u1[r] <= u0[r]) continue;
                    if (keep >= 0 && Math.abs(b0[r] - b0[keep]) < 1e-4f && Math.abs(b1[r] - b1[keep]) < 1e-4f && Math.abs(a0[r] - a1[keep]) < 1e-4f) {
                        a1[keep] = a1[r];
                        // already merged
                        u1[r] = u0[r];
                        changed = true;
                    } else {
                        keep = r;
                    }
                }
            }
        }
    }

    // Position as a sortable int
    private static int sortKey(float x, float scale, int most) {
        return Math.max(0, Math.min(most, Math.round(x * scale) + (most + 1) / 8));
    }

    private record PartKey(int axis, int plane, int intensity, int color, int flags, int id) {}

    private static PartKey partKey(int a) {
        return new PartKey(axis[a], Math.round(plane[a] * 4096f), intensity[a], color[a] & 0xFFFFFF, flags[a], ids[a] & 0xFFFF);
    }

    private static long lookKey(int a) {
        return axis[a] | (long) ((Math.round(plane[a]) + 64) & 127) << 3 | (long) intensity[a] << 10 | (long) (color[a] & 0xFFFFFF) << 18
            | (long) (flags[a] & 1) << 42 | (long) (ids[a] & 0xFFFF) << 43;
    }

    // U x V has to point out of the face
    private static int put(float[] f, int[] packed, int n, int a, float lu, float hu, float lv, float hv) {
        final int dim = axis[a] >> 1;
        final int tu = dim == 0 ? 2 : 0, tv = dim == 1 ? 2 : 1;
        final int at = n * 10;
        Arrays.fill(f, at, at + 10, 0f);
        f[at + dim] = plane[a];
        f[at + tu] = (lu + hu) * 0.5f;
        f[at + tv] = (lv + hv) * 0.5f;
        final float halfU = (hu - lu) * 0.5f, halfV = (hv - lv) * 0.5f;
        f[at + 3 + tu] = halfU;
        // flip V where the axes don't
        final float along = dim == 2 ? 1f : -1f;
        final float outward = (axis[a] & 1) == 0 ? 1f : -1f;
        f[at + 6 + tv] = halfV * along * outward;
        f[at + 9] = power(4f * halfU * halfV, intensity[a], lum[a]);
        packed[n * 2] = word(f[at + 9], lum[a], intensity[a], ids[a]);
        packed[n * 2 + 1] = color[a] | flags[a] << 24;
        return n + 1;
    }

    private static void grow() {
        final int size = axis.length * 2;
        axis = Arrays.copyOf(axis, size);
        intensity = Arrays.copyOf(intensity, size);
        color = Arrays.copyOf(color, size);
        ids = Arrays.copyOf(ids, size);
        flags = Arrays.copyOf(flags, size);
        plane = Arrays.copyOf(plane, size);
        u0 = Arrays.copyOf(u0, size);
        u1 = Arrays.copyOf(u1, size);
        v0 = Arrays.copyOf(v0, size);
        v1 = Arrays.copyOf(v1, size);
        lum = Arrays.copyOf(lum, size);
        part = Arrays.copyOf(part, size);
    }

    static boolean failed() {
        return failed;
    }

    static String stats() {
        if (failed) return VkRt.STOPPED;
        final Built built = lastBuilt;
        return built == null ? null : String.format(Locale.ROOT, "%d lights, %d cells, %.2f ms", built.entries, built.out.cellsUsed, built.ms);
    }

    // Null until one matches the TLAS origin
    static Grid grid() {
        final Grid grid = published;
        return grid != null && grid.originX == VkRtTerrain.originX() && grid.originZ == VkRtTerrain.originZ() ? grid : null;
    }

    static void worldGone() {
        sections.clear();
        epoch++;
        if (published != null) graveyard.add(new Dead(published.buffer, tick + VkRtRetired.KEEP_FRAMES));
        published = null;
        builtCenterX = Integer.MIN_VALUE;
        dirty = true;
    }

    static void frame(double cameraX, double cameraY, double cameraZ) {
        if (failed) return;
        try {
            if (ctx == null) init();
            tick++;
            if (jobInFlight && vkGetFenceStatus(vk, fence) == VK_SUCCESS) publish();
            bury();
            if ((tick & 31) == 0) dropDisposed();
            if (building != null && building.isDone()) {
                final Built built = building.get();
                building = null;
                if (built != null && built.epoch == epoch && built.originX == VkRtTerrain.originX() && built.originZ == VkRtTerrain.originZ()) upload(built);
            }
            final long now = System.nanoTime();
            final int cells = perCell();
            if (cells != lastPerCell) {
                lastPerCell = cells;
                dirty = true;
            }
            if (building == null && !jobInFlight && VkRtTerrain.originSet()) {
                final int centerX = Math.floorDiv((int) Math.floor(cameraX), CELL);
                final int centerZ = Math.floorDiv((int) Math.floor(cameraZ), CELL);
                final boolean moved = builtCenterX == Integer.MIN_VALUE || Math.abs(centerX - builtCenterX) >= MOVE || Math.abs(centerZ - builtCenterZ) >= MOVE
                    || builtOriginX != VkRtTerrain.originX() || builtOriginZ != VkRtTerrain.originZ();
                if (moved || dirty && now - lastBuild >= REBUILD_NANOS) {
                    lastBuild = now;
                    dirty = false;
                    builtCenterX = centerX;
                    builtCenterZ = centerZ;
                    builtOriginX = VkRtTerrain.originX();
                    builtOriginZ = VkRtTerrain.originZ();
                    if (VkRt.packBounce()) VkRtBounce.lampListsBuilding();
                    final SectionArea[] snapshot = sections.values().toArray(new SectionArea[0]);
                    final int originX = builtOriginX, originZ = builtOriginZ, buildEpoch = epoch;
                    final double cx = cameraX, cy = cameraY, cz = cameraZ;
                    final int perCell = lastPerCell;
                    building = worker.submit(() -> build(snapshot, centerX, centerZ, cx, cy, cz, originX, originZ, buildEpoch, perCell));
                }
            }
        } catch (Throwable t) {
            failed = true;
            if (published != null) graveyard.add(new Dead(published.buffer, tick + VkRtRetired.KEEP_FRAMES));
            published = null;
            VkRt.LOG.error("area lights: stopped after an error", t);
        }
    }

    private static int perCell() {
        return RayTracing.setting(RayTracing.AREA_CELL_KEY, PER_CELL, 8, 64);
    }

    // Worker thread: picks near, far or folds only for each section, then builds the cells
    private static Built build(SectionArea[] snapshot, int centerX, int centerZ, double cameraX, double cameraY, double cameraZ, int originX, int originZ,
                               int buildEpoch, int perCell) {
        final long start = System.nanoTime();
        final int minX = (centerX - GRID_XZ / 2) * CELL, minZ = (centerZ - GRID_XZ / 2) * CELL;
        final int maxX = minX + GRID_XZ * CELL, maxZ = minZ + GRID_XZ * CELL, maxY = GRID_Y * CELL;
        final Lights[] chosen = new Lights[snapshot.length];
        final float[] distance = new float[snapshot.length];
        int total = 0, coarse = 0;
        for (int si = 0; si < snapshot.length; si++) {
            final SectionArea s = snapshot[si];
            final double dx = (s.x << 4) + 8 - cameraX, dy = (s.y << 4) + 8 - cameraY, dz = (s.z << 4) + 8 - cameraZ;
            distance[si] = (float) (dx * dx + dy * dy + dz * dz);
            chosen[si] = distance[si] > FAR * FAR ? s.far : s.near;
            total += chosen[si].count() + chosen[si].folds();
        }
        if (total > ENTRY_BUDGET) {
            // farthest sections first, until it fits the budget
            final Integer[] farthest = new Integer[snapshot.length];
            for (int si = 0; si < snapshot.length; si++) farthest[si] = si;
            Arrays.sort(farthest, (a, b) -> Float.compare(distance[b], distance[a]));
            for (int r = 0; r < farthest.length && total > ENTRY_BUDGET; r++) {
                final int si = farthest[r];
                final Lights l = snapshot[si].coarse;
                final int now = chosen[si].count() + chosen[si].folds(), then = l.count() + l.folds();
                if (then >= now) continue;
                total += then - now;
                chosen[si] = l;
                coarse++;
            }
        }
        int lights = 0, folds = 0;
        for (final Lights l : chosen) {
            lights += l.count();
            folds += l.folds();
        }
        final float[] lf = new float[lights * 10];
        final int[] li = new int[lights * 2];
        final float[] lg = new float[folds * VkRtAreaGrid.FOLD];
        int n = 0, m = 0;
        for (int si = 0; si < snapshot.length; si++) {
            final SectionArea s = snapshot[si];
            final Lights l = chosen[si];
            final int ox = s.x << 4, oy = s.y << 4, oz = s.z << 4;
            for (int k = 0; k < l.count(); k++) {
                final int f = k * 10, reach = l.i[k * 2] & 0xFF;
                final float x = ox + l.f[f], y = oy + l.f[f + 1], z = oz + l.f[f + 2];
                final float ex = Math.abs(l.f[f + 3]) + Math.abs(l.f[f + 6]) + reach, ey = Math.abs(l.f[f + 4]) + Math.abs(l.f[f + 7]) + reach;
                final float ez = Math.abs(l.f[f + 5]) + Math.abs(l.f[f + 8]) + reach;
                if (x + ex < minX || x - ex >= maxX || z + ez < minZ || z - ez >= maxZ || y + ey < 0 || y - ey >= maxY) continue;
                System.arraycopy(l.f, f, lf, n * 10, 10);
                lf[n * 10] = x;
                lf[n * 10 + 1] = y;
                lf[n * 10 + 2] = z;
                li[n * 2] = l.i[k * 2];
                li[n * 2 + 1] = l.i[k * 2 + 1];
                n++;
            }
            for (int k = 0; k < l.folds(); k++) {
                final int g = k * VkRtAreaGrid.FOLD, reach = VkRtAreaGrid.reach(l.g[g]);
                if (ox + l.g[g + 14] + reach < minX || ox + l.g[g + 11] - reach >= maxX || oz + l.g[g + 16] + reach < minZ || oz + l.g[g + 13] - reach >= maxZ
                    || oy + l.g[g + 15] + reach < 0 || oy + l.g[g + 12] - reach >= maxY) continue;
                VkRtAreaGrid.clear(lg, m * VkRtAreaGrid.FOLD);
                VkRtAreaGrid.foldFold(lg, m * VkRtAreaGrid.FOLD, l.g, g, ox, oy, oz);
                m++;
            }
        }
        final VkRtAreaGrid.Input input = new VkRtAreaGrid.Input(lf, li, n, lg, m);
        final VkRtAreaGrid.Output out = VkRtAreaGrid.build(input, minX, minZ, GRID_XZ, GRID_Y, CELL, perCell, originX, originZ, false);
        final VkRtFarGrid.Output far = VkRt.packBounce() ? VkRtFarGrid.build(input, minX, minZ, FAR_GRID_XZ, FAR_GRID_Y, originX, originZ) : null;
        return new Built(out, far, minX, minZ, originX, originZ, buildEpoch, n + m, coarse, (System.nanoTime() - start) / 1e6);
    }

    private static void upload(Built built) {
        final int[] data = built.out.data, more = built.far == null ? new int[0] : built.far.data;
        // uvec4, so 16 byte aligned
        final long farAt = (data.length * 4L + 15) & ~15L, bytes = Math.max(4L, farAt + more.length * 4L);
        if (staging == null || staging.size < bytes) {
            final VkRtBuffer larger = VkRtBuffer.create(ctx, Math.max(bytes, staging == null ? 1L << 20 : staging.size * 2), VkRtBuffer.UPLOAD, true);
            if (staging != null) staging.destroy(vk);
            staging = larger;
        }
        MemoryUtil.memIntBuffer(staging.mapped, data.length).put(data);
        if (more.length > 0) MemoryUtil.memIntBuffer(staging.mapped + farAt, more.length).put(more);
        final VkRtBuffer buffer = takeBuffer(bytes);
        boolean submitted = false;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkRtBuffer.check(vkResetCommandBuffer(commands, 0), "vkResetCommandBuffer");
            VkRtBuffer.check(vkBeginCommandBuffer(commands, VkCommandBufferBeginInfo.calloc(stack).sType$Default().flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT)), "vkBeginCommandBuffer");
            vkCmdCopyBuffer(commands, staging.buffer, buffer.buffer, VkBufferCopy.calloc(1, stack).srcOffset(0).dstOffset(0).size(bytes));
            VkRtContext.barrier(commands, stack);
            VkRtBuffer.check(vkEndCommandBuffer(commands), "vkEndCommandBuffer");
            VkRtBuffer.check(vkResetFences(vk, fence), "vkResetFences");
            VkRtBuffer.check(ctx.submit(VkSubmitInfo.calloc(stack).sType$Default().pCommandBuffers(stack.pointers(commands)), fence), "vkQueueSubmit");
            submitted = true;
        } finally {
            if (!submitted) buffer.destroy(vk);
        }
        if (built.coarse > 0 && (lastBuilt == null || lastBuilt.coarse == 0)) {
            VkRt.LOG.info("area lights: more than {} lights and folds in range, the {} farthest sections are coarsened to their folds", ENTRY_BUDGET, built.coarse);
        }
        final VkRtAreaGrid.Output out = built.out;
        if (out.lostPairs != 0) VkRt.LOG.warn("area lights: {} light-cell pairs neither listed nor folded, a bug", out.lostPairs);
        job = new Grid(buffer, built.minX, built.minZ, built.originX, built.originZ, out.lights, out.cellsAt * 4L, out.indicesAt * 4L, out.aggregatesAt * 4L, out.aggregates,
            built.far == null ? null : new Far(farAt, farAt + built.far.cellsAt * 4L, farAt + built.far.indicesAt * 4L, built.far.minX, built.far.minZ, built.far.counts));
        jobInFlight = true;
        jobEpoch = built.epoch;
        lastBuilt = built;
    }

    private static void publish() {
        jobInFlight = false;
        if (jobEpoch != epoch) {
            graveyard.add(new Dead(job.buffer, tick + VkRtRetired.KEEP_FRAMES));
        } else {
            if (published != null) graveyard.add(new Dead(published.buffer, tick + VkRtRetired.KEEP_FRAMES));
            published = job;
            if (VkRt.packBounce()) VkRtBounce.lampListsPublished();
        }
        job = null;
    }

    private static void bury() {
        while (!graveyard.isEmpty() && graveyard.peek().dieAt() <= tick) {
            final VkRtBuffer buffer = graveyard.poll().buffer();
            if (spare.size() < SPARE_BUFFERS) spare.add(buffer);
            else buffer.destroy(vk);
        }
    }

    private static VkRtBuffer takeBuffer(long bytes) {
        final VkRtBuffer buffer = spare.poll();
        if (buffer != null && buffer.size >= bytes) return buffer;
        if (buffer != null) buffer.destroy(vk);
        // headroom for a few more lights
        return VkRtBuffer.create(ctx, Math.max(bytes + bytes / 2, 1L << 16), VkRtBuffer.RECORDS, false);
    }

    private static void dropDisposed() {
        for (final ObjectIterator<SectionArea> it = sections.values().iterator(); it.hasNext(); ) {
            final SectionArea section = it.next();
            if (section.render.isDisposed()) {
                it.remove();
                changed(section.x, section.y, section.z, section, null);
            }
        }
    }

    private static void init() {
        ctx = VkRt.context();
        vk = ctx.device;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            final LongBuffer pHandle = stack.mallocLong(1);
            VkRtBuffer.check(vkCreateCommandPool(vk, VkCommandPoolCreateInfo.calloc(stack).sType$Default()
                .flags(VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT).queueFamilyIndex(ctx.queueFamily), null, pHandle), "vkCreateCommandPool");
            commandPool = pHandle.get(0);
            final PointerBuffer pCommands = stack.mallocPointer(1);
            VkRtBuffer.check(vkAllocateCommandBuffers(vk, VkCommandBufferAllocateInfo.calloc(stack).sType$Default()
                .commandPool(commandPool).level(VK_COMMAND_BUFFER_LEVEL_PRIMARY).commandBufferCount(1), pCommands), "vkAllocateCommandBuffers");
            commands = new VkCommandBuffer(pCommands.get(0), vk);
            VkRtBuffer.check(vkCreateFence(vk, VkFenceCreateInfo.calloc(stack).sType$Default(), null, pHandle), "vkCreateFence");
            fence = pHandle.get(0);
        }
    }

    private static long key(int x, int y, int z) {
        return ((long) (x & 0x3FFFFF) << 42) | ((long) (y & 0xFFFFF) << 22) | (z & 0x3FFFFF);
    }

    // Starts over, what the GPU may still read is freed later
    static void retire() {
        if (building != null) {
            building.cancel(false);
            building = null;
        }
        if (ctx != null) {
            final ArrayList<VkRtBuffer> buffers = new ArrayList<>(spare);
            for (final Dead dead : graveyard) buffers.add(dead.buffer());
            if (job != null) buffers.add(job.buffer);
            if (published != null) buffers.add(published.buffer);
            if (staging != null) buffers.add(staging);
            final VkDevice device = vk;
            final long oldFence = fence, oldPool = commandPool;
            VkRtRetired.add(device, jobInFlight ? oldFence : 0, () -> {
                for (final VkRtBuffer buffer : buffers) buffer.destroy(device);
                vkDestroyFence(device, oldFence, null);
                vkDestroyCommandPool(device, oldPool, null);
            });
        }
        sections.clear();
        graveyard.clear();
        spare.clear();
        job = published = null;
        staging = null;
        jobInFlight = failed = false;
        dirty = true;
        builtCenterX = Integer.MIN_VALUE;
        epoch++;
        ctx = null;
        vk = null;
    }
}
