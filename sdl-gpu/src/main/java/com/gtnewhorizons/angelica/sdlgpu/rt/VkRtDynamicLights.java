package com.gtnewhorizons.angelica.sdlgpu.rt;

import com.gtnewhorizons.angelica.glsm.rt.RayTracing;
import com.gtnewhorizons.angelica.glsm.rt.RayTracing.BlockLight;
import org.lwjgl.vulkan.VkDevice;

import static org.lwjgl.system.MemoryUtil.memPutFloat;
import static org.lwjgl.system.MemoryUtil.memPutInt;

/** Lights that move (held torches, burning mobs), written anew each frame. Same 16 bytes per light as the light grid. Client thread. */
final class VkRtDynamicLights {
    private static final int LIGHT_BYTES = 16;
    private static final int FRAME_BYTES = RayTracing.DYNAMIC_LIGHTS * LIGHT_BYTES;

    private static final double[] at = new double[RayTracing.DYNAMIC_LIGHTS * 3];
    private static final int[] looks = new int[RayTracing.DYNAMIC_LIGHTS];
    // A part per frame that may still be read
    private static VkRtBuffer buffer;
    private static VkDevice vk;
    private static int slot;
    private static int count;

    private VkRtDynamicLights() {}

    static void frame(BlockLight game) {
        if (buffer == null) {
            final VkRtContext ctx = VkRt.context();
            vk = ctx.device;
            buffer = VkRtBuffer.create(ctx, (long) FRAME_BYTES * VkRtRetired.KEEP_FRAMES, VkRtBuffer.SCRATCH, true);
        }
        slot = (slot + 1) % VkRtRetired.KEEP_FRAMES;
        count = game.dynamicLights(at, looks);
        long dst = buffer.mapped + (long) slot * FRAME_BYTES;
        for (int i = 0; i < count; i++, dst += LIGHT_BYTES) {
            memPutFloat(dst, (float) (at[i * 3] - VkRtTerrain.originX()));
            memPutFloat(dst + 4, (float) at[i * 3 + 1]);
            memPutFloat(dst + 8, (float) (at[i * 3 + 2] - VkRtTerrain.originZ()));
            memPutInt(dst + 12, looks[i]);
        }
    }

    static long address() {
        return buffer == null ? 0 : buffer.address + (long) slot * FRAME_BYTES;
    }

    static int count() {
        return count;
    }

    static String stats() {
        return count + " lights";
    }

    // Starts over, what the GPU may still read is freed later
    static void retire() {
        if (buffer != null) {
            final VkRtBuffer old = buffer;
            final VkDevice device = vk;
            VkRtRetired.add(device, 0, () -> old.destroy(device));
        }
        buffer = null;
        vk = null;
        count = 0;
    }
}
