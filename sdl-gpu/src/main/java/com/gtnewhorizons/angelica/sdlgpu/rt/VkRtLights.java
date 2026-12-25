package com.gtnewhorizons.angelica.sdlgpu.rt;

import com.gtnewhorizons.angelica.glsm.rt.RayTracing;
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
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.lwjgl.vulkan.VK10.*;

/** Light grid of a pack: light emitting blocks per 16 block cell. The ones that don't fit are folded, never dropped. */
final class VkRtLights {
    static final int CELL = RayTracing.LIGHT_CELL;
    static final int GRID_XZ = RayTracing.LIGHT_GRID_XZ;
    static final int GRID_Y = RayTracing.LIGHT_GRID_Y; // the whole world height
    static final int PER_CELL = 63; // the cell header keeps the count in 6 bits
    // slots kept for lights right next to the cell
    static final int RESERVED = 16;
    // 0.5 and 1.5 blocks count as near, 2.5 doesn't
    private static final float NEAR = 2f;
    private static final int CELLS = GRID_XZ * GRID_Y * GRID_XZ;
    // lights kept as they are, the farther ones are folded per region
    static final int MAX_LIGHTS = 32768;
    private static int maxLights = MAX_LIGHTS;
    // aggregates per full cell, size of a region in blocks
    static final int AGGREGATES = 4, REGION = 8;
    // aggregate: lights << 24 (127 at most) | radius in 1/8 block << 16 | power as a half float
    static final int AGGREGATE = 0x80000000;
    private static final int SPARE_BUFFERS = 2;
    private static final long REBUILD_NANOS = 50_000_000L;

    // x | y << 4 | z << 8 | level << 12 | colour key << 16, level 0: the key gives it. ids: pack block ids or null
    private record SectionLights(RenderSection render, int x, int y, int z, int[] lights, int[] ids) {}

    // Lights at 0, headers (first << 6 | count) at cells, block ids at ids, positions relative to originX/Z
    record Grid(VkRtBuffer buffer, int minX, int minZ, int originX, int originZ, int lights, long cells, long ids) {}

    private record Dead(VkRtBuffer buffer, long dieAt) {}

    private static final Long2ObjectOpenHashMap<SectionLights> sections = new Long2ObjectOpenHashMap<>();
    private static final ArrayDeque<Dead> graveyard = new ArrayDeque<>();
    // buffers the GPU is done with
    private static final ArrayDeque<VkRtBuffer> spare = new ArrayDeque<>();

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
    private static int epoch;
    private static boolean dirty;
    private static boolean failed;
    private static long tick;
    private static long lastBuild;
    private static int builtCenterX = Integer.MIN_VALUE, builtCenterZ;
    private static int builtOriginX, builtOriginZ;

    private static int[] lx = new int[1024], ly = new int[1024], lz = new int[1024], level = new int[1024], color = new int[1024], lid = new int[1024];
    private static float[] dist2 = new float[1024];
    // centre, weight (level / 15)^2, radius and lights of each
    private static float[] px = new float[1024], py = new float[1024], pz = new float[1024], weight = new float[1024], radius = new float[1024];
    private static int[] members = new int[1024];
    // per cell: lights in reach, and their sums per octant
    private static final int[] reachCount = new int[CELLS];
    // the same, a folded region counts all its lights
    private static final int[] reachMembers = new int[CELLS];
    private static final float[] octants = new float[CELLS * 8 * Fold.FLOATS];
    private static final int[] cellCount = new int[CELLS];
    private static final int[] cellLight = new int[CELLS * PER_CELL];
    private static final float[] cellScore = new float[CELLS * PER_CELL];
    private static final int[] nearCount = new int[CELLS];
    private static final int[] nearLight = new int[CELLS * RESERVED];
    private static final float[] nearScore = new float[CELLS * RESERVED];

