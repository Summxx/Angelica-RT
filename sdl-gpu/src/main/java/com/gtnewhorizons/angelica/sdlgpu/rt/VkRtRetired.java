package com.gtnewhorizons.angelica.sdlgpu.rt;

import com.gtnewhorizons.angelica.glsm.backend.RenderBackend;
import org.lwjgl.vulkan.VkDevice;

import java.util.ArrayDeque;
import java.util.Iterator;

import static org.lwjgl.vulkan.VK10.VK_SUCCESS;
import static org.lwjgl.vulkan.VK10.vkGetFenceStatus;
import static org.lwjgl.vulkan.VK10.vkWaitForFences;

/**
 * Everything a part owned when the pack changed. The frame being drawn has the old addresses in commands it has not
 * submitted yet, so waiting for the GPU is not enough. Client thread.
 */
final class VkRtRetired {
    // Frames replaced memory is kept: SDL may still be tracing it, and so does the frame being drawn
    static final int KEEP_FRAMES = RenderBackend.MAX_FRAMES_IN_FLIGHT + 1;
    private static final long JOB_TIMEOUT_NANOS = 2_000_000_000L;

    // job: fence of the part's running build, 0 without one
    private record Entry(VkDevice vk, long job, Runnable free, long dieAt) {}

    private static final ArrayDeque<Entry> entries = new ArrayDeque<>();
    private static long tick;

    private VkRtRetired() {}

    static void add(VkDevice vk, long job, Runnable free) {
        entries.add(new Entry(vk, job, free, tick + KEEP_FRAMES));
    }

    // Once a frame, whatever the pack asks for
    static void frame() {
        tick++;
        VkRtTrace.frame();
        for (final Iterator<Entry> it = entries.iterator(); it.hasNext(); ) {
            final Entry entry = it.next();
            if (entry.dieAt > tick) return;
            if (entry.job != 0 && vkGetFenceStatus(entry.vk, entry.job) != VK_SUCCESS) continue;
            it.remove();
            free(entry);
        }
    }

    // The device is idle, SDL destroys it next
    static void freeAll() {
        while (!entries.isEmpty()) {
            final Entry entry = entries.poll();
            if (entry.job != 0) vkWaitForFences(entry.vk, entry.job, true, JOB_TIMEOUT_NANOS);
            free(entry);
        }
        VkRtArena.drain();
    }

    static int size() {
        return entries.size();
    }

    private static void free(Entry entry) {
        try {
            entry.free.run();
        } catch (Throwable t) {
            VkRt.LOG.warn("cleanup failed: {}", t.toString());
        }
    }
}
