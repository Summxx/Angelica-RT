package com.gtnewhorizons.angelica.sdlgpu.rt;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Sections share large buffers, drivers limit the number of allocations. */
final class VkRtArena {
    private static final long BLOCK_BYTES = 32L << 20;
    private static final long ALIGN = 256;
    private static final int BLOCK_SHIFT = 40;
    private static final long OFFSET_MASK = (1L << BLOCK_SHIFT) - 1;

    private static final class Block {
        VkRtBuffer buffer;
        final TreeMap<Long, Long> free = new TreeMap<>(); // offset -> length
    }

    private final VkRtContext ctx;
    private final int usage;
    private final List<Block> blocks = new ArrayList<>();
    private long used;
    private long reserved;

    VkRtArena(VkRtContext ctx, int usage) {
        this.ctx = ctx;
        this.usage = usage;
    }

    long alloc(long bytes) {
        final long size = (bytes + ALIGN - 1) / ALIGN * ALIGN;
        for (int b = 0; b < blocks.size(); b++) {
            final Block block = blocks.get(b);
            if (block.buffer == null) continue;
            for (final Map.Entry<Long, Long> range : block.free.entrySet()) {
                if (range.getValue() >= size) return take(b, block, range.getKey(), range.getValue(), size);
            }
        }
        final Block block = new Block();
        final long blockSize = Math.max(BLOCK_BYTES, size);
        block.buffer = VkRtBuffer.create(ctx, blockSize, usage, false);
        block.free.put(0L, blockSize);
        reserved += blockSize;
        int index = -1;
        for (int b = 0; b < blocks.size() && index < 0; b++) {
            if (blocks.get(b).buffer == null) index = b;
        }
        if (index < 0) {
            index = blocks.size();
            blocks.add(block);
        } else {
            blocks.set(index, block);
        }
        return take(index, block, 0L, blockSize, size);
    }

    private long take(int index, Block block, long offset, long length, long size) {
        block.free.remove(offset);
        if (length > size) block.free.put(offset + size, length - size);
        used += size;
        return ((long) index << BLOCK_SHIFT) | offset;
    }

    void free(long handle, long bytes) {
        final long size = (bytes + ALIGN - 1) / ALIGN * ALIGN;
        final Block block = blocks.get((int) (handle >>> BLOCK_SHIFT));
        long offset = handle & OFFSET_MASK;
        long length = size;
        final Map.Entry<Long, Long> before = block.free.floorEntry(offset);
        if (before != null && before.getKey() + before.getValue() == offset) {
            offset = before.getKey();
            length += before.getValue();
            block.free.remove(offset);
        }
        final Long after = block.free.get(offset + length);
        if (after != null) {
            block.free.remove(offset + length);
            length += after;
        }
        block.free.put(offset, length);
        used -= size;
        // keep the last block
        if (length == block.buffer.size && reserved > block.buffer.size) {
            reserved -= block.buffer.size;
            block.buffer.destroy(ctx.device);
            block.buffer = null;
            block.free.clear();
        }
    }

    long buffer(long handle) {
        return blocks.get((int) (handle >>> BLOCK_SHIFT)).buffer.buffer;
    }

    long offset(long handle) {
        return handle & OFFSET_MASK;
    }

    long address(long handle) {
        return blocks.get((int) (handle >>> BLOCK_SHIFT)).buffer.address + (handle & OFFSET_MASK);
    }

    long usedBytes() {
        return used;
    }

    void destroy() {
        for (final Block block : blocks) {
            if (block.buffer != null) block.buffer.destroy(ctx.device);
        }
        blocks.clear();
        used = reserved = 0;
    }
}
