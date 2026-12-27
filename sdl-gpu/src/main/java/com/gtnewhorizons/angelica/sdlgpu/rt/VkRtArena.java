package com.gtnewhorizons.angelica.sdlgpu.rt;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/** Sections share large buffers, drivers limit the number of allocations. */
final class VkRtArena {
    private static final long BLOCK_BYTES = 32L << 20;
    private static final long ALIGN = 256;
    private static final int BLOCK_SHIFT = 40;
    private static final long OFFSET_MASK = (1L << BLOCK_SHIFT) - 1;

    // The driver takes milliseconds for a block, far too long inside a frame: the next one is made beforehand
    private static final long SPARE_BELOW = BLOCK_BYTES / 2;
    private static final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        final Thread t = new Thread(r, "Angelica-VKRT-memory");
        t.setDaemon(true);
        return t;
    });

    private static final class Block {
        VkRtBuffer buffer;
        final TreeMap<Long, Long> free = new TreeMap<>(); // offset -> length
    }

    private final VkRtContext ctx;
    private final int usage;
    private final List<Block> blocks = new ArrayList<>();
    private long used;
    private long reserved;
    private Future<VkRtBuffer> spare;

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
        if (blockSize == BLOCK_BYTES) block.buffer = takeSpare();
        if (block.buffer == null) block.buffer = VkRtBuffer.create(ctx, blockSize, usage, false);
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
        if (reserved - used < SPARE_BELOW) prepareSpare();
        VkRtTrace.log("RANGE+ " + VkRtTrace.hex(block.buffer.address + offset) + " size=" + size + " usage=0x" + Integer.toHexString(usage));
        return ((long) index << BLOCK_SHIFT) | offset;
    }

    private void prepareSpare() {
        if (spare == null) spare = worker.submit(() -> VkRtBuffer.create(ctx, BLOCK_BYTES, usage, false));
    }

    // Null when there is none, waits for one on its way
    private VkRtBuffer takeSpare() {
        final Future<VkRtBuffer> taken = spare;
        spare = null;
        if (taken == null) return null;
        try {
            return taken.get();
        } catch (InterruptedException e) {
            // asked for again by destroy()
            spare = taken;
            Thread.currentThread().interrupt();
            return null;
        } catch (ExecutionException e) {
            return null;
        }
    }

    void free(long handle, long bytes) {
        final long size = (bytes + ALIGN - 1) / ALIGN * ALIGN;
        final Block block = blocks.get((int) (handle >>> BLOCK_SHIFT));
        long offset = handle & OFFSET_MASK;
        long length = size;
        VkRtTrace.log("RANGE- " + VkRtTrace.hex(block.buffer.address + offset) + " size=" + size + " usage=0x" + Integer.toHexString(usage));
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
            final VkRtBuffer empty = block.buffer;
            if (spare == null && empty.size == BLOCK_BYTES) spare = CompletableFuture.completedFuture(empty);
            else worker.execute(() -> empty.destroy(ctx.device));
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

    /** Before the device goes away */
    static void drain() {
        try {
            worker.submit(() -> {}).get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException e) {
            // nothing to do about it
        }
    }

    long usedBytes() {
        return used;
    }

    void destroy() {
        for (final Block block : blocks) {
            if (block.buffer != null) block.buffer.destroy(ctx.device);
        }
        blocks.clear();
        final VkRtBuffer left = takeSpare();
        if (left != null) left.destroy(ctx.device);
        used = reserved = 0;
    }
}
