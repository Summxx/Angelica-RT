package com.gtnewhorizons.angelica.sdlgpu.rt;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The listed lights of a cell stand for all that reach it, and stay the same ones when the grid is built from another place. */
class VkRtFarGridTest {
    private static final int XZ = 8, Y = 4, CELL = VkRtFarGrid.CELL;

    @Test
    void theListsWeighAsMuchAsAllLights() {
        for (int seed = 1; seed <= 10; seed++) {
            final VkRtAreaGrid.Input in = scene(new Random(seed), 600);
            final VkRtFarGrid.Output all = VkRtFarGrid.build(in, 0, 0, XZ, Y, 0, 0, 600, 1), few = VkRtFarGrid.build(in, 0, 0, XZ, Y, 0, 0, 16, 16);
            assertEquals(all.pairs, few.pairs);
            boolean cut = false;
            for (int c = 0; c < XZ * XZ * Y; c++) {
                final int n = few.data[few.cellsAt + c * 4 + 1];
                assertTrue(n <= 32);
                cut |= all.data[all.cellsAt + c * 4 + 1] > n;
                final double want = strength(all, c), got = strength(few, c);
                assertEquals(want, got, want * 0.02, "cell " + c);
            }
            assertTrue(cut, "no cell had too many lights, the test says nothing");
        }
    }

    @Test
    void walkingDoesNotChangeTheLists() {
        final VkRtAreaGrid.Input in = scene(new Random(5), 600);
        final VkRtFarGrid.Output here = VkRtFarGrid.build(in, 0, 0, XZ, Y, 0, 0, 16, 16), there = VkRtFarGrid.build(in, 24, 40, XZ, Y, 0, 0, 16, 16);
        // on the same raster whatever it starts at
        assertEquals(16, there.minX);
        assertEquals(32, there.minZ);
        for (int y = 0; y < Y; y++) {
            for (int z = 0; z < XZ - 2; z++) {
                for (int x = 0; x < XZ - 1; x++) assertArrayEquals(lights(here, x + 1 + XZ * (z + 2 + XZ * y)), lights(there, x + XZ * (z + XZ * y)));
            }
        }
    }

    private static int[] lights(VkRtFarGrid.Output out, int c) {
        final int first = out.data[out.cellsAt + c * 4];
        final int[] list = Arrays.copyOfRange(out.data, out.indicesAt + first, out.indicesAt + first + out.data[out.cellsAt + c * 4 + 1]);
        Arrays.sort(list);
        return list;
    }

    // Power over distance of the listed ones, as often as they count
    private static double strength(VkRtFarGrid.Output out, int c) {
        double sum = 0;
        final float x = out.minX + c % XZ * CELL, y = c / (XZ * XZ) * CELL, z = out.minZ + c / XZ % XZ * CELL;
        for (final int entry : lights(out, c)) {
            final int at = (entry & 0xFFFFF) * VkRtAreaGrid.LIGHT_INTS;
            final float[] low = { x, y, z };
            double gap = 0;
            for (int a = 0; a < 3; a++) {
                final float centre = Float.intBitsToFloat(out.data[at + a]);
                final float half = Math.abs(Float.intBitsToFloat(out.data[at + 4 + a])) + Math.abs(Float.intBitsToFloat(out.data[at + 8 + a]));
                final double d = Math.max(0, Math.max(low[a] - (centre + half), centre - half - (low[a] + CELL)));
                gap += d * d;
            }
            sum += Math.pow(2, (entry >>> 20) / 256.0 - 4) * Float.intBitsToFloat(out.data[at + 11]) / (1 + gap);
        }
        return sum;
    }

    private static VkRtAreaGrid.Input scene(Random random, int lights) {
        final float[] lf = new float[lights * VkRtAreaGrid.LIGHT];
        final int[] li = new int[lights * 2];
        for (int k = 0; k < lights; k++) {
            final int f = k * VkRtAreaGrid.LIGHT;
            lf[f] = random.nextFloat() * XZ * CELL;
            lf[f + 1] = random.nextFloat() * Y * CELL;
            lf[f + 2] = random.nextFloat() * XZ * CELL;
            lf[f + 3] = 0.5f;
            lf[f + 7] = random.nextBoolean() ? 0.5f : -0.5f;
            lf[f + 9] = 0.1f + random.nextFloat() * 3f;
            li[k * 2] = VkRtAreaGrid.reach(lf[f + 9]) | 200 << 8 | 0xFFFF << 16;
            li[k * 2 + 1] = 0xFFFFFF;
        }
        return new VkRtAreaGrid.Input(lf, li, lights, new float[0], 0);
    }
}
