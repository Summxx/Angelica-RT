package com.gtnewhorizons.angelica.sdlgpu.rt;

import com.gtnewhorizons.angelica.glsm.rt.AtlasHoles;
import com.gtnewhorizons.angelica.glsm.rt.RayTracing;
import com.gtnewhorizons.angelica.glsm.shader.SpirvCompiler;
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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.lwjgl.system.MemoryUtil.*;
import static org.lwjgl.vulkan.VK10.*;
import static org.lwjgl.vulkan.VK12.VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT;

/**
 * Stored lamp light: light of the area lights and bounce light for spots on the surfaces a pack draws. The pack looks them up in a table on
 * the GPU and asks for the ones it misses, spots.csh traces those before the next picture, and does the ones on the screen again
 * all the time, a few in each picture: whatever changes shows a moment later. Client thread.
 */
final class VkRtSpots {
    private static final String SHADER = "/assets/angelica/shaders/sdlgpu/rt/spots.csh";
    private static final String[] JOBS = { "SWEEP", "SHADE", "COUNT", "TRACE" };
    private static final int SWEEP = 0, SHADE = 1, COUNT = 2, TRACE = 3;
    // in the shader too
    private static final int LISTS = 16, LIST = 65536, ON_SCREEN = 32768, HEAD_BYTES = 80, SCENE_BYTES = 112, PUSH_BYTES = 48, WANTED = 1 << 18;
    private static final int T_NEW = 3, T_SEEN = 7, T_TILES = 8, T_CHANGED_NOW = 9, T_OPEN = 10, T_SHADE = 11, T_SHADED = 14;
    // tiles of 8 x 8 spots, 8 in a bucket
    private static final int BUCKETS = 1 << 13, TILES = BUCKETS * 8;
    // GPU time for what is new or has changed, and for doing the others again, in 1/100 ms a picture
    private static final int SPEND = RayTracing.setting(RayTracing.STORED_SPEND_KEY, 60, 5, 1000), AGAIN = RayTracing.setting(RayTracing.STORED_AGAIN_KEY, 8, 1, 1000);
    private static final int FRESH_LEAST = 512, FRESH_MOST = 16384, AGAIN_LEAST = 128, AGAIN_MOST = 8192;
    // pictures a tile stays that nobody sees, less when the table fills up
    private static final int KEEP = 3000, KEEP_LEAST = 60;
    // More changes than that at once: a new place. The ones on the screen are done again anyway
    static final int CHANGES = 16;
    private static final int JOBS_RUNNING = 4, STAMPS = 3;

    private static final class Job {
        VkCommandBuffer commands;
        long fence;
        int query;
        VkRtBuffer scene, back;
        boolean running;
        int epoch;
    }

    private record Pipelines(VkDevice vk, long layout, long[] jobs) {}

    // lamps: how far the light of the lamps goes that changed, 0: something else
    private record Change(float x0, float y0, float z0, float x1, float y1, float z1, float lamps) {}

