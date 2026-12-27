package com.gtnewhorizons.angelica.sdlgpu.rt;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.stream.Collectors;

/**
 * Test build only: writes what ray tracing does with GPU memory to logs/angelica-rt-memory.log, to find whose address
 * a GPU page fault hit. Written out at least once a frame, the lines before a lost device are there.
 */
final class VkRtTrace {
    private static final StackWalker WALKER = StackWalker.getInstance();
    private static final long START = System.nanoTime();
    private static BufferedWriter out;
    private static boolean failed;
    private static long frame;

    private VkRtTrace() {}

    static String hex(long address) {
        return "0x" + Long.toHexString(address);
    }

    static synchronized void log(String line) {
        if (failed) return;
        try {
            if (out == null) {
                final Path file = Paths.get("logs", "angelica-rt-memory.log").toAbsolutePath();
                Files.createDirectories(file.getParent());
                out = Files.newBufferedWriter(file);
                VkRt.LOG.info("test build: GPU memory of the ray tracing is traced in {}", file);
            }
            out.write((System.nanoTime() - START) / 1000 + " f" + frame + " " + line + "\n");
        } catch (IOException e) {
            stop(e);
        }
    }

    static synchronized void flush() {
        if (failed || out == null) return;
        try {
            out.flush();
        } catch (IOException e) {
            stop(e);
        }
    }

    static synchronized void frame() {
        frame++;
        flush();
    }

    private static void stop(IOException e) {
        failed = true;
        VkRt.LOG.warn("test build: the memory trace stopped: {}", e.toString());
    }

    // Who asked for a buffer, the nearest methods first
    static String caller() {
        return WALKER.walk(frames -> frames
            .filter(f -> !f.getClassName().endsWith(".VkRtTrace") && !f.getClassName().endsWith(".VkRtBuffer"))
            .limit(3)
            .map(f -> f.getClassName().substring(f.getClassName().lastIndexOf('.') + 1) + "." + f.getMethodName() + ":" + f.getLineNumber())
            .collect(Collectors.joining("<")));
    }
}
