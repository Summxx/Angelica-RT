package com.gtnewhorizons.angelica.sdlgpu.rt;

import com.gtnewhorizons.angelica.glsm.profiling.Tracy;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties;
import org.lwjgl.vulkan.VkQueryPoolCreateInfo;
import org.lwjgl.vulkan.VkQueueFamilyProperties;

import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.util.Arrays;
import java.util.Locale;

import static org.lwjgl.vulkan.KHRAccelerationStructure.VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR;
import static org.lwjgl.vulkan.VK10.*;

/** What the terrain and entity builds cost: GPU timestamps around each part of a job, CPU time of the client thread. */
final class VkRtTimings {
    // GPU parts in the order a job builds them, each ends with a timestamp
    static final int SECTIONS = 0, ENTITIES = 1, TLAS = 2;
    // CPU parts
    static final int TAKE = 3, JOB = 4;
    private static final int GPU_PARTS = 3, PARTS = 5;
    private static final long WINDOW_NANOS = 1_000_000_000L;
    private static final long[] PLOTS = {
        Tracy.plotHandle("rt.gpu.sectionsUs"), Tracy.plotHandle("rt.gpu.entitiesUs"), Tracy.plotHandle("rt.gpu.tlasUs"),
        Tracy.plotHandle("rt.cpu.takeUs"), Tracy.plotHandle("rt.cpu.jobUs")
    };

    private final VkDevice vk;
    // 0 when the queue has no timestamps
    private final long pool;
    private final double nanosPerTick;
    private final long tickMask;
    private final double[] sums = new double[PARTS];
    private long windowStart = System.nanoTime();
    private int frames;
    private String text;

    VkRtTimings(VkRtContext ctx) {
        vk = ctx.device;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            final IntBuffer count = stack.mallocInt(1);
            vkGetPhysicalDeviceQueueFamilyProperties(ctx.physicalDevice, count, null);
            final VkQueueFamilyProperties.Buffer families = VkQueueFamilyProperties.calloc(count.get(0), stack);
            vkGetPhysicalDeviceQueueFamilyProperties(ctx.physicalDevice, count, families);
            final int bits = families.get(ctx.queueFamily).timestampValidBits();
            tickMask = bits == 64 ? -1L : (1L << bits) - 1;
            final VkPhysicalDeviceProperties properties = VkPhysicalDeviceProperties.calloc(stack);
            vkGetPhysicalDeviceProperties(ctx.physicalDevice, properties);
            nanosPerTick = properties.limits().timestampPeriod();
            if (bits == 0) {
                pool = 0;
                return;
            }
            final LongBuffer pPool = stack.mallocLong(1);
            VkRtBuffer.check(vkCreateQueryPool(vk, VkQueryPoolCreateInfo.calloc(stack).sType$Default().queryType(VK_QUERY_TYPE_TIMESTAMP)
                .queryCount(GPU_PARTS + 1), null, pPool), "vkCreateQueryPool");
            pool = pPool.get(0);
        }
    }

    void begin(VkCommandBuffer commands) {
        if (pool == 0) return;
        vkCmdResetQueryPool(commands, pool, 0, GPU_PARTS + 1);
        vkCmdWriteTimestamp(commands, VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR, pool, 0);
    }

    // Every part of every job, also when it had nothing to build
    void end(VkCommandBuffer commands, int part) {
        if (pool != 0) vkCmdWriteTimestamp(commands, VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR, pool, part + 1);
    }

    // The job's fence has signalled
    void read() {
        if (pool == 0) return;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            final LongBuffer ticks = stack.mallocLong(GPU_PARTS + 1);
            if (vkGetQueryPoolResults(vk, pool, 0, GPU_PARTS + 1, ticks, Long.BYTES, VK_QUERY_RESULT_64_BIT) != VK_SUCCESS) return;
            for (int part = 0; part < GPU_PARTS; part++) add(part, (ticks.get(part + 1) - ticks.get(part) & tickMask) * nanosPerTick);
        }
    }

    void add(int part, double nanos) {
        sums[part] += nanos;
        Tracy.plot(PLOTS[part], nanos / 1e3);
    }

    void frame() {
        frames++;
        final long now = System.nanoTime();
        if (now - windowStart < WINDOW_NANOS) return;
        final double perFrame = 1e-6 / frames;
        final String gpu = pool == 0 ? "GPU not measured" : String.format(Locale.ROOT, "GPU sections %.2f, entities %.2f, TLAS %.2f",
            sums[SECTIONS] * perFrame, sums[ENTITIES] * perFrame, sums[TLAS] * perFrame);
        text = String.format(Locale.ROOT, "%s, CPU sections %.2f, jobs %.2f ms", gpu, sums[TAKE] * perFrame, sums[JOB] * perFrame);
        Arrays.fill(sums, 0);
        windowStart = now;
        frames = 0;
    }

    // Milliseconds per frame over the last second, null before the first one
    String text() {
        return text;
    }

    void destroy() {
        if (pool != 0) vkDestroyQueryPool(vk, pool, null);
    }
}