    private static final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        final Thread t = new Thread(r, "Angelica-VKRT-spots");
        t.setDaemon(true);
        return t;
    });

    private static VkRtContext ctx;
    private static VkDevice vk;
    private static long commandPool, queries;
    private static float nanosPerTick;
    private static Job[] jobs;
    private static int next;
    private static Pipelines pipelines;
    private static Future<Pipelines> compiling;
    private static VkRtBuffer head, table, todo, holes, holesUp;
    private static int[] band;
    private static AtlasHoles atlas;
    private static boolean clear, live, failed;
    private static int epoch, picture;
    private static final ArrayList<Change> changes = new ArrayList<>();
    private static boolean moving;
    // of the last job that is done
    private static int seen, tiles, open, shaded;
    private static int keep = KEEP;
    private static double nanosPerSpot = 60, sweepNanos;

    private VkRtSpots() {}

    static long address() {
        return live ? head.address : 0;
    }

    // ---------------------------------------------------------------- what changes

    // Corners in the TLAS's space. lamps: how far their light goes, 0 when it was something else
    static void changed(float x0, float y0, float z0, float x1, float y1, float z1, float lamps) {
        if (ctx == null || changes.size() > CHANGES) return;
        changes.add(new Change(x0, y0, z0, x1, y1, z1, lamps));
    }

    static void sectionChanged(int x, int y, int z, float lamps) {
        final float x0 = (x << 4) - VkRtTerrain.originX(), y0 = y << 4, z0 = (z << 4) - VkRtTerrain.originZ();
        changed(x0, y0, z0, x0 + 16, y0 + 16, z0 + 16, lamps);
    }

    // Whether anything does
    static void moving(boolean any) {
        moving = any;
    }

    // ---------------------------------------------------------------- once a frame

    static void frame() {
        if (failed) return;
        try {
            if (ctx == null) init();
            for (int i = 0; i < JOBS_RUNNING; i++) {
                final Job job = jobs[(next + i) % JOBS_RUNNING];
                if (job.running && vkGetFenceStatus(vk, job.fence) == VK_SUCCESS) finish(job);
            }
            final VkRtAreaLights.Grid grid = VkRtAreaLights.grid();
            final long tlas = VkRtTerrain.tlasAddress();
            if (!ready() || tlas == 0 || grid == null) {
                live = false;
                return;
            }
            // the GPU is behind: the pack goes on with what is there
            if (jobs[next].running) return;
            final AtlasHoles now = VkRt.game() == null ? null : VkRt.game().holes();
            if (now == null) {
                live = false;
                return;
            }
            if (now != atlas) holes(now);
            record(tlas, grid);
            live = true;
        } catch (Throwable t) {
            failed = true;
            live = false;
            VkRt.LOG.error("stored lamp light: stopped after an error", t);
        }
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

    private static void holes(AtlasHoles now) {
        final long bytes = (long) now.bands() * now.bandInts() * 4;
        final VkRtBuffer old = holes, oldUp = holesUp;
        final VkDevice device = vk;
        if (old != null) VkRtRetired.add(device, 0, () -> {
            old.destroy(device);
            oldUp.destroy(device);
        });
        holes = holesUp = null;
        holes = VkRtBuffer.create(ctx, bytes, VkRtBuffer.RECORDS, false);
        // each running job has its own part
        band = new int[now.bandInts()];
        holesUp = VkRtBuffer.create(ctx, JOBS_RUNNING * BANDS * band.length * 4L, VkRtBuffer.UPLOAD, true);
        atlas = now;
        now.all();
        // solid until the first upload
        solid = true;
    }

    private static final int BANDS = 32;
    private static boolean solid;

    private static void record(long tlas, VkRtAreaLights.Grid grid) {
        final Job job = jobs[next];
        final int number = next;
        next = (next + 1) % JOBS_RUNNING;
        picture = picture + 1 & 0x3FFFFFFF;
        final VkCommandBuffer commands = job.commands;
        final int fresh = budget(SPEND, FRESH_LEAST, FRESH_MOST), again = budget(AGAIN, AGAIN_LEAST, AGAIN_MOST);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkRtBuffer.check(vkResetCommandBuffer(commands, 0), "vkResetCommandBuffer");
            VkRtBuffer.check(vkBeginCommandBuffer(commands, VkCommandBufferBeginInfo.calloc(stack).sType$Default().flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT)), "vkBeginCommandBuffer");
            vkCmdResetQueryPool(commands, queries, job.query, STAMPS);
            // after the picture before: it wrote what it wants
            barrier(stack, commands, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT);
            vkCmdWriteTimestamp(commands, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, queries, job.query);
            if (clear) {
                vkCmdFillBuffer(commands, table.buffer, 0, LIGHTS, 0);
                vkCmdFillBuffer(commands, table.buffer, LIGHTS, PLACES - LIGHTS, 0xFFFFFFFF);
                final ByteBuffer words = stack.calloc(16, HEAD_BYTES);
                words.putLong(0, table.address).putLong(8, table.address + LIGHTS).putLong(16, table.address + PLACES).putLong(24, table.address + SEEN).putLong(32, table.address + ASKS);
                words.putInt(48, BUCKETS - 1).putInt(56, WANTED - 1);
                vkCmdUpdateBuffer(commands, head.buffer, 0, words);
                clear = false;
            }
            if (solid) vkCmdFillBuffer(commands, holes.buffer, 0, VK_WHOLE_SIZE, 0xFFFFFFFF);
            // the fills may touch the same memory
            barrier(stack, commands, VK_PIPELINE_STAGE_TRANSFER_BIT);
            solid = false;
            final VkBufferCopy.Buffer region = VkBufferCopy.calloc(1, stack);
            for (int i = 0; i < BANDS; i++) {
                final int b = atlas.take(band);
                if (b < 0) break;
                final long at = (long) (number * BANDS + i) * band.length * 4, to = (long) b * band.length * 4;
                memIntBuffer(holesUp.mapped + at, band.length).put(band);
                vkCmdCopyBuffer(commands, holesUp.buffer, holes.buffer, region.srcOffset(at).dstOffset(to).size(band.length * 4L));
            }
            final int count = changes.size() > CHANGES ? 0 : changes.size();
            final ByteBuffer scene = stack.calloc(16, SCENE_BYTES + CHANGES * 32);
            final long lamps = grid.buffer().address;
            scene.putLong(0, tlas).putLong(8, VkRtTerrain.tableAddress());
            scene.putLong(16, lamps).putLong(24, lamps + grid.cells()).putLong(32, lamps + grid.indices()).putLong(40, lamps + grid.aggregates());
            scene.putLong(48, holes.address).putLong(56, VkRt.packBounce() ? VkRtBounce.address() : 0);
            scene.putFloat(64, grid.minX() - grid.originX()).putFloat(68, 0f).putFloat(72, grid.minZ() - grid.originZ()).putFloat(76, VkRtAreaLights.CELL);
            scene.putInt(80, VkRtAreaLights.GRID_XZ).putInt(84, VkRtAreaLights.GRID_Y).putInt(88, VkRtAreaLights.GRID_XZ);
            scene.putInt(96, atlas.width).putInt(100, atlas.height);
            for (int i = 0; i < count; i++) {
                final Change c = changes.get(i);
                final int at = SCENE_BYTES + i * 32;
                scene.putFloat(at, c.x0).putFloat(at + 4, c.y0).putFloat(at + 8, c.z0).putFloat(at + 12, c.lamps);
                scene.putFloat(at + 16, c.x1).putFloat(at + 20, c.y1).putFloat(at + 24, c.z1);
            }
            vkCmdUpdateBuffer(commands, job.scene.buffer, 0, scene);
            vkCmdUpdateBuffer(commands, head.buffer, 52, stack.calloc(4).putInt(0, picture));
            vkCmdUpdateBuffer(commands, todo.buffer, 0, stack.calloc(LISTS * 4).putInt((T_SHADE + 1) * 4, 1).putInt((T_SHADE + 2) * 4, 1));
            barrier(stack, commands, VK_PIPELINE_STAGE_TRANSFER_BIT);

            final ByteBuffer push = stack.calloc(8, PUSH_BYTES);
            push.putLong(0, head.address).putLong(8, job.scene.address).putLong(16, todo.address);
            // so that all on the screen get their turn
            push.putInt(24, keep).putInt(28, Math.max(1, (seen + again - 1) / again)).putInt(32, fresh).putInt(36, again).putInt(40, count).putInt(44, moving ? 1 : 0);
            vkCmdPushConstants(commands, pipelines.layout, VK_SHADER_STAGE_COMPUTE_BIT, 0, push);
            vkCmdBindPipeline(commands, VK_PIPELINE_BIND_POINT_COMPUTE, pipelines.jobs[SWEEP]);
            vkCmdDispatch(commands, TILES / 64, 1, 1);
            barrier(stack, commands, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);
            if (moving) {
                vkCmdBindPipeline(commands, VK_PIPELINE_BIND_POINT_COMPUTE, pipelines.jobs[SHADE]);
                vkCmdDispatchIndirect(commands, todo.buffer, T_SHADE * 4);
                barrier(stack, commands, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);
            }
            vkCmdBindPipeline(commands, VK_PIPELINE_BIND_POINT_COMPUTE, pipelines.jobs[COUNT]);
            vkCmdDispatch(commands, 1, 1, 1);
            barrier(stack, commands, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);
            vkCmdWriteTimestamp(commands, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, queries, job.query + 1);
            vkCmdBindPipeline(commands, VK_PIPELINE_BIND_POINT_COMPUTE, pipelines.jobs[TRACE]);
            vkCmdDispatchIndirect(commands, todo.buffer, 0);
            vkCmdCopyBuffer(commands, todo.buffer, job.back.buffer, region.srcOffset(0).dstOffset(0).size(LISTS * 4L));
            // for the picture that comes, and the next job
            barrier(stack, commands, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT);
            vkCmdWriteTimestamp(commands, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, queries, job.query + 2);
            VkRtBuffer.check(vkEndCommandBuffer(commands), "vkEndCommandBuffer");
            VkRtBuffer.check(vkResetFences(vk, job.fence), "vkResetFences");
            VkRtBuffer.check(ctx.submitToDraw(VkSubmitInfo.calloc(stack).sType$Default().pCommandBuffers(stack.pointers(commands)), job.fence), "vkQueueSubmit");
        }
        changes.clear();
        job.running = true;
        job.epoch = epoch;
    }

    // Spots that fit in that many 1/100 ms
    private static int budget(int spend, int least, int most) {
        return Math.max(least, Math.min(most, (int) (spend * 1e4 / nanosPerSpot)));
    }

    private static void barrier(MemoryStack stack, VkCommandBuffer commands, int from) {
        final VkMemoryBarrier.Buffer barrier = VkMemoryBarrier.calloc(1, stack);
        barrier.get(0).sType$Default().srcAccessMask(VK_ACCESS_MEMORY_WRITE_BIT).dstAccessMask(VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT);
        vkCmdPipelineBarrier(commands, from, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT | VK_PIPELINE_STAGE_HOST_BIT, 0, barrier, null, null);
    }

    private static void finish(Job job) {
        job.running = false;
        if (job.epoch != epoch) return;
        final long back = job.back.mapped;
        seen = memGetInt(back + T_SEEN * 4);
        tiles = memGetInt(back + T_TILES * 4);
        open = memGetInt(back + T_OPEN * 4);
        shaded = memGetInt(back + T_SHADED * 4);
        final int done = memGetInt(back);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            final LongBuffer ticks = stack.mallocLong(STAMPS);
            if (vkGetQueryPoolResults(vk, queries, job.query, STAMPS, ticks, 8, VK_QUERY_RESULT_64_BIT) == VK_SUCCESS) {
                sweepNanos = (ticks.get(1) - ticks.get(0)) * (double) nanosPerTick;
                final double nanos = (ticks.get(2) - ticks.get(1)) * (double) nanosPerTick / Math.max(done, 1);
                // a job with little to do is mostly waiting
                if (done > 256) nanosPerSpot += (Math.max(5, Math.min(5000, nanos)) - nanosPerSpot) * (nanos > nanosPerSpot ? 0.3 : 0.1);
            }
        }
        // a full table has no room for what is seen now
        if (tiles > TILES / 2) keep = Math.max(KEEP_LEAST, keep * 7 / 8);
        else if (tiles < TILES / 3) keep = Math.min(KEEP, keep + 10);
        counted[FRAMES]++;
        counted[NEW] += memGetInt(back + T_NEW * 4);
        counted[CHANGED] += memGetInt(back + T_CHANGED_NOW * 4);
        counted[ALL] += done;
        if (COUNTS) report();
    }

    // What it did in the last seconds, for the log with -Dangelica.vkrt.debug=true
    private static final boolean COUNTS = Boolean.getBoolean(RayTracing.DEBUG_KEY);
    private static final int FRAMES = 0, NEW = 1, CHANGED = 2, ALL = 3;
    private static final long[] counted = new long[4];
    private static long countedSince;

    private static void report() {
        final long now = System.nanoTime();
        if (now - countedSince < 5_000_000_000L) return;
        countedSince = now;
        VkRt.LOG.info(String.format(Locale.ROOT, "stored lamp light, 5 s: %d pictures, %d new spots, %d after changes, %d in all; %s", counted[FRAMES], counted[NEW], counted[CHANGED], counted[ALL], stats()));
        Arrays.fill(counted, 0);
    }

    static boolean failed() {
        return failed;
    }

    static String stats() {
        if (failed) return VkRt.STOPPED;
        return ctx == null ? null : String.format(Locale.ROOT, "%dk spots on the screen, %d%% of the table, %d open, %d still parts, %d tiles in moving shadows, %.0f ns a spot, %.2f ms for the table and moving shadows", seen / 1000, 100 * tiles / TILES, open,
            VkRtStill.size(), shaded, nanosPerSpot, sweepNanos / 1e6);
    }

    // ---------------------------------------------------------------- Vulkan

    // Parts of the table buffer: keys first
    private static final long LIGHTS = TILES * 4L, PLACES = LIGHTS + TILES * 256L, SEEN = PLACES + TILES * 32L, ASKS = SEEN + TILES * 4L, TABLE_BYTES = ASKS + WANTED * 4L;

    private static void init() {
        ctx = VkRt.context();
        vk = ctx.device;
        table = VkRtBuffer.create(ctx, TABLE_BYTES, VkRtBuffer.RECORDS, false);
        head = VkRtBuffer.create(ctx, HEAD_BYTES, VkRtBuffer.RECORDS, false);
        todo = VkRtBuffer.create(ctx, (LISTS + 2L * LIST + ON_SCREEN) * 4, VkRtBuffer.RECORDS | VK_BUFFER_USAGE_INDIRECT_BUFFER_BIT | VK_BUFFER_USAGE_TRANSFER_SRC_BIT, false);
        clear = true;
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
                job.scene = VkRtBuffer.create(ctx, SCENE_BYTES + CHANGES * 32L, VkRtBuffer.RECORDS, false);
                job.back = VkRtBuffer.create(ctx, LISTS * 4L, VK_BUFFER_USAGE_TRANSFER_DST_BIT | VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT, true);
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
        try (InputStream in = VkRtSpots.class.getResourceAsStream(SHADER)) {
            if (in == null) throw new IOException(SHADER + " is not in the jar");
            source = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        final int line = source.indexOf('\n') + 1;
        final long[] made = new long[JOBS.length];
        try (MemoryStack stack = MemoryStack.stackPush()) {
            final LongBuffer pHandle = stack.mallocLong(1);
            VkRtBuffer.check(vkCreatePipelineLayout(device, VkPipelineLayoutCreateInfo.calloc(stack).sType$Default()
                .pPushConstantRanges(VkPushConstantRange.calloc(1, stack).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT).size(PUSH_BYTES)), null, pHandle), "vkCreatePipelineLayout");
            final long layout = pHandle.get(0);
            for (int i = 0; i < JOBS.length; i++) {
                final SpirvCompiler.Result compiled = SpirvCompiler.compile(source.substring(0, line) + "#define " + JOBS[i] + "\n" + source.substring(line),
                    Shaderc.shaderc_compute_shader, "vkrt_spots_" + JOBS[i], VkRtSelfTest.OPTIONS);
                if (compiled.spirv() == null) throw new IllegalStateException("shaderc rejected spots.csh " + JOBS[i] + ": " + compiled.error());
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
                made[i] = pHandle.get(0);
            }
            return new Pipelines(device, layout, made);
        }
    }

    // Another world: the same places have other light
    static void worldGone() {
        epoch++;
        live = false;
        clear = true;
        changes.clear();
        moving = false;
        seen = tiles = open = shaded = 0;
    }

    // Starts over, what the GPU may still read is freed later
    static void retire() {
        if (ctx != null) {
            final List<VkRtBuffer> buffers = new ArrayList<>(Arrays.asList(table, head, todo));
            if (holes != null) buffers.addAll(Arrays.asList(holes, holesUp));
            final long[] fences = new long[JOBS_RUNNING];
            for (int i = 0; i < JOBS_RUNNING; i++) {
                // stopped while it started
                if (jobs == null || jobs[i] == null) break;
                fences[i] = jobs[i].fence;
                // a few frames at most, and only when the pack changes
                if (jobs[i].running) vkWaitForFences(vk, jobs[i].fence, true, 2_000_000_000L);
                buffers.add(jobs[i].scene);
                buffers.add(jobs[i].back);
            }
            final VkDevice device = vk;
            final long oldPool = commandPool, oldQueries = queries;
            VkRtRetired.add(device, 0, () -> {
                for (final VkRtBuffer buffer : buffers) if (buffer != null) buffer.destroy(device);
                for (final long fence : fences) vkDestroyFence(device, fence, null);
                vkDestroyQueryPool(device, oldQueries, null);
                vkDestroyCommandPool(device, oldPool, null);
            });
        }
        worldGone();
        table = head = todo = holes = holesUp = null;
        atlas = null;
        jobs = null;
        commandPool = queries = 0;
        failed = false;
        ctx = null;
        vk = null;
    }

    // The device goes: after retire
    static void destroy() {
        try {
            if (compiling != null) pipelines = compiling.get();
        } catch (Exception e) {
            VkRt.LOG.warn("stored lamp light: {}", e.toString());
        }
        compiling = null;
        if (pipelines == null) return;
        for (final long pipeline : pipelines.jobs) vkDestroyPipeline(pipelines.vk, pipeline, null);
        vkDestroyPipelineLayout(pipelines.vk, pipelines.layout, null);
        pipelines = null;
    }
}
