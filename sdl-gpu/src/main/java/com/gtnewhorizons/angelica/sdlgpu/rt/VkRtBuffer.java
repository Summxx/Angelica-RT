package com.gtnewhorizons.angelica.sdlgpu.rt;

import com.gtnewhorizons.angelica.glsm.profiling.Tracy;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkBufferCreateInfo;
import org.lwjgl.vulkan.VkBufferDeviceAddressInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkMemoryAllocateFlagsInfo;
import org.lwjgl.vulkan.VkMemoryAllocateInfo;
import org.lwjgl.vulkan.VkMemoryRequirements;
import org.lwjgl.vulkan.VkPhysicalDeviceMemoryProperties;

import java.nio.LongBuffer;

import static org.lwjgl.vulkan.KHRAccelerationStructure.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR;
import static org.lwjgl.vulkan.KHRAccelerationStructure.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_STORAGE_BIT_KHR;
import static org.lwjgl.vulkan.VK10.*;
import static org.lwjgl.vulkan.VK12.VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT;
import static org.lwjgl.vulkan.VK12.VK_MEMORY_ALLOCATE_DEVICE_ADDRESS_BIT;
import static org.lwjgl.vulkan.VK12.vkGetBufferDeviceAddress;

/** A Vulkan buffer with its own memory and a device address. */
final class VkRtBuffer {
    private static final Tracy.ZoneId Z_CREATE = Tracy.zoneId("rtMemory");
    static final int BUILD_INPUT = VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR | VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT;
    static final int SCRATCH = VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT;
    static final int STORAGE = VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_STORAGE_BIT_KHR | VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT;
    static final int RECORDS = VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT | VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT;
    static final int UPLOAD = VK_BUFFER_USAGE_TRANSFER_SRC_BIT | VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT;

    final long buffer;
    final long memory;
    final long size;
    final long address;
    final long mapped; // 0 unless host visible

    private VkRtBuffer(long buffer, long memory, long size, long address, long mapped) {
        this.buffer = buffer;
        this.memory = memory;
        this.size = size;
        this.address = address;
        this.mapped = mapped;
    }

    static VkRtBuffer create(VkRtContext ctx, long size, int usage, boolean hostVisible) {
        Tracy.beginZone(Z_CREATE);
        try {
            return make(ctx, size, usage, hostVisible);
        } finally {
            Tracy.endZone();
        }
    }

    private static VkRtBuffer make(VkRtContext ctx, long size, int usage, boolean hostVisible) {
        final VkDevice vk = ctx.device;
        final int wanted = hostVisible ? VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT : VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            final LongBuffer pBuffer = stack.mallocLong(1);
            check(vkCreateBuffer(vk, VkBufferCreateInfo.calloc(stack).sType$Default().size(size).usage(usage).sharingMode(VK_SHARING_MODE_EXCLUSIVE), null, pBuffer), "vkCreateBuffer");
            final long buffer = pBuffer.get(0);
            long memory = 0;
            try {
                final VkMemoryRequirements requirements = VkMemoryRequirements.calloc(stack);
                vkGetBufferMemoryRequirements(vk, buffer, requirements);
                final VkPhysicalDeviceMemoryProperties types = VkPhysicalDeviceMemoryProperties.calloc(stack);
                vkGetPhysicalDeviceMemoryProperties(ctx.physicalDevice, types);
                int type = -1;
                for (int i = 0; i < types.memoryTypeCount() && type < 0; i++) {
                    if ((requirements.memoryTypeBits() & (1 << i)) != 0 && (types.memoryTypes(i).propertyFlags() & wanted) == wanted) type = i;
                }
                if (type < 0) throw new IllegalStateException("no Vulkan memory type for flags 0x" + Integer.toHexString(wanted));

                final VkMemoryAllocateFlagsInfo flags = VkMemoryAllocateFlagsInfo.calloc(stack).sType$Default().flags(VK_MEMORY_ALLOCATE_DEVICE_ADDRESS_BIT);
                final LongBuffer pMemory = stack.mallocLong(1);
                check(vkAllocateMemory(vk, VkMemoryAllocateInfo.calloc(stack).sType$Default().allocationSize(requirements.size()).memoryTypeIndex(type).pNext(flags.address()), null, pMemory), "vkAllocateMemory");
                memory = pMemory.get(0);
                check(vkBindBufferMemory(vk, buffer, memory, 0), "vkBindBufferMemory");
                long mapped = 0;
                if (hostVisible) {
                    final PointerBuffer pMapped = stack.mallocPointer(1);
                    check(vkMapMemory(vk, memory, 0, VK_WHOLE_SIZE, 0, pMapped), "vkMapMemory");
                    mapped = pMapped.get(0);
                }
                final long address = vkGetBufferDeviceAddress(vk, VkBufferDeviceAddressInfo.calloc(stack).sType$Default().buffer(buffer));
                VkRtTrace.log("BUFFER+ " + VkRtTrace.hex(address) + " size=" + size + " allocated=" + requirements.size() + " usage=0x" + Integer.toHexString(usage)
                    + " memoryType=" + type + " by " + VkRtTrace.caller());
                return new VkRtBuffer(buffer, memory, size, address, mapped);
            } catch (RuntimeException e) {
                vkDestroyBuffer(vk, buffer, null);
                if (memory != 0) vkFreeMemory(vk, memory, null);
                throw e;
            }
        }
    }

    void destroy(VkDevice vk) {
        Tracy.beginZone(Z_CREATE);
        VkRtTrace.log("BUFFER- " + VkRtTrace.hex(address) + " size=" + size + " by " + VkRtTrace.caller());
        VkRtTrace.flush();
        vkDestroyBuffer(vk, buffer, null);
        vkFreeMemory(vk, memory, null);
        Tracy.endZone();
    }

    static void check(int result, String what) {
        if (result != VK_SUCCESS) throw new IllegalStateException(what + " returned " + result);
    }
}
