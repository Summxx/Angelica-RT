package com.gtnewhorizons.angelica.sdlgpu.rt;

import com.gtnewhorizons.angelica.glsm.rt.RayTracing;
import com.gtnewhorizons.angelica.glsm.shader.SpirvCompiler;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.Long2IntMap;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import org.embeddedt.embeddium.impl.render.chunk.RenderSection;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.util.shaderc.Shaderc;
import org.lwjgl.vulkan.VkBufferCopy;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkCommandBufferAllocateInfo;
import org.lwjgl.vulkan.VkCommandBufferBeginInfo;
import org.lwjgl.vulkan.VkCommandPoolCreateInfo;
import org.lwjgl.vulkan.VkComputePipelineCreateInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkFenceCreateInfo;
import org.lwjgl.vulkan.VkMemoryBarrier;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties;
import org.lwjgl.vulkan.VkPipelineLayoutCreateInfo;
import org.lwjgl.vulkan.VkPushConstantRange;
import org.lwjgl.vulkan.VkQueryPoolCreateInfo;
import org.lwjgl.vulkan.VkShaderModuleCreateInfo;
import org.lwjgl.vulkan.VkSubmitInfo;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.LongBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.lwjgl.system.MemoryUtil.*;
import static org.lwjgl.vulkan.VK10.*;

/**
 * Bounce light of a pack: a light meter for each block of air next to a surface (a cell), kept in the world. A section's cells are a
 * page. bounce.csh fills them with rays, a few pages a frame, and only while something changes. Client thread,
 * except for beginSection, quad and endSection: those run where the section is decoded, one section at a time.
 */
final class VkRtBounce {
    private static final String SHADER = "/assets/angelica/shaders/sdlgpu/rt/bounce.csh";
    // in the shader too
    private static final int CELL_BYTES = 112, MAP_BYTES = 8192, PAGES = 4096, PAGES_BYTES = PAGES * 16, SCENE_BYTES = 96, PUSH_BYTES = 64;
    private static final int COPY = 0, DIRECT = 1, BOUNCE = 2;
    private static final String[] JOBS = { "COPY", "DIRECT", "BOUNCE" };
    // sections each way around the camera's. The pages wrap around after 16
    private static final int RANGE = RayTracing.setting(RayTracing.BOUNCE_RANGE_KEY, 7, 2, 7);
    // a change reaches this many sections
    private static final int REACH = 2;
    // sets of rays, in the shader too. The first one goes round until the light has settled, the others make it smooth
    private static final int PHASES = 4;
    // how much the light to show moves in a check
    private static final float IDLE_SHARE = 1f / 8f;
    // GPU time to spend in a frame while something changes, in 1/100 ms. Up to three times as much in a new place, until each page has had
    // its first light
    private static final int SPEND = RayTracing.setting(RayTracing.BOUNCE_SPEND_KEY, 40, 5, 1000);
    // What a side costs in the light of the lamps: at all, in lamps. What a page costs at all, in cells
    private static final int SIDE_COST = 16, PAGE_COST = 32;
    // Smallest piece of a page's list of sides
    private static final int PIECE = 32;
    private static final int NEW_PAGES = 8, NEW_CELLS = 4096;
    // pages looked at in a frame for one whose neighbours are done
    private static final int LOOKS = 64;
    // Sections arrive one by one, and each one changes the light of the pages around: wait until nothing has for a while, but not for
    // ever. The first change after a quiet time shows at once near the camera
    private static final long QUIET_NANOS = 250_000_000L, LONGEST_WAIT_NANOS = 2_000_000_000L, CALM_NANOS = 1_000_000_000L;
    private static final int AT_ONCE = 2;
    // pages up to this many sections away have the first two thirds of it
    private static final int CLOSE = 3;
    private static final int CROWD = 200;
    // now and then a page is done again though nothing near it changed: light comes from further than REACH too
    // Each round that finds nothing makes the next one slower
    private static final int IDLE_FRAMES = 8, IDLE_FRAMES_MOST = 64, IDLE_NANOS = 100_000;
    // Blinking machines and lamps. The first changes of a section show at once, then it has to hold still for longer each time, or a look
    // is taken after the longest
    private static final int BLINKS = 3, BLINKS_MOST = 8;
    private static final long BLINK_NANOS = 500_000_000L, BLINK_FORGET_NANOS = 30_000_000_000L, BLINK_LONGEST_NANOS = 60_000_000_000L;

    // What a section's surfaces add to the cells of its own and the six sections around it: place | side << 12 | plane << 15 | area << 19 | sky << 23
    // shape: hash of where the quads are, look: with their colours
    record Source(RenderSection render, int x, int y, int z, int[][] sides, long shape, long look, long decodeMicros) {}

    private static final class Page {
        int x, y, z;
        long alloc, bytes, address;
        int cells, sides;
        // place and planes of each cell
        int[] list;
        // still to do: light of the lamps, another round of bounces, sets of rays that make it smooth
        boolean direct, settle;
        int smooth;
        // direct: done up to this side, and whether something changed meanwhile
        int from;
        boolean again;
        // when it changed: last, for the first time since its light was right. When its light was right
        long touched, dirty, right;
        // the work under way
        long worked;
        int phase;
        float share;
        float distance;
    }

    // Some sides of a page
    private record Part(Page page, int from, int to) {}

    /** Changes of one section that came again and again */
    private static final class Blink {
        long last, due, first;
        int times, reach;
        // the state the light was worked out for
        Object shown;
    }

    private record Dead(Page page, VkRtBuffer table, long dieAt) {}

    // One submit. Several may be on their way: they run in line with the pictures, so the GPU is a few frames behind
    private static final class Job {
        VkCommandBuffer commands;
        long fence;
        int query;
        VkRtBuffer staging, scene;
        // a word per page of bounce, set when its light still moves
        VkRtBuffer moved;
        final ArrayList<Page> bounce = new ArrayList<>();
        boolean running;
        int epoch;
        // that much work, when its time is taken
        boolean timed;
        double lampWork, bounceWork;
    }

    private static final int JOBS_RUNNING = 4;
    // One job in so many waits until the picture before it is done, and takes the time. The others run beside it, that costs less but
    // says nothing about how much there is to do
    private static final int TIMED = 8, STAMPS = 3;

    private record Pipelines(VkDevice vk, long layout, long[] jobs) {}