    private static Built lastBuilt;
    private static Future<Built> building;
    // the worker owns the scratch arrays while this is set
    private static final AtomicBoolean computing = new AtomicBoolean();
    private static final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        final Thread t = new Thread(r, "Angelica-VKRT-lights");
        t.setDaemon(true);
        return t;
    });

    // lost must stay 0
    private record Built(int[] data, int entries, int minX, int minZ, int originX, int originZ, int epoch, int lights, int found, int used, long lost, double ms) {}

    static {
        // putBackNear needs a free slot and keeps its masks in an int and a long
        if (RESERVED > 32 || RESERVED >= PER_CELL || PER_CELL > 63) throw new IllegalStateException("lights: RESERVED or PER_CELL out of range");
    }

    private VkRtLights() {}

    static boolean failed() {
        return failed;
    }

    static String stats() {
        if (failed) return VkRt.STOPPED;
        final Built b = lastBuilt;
        return b == null ? null : String.format(Locale.ROOT, "%d lights, %d cells, %.2f ms", b.found, b.used, b.ms);
    }

    // Null until one matches the TLAS origin
    static Grid grid() {
        final Grid grid = published;
        return grid != null && grid.originX == VkRtTerrain.originX() && grid.originZ == VkRtTerrain.originZ() ? grid : null;
    }

    static void sectionBuilt(RenderSection render, int[] lights, int[] ids) {
        final long key = key(render.getChunkX(), render.getChunkY(), render.getChunkZ());
        if (lights == null || lights.length == 0) {
            if (sections.remove(key) != null) dirty = true;
            return;
        }
        // same lights as before (flowing lava, a block placed nearby)
        final SectionLights old = sections.put(key, new SectionLights(render, render.getChunkX(), render.getChunkY(), render.getChunkZ(), lights, ids));
        if (old == null || !Arrays.equals(old.lights, lights) || !Arrays.equals(old.ids, ids)) dirty = true;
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
            final RayTracing.BlockLight game = VkRt.game();
            if (game != null && game.refreshLightColors()) dirty = true;
            final int cap = RayTracing.setting(RayTracing.LIGHTS_MAX_KEY, MAX_LIGHTS, 1024, 65536);
            if (cap != maxLights) {
                maxLights = cap;
                dirty = true;
            }
            if (building != null && building.isDone()) {
                final Built built = building.get();
                building = null;
                if (built.epoch == epoch && built.originX == VkRtTerrain.originX() && built.originZ == VkRtTerrain.originZ()) upload(built);
            }
            final long now = System.nanoTime();
            if (building == null && !computing.get() && !jobInFlight && VkRtTerrain.originSet()) {
                final int centerX = Math.floorDiv((int) Math.floor(cameraX), CELL);
                final int centerZ = Math.floorDiv((int) Math.floor(cameraZ), CELL);
                final boolean moved = builtCenterX == Integer.MIN_VALUE || Math.abs(centerX - builtCenterX) >= 2 || Math.abs(centerZ - builtCenterZ) >= 2
                    || builtOriginX != VkRtTerrain.originX() || builtOriginZ != VkRtTerrain.originZ();
                if (moved || dirty && now - lastBuild >= REBUILD_NANOS) {
                    lastBuild = now;
                    gather(centerX, centerZ, cameraX, cameraY, cameraZ);
                }
            }
        } catch (Throwable t) {
            failed = true;
            if (published != null) graveyard.add(new Dead(published.buffer, tick + VkRtRetired.KEEP_FRAMES));
            published = null;
            VkRt.LOG.error("lights: the light grid stopped after an error", t);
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

    private static void dropDisposed() {
        for (final ObjectIterator<SectionLights> it = sections.values().iterator(); it.hasNext(); ) {
            if (it.next().render.isDisposed()) {
                it.remove();
                dirty = true;
            }
        }
    }

    // best near lights of the cell
    private static void keepNear(int cell, int light, float score) {
        final int base = cell * RESERVED;
        final int count = nearCount[cell];
        if (count < RESERVED) {
            nearLight[base + count] = light;
            nearScore[base + count] = score;
            nearCount[cell] = count + 1;
            return;
        }
        int worst = 0;
        float worstScore = nearScore[base];
        for (int k = 1; k < RESERVED; k++) {
            final float s = nearScore[base + k];
            if (s > worstScore) {
                worst = k;
                worstScore = s;
            }
        }
        if (score < worstScore) {
            nearLight[base + worst] = light;
            nearScore[base + worst] = score;
        }
    }

    // Gives near lights their slot back
    private static void putBackNear(int cell) {
        final int base = cell * PER_CELL, nearBase = cell * RESERVED, near = nearCount[cell];
        // below the worst kept score it can't have lost its slot
        float worstKept = cellScore[base], worstNear = nearScore[nearBase];
        for (int k = 1; k < PER_CELL; k++) {
            if (cellScore[base + k] > worstKept) worstKept = cellScore[base + k];
        }
        for (int j = 1; j < near; j++) {
            if (nearScore[nearBase + j] > worstNear) worstNear = nearScore[nearBase + j];
        }
        if (worstNear < worstKept) return;
        long kept = 0L; // slots with a near light
        int missing = 0;
        for (int j = 0; j < near; j++) {
            final int light = nearLight[nearBase + j];
            int at = -1;
            for (int k = 0; k < PER_CELL; k++) {
                if (cellLight[base + k] == light) {
                    at = k;
                    break;
                }
            }
            if (at >= 0) kept |= 1L << at;
            else missing |= 1 << j;
        }
        if (missing == 0) return;
        for (int j = 0; j < near; j++) {
            if ((missing & (1 << j)) == 0) continue;
            int worst = -1;
            for (int k = 0; k < PER_CELL; k++) {
                if ((kept & (1L << k)) == 0 && (worst < 0 || cellScore[base + k] > cellScore[base + worst])) worst = k;
            }
            cellLight[base + worst] = nearLight[nearBase + j];
            cellScore[base + worst] = nearScore[nearBase + j];
            kept |= 1L << worst;
        }
    }

    // Client thread: gathers the lights in range and their colours, then starts the worker
    private static void gather(int centerX, int centerZ, double cameraX, double cameraY, double cameraZ) {
        final int originX = VkRtTerrain.originX(), originZ = VkRtTerrain.originZ();
        final int minX = (centerX - GRID_XZ / 2) * CELL, minZ = (centerZ - GRID_XZ / 2) * CELL;
        final int maxX = minX + GRID_XZ * CELL, maxZ = minZ + GRID_XZ * CELL;

        final RayTracing.BlockLight game = VkRt.game();
        if (game != null) game.startLightColors();
        int n = 0;
        for (final SectionLights s : sections.values()) {
            for (int j = 0; j < s.lights.length; j++) {
                final int packed = s.lights[j];
                final int x = (s.x << 4) + (packed & 15), y = (s.y << 4) + ((packed >>> 4) & 15), z = (s.z << 4) + ((packed >>> 8) & 15);
                int l = (packed >>> 12) & 15;
                int word = 0;
                if (l == 0) {
                    // glows through its textures only, the colour word has the level
                    if (game == null) continue;
                    word = game.lightColor(packed >>> 16);
                    l = word & 15;
                    if (l == 0) continue;
                }
                if (x + l < minX || x - l >= maxX || z + l < minZ || z - l >= maxZ || y < 0 || y >= GRID_Y * CELL) continue;
                if (n == lx.length) {
                    lx = Arrays.copyOf(lx, n * 2);
                    ly = Arrays.copyOf(ly, n * 2);
                    lz = Arrays.copyOf(lz, n * 2);
                    level = Arrays.copyOf(level, n * 2);
                    color = Arrays.copyOf(color, n * 2);
                    lid = Arrays.copyOf(lid, n * 2);
                    dist2 = Arrays.copyOf(dist2, n * 2);
                }
                final double dx = x + 0.5 - cameraX, dy = y + 0.5 - cameraY, dz = z + 0.5 - cameraZ;
                lx[n] = x;
                ly[n] = y;
                lz[n] = z;
                dist2[n] = (float) (dx * dx + dy * dy + dz * dz);
                color[n] = (word != 0 ? word : game == null ? 0 : game.lightColor(packed >>> 16)) & ~15;
                lid[n] = s.ids != null && j < s.ids.length ? s.ids[j] & 0xFFFF : 0xFFFF;
                level[n++] = l;
            }
        }
        final int found = n, buildEpoch = epoch, budget = maxLights;
        dirty = game != null && game.lightColorsPending();
        builtCenterX = centerX;
        builtCenterZ = centerZ;
        builtOriginX = originX;
        builtOriginZ = originZ;
        computing.set(true);
        try {
            building = worker.submit(() -> {
                try {
                    return compute(found, minX, minZ, originX, originZ, buildEpoch, budget);
                } finally {
                    computing.set(false);
                }
            });
        } catch (RuntimeException e) {
            computing.set(false);
            throw e;
        }
    }

    private static Built compute(int n, int minX, int minZ, int originX, int originZ, int buildEpoch, int budget) {
        final long start = System.nanoTime();
        final int found = n;
        // past the budget the farthest ones are folded per region
        ensure(n);
        if (n > budget) selectNearest(n, budget);
        for (int k = 0; k < n; k++) {
            px[k] = lx[k] + 0.5f;
            py[k] = ly[k] + 0.5f;
            pz[k] = lz[k] + 0.5f;
            weight[k] = level[k] * level[k] / 225f;
            radius[k] = 0f;
            members[k] = 1;
        }
        if (n > budget) n = budget + coarsen(budget, n);

        // Each cell keeps the lights that reach closest to its centre and sums all of them per octant
        Arrays.fill(cellCount, 0);
        Arrays.fill(nearCount, 0);
        Arrays.fill(reachCount, 0);
        Arrays.fill(reachMembers, 0);
        for (int i = 0; i < n; i++) {
            final float cx = px[i], cy = py[i], cz = pz[i], reach = level[i] + radius[i];
            final int x0 = Math.max(0, (int) Math.floor((cx - reach - minX) / CELL)), x1 = Math.min(GRID_XZ - 1, (int) Math.floor((cx + reach - minX) / CELL));
            final int y0 = Math.max(0, (int) Math.floor((cy - reach) / CELL)), y1 = Math.min(GRID_Y - 1, (int) Math.floor((cy + reach) / CELL));
            final int z0 = Math.max(0, (int) Math.floor((cz - reach - minZ) / CELL)), z1 = Math.min(GRID_XZ - 1, (int) Math.floor((cz + reach - minZ) / CELL));
            for (int y = y0; y <= y1; y++) {
                for (int z = z0; z <= z1; z++) {
                    for (int x = x0; x <= x1; x++) {
                        final float bx = minX + x * CELL, by = y * CELL, bz = minZ + z * CELL;
                        final float dx = Math.max(0f, Math.max(bx - cx, cx - bx - CELL));
                        final float dy = Math.max(0f, Math.max(by - cy, cy - by - CELL));
                        final float dz = Math.max(0f, Math.max(bz - cz, cz - bz - CELL));
                        if (dx * dx + dy * dy + dz * dz >= reach * reach) continue;
                        final float mx = bx + CELL * 0.5f - cx, my = by + CELL * 0.5f - cy, mz = bz + CELL * 0.5f - cz;
                        final float score = (float) Math.sqrt(mx * mx + my * my + mz * mz) - reach;
                        final int cell = x + GRID_XZ * (z + GRID_XZ * y);
                        if (reachCount[cell]++ == 0) Fold.clearCell(octants, cell);
                        reachMembers[cell] += members[i];
                        Fold.add(octants, Fold.at(cell, octant(i, bx, by, bz)), i, 1f, bx, by, bz);
                        if (Math.max(dx, Math.max(dy, dz)) <= NEAR) keepNear(cell, i, score);
                        final int base = cell * PER_CELL;
                        final int count = cellCount[cell];
                        if (count < PER_CELL) {
                            cellLight[base + count] = i;
                            cellScore[base + count] = score;
                            cellCount[cell] = count + 1;
                        } else {
                            int worst = 0;
                            float worstScore = cellScore[base];
                            for (int k = 1; k < PER_CELL; k++) {
                                final float s = cellScore[base + k];
                                if (s > worstScore) {
                                    worst = k;
                                    worstScore = s;
                                }
                            }
                            if (score < worstScore) {
                                cellLight[base + worst] = i;
                                cellScore[base + worst] = score;
                            }
                        }
                    }
                }
            }
        }

        for (int cell = 0; cell < CELLS; cell++) {
            if (cellCount[cell] == PER_CELL && nearCount[cell] > 0) putBackNear(cell);
        }

        // Full cell: the octants' sums, minus the lights it keeps, become its aggregates
        final float[] merged = new float[8 * Fold.FLOATS];
        final int[] cellAggregates = new int[CELLS];
        float[] aggregateOut = new float[64 * Fold.FLOATS];
        final int[] firstAggregate = new int[CELLS];
        int aggregates = 0, entries = 0;
        long lost = 0;
        for (int cell = 0; cell < CELLS; cell++) {
            firstAggregate[cell] = aggregates;
            if (reachCount[cell] > PER_CELL) {
                final int base = cell * PER_CELL, keep = PER_CELL - AGGREGATES;
                sortByScore(base, PER_CELL);
                cellCount[cell] = keep;
                final float bx = minX + (cell % GRID_XZ) * CELL, bz = minZ + (cell / GRID_XZ % GRID_XZ) * CELL, by = cell / (GRID_XZ * GRID_XZ) * CELL;
                for (int k = 0; k < keep; k++) {
                    final int i = cellLight[base + k];
                    Fold.add(octants, Fold.at(cell, octant(i, bx, by, bz)), i, -1f, bx, by, bz);
                }
                int folds = 0;
                for (int o = 0; o < 8; o++) {
                    final int at = Fold.at(cell, o);
                    if (Math.round(octants[at + Fold.COUNT]) <= 0) continue;
                    System.arraycopy(octants, at, merged, folds * Fold.FLOATS, Fold.FLOATS);
                    folds++;
                }
                // the sums count what a light stands for, past the budget that is a whole region
                int left = 0, kept = 0;
                for (int k = 0; k < keep; k++) kept += members[cellLight[base + k]];
                for (int f = 0; f < folds; f++) left += Math.round(merged[f * Fold.FLOATS + Fold.COUNT]);
                lost += Math.abs(reachMembers[cell] - kept - left);
                folds = Fold.mergeDown(merged, folds, AGGREGATES);
                if (aggregateOut.length < (aggregates + folds) * Fold.FLOATS) aggregateOut = Arrays.copyOf(aggregateOut, Math.max(aggregateOut.length * 2, (aggregates + folds) * Fold.FLOATS));
                System.arraycopy(merged, 0, aggregateOut, aggregates * Fold.FLOATS, folds * Fold.FLOATS);
                cellAggregates[cell] = folds;
                aggregates += folds;
            }
            entries += cellCount[cell] + cellAggregates[cell];
            if (reachCount[cell] <= PER_CELL) lost += Math.abs(reachCount[cell] - cellCount[cell]);
        }

        // lights are copied into each cell, the shader reads them without an index
        final int cellsAt = entries * 4, idsAt = cellsAt + CELLS;
        final int[] data = new int[idsAt + entries];
        int first = 0;
        int used = 0;
        for (int cell = 0; cell < CELLS; cell++) {
            final int count = cellCount[cell], folds = cellAggregates[cell];
            final int base = cell * PER_CELL;
            data[cellsAt + cell] = (first << 6) | (count + folds);
            for (int k = 0; k < count; k++) {
                final int i = cellLight[base + k];
                final int e = (first + k) * 4;
                data[e] = Float.floatToRawIntBits(px[i] - originX);
                data[e + 1] = Float.floatToRawIntBits(py[i]);
                data[e + 2] = Float.floatToRawIntBits(pz[i] - originZ);
                data[e + 3] = level[i] | color[i];
                data[idsAt + first + k] = members[i] > 1 ? Fold.idWord(weight[i], level[i], radius[i], members[i]) : lid[i];
            }
            // sums are relative to the cell's lowest corner
            final float bx = minX + (cell % GRID_XZ) * CELL, bz = minZ + (cell / GRID_XZ % GRID_XZ) * CELL, by = cell / (GRID_XZ * GRID_XZ) * CELL;
            for (int f = 0; f < folds; f++) {
                final int g = (firstAggregate[cell] + f) * Fold.FLOATS;
                final int e = (first + count + f) * 4;
                final float w = Math.max(aggregateOut[g], 1e-6f);
                data[e] = Float.floatToRawIntBits(bx + aggregateOut[g + 1] / w - originX);
                data[e + 1] = Float.floatToRawIntBits(by + aggregateOut[g + 2] / w);
                data[e + 2] = Float.floatToRawIntBits(bz + aggregateOut[g + 3] / w - originZ);
                final int lvl = Math.max(1, Math.round(aggregateOut[g + Fold.LEVEL]));
                data[e + 3] = lvl | Fold.colorWord(aggregateOut, g);
                data[idsAt + first + count + f] = Fold.idWord(w, lvl, Fold.radius(aggregateOut, g), Math.round(aggregateOut[g + Fold.COUNT]));
            }
            first += count + folds;
            if (count + folds > 0) used++;
        }
        return new Built(data, entries, minX, minZ, originX, originZ, buildEpoch, n, found, used, lost, (System.nanoTime() - start) / 1e6);
    }

    // Client thread, published after the copy's fence
    private static void upload(Built built) {
        final long cellsOffset = (long) built.entries * 16;
        final long idsOffset = cellsOffset + CELLS * 4L;
        final long bytes = idsOffset + built.entries * 4L;
        if (staging == null || staging.size < bytes) {
            final VkRtBuffer larger = VkRtBuffer.create(ctx, Math.max(bytes, staging == null ? 1L << 20 : staging.size * 2), VkRtBuffer.UPLOAD, true);
            if (staging != null) staging.destroy(vk);
            staging = larger;
        }
        MemoryUtil.memIntBuffer(staging.mapped, built.data.length).put(built.data);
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
        job = new Grid(buffer, built.minX, built.minZ, built.originX, built.originZ, built.lights, cellsOffset, idsOffset);
        jobInFlight = true;
        jobEpoch = built.epoch;
        lastBuilt = built;
        if (built.lost != 0) VkRt.LOG.warn("lights: {} light-cell pairs neither listed nor folded, a bug", built.lost);
    }

    private static void ensure(int n) {
        if (px.length >= n) return;
        final int size = Math.max(n, px.length * 2);
        px = Arrays.copyOf(px, size);
        py = Arrays.copyOf(py, size);
        pz = Arrays.copyOf(pz, size);
        weight = Arrays.copyOf(weight, size);
        radius = Arrays.copyOf(radius, size);
        members = Arrays.copyOf(members, size);
    }

    // Folds the farthest lights per region, with larger regions when there are too many. Returns how many
    private static int coarsen(int from, int n) {
        for (int side = REGION; ; side *= 2) {
            final it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap region = new it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap();
            region.defaultReturnValue(-1);
            for (int k = from; k < n; k++) {
                final long key = ((long) Math.floorDiv(lx[k], side) & 0x1FFFFF) << 42 | ((long) Math.floorDiv(ly[k], side) & 0x1FFFFF) << 21 | ((long) Math.floorDiv(lz[k], side) & 0x1FFFFF);
                if (region.get(key) < 0) region.put(key, region.size());
            }
            if (region.size() > from / 4 && side < 1024) continue;
            final int regions = region.size();
            final float[] sums = new float[regions * Fold.FLOATS];
            // relative to the region's corner for precision
            final int[] corner = new int[regions * 3];
            for (int r = 0; r < regions; r++) Fold.clear(sums, r * Fold.FLOATS);
            for (int k = from; k < n; k++) {
                final long key = ((long) Math.floorDiv(lx[k], side) & 0x1FFFFF) << 42 | ((long) Math.floorDiv(ly[k], side) & 0x1FFFFF) << 21 | ((long) Math.floorDiv(lz[k], side) & 0x1FFFFF);
                final int r = region.get(key);
                corner[r * 3] = Math.floorDiv(lx[k], side) * side;
                corner[r * 3 + 1] = Math.floorDiv(ly[k], side) * side;
                corner[r * 3 + 2] = Math.floorDiv(lz[k], side) * side;
                Fold.add(sums, r * Fold.FLOATS, k, 1f, corner[r * 3], corner[r * 3 + 1], corner[r * 3 + 2]);
            }
            for (int r = 0; r < regions; r++) {
                final int g = r * Fold.FLOATS, k = from + r;
                final float w = Math.max(sums[g], 1e-6f);
                px[k] = corner[r * 3] + sums[g + 1] / w;
                py[k] = corner[r * 3 + 1] + sums[g + 2] / w;
                pz[k] = corner[r * 3 + 2] + sums[g + 3] / w;
                weight[k] = w;
                radius[k] = Fold.radius(sums, g);
                members[k] = Math.round(sums[g + Fold.COUNT]);
                level[k] = Math.max(1, Math.round(sums[g + Fold.LEVEL]));
                color[k] = Fold.colorWord(sums, g);
                lid[k] = 0xFFFF;
            }
            return regions;
        }
    }

    private static int octant(int i, float bx, float by, float bz) {
        final float h = CELL * 0.5f;
        return (px[i] >= bx + h ? 1 : 0) | (py[i] >= by + h ? 2 : 0) | (pz[i] >= bz + h ? 4 : 0);
    }

    // Worst score first
    private static void sortByScore(int base, int count) {
        for (int a = base + 1; a < base + count; a++) {
            final int light = cellLight[a];
            final float score = cellScore[a];
            int b = a;
            while (b > base && cellScore[b - 1] > score) {
                cellLight[b] = cellLight[b - 1];
                cellScore[b] = cellScore[b - 1];
                b--;
            }
            cellLight[b] = light;
            cellScore[b] = score;
        }
    }

    // weight, centre (3), squared distance, colour share, colour (3), lights, highest level
    static final class Fold {
        static final int FLOATS = 11, COUNT = 9, LEVEL = 10;
        private static final float[] DECODE = new float[256];

        static {
            for (int i = 0; i < 256; i++) DECODE[i] = (float) Math.pow(i / 255f, 2.2);
        }

        private Fold() {}

        static int at(int cell, int octant) {
            return (cell * 8 + octant) * FLOATS;
        }

        static void clear(float[] to, int g) {
            Arrays.fill(to, g, g + FLOATS, 0f);
        }

        static void clearCell(float[] to, int cell) {
            Arrays.fill(to, at(cell, 0), at(cell, 0) + 8 * FLOATS, 0f);
        }

        // sign -1 takes the light out again, the highest level stays
        static void add(float[] to, int g, int i, float sign, float rx, float ry, float rz) {
            final float w = weight[i] * sign, x = px[i] - rx, y = py[i] - ry, z = pz[i] - rz;
            // radius = spread + half a block
            final float spread = radius[i] > 0.5f ? radius[i] - 0.5f : 0f;
            final int c = color[i];
            final float share = (c >>> 4 & 15) / 15f;
            to[g] += w;
            to[g + 1] += w * x;
            to[g + 2] += w * y;
            to[g + 3] += w * z;
            to[g + 4] += w * (x * x + y * y + z * z + spread * spread);
            to[g + 5] += w * share;
            to[g + 6] += w * share * DECODE[c >>> 8 & 0xFF];
            to[g + 7] += w * share * DECODE[c >>> 16 & 0xFF];
            to[g + 8] += w * share * DECODE[c >>> 24 & 0xFF];
            to[g + COUNT] += members[i] * sign;
            if (sign > 0f) to[g + LEVEL] = Math.max(to[g + LEVEL], level[i]);
        }

        // Merges the lightest into its nearest neighbour until most are left. Returns how many
        static int mergeDown(float[] f, int n, int most) {
            while (n > most) {
                int lightest = 0;
                for (int a = 1; a < n; a++) if (f[a * FLOATS] < f[lightest * FLOATS]) lightest = a;
                int nearest = -1;
                float closest = Float.MAX_VALUE;
                for (int a = 0; a < n; a++) {
                    if (a == lightest) continue;
                    float d = 0f;
                    for (int k = 1; k <= 3; k++) {
                        final float v = f[a * FLOATS + k] / f[a * FLOATS] - f[lightest * FLOATS + k] / f[lightest * FLOATS];
                        d += v * v;
                    }
                    if (d < closest) {
                        closest = d;
                        nearest = a;
                    }
                }
                final int from = lightest * FLOATS, to = nearest * FLOATS;
                for (int k = 0; k < LEVEL; k++) f[to + k] += f[from + k];
                f[to + LEVEL] = Math.max(f[to + LEVEL], f[from + LEVEL]);
                System.arraycopy(f, (n - 1) * FLOATS, f, from, FLOATS);
                n--;
            }
            return n;
        }

        static float radius(float[] f, int g) {
            final float w = Math.max(f[g], 1e-6f), cx = f[g + 1] / w, cy = f[g + 2] / w, cz = f[g + 3] / w;
            return (float) Math.sqrt(Math.max(0f, f[g + 4] / w - (cx * cx + cy * cy + cz * cz))) + 0.5f;
        }

        // share << 4 | rgb << 8, gamma, strongest channel 255
        static int colorWord(float[] f, int g) {
            final float w = Math.max(f[g], 1e-6f), r = f[g + 6], gr = f[g + 7], b = f[g + 8], top = Math.max(r, Math.max(gr, b));
            final int share = Math.max(0, Math.min(15, Math.round(15f * f[g + 5] / w)));
            if (!(top > 0f)) return 0xFFFFFF << 8;
            return share << 4 | gamma(r / top) << 8 | gamma(gr / top) << 16 | gamma(b / top) << 24;
        }

        static int idWord(float weight, int level, float radius, int lights) {
            final float power = weight / (level * level / 225f);
            return AGGREGATE | Math.min(127, lights) << 24 | Math.min(255, Math.round(radius * 8f)) << 16 | half(power);
        }

        private static int gamma(float linear) {
            return Math.max(0, Math.min(255, Math.round((float) Math.pow(Math.max(linear, 0f), 1 / 2.2) * 255f)));
        }

        // Rounded, 65504 at most
        static int half(float value) {
            if (!(value > 0f)) return 0;
            if (value >= 65504f) return 0x7BFF;
            final int bits = Float.floatToRawIntBits(value);
            final int exponent = (bits >>> 23 & 0xFF) - 127 + 15;
            int mantissa = bits & 0x7FFFFF;
            if (exponent <= 0) {
                // subnormal
                if (exponent < -10) return 0;
                mantissa |= 0x800000;
                final int shift = 14 - exponent;
                return (mantissa + (1 << (shift - 1))) >>> shift;
            }
            final int rounded = (exponent << 10 | mantissa >>> 13) + ((mantissa >>> 12) & 1);
            return Math.min(rounded, 0x7BFF);
        }
    }

    private static void publish() {
        jobInFlight = false;
        if (jobEpoch != epoch) {
            graveyard.add(new Dead(job.buffer, tick + VkRtRetired.KEEP_FRAMES));
        } else {
            if (published != null) graveyard.add(new Dead(published.buffer, tick + VkRtRetired.KEEP_FRAMES));
            published = job;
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

    // Quickselect: the k nearest lights first
    private static void selectNearest(int n, int k) {
        int lo = 0, hi = n - 1;
        while (lo < hi) {
            final float pivot = dist2[(lo + hi) >>> 1];
            int i = lo, j = hi;
            while (i <= j) {
                while (dist2[i] < pivot) i++;
                while (dist2[j] > pivot) j--;
                if (i <= j) swap(i++, j--);
            }
            if (k - 1 <= j) hi = j;
            else if (k - 1 >= i) lo = i;
            else return;
        }
    }

    private static void swap(int a, int b) {
        int t = lx[a]; lx[a] = lx[b]; lx[b] = t;
        t = ly[a]; ly[a] = ly[b]; ly[b] = t;
        t = lz[a]; lz[a] = lz[b]; lz[b] = t;
        t = level[a]; level[a] = level[b]; level[b] = t;
        t = color[a]; color[a] = color[b]; color[b] = t;
        t = lid[a]; lid[a] = lid[b]; lid[b] = t;
        final float d = dist2[a]; dist2[a] = dist2[b]; dist2[b] = d;
    }

    private static long key(int x, int y, int z) {
        return ((long) (x & 0x3FFFFF) << 42) | ((long) (y & 0xFFFFF) << 22) | (z & 0x3FFFFF);
    }

    // Starts over, what the GPU may still read is freed later
    static void retire() {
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
        // a running build finishes on its own, its result is dropped
        building = null;
        epoch++;
        job = published = null;
        staging = null;
        jobInFlight = failed = false;
        dirty = true;
        builtCenterX = Integer.MIN_VALUE;
        ctx = null;
        vk = null;
    }
}