    private static final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        final Thread t = new Thread(r, "Angelica-VKRT-bounce");
        t.setDaemon(true);
        return t;
    });

    private static VkRtContext ctx;
    private static VkDevice vk;
    private static VkRtArena arena;
    private static long commandPool;
    private static long queries;
    private static float nanosPerTick;
    // oldest first from next on
    private static Job[] jobs;
    private static int next;
    private static int submits;
    // stays while the device does
    private static Pipelines pipelines;
    private static Future<Pipelines> compiling;

    private static final Long2ObjectOpenHashMap<Source> sources = new Long2ObjectOpenHashMap<>();
    // sections whose cells changed
    private static final LongLinkedOpenHashSet stale = new LongLinkedOpenHashSet();
    // sections that changed, until rays meet them, and the ones whose lamps did, until the lists have them
    private static final LongOpenHashSet changed = new LongOpenHashSet(), recolored = new LongOpenHashSet();
    // with how far their light goes, in blocks
    private static final Long2IntOpenHashMap lampsNext = new Long2IntOpenHashMap(), lampsBuilding = new Long2IntOpenHashMap();
    private static final Long2ObjectOpenHashMap<Blink> blinkingLamps = new Long2ObjectOpenHashMap<>(), blinkingColors = new Long2ObjectOpenHashMap<>();
    private static final Page[] pages = new Page[PAGES];
    // nearest first
    private static Page[] order = new Page[0];
    private static boolean unordered;
    private static int closeCursor, cursor, smoothCursor, idleCursor, idlePhase, idleFrames = IDLE_FRAMES;
    private static int cameraX = Integer.MIN_VALUE, cameraY, cameraZ;

    private static final ArrayDeque<Dead> graveyard = new ArrayDeque<>();
    private static final ArrayDeque<VkRtBuffer> spare = new ArrayDeque<>();
    private static VkRtBuffer published;
    // replaced, but the published table still has them
    private static final ArrayList<Page> replaced = new ArrayList<>();
    private static int epoch;
    private static boolean tableStale;
    private static volatile boolean failed;
    private static long tick;
    // for a lamp of a side, and for the bounce rays of a cell
    private static double nanosPerLamp = 0.4, nanosPerCell = 120;
    private static double lastMs;
    private static long filledSince;

    // The section being decoded. found: by side, place and direction
    private static int[] found;
    private static final IntArrayList touched = new IntArrayList();
    private static long look, shape;
    private static boolean collecting;
    private static long sectionStart;

    private VkRtBounce() {}

    static long address() {
        return published == null ? 0 : published.address;
    }

    // ---------------------------------------------------------------- what the terrain tells

    static void beginSection() {
        if (found == null) found = new int[7 * 4096 * 6];
        look = shape = 0;
        // left by a section that failed on the way
        for (int i = 0; i < touched.size(); i++) found[touched.getInt(i)] = 0;
        touched.clear();
        collecting = !failed;
        sectionStart = System.nanoTime();
    }

    // One decoded quad, section relative. sky: 0 to 15, albedo: see VkRtTerrain.look
    static void quad(float[] q, float[] n, int sky, int albedo) {
        if (!collecting) return;
        final float ax = Math.abs(n[0]), ay = Math.abs(n[1]), az = Math.abs(n[2]);
        final int a = ax >= ay && ax >= az ? 0 : ay >= az ? 1 : 2, u = a == 0 ? 2 : 0, v = a == 1 ? 2 : 1;
        final int side = a * 2 + (n[a] < 0f ? 1 : 0);
        final float at = (q[a] + q[3 + a] + q[6 + a] + q[9 + a]) * 0.25f;
        final int block = floor(at + n[a] * 0.01f);
        final float in = Math.max(0f, Math.min(1f, at - block)) * 15f;
        // never inside the block it belongs to
        final int plane = (side & 1) == 0 ? (int) Math.ceil(in - 1e-3f) : (int) Math.floor(in + 1e-3f);
        float loU = Math.min(Math.min(q[u], q[3 + u]), Math.min(q[6 + u], q[9 + u])), hiU = Math.max(Math.max(q[u], q[3 + u]), Math.max(q[6 + u], q[9 + u]));
        float loV = Math.min(Math.min(q[v], q[3 + v]), Math.min(q[6 + v], q[9 + v])), hiV = Math.max(Math.max(q[v], q[3 + v]), Math.max(q[6 + v], q[9 + v]));
        // also false for NaN
        if (!(at > -15f && at < 31f && hiU > -1f && loU < 17f && hiV > -1f && loV < 17f)) return;
        // thinner than the margin: the block its middle is in
        final int u0 = Math.max(floor(Math.min(loU + 0.01f, (loU + hiU) * 0.5f)), -1), u1 = Math.min(floor(Math.max(hiU - 0.01f, (loU + hiU) * 0.5f)), 16);
        final int v0 = Math.max(floor(Math.min(loV + 0.01f, (loV + hiV) * 0.5f)), -1), v1 = Math.min(floor(Math.max(hiV - 0.01f, (loV + hiV) * 0.5f)), 16);
        for (int cv = v0; cv <= v1; cv++) {
            for (int cu = u0; cu <= u1; cu++) {
                final float area = (Math.min(hiU, cu + 1) - Math.max(loU, cu)) * (Math.min(hiV, cv + 1) - Math.max(loV, cv));
                add(a == 0 ? block : cu, a == 1 ? block : cv, a == 2 ? block : a == 0 ? cu : cv, side, plane, Math.max(0, Math.min(15, Math.round(area * 15f))), sky);
            }
        }
        // the same for any order of the quads
        long h = (long) Math.round(q[0] * 64f) * 0x9E3779B97F4A7C15L ^ (long) Math.round(q[1] * 64f) * 0xC2B2AE3D27D4EB4FL ^ (long) Math.round(q[2] * 64f) * 0x165667B19E3779F9L;
        h = (h ^ h >>> 29 ^ Math.round(q[6] * 64f) * 31L ^ Math.round(q[7] * 64f) * 961L ^ Math.round(q[8] * 64f) * 29791L ^ (long) (albedo & 0xE000) << 40 ^ side) * 0x94D049BB133111EBL;
        h ^= h >>> 31;
        shape += h;
        h = (h ^ albedo & 0xEEE) * 0x9E3779B97F4A7C15L;
        look += h ^ h >>> 29;
    }

    private static int floor(float f) {
        final int i = (int) f;
        return f < i ? i - 1 : i;
    }

    private static void add(int x, int y, int z, int side, int plane, int area, int sky) {
        final int ox = x < 0 ? 2 : x > 15 ? 1 : 0, oy = y < 0 ? 4 : y > 15 ? 3 : 0, oz = z < 0 ? 6 : z > 15 ? 5 : 0;
        // over an edge of the section: a neighbour's own surfaces give that cell what it needs
        if ((ox == 0 ? 0 : 1) + (oy == 0 ? 0 : 1) + (oz == 0 ? 0 : 1) > 1) return;
        final int place = x & 15 | (z & 15) << 4 | (y & 15) << 8;
        final int at = ((ox + oy + oz) * 4096 + place) * 6 + side;
        final int now = 1 << 31 | place | side << 12 | plane << 15 | area << 19 | sky << 23, before = found[at];
        if (before == 0) touched.add(at);
        else if ((before >>> 19 & 15) >= area) return;
        found[at] = now;
    }

    // Null without surfaces
    static Source endSection(RenderSection render) {
        if (!collecting) return null;
        collecting = false;
        if (touched.isEmpty()) return null;
        final int[] count = new int[7];
        for (int i = 0; i < touched.size(); i++) count[touched.getInt(i) / (4096 * 6)]++;
        final int[][] sides = new int[7][];
        for (int s = 0; s < 7; s++) if (count[s] > 0) sides[s] = new int[count[s]];
        Arrays.fill(count, 0);
        for (int i = 0; i < touched.size(); i++) {
            final int at = touched.getInt(i), s = at / (4096 * 6);
            sides[s][count[s]++] = found[at];
            found[at] = 0;
        }
        touched.clear();
        for (final int[] s : sides) if (s != null) Arrays.sort(s);
        return new Source(render, render.getChunkX(), render.getChunkY(), render.getChunkZ(), sides, shape, look, (System.nanoTime() - sectionStart) / 1000);
    }

    // Client thread: replaces what the section adds to the cells
    static void publishSection(RenderSection render, Source now) {
        if (failed) return;
        final long key = key(render.getChunkX(), render.getChunkY(), render.getChunkZ());
        final Source old = sources.get(key);
        if (now == null) {
            if (old != null) drop(key, old);
            return;
        }
        sources.put(key, now);
        final int[][] sides = now.sides;
        boolean same = old != null && old.shape == now.shape;
        for (int s = 0; s < 7; s++) {
            if (old != null && Arrays.equals(old.sides[s], sides[s])) continue;
            if (old == null && sides[s] == null) continue;
            same = false;
            stale.add(beside(now, s));
        }
        if (!same) changed.add(key);
        else if (old.look != now.look) recolored.add(key);
        counted[SECTIONS]++;
        counted[DECODE_US] += now.decodeMicros;
    }

    private static void drop(long key, Source old) {
        sources.remove(key);
        for (int s = 0; s < 7; s++) if (old.sides[s] != null) stale.add(beside(old, s));
        changed.add(key);
    }

    // Rays meet this section's newest mesh from now on
    static void traced(int x, int y, int z) {
        final long key = key(x, y, z);
        final boolean colors = recolored.remove(key);
        if (changed.remove(key)) {
            counted[CHANGED]++;
            // whatever blinked there, this is something else
            blinkingColors.remove(key);
            around(x, y, z, REACH, true);
            if (VkRt.packStored()) VkRtSpots.sectionChanged(x, y, z, 0f);
        } else if (colors) {
            counted[RECOLORED]++;
            // what comes back from it reaches the next pages by itself, if it can be seen there
            if (blinks(blinkingColors, key, 1, lookOf(key))) around(x, y, z, 1, false);
        }
    }

    // reach: how far the light goes of what changed, in blocks
    static void lampsChanged(int x, int y, int z, int reach) {
        if (reach == 0) return;
        final long key = key(x, y, z);
        lampsNext.put(key, Math.max(lampsNext.get(key), reach));
    }

    static void lampListsBuilding() {
        for (final Long2IntMap.Entry lamp : lampsNext.long2IntEntrySet()) {
            lampsBuilding.put(lamp.getLongKey(), Math.max(lampsBuilding.get(lamp.getLongKey()), lamp.getIntValue()));
        }
        lampsNext.clear();
    }

    static void lampListsPublished() {
        for (final Long2IntMap.Entry lamp : lampsBuilding.long2IntEntrySet()) {
            final long key = lamp.getLongKey();
            counted[LAMPS]++;
            final int reach = (lamp.getIntValue() + 15) / 16;
            if (VkRt.packStored()) VkRtSpots.sectionChanged(keyX(key), keyY(key), keyZ(key), Math.min(lamp.getIntValue(), 31));
            if (blinks(blinkingLamps, key, reach, VkRtAreaLights.lampsOf(keyX(key), keyY(key), keyZ(key)))) around(keyX(key), keyY(key), keyZ(key), reach, true);
        }
        lampsBuilding.clear();
    }

    private static Object lookOf(long key) {
        final Source source = sources.get(key);
        return source == null ? null : source.look;
    }

    // True when the change shows at once. Else it waits for blinksDue
    private static boolean blinks(Long2ObjectOpenHashMap<Blink> blinking, long key, int reach, Object now) {
        final long time = System.nanoTime();
        Blink blink = blinking.get(key);
        if (blink == null) {
            blinking.put(key, blink = new Blink());
        } else {
            blink.times = (int) Math.max(0, blink.times - (time - blink.last) / BLINK_FORGET_NANOS);
            // back to what is shown before that changed
            if (blink.due == 0 && Objects.equals(blink.shown, now) && blink.times > 0) return false;
        }
        blink.last = time;
        blink.times = Math.min(blink.times + 1, BLINKS_MOST);
        if (blink.times <= BLINKS && blink.due == 0) {
            blink.shown = now;
            return true;
        }
        if (blink.due == 0) {
            blink.first = time;
            blink.reach = 0;
        }
        blink.reach = Math.max(blink.reach, reach);
        blink.due = Math.min(time + (BLINK_NANOS << Math.max(0, blink.times - BLINKS)), blink.first + BLINK_LONGEST_NANOS);
        return false;
    }

    private static void blinksDue() {
        final long time = System.nanoTime();
        for (int kind = 0; kind < 2; kind++) {
            final boolean lamps = kind == 0;
            for (final ObjectIterator<Long2ObjectMap.Entry<Blink>> it = (lamps ? blinkingLamps : blinkingColors).long2ObjectEntrySet().fastIterator(); it.hasNext(); ) {
                final Long2ObjectMap.Entry<Blink> entry = it.next();
                final Blink blink = entry.getValue();
                if (blink.due == 0) {
                    if (time - blink.last > BLINKS_MOST * BLINK_FORGET_NANOS) it.remove();
                    continue;
                }
                if (blink.due > time) continue;
                blink.due = 0;
                final long key = entry.getLongKey();
                final Object now = lamps ? VkRtAreaLights.lampsOf(keyX(key), keyY(key), keyZ(key)) : lookOf(key);
                if (Objects.equals(blink.shown, now)) continue;
                blink.shown = now;
                counted[BLINKED]++;
                around(keyX(key), keyY(key), keyZ(key), blink.reach, lamps);
            }
        }
    }

    // Light around a section has to be worked out again
    private static void around(int x, int y, int z, int reach, boolean direct) {
        final long now = System.nanoTime();
        for (int dy = -reach; dy <= reach; dy++) {
            for (int dz = -reach; dz <= reach; dz++) {
                for (int dx = -reach; dx <= reach; dx++) {
                    final Page page = page(x + dx, y + dy, z + dz);
                    if (page == null) continue;
                    if (direct) {
                        if (!page.direct) page.dirty = now;
                        page.direct = true;
                        page.touched = now;
                        page.again |= page.from > 0;
                    }
                    page.settle = true;
                    page.smooth = PHASES - 1;
                }
            }
        }
    }

    private static Page page(int x, int y, int z) {
        if (y < 0 || y > 15) return null;
        final Page page = pages[slot(x, y, z)];
        return page != null && page.x == x && page.z == z ? page : null;
    }

    // Worth working out the light of the lamps: not when the next change is about to come
    private static boolean settledDown(Page page, long now) {
        return page.from > 0 || page.distance <= AT_ONCE * AT_ONCE && now - page.right > CALM_NANOS || now - page.touched > QUIET_NANOS || now - page.dirty > LONGEST_WAIT_NANOS;
    }

    // Light next to it is still on its way
    private static boolean restless(Page p) {
        for (int dy = -1; dy <= 1; dy++) {
            for (int dz = -1; dz <= 1; dz++) {
                for (int dx = -1; dx <= 1; dx++) {
                    final Page page = page(p.x + dx, p.y + dy, p.z + dz);
                    if (page != null && (page.settle || page.worked == tick)) return true;
                }
            }
        }
        return false;
    }

    // ---------------------------------------------------------------- once a frame

    // What it did in the last seconds, for the log with -Dangelica.vkrt.debug=true
    private static final boolean COUNT = Boolean.getBoolean(RayTracing.DEBUG_KEY);
    private static final int FRAMES = 0, SUBMITS = 1, NEW = 2, DIRECT_PAGES = 3, SETTLE_PAGES = 4, SMOOTH_PAGES = 5, IDLE_PAGES = 6, CELLS = 7, GPU_US = 8, CPU_US = 9, SECTIONS = 10,
        CHANGED = 11, LAMPS = 12, DECODE_US = 13, WOKEN = 14, RECOLORED = 15, BLINKED = 16;
    private static final String[] COUNTED = { "frames", "jobs", "new pages", "direct", "settle", "smooth", "idle", "cells", "gpu us", "cpu us", "sections", "changed", "lamps", "decode us", "woken", "recolored", "blinked" };
    private static final long[] counted = new long[COUNTED.length];
    private static long countedSince;

    private static void report() {
        final long now = System.nanoTime();
        if (now - countedSince < 5_000_000_000L) return;
        countedSince = now;
        final StringBuilder text = new StringBuilder("bounce light, 5 s:");
        for (int i = 0; i < COUNTED.length; i++) text.append(' ').append(counted[i]).append(' ').append(COUNTED[i]).append(i < COUNTED.length - 1 ? "," : "");
        VkRt.LOG.info(String.format(Locale.ROOT, "%s, %.3f ns a lamp, %.0f a cell; %s", text, nanosPerLamp, nanosPerCell, stats()));
        Arrays.fill(counted, 0);
    }

    static void frame(double x, double y, double z) {
        final long start = System.nanoTime();
        work(x, y, z);
        counted[FRAMES]++;
        counted[CPU_US] += (System.nanoTime() - start) / 1000;
        if (COUNT) report();
    }

    private static void work(double x, double y, double z) {
        if (failed) return;
        try {
            if (ctx == null) init();
            tick++;
            for (int i = 0; i < JOBS_RUNNING; i++) {
                final Job job = jobs[(next + i) % JOBS_RUNNING];
                if (job.running && vkGetFenceStatus(vk, job.fence) == VK_SUCCESS) finish(job);
            }
            bury();
            if ((tick & 31) == 0) dropDisposed();
            if ((tick & 7) == 0) blinksDue();
            if (jobs[next].running || !ready() || !VkRtTerrain.originSet()) return;
            final int sx = Math.floorDiv((int) Math.floor(x), 16), sy = Math.floorDiv((int) Math.floor(y), 16), sz = Math.floorDiv((int) Math.floor(z), 16);
            if (sx != cameraX || sy != cameraY || sz != cameraZ) moved(sx, sy, sz);
            startJob();
        } catch (Throwable t) {
            stop(t);
        }
    }

    private static void stop(Throwable t) {
        failed = true;
        if (published != null) graveyard.add(new Dead(null, published, tick + VkRtRetired.KEEP_FRAMES));
        published = null;
        sources.clear();
        stale.clear();
        VkRt.LOG.error("bounce light: stopped after an error", t);
    }

    private static boolean ready() throws Exception {
        if (pipelines != null) return true;
        if (compiling == null) {
            final VkDevice device = vk;
            compiling = worker.submit(() -> compile(device));
        }
        if (!compiling.isDone()) return false;
        final Future<Pipelines> done = compiling;
        // compiled again after an error
        compiling = null;
        pipelines = done.get();
        return true;
    }

    private static void moved(int sx, int sy, int sz) {
        cameraX = sx;
        cameraY = sy;
        cameraZ = sz;
        unordered = true;
        for (int i = 0; i < PAGES; i++) {
            if (pages[i] != null && !near(pages[i].x, pages[i].z)) remove(i);
        }
        for (final Source source : sources.values()) {
            for (int s = 0; s < 7; s++) {
                if (source.sides[s] == null) continue;
                final long key = beside(source, s);
                if (near(keyX(key), keyZ(key)) && keyY(key) >= 0 && keyY(key) < 16 && pages[slot(keyX(key), keyY(key), keyZ(key))] == null) stale.add(key);
            }
        }
    }

    private static boolean near(int x, int z) {
        return Math.abs(x - cameraX) <= RANGE && Math.abs(z - cameraZ) <= RANGE;
    }

    // The pack may read it until the next table is out
    private static void remove(int slot) {
        replaced.add(pages[slot]);
        pages[slot] = null;
        tableStale = unordered = true;
    }

    private static void startJob() {
        final long tlas = VkRtTerrain.tlasAddress();
        final VkRtAreaLights.Grid grid = VkRtAreaLights.grid();
        if (tlas == 0 || grid == null || grid.far() == null) return;

        // new pages, and the ones they replace
        final ArrayList<Page> fresh = new ArrayList<>(), before = new ArrayList<>();
        final ArrayList<int[]> lists = new ArrayList<>();
        int cells = 0;
        while (!stale.isEmpty() && fresh.size() < NEW_PAGES && cells < NEW_CELLS) {
            final long key = stale.removeFirstLong();
            final int x = keyX(key), y = keyY(key), z = keyZ(key);
            if (y < 0 || y > 15 || !near(x, z)) continue;
            final int slot = slot(x, y, z);
            final Page old = pages[slot];
            final int[] list = cellsOf(x, y, z);
            if (list.length == 0) {
                if (old != null) remove(slot);
                continue;
            }
            // only the sky light there, or nothing at all
            final boolean sameSides = old != null && sameSides(old.list, list);
            if (sameSides && Arrays.equals(old.list, list)) continue;
            final Page page = new Page();
            page.x = x;
            page.y = y;
            page.z = z;
            page.cells = list.length / 2;
            page.list = list;
            for (int c = 0; c < page.cells; c++) page.sides += Integer.bitCount(list[c * 2] >>> 12 & 63);
            page.bytes = MAP_BYTES + (long) page.cells * CELL_BYTES + (page.sides + 1 & ~1) * 2L;
            page.alloc = arena.alloc(page.bytes);
            page.address = arena.address(page.alloc);
            page.direct = !sameSides || old.direct;
            page.settle = true;
            page.touched = page.dirty = System.nanoTime();
            page.right = old != null ? old.right : page.touched - 2 * CALM_NANOS;
            page.smooth = PHASES - 1;
            if (old != null) replaced.add(old);
            pages[slot] = page;
            fresh.add(page);
            before.add(old);
            lists.add(list);
            cells += page.cells;
            tableStale = unordered = true;
        }
        if (unordered) sort();

        // work for this frame: light of the lamps first, nearest pages first. Then bounces, in turns. Then what makes them smooth
        final ArrayList<Part> direct = new ArrayList<>();
        final ArrayList<Page> bounce = new ArrayList<>();
        final long now = System.nanoTime();
        int first = 0, close = 0;
        for (final Page page : order) {
            if (page.direct) first++;
            if (page.distance <= CLOSE * CLOSE) close++;
        }
        final double budget = SPEND * 1e4 * (1 + 2 * Math.min(first, CROWD) / (double) CROWD);
        double spent = 0, lampWork = 0;
        boolean waiting = false;
        for (final Page page : order) {
            if (spent >= budget) break;
            if (!page.direct) continue;
            if (!settledDown(page, now)) {
                waiting = true;
                continue;
            }
            final double each = sideCost(grid, page) * nanosPerLamp;
            final int to = Math.min(page.sides, page.from + Math.max(PIECE, (int) ((budget - spent) / each) & -PIECE));
            direct.add(new Part(page, page.from, to));
            lampWork += (to - page.from) * sideCost(grid, page);
            spent += (to - page.from) * each;
            page.from = to;
            if (to < page.sides) continue;
            page.from = 0;
            page.direct = page.again;
            page.again = false;
            page.right = page.dirty = now;
        }
        for (int i = 0; i < close && spent < budget * 2 / 3; i++) {
            if (closeCursor >= close) closeCursor = 0;
            spent += settle(bounce, order[closeCursor++]);
        }
        for (int i = 0; i < order.length && spent < budget; i++) {
            if (cursor >= order.length) cursor = 0;
            spent += settle(bounce, order[cursor++]);
        }
        for (int i = 0, looks = 0; i < order.length && spent < budget && looks < LOOKS; i++) {
            if (smoothCursor >= order.length) smoothCursor = 0;
            final Page page = order[smoothCursor++];
            if (page.smooth == 0 || page.worked == tick) continue;
            looks++;
            waiting = true;
            if (restless(page)) continue;
            final int phase = PHASES - page.smooth--;
            counted[SMOOTH_PAGES]++;
            spent += work(bounce, page, phase, 1f / (phase + 1));
        }
        if (spent == 0 && !waiting && order.length > 0) {
            if (filledSince != 0) {
                VkRt.LOG.debug("bounce light: {} pages up to date after {} ms", order.length, (System.nanoTime() - filledSince) / 1_000_000);
                if (COUNT) VkRt.LOG.info("bounce light: {} pages up to date after {} ms", order.length, (System.nanoTime() - filledSince) / 1_000_000);
                filledSince = 0;
            }
            if (tick % idleFrames == 0) {
                for (int i = 0; i < order.length && spent < IDLE_NANOS; i++) {
                    if (idleCursor >= order.length) {
                        idleCursor = 0;
                        idlePhase = (idlePhase + 1) % PHASES;
                        if (idlePhase == 0) idleFrames = Math.min(IDLE_FRAMES_MOST, idleFrames * 2);
                    }
                    final Page page = order[idleCursor++];
                    if (idlePhase == 0) {
                        direct.add(new Part(page, 0, page.sides));
                        lampWork += page.sides * sideCost(grid, page);
                        spent += page.sides * sideCost(grid, page) * nanosPerLamp;
                    }
                    counted[IDLE_PAGES]++;
                    spent += work(bounce, page, idlePhase, IDLE_SHARE);
                }
            }
        } else {
            idleFrames = IDLE_FRAMES;
            if (filledSince == 0) filledSince = now;
        }
        if (spent == 0 && !tableStale) return;
        final Job job = jobs[next];
        next = (next + 1) % JOBS_RUNNING;
        job.bounce.clear();
        job.bounce.addAll(bounce);
        job.lampWork = lampWork;
        job.bounceWork = 0;
        for (final Page page : bounce) job.bounceWork += page.cells + PAGE_COST;
        job.timed = submits++ % TIMED == 0 && fresh.isEmpty() && spent > 0;
        record(job, tlas, grid, fresh, before, lists, direct);
        counted[SUBMITS]++;
        counted[NEW] += fresh.size();
        counted[DIRECT_PAGES] += direct.size();
    }

    // The same surfaces, whatever light the sky gives them
    private static boolean sameSides(int[] a, int[] b) {
        if (a.length != b.length) return false;
        for (int i = 0; i < a.length; i++) if (((i & 1) == 0 ? (a[i] ^ b[i]) & 0x3FFFF : a[i] ^ b[i]) != 0) return false;
        return true;
    }

    // The nanoseconds it will take
    private static double settle(ArrayList<Page> bounce, Page page) {
        if (!page.settle || page.direct) return 0;
        page.settle = false;
        counted[SETTLE_PAGES]++;
        return work(bounce, page, 0, 0f);
    }

    private static int sideCost(VkRtAreaLights.Grid grid, Page page) {
        return SIDE_COST + grid.far().count(page.x, page.y, page.z);
    }

    private static double work(ArrayList<Page> bounce, Page page, int phase, float share) {
        page.worked = tick;
        page.phase = phase;
        page.share = share;
        bounce.add(page);
        counted[CELLS] += page.cells;
        return (page.cells + PAGE_COST) * nanosPerCell;
    }

    private static void record(Job job, long tlas, VkRtAreaLights.Grid grid, ArrayList<Page> fresh, ArrayList<Page> before, ArrayList<int[]> lists, ArrayList<Part> direct) {
        long bytes = PAGES_BYTES;
        for (final Page page : fresh) bytes += MAP_BYTES + page.list.length * 4L + (page.sides + 1 & ~1) * 2L;
        if (job.staging == null || job.staging.size < bytes) {
            final long size = Math.max(bytes, job.staging == null ? 1L << 18 : job.staging.size * 2);
            if (job.staging != null) job.staging.destroy(vk);
            job.staging = null;
            job.staging = VkRtBuffer.create(ctx, size, VkRtBuffer.UPLOAD | VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, true);
        }
        final VkRtBuffer staging = job.staging;
        final VkCommandBuffer commands = job.commands;
        final boolean newTable = tableStale || published == null;
        VkRtBuffer table = published;
        if (newTable) {
            table = spare.isEmpty() ? VkRtBuffer.create(ctx, PAGES_BYTES, VkRtBuffer.RECORDS, false) : spare.poll();
            memSet(staging.mapped, 0, PAGES_BYTES);
            for (int i = 0; i < PAGES; i++) {
                if (pages[i] == null) continue;
                memPutLong(staging.mapped + i * 16L, pages[i].address);
                memPutInt(staging.mapped + i * 16L + 8, pages[i].x - (VkRtTerrain.originX() >> 4) & 0xFFFF | pages[i].z - (VkRtTerrain.originZ() >> 4) << 16);
            }
        }
        boolean submitted = false;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkRtBuffer.check(vkResetCommandBuffer(commands, 0), "vkResetCommandBuffer");
            VkRtBuffer.check(vkBeginCommandBuffer(commands, VkCommandBufferBeginInfo.calloc(stack).sType$Default().flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT)), "vkBeginCommandBuffer");
            vkCmdResetQueryPool(commands, queries, job.query, STAMPS);
            if (job.timed) {
                vkCmdPipelineBarrier(commands, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, 0, null, null, null);
                vkCmdWriteTimestamp(commands, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, queries, job.query);
            }

            final VkBufferCopy.Buffer region = VkBufferCopy.calloc(1, stack);
            if (newTable) vkCmdCopyBuffer(commands, staging.buffer, table.buffer, region.srcOffset(0).dstOffset(0).size(PAGES_BYTES));
            long at = PAGES_BYTES;
            final long[] listAt = new long[fresh.size()];
            for (int i = 0; i < fresh.size(); i++) {
                final Page page = fresh.get(i);
                final int[] list = lists.get(i);
                final long map = staging.mapped + at;
                memSet(map, 0xFF, MAP_BYTES);
                for (int c = 0; c < page.cells; c++) memPutShort(map + (list[c * 2] & 4095) * 2L, (short) c);
                vkCmdCopyBuffer(commands, staging.buffer, arena.buffer(page.alloc), region.srcOffset(at).dstOffset(arena.offset(page.alloc)).size(MAP_BYTES));
                at += MAP_BYTES;
                listAt[i] = staging.address + at;
                memIntBuffer(staging.mapped + at, list.length).put(list);
                at += list.length * 4L;
                // the sides, one way after the other
                int n = 0;
                for (int d = 0; d < 6; d++) {
                    for (int c = 0; c < page.cells; c++) {
                        if ((list[c * 2] >>> 12 + d & 1) != 0) memPutShort(staging.mapped + at + n++ * 2L, (short) (c | d << 12));
                    }
                }
                final long listBytes = (page.sides + 1 & ~1) * 2L;
                if (n > 0) vkCmdCopyBuffer(commands, staging.buffer, arena.buffer(page.alloc), region.srcOffset(at).dstOffset(arena.offset(page.alloc) + MAP_BYTES + (long) page.cells * CELL_BYTES).size(listBytes));
                at += listBytes;
            }
            final ByteBuffer words = stack.calloc(16, SCENE_BYTES);
            words.putLong(0, tlas).putLong(8, VkRtTerrain.tableAddress());
            final long lamps = grid.buffer().address;
            words.putLong(16, lamps + grid.far().lights()).putLong(24, lamps + grid.far().cells());
            words.putLong(32, lamps + grid.far().indices());
            words.putLong(48, table.address).putLong(56, job.moved.address);
            words.putFloat(64, grid.far().minX() - grid.originX()).putFloat(68, 0f).putFloat(72, grid.far().minZ() - grid.originZ()).putFloat(76, VkRtFarGrid.CELL);
            words.putInt(80, VkRtAreaLights.FAR_GRID_XZ).putInt(84, VkRtAreaLights.FAR_GRID_Y).putInt(88, VkRtAreaLights.FAR_GRID_XZ);
            vkCmdUpdateBuffer(commands, job.scene.buffer, 0, words);
            barrier(stack, commands, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT);

            final ByteBuffer push = stack.calloc(8, PUSH_BYTES);
            if (!fresh.isEmpty()) {
                vkCmdBindPipeline(commands, VK_PIPELINE_BIND_POINT_COMPUTE, pipelines.jobs[COPY]);
                for (int i = 0; i < fresh.size(); i++) dispatch(job, push, fresh.get(i), before.get(i) == null ? 0 : before.get(i).address, listAt[i], 0, (fresh.get(i).cells + 31) / 32);
                barrier(stack, commands, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_WRITE_BIT);
            }
            if (!direct.isEmpty()) {
                vkCmdBindPipeline(commands, VK_PIPELINE_BIND_POINT_COMPUTE, pipelines.jobs[DIRECT]);
                for (final Part part : direct) {
                    push.putInt(48, part.to);
                    dispatch(job, push, part.page, 0, 0, part.from, part.to - part.from);
                }
                barrier(stack, commands, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_WRITE_BIT);
            }
            if (job.timed) vkCmdWriteTimestamp(commands, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, queries, job.query + 1);
            if (!job.bounce.isEmpty()) {
                vkCmdBindPipeline(commands, VK_PIPELINE_BIND_POINT_COMPUTE, pipelines.jobs[BOUNCE]);
                memSet(job.moved.mapped, 0, job.bounce.size() * 4L);
                for (int i = 0; i < job.bounce.size(); i++) {
                    push.putInt(48, job.bounce.get(i).phase);
                    dispatch(job, push, job.bounce.get(i), 0, 0, i, job.bounce.get(i).cells);
                }
                barrier(stack, commands, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_WRITE_BIT);
            }
            if (job.timed) vkCmdWriteTimestamp(commands, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, queries, job.query + 2);
            VkRtBuffer.check(vkEndCommandBuffer(commands), "vkEndCommandBuffer");
            VkRtBuffer.check(vkResetFences(vk, job.fence), "vkResetFences");
            VkRtBuffer.check(ctx.submitToDraw(VkSubmitInfo.calloc(stack).sType$Default().pCommandBuffers(stack.pointers(commands)), job.fence), "vkQueueSubmit");
            submitted = true;
        } finally {
            if (!submitted && newTable) table.destroy(vk);
        }
        job.running = true;
        job.epoch = epoch;
        if (!newTable) return;
        // the next picture comes after this job in the same queue
        final long dieAt = tick + VkRtRetired.KEEP_FRAMES;
        if (published != null) graveyard.add(new Dead(null, published, dieAt));
        for (final Page page : replaced) graveyard.add(new Dead(page, null, dieAt));
        replaced.clear();
        published = table;
        tableStale = false;
    }

    // groups: one a cell or a side, COPY has 32 cells in one
    private static void dispatch(Job job, ByteBuffer push, Page page, long old, long list, int number, int groups) {
        push.putFloat(52, page.share).putInt(56, number);
        push.putLong(0, job.scene.address).putLong(8, page.address);
        push.putInt(16, page.x - (VkRtTerrain.originX() >> 4)).putInt(20, page.y).putInt(24, page.z - (VkRtTerrain.originZ() >> 4)).putInt(28, page.cells);
        push.putLong(32, old).putLong(40, list);
        vkCmdPushConstants(job.commands, pipelines.layout, VK_SHADER_STAGE_COMPUTE_BIT, 0, push);
        vkCmdDispatch(job.commands, groups, 1, 1);
    }

    private static void barrier(MemoryStack stack, VkCommandBuffer commands, int from, int access) {
        final VkMemoryBarrier.Buffer barrier = VkMemoryBarrier.calloc(1, stack);
        barrier.get(0).sType$Default().srcAccessMask(access).dstAccessMask(VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT);
        vkCmdPipelineBarrier(commands, from, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT, 0, barrier, null, null);
    }

    private static void finish(Job job) {
        job.running = false;
        if (job.timed) {
            try (MemoryStack stack = MemoryStack.stackPush()) {
                final LongBuffer ticks = stack.mallocLong(STAMPS);
                if (vkGetQueryPoolResults(vk, queries, job.query, STAMPS, ticks, 8, VK_QUERY_RESULT_64_BIT) == VK_SUCCESS) {
                    final double lamps = (ticks.get(1) - ticks.get(0)) * (double) nanosPerTick, bounces = (ticks.get(2) - ticks.get(1)) * (double) nanosPerTick;
                    lastMs = (lamps + bounces) / 1e6;
                    counted[GPU_US] += (long) ((lamps + bounces) / 1000);
                    // a job with little to do is mostly waiting
                    if (job.lampWork * nanosPerLamp > 50_000) nanosPerLamp = learned(nanosPerLamp, lamps / job.lampWork, 0.01, 20);
                    if (job.bounceWork * nanosPerCell > 50_000) nanosPerCell = learned(nanosPerCell, bounces / job.bounceWork, 2, 2000);
                }
            }
        }
        if (job.epoch == epoch) {
            for (int i = 0; i < job.bounce.size(); i++) {
                if (memGetInt(job.moved.mapped + i * 4L) == 0) continue;
                counted[WOKEN]++;
                final Page page = job.bounce.get(i);
                around(page.x, page.y, page.z, 1, false);
            }
        }
        job.bounce.clear();
    }

    // Quicker up than down: a frame too long shows, one too short does not
    private static double learned(double before, double now, double least, double most) {
        now = Math.max(least, Math.min(most, now));
        return before + (now - before) * (now > before ? 0.4 : 0.15);
    }

    private static void bury() {
        while (!graveyard.isEmpty() && graveyard.peek().dieAt() <= tick) {
            final Dead dead = graveyard.poll();
            if (dead.page != null) arena.free(dead.page.alloc, dead.page.bytes);
            if (dead.table != null) spare.add(dead.table);
        }
    }

    private static void sort() {
        unordered = false;
        int n = 0;
        for (final Page page : pages) if (page != null) n++;
        final Page[] sorted = new Page[n];
        n = 0;
        for (final Page page : pages) {
            if (page == null) continue;
            final float dx = page.x - cameraX, dy = page.y - cameraY, dz = page.z - cameraZ;
            page.distance = dx * dx + dy * dy + dz * dz;
            sorted[n++] = page;
        }
        Arrays.sort(sorted, (a, b) -> Float.compare(a.distance, b.distance));
        order = sorted;
    }

    // ---------------------------------------------------------------- cells of a section

    private static final int[] cellSides = new int[4096], cellPlanes = new int[4096], cellSky = new int[4096];
    private static final byte[] cellArea = new byte[4096 * 6];

    // Place | sides << 12 | sky << 18, and planes, for each cell: from the surfaces of the section and of the six around it
    private static int[] cellsOf(int x, int y, int z) {
        final IntArrayList places = new IntArrayList();
        for (int s = 0; s < 7; s++) {
            final int d = s == 0 ? 0 : (s & 1) == 1 ? -1 : 1, a = (s - 1) / 2;
            final Source source = sources.get(s == 0 ? key(x, y, z) : key(a == 0 ? x + d : x, a == 1 ? y + d : y, a == 2 ? z + d : z));
            if (source == null || source.sides[s] == null) continue;
            for (final int w : source.sides[s]) {
                final int place = w & 4095, side = w >>> 12 & 7, plane = w >>> 15 & 15, area = w >>> 19 & 15, bit = 1 << side;
                if (cellSides[place] == 0) {
                    places.add(place);
                    cellPlanes[place] = cellSky[place] = 0;
                }
                cellSky[place] = Math.max(cellSky[place], w >>> 23 & 15);
                if ((cellSides[place] & bit) != 0 && cellArea[place * 6 + side] >= area) continue;
                cellSides[place] |= bit;
                cellArea[place * 6 + side] = (byte) area;
                cellPlanes[place] = cellPlanes[place] & ~(15 << side * 4) | plane << side * 4;
            }
        }
        places.sort(null);
        final int[] out = new int[places.size() * 2];
        for (int i = 0; i < places.size(); i++) {
            final int place = places.getInt(i);
            out[i * 2] = place | cellSides[place] << 12 | cellSky[place] << 18;
            out[i * 2 + 1] = cellPlanes[place];
            cellSides[place] = 0;
        }
        return out;
    }

    // Key of the section a side's cells are in: 0 its own, then +x -x +y -y +z -z
    private static long beside(Source source, int s) {
        final int d = s == 0 ? 0 : (s & 1) == 1 ? 1 : -1, a = (s - 1) / 2;
        return s == 0 ? key(source.x, source.y, source.z) : key(a == 0 ? source.x + d : source.x, a == 1 ? source.y + d : source.y, a == 2 ? source.z + d : source.z);
    }

    private static int slot(int x, int y, int z) {
        // like the shaders: counted from the origin of the TLAS
        return x - (VkRtTerrain.originX() >> 4) & 15 | (z - (VkRtTerrain.originZ() >> 4) & 15) << 4 | (y & 15) << 8;
    }

    private static long key(int x, int y, int z) {
        return (long) (x & 0x3FFFFF) << 42 | (long) (y & 0xFFFFF) << 22 | z & 0x3FFFFF;
    }

    private static int keyX(long key) {
        return (int) (key >> 42);
    }

    private static int keyY(long key) {
        return (int) (key << 22 >> 44);
    }

    private static int keyZ(long key) {
        return (int) (key << 42 >> 42);
    }

    private static void dropDisposed() {
        ArrayList<Source> gone = null;
        for (final ObjectIterator<Source> it = sources.values().iterator(); it.hasNext(); ) {
            final Source source = it.next();
            if (!source.render.isDisposed()) continue;
            if (gone == null) gone = new ArrayList<>();
            gone.add(source);
        }
        if (gone != null) for (final Source source : gone) drop(key(source.x, source.y, source.z), source);
    }

    // ---------------------------------------------------------------- Vulkan

    private static void init() {
        ctx = VkRt.context();
        vk = ctx.device;
        arena = new VkRtArena(ctx, VkRtBuffer.RECORDS);
        jobs = new Job[JOBS_RUNNING];
        next = 0;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            final LongBuffer pHandle = stack.mallocLong(1);
            VkRtBuffer.check(vkCreateCommandPool(vk, VkCommandPoolCreateInfo.calloc(stack).sType$Default()
                .flags(VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT).queueFamilyIndex(ctx.queueFamily), null, pHandle), "vkCreateCommandPool");
            commandPool = pHandle.get(0);
            final PointerBuffer pCommands = stack.mallocPointer(JOBS_RUNNING);
            VkRtBuffer.check(vkAllocateCommandBuffers(vk, VkCommandBufferAllocateInfo.calloc(stack).sType$Default()
                .commandPool(commandPool).level(VK_COMMAND_BUFFER_LEVEL_PRIMARY).commandBufferCount(JOBS_RUNNING), pCommands), "vkAllocateCommandBuffers");
            for (int i = 0; i < JOBS_RUNNING; i++) {
                final Job job = jobs[i] = new Job();
                job.commands = new VkCommandBuffer(pCommands.get(i), vk);
                VkRtBuffer.check(vkCreateFence(vk, VkFenceCreateInfo.calloc(stack).sType$Default(), null, pHandle), "vkCreateFence");
                job.fence = pHandle.get(0);
                job.query = i * STAMPS;
                job.scene = VkRtBuffer.create(ctx, SCENE_BYTES, VkRtBuffer.RECORDS, false);
                job.moved = VkRtBuffer.create(ctx, PAGES * 4L, VkRtBuffer.SCRATCH, true);
            }
            VkRtBuffer.check(vkCreateQueryPool(vk, VkQueryPoolCreateInfo.calloc(stack).sType$Default().queryType(VK_QUERY_TYPE_TIMESTAMP).queryCount(STAMPS * JOBS_RUNNING), null, pHandle), "vkCreateQueryPool");
            queries = pHandle.get(0);
            final VkPhysicalDeviceProperties properties = VkPhysicalDeviceProperties.calloc(stack);
            vkGetPhysicalDeviceProperties(ctx.physicalDevice, properties);
            nanosPerTick = properties.limits().timestampPeriod();
        }
    }

    // Worker thread
    private static Pipelines compile(VkDevice device) throws IOException {
        final String source;
        try (InputStream in = VkRtBounce.class.getResourceAsStream(SHADER)) {
            if (in == null) throw new IOException(SHADER + " is not in the jar");
            source = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        final int line = source.indexOf('\n') + 1;
        final long[] jobs = new long[JOBS.length];
        try (MemoryStack stack = MemoryStack.stackPush()) {
            final LongBuffer pHandle = stack.mallocLong(1);
            VkRtBuffer.check(vkCreatePipelineLayout(device, VkPipelineLayoutCreateInfo.calloc(stack).sType$Default()
                .pPushConstantRanges(VkPushConstantRange.calloc(1, stack).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT).size(PUSH_BYTES)), null, pHandle), "vkCreatePipelineLayout");
            final long layout = pHandle.get(0);
            for (int i = 0; i < JOBS.length; i++) {
                final SpirvCompiler.Result compiled = SpirvCompiler.compile(source.substring(0, line) + "#define " + JOBS[i] + "\n" + source.substring(line),
                    Shaderc.shaderc_compute_shader, "vkrt_bounce_" + JOBS[i], VkRtSelfTest.OPTIONS);
                if (compiled.spirv() == null) throw new IllegalStateException("shaderc rejected bounce.csh " + JOBS[i] + ": " + compiled.error());
                try {
                    VkRtBuffer.check(vkCreateShaderModule(device, VkShaderModuleCreateInfo.calloc(stack).sType$Default().pCode(compiled.spirv()), null, pHandle), "vkCreateShaderModule");
                } finally {
                    memFree(compiled.spirv());
                }
                final long module = pHandle.get(0);
                final VkComputePipelineCreateInfo.Buffer info = VkComputePipelineCreateInfo.calloc(1, stack);
                info.get(0).sType$Default().layout(layout).stage().sType$Default().stage(VK_SHADER_STAGE_COMPUTE_BIT).module(module).pName(stack.ASCII("main"));
                final int result = vkCreateComputePipelines(device, VK_NULL_HANDLE, info, null, pHandle);
                vkDestroyShaderModule(device, module, null);
                VkRtBuffer.check(result, "vkCreateComputePipelines");
                jobs[i] = pHandle.get(0);
            }
            return new Pipelines(device, layout, jobs);
        }
    }

    static boolean failed() {
        return failed;
    }

    static String stats() {
        if (failed) return VkRt.STOPPED;
        if (ctx == null) return null;
        int cells = 0, waiting = 0;
        for (final Page page : order) {
            cells += page.cells;
            if (page.direct || page.settle || page.smooth > 0) waiting++;
        }
        return String.format(Locale.ROOT, "%dk cells, %d of %d pages waiting, %.0f MiB, %.2f ms", cells / 1000, waiting + stale.size(), order.length,
            arena.usedBytes() / 1048576.0, lastMs);
    }

    static void worldGone() {
        epoch++;
        sources.clear();
        stale.clear();
        changed.clear();
        recolored.clear();
        blinkingLamps.clear();
        blinkingColors.clear();
        lampsNext.clear();
        lampsBuilding.clear();
        final long dieAt = tick + VkRtRetired.KEEP_FRAMES;
        for (int i = 0; i < PAGES; i++) {
            if (pages[i] != null) graveyard.add(new Dead(pages[i], null, dieAt));
            pages[i] = null;
        }
        for (final Page page : replaced) graveyard.add(new Dead(page, null, dieAt));
        replaced.clear();
        if (published != null) graveyard.add(new Dead(null, published, dieAt));
        published = null;
        order = new Page[0];
        unordered = tableStale = false;
        cameraX = Integer.MIN_VALUE;
    }

    // Starts over, what the GPU may still read is freed later
    static void retire() {
        if (ctx != null) {
            final ArrayList<VkRtBuffer> buffers = new ArrayList<>(spare);
            for (final Dead dead : graveyard) if (dead.table != null) buffers.add(dead.table);
            if (published != null) buffers.add(published);
            final VkDevice device = vk;
            final long[] fences = new long[JOBS_RUNNING];
            for (int i = 0; i < JOBS_RUNNING; i++) {
                final Job job = jobs[i];
                // stopped while it started
                if (job == null) break;
                fences[i] = job.fence;
                // a few frames at most, and only when the pack changes
                if (job.running) vkWaitForFences(vk, job.fence, true, 2_000_000_000L);
                if (job.staging != null) buffers.add(job.staging);
                buffers.add(job.scene);
                buffers.add(job.moved);
            }
            final VkRtArena oldArena = arena;
            final long oldPool = commandPool, oldQueries = queries;
            VkRtRetired.add(device, 0, () -> {
                oldArena.destroy();
                for (final VkRtBuffer buffer : buffers) if (buffer != null) buffer.destroy(device);
                for (final long fence : fences) vkDestroyFence(device, fence, null);
                vkDestroyQueryPool(device, oldQueries, null);
                vkDestroyCommandPool(device, oldPool, null);
            });
        }
        published = null;
        worldGone();
        graveyard.clear();
        spare.clear();
        jobs = null;
        commandPool = queries = 0;
        failed = false;
        arena = null;
        ctx = null;
        vk = null;
    }

    // The device goes: after retire
    static void destroy() {
        try {
            if (compiling != null) pipelines = compiling.get();
        } catch (Exception e) {
            VkRt.LOG.warn("bounce light: {}", e.toString());
        }
        compiling = null;
        if (pipelines == null) return;
        for (final long pipeline : pipelines.jobs) vkDestroyPipeline(pipelines.vk, pipeline, null);
        vkDestroyPipelineLayout(pipelines.vk, pipelines.layout, null);
        pipelines = null;
    }
}
