package com.gtnewhorizons.angelica.sdlgpu.rt;

import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/** Every light that reaches a cell is listed or folded there, exactly once. */
class VkRtAreaGridTest {
    private static final int GRID_XZ = 6, GRID_Y = 4, CELL = 8, PER_CELL = 4, ORIGIN_X = 16, ORIGIN_Z = -32;

    @Test
    void everyCellListsOrFoldsExactlyWhatReachesIt() {
        for (int seed = 1; seed <= 20; seed++) check(scene(new Random(seed), 200, 12));
    }

    @Test
    void emptySceneHasNoCells() {
        final VkRtAreaGrid.Output out = VkRtAreaGrid.build(new VkRtAreaGrid.Input(new float[0], new int[0], 0, new float[0], 0), 0, 0, GRID_XZ, GRID_Y, CELL, PER_CELL, 0, 0, true);
        assertEquals(0, out.cellsUsed);
        assertEquals(0, out.lights);
        assertEquals(0, out.aggregates);
    }

    private static VkRtAreaGrid.Input scene(Random random, int lights, int folds) {
        final float[] lf = new float[lights * VkRtAreaGrid.LIGHT];
        final int[] li = new int[lights * 2];
        for (int k = 0; k < lights; k++) {
            final int f = k * VkRtAreaGrid.LIGHT, axis = random.nextInt(3), tu = axis == 0 ? 2 : 0, tv = axis == 1 ? 2 : 1;
            lf[f] = random.nextFloat() * GRID_XZ * CELL;
            lf[f + 1] = random.nextFloat() * GRID_Y * CELL;
            lf[f + 2] = random.nextFloat() * GRID_XZ * CELL;
            final float side = random.nextBoolean() ? 1f : -1f;
            lf[f + 3 + tu] = 0.05f + random.nextFloat() * 2f;
            lf[f + 6 + tv] = (0.05f + random.nextFloat() * 2f) * side;
            final float area = 4f * Math.abs(lf[f + 3 + tu] * lf[f + 6 + tv]);
            lf[f + 9] = area * (0.1f + random.nextFloat());
            final int flags = (random.nextInt(8) == 0 ? VkRtAreaGrid.FLAG_OMNI : 0) | (random.nextInt(4) == 0 ? VkRtAreaGrid.FLAG_LEVEL : 0);
            li[k * 2] = VkRtAreaGrid.reach(lf[f + 9]) | 200 << 8 | 0xFFFF << 16;
            li[k * 2 + 1] = random.nextInt(0x1000000) | 0x0000FF | flags << 24;
        }
        final float[] g = new float[folds * VkRtAreaGrid.FOLD];
        for (int j = 0; j < folds; j++) {
            final int at = j * VkRtAreaGrid.FOLD;
            VkRtAreaGrid.clear(g, at);
            final float[] two = new float[2 * VkRtAreaGrid.LIGHT];
            final int[] twoI = new int[4];
            final float x = random.nextFloat() * GRID_XZ * CELL, y = random.nextFloat() * GRID_Y * CELL, z = random.nextFloat() * GRID_XZ * CELL;
            for (int k = 0; k < 2; k++) {
                final int f = k * VkRtAreaGrid.LIGHT;
                two[f] = x + random.nextFloat() * 4f;
                two[f + 1] = y + random.nextFloat() * 4f;
                two[f + 2] = z + random.nextFloat() * 4f;
                two[f + 3] = 0.5f;
                two[f + 7] = 0.5f;
                two[f + 9] = 0.5f + random.nextFloat();
                twoI[k * 2] = VkRtAreaGrid.reach(two[f + 9]);
                twoI[k * 2 + 1] = 0xFFFFFF;
                VkRtAreaGrid.foldLight(g, at, two, twoI, k, 0f, 0f, 0f);
            }
        }
        return new VkRtAreaGrid.Input(lf, li, lights, g, folds);
    }

    private static void check(VkRtAreaGrid.Input in) {
        final VkRtAreaGrid.Output out = VkRtAreaGrid.build(in, 0, 0, GRID_XZ, GRID_Y, CELL, PER_CELL, ORIGIN_X, ORIGIN_Z, true);
        final float[] box = new float[6], normal = new float[3], centre = new float[3];
        int fullCells = 0;
        long pairs = 0;
        for (int cy = 0; cy < GRID_Y; cy++) {
            for (int cz = 0; cz < GRID_XZ; cz++) {
                for (int cx = 0; cx < GRID_XZ; cx++) {
                    final int c = cx + GRID_XZ * (cz + GRID_XZ * cy);
                    // same test as the build
                    final IntOpenHashSet reaching = new IntOpenHashSet();
                    for (int k = 0; k < in.items(); k++) {
                        VkRtAreaGrid.box(in, k, box);
                        VkRtAreaGrid.normal(in, k, normal);
                        VkRtAreaGrid.centre(in, k, centre);
                        if (VkRtAreaGrid.gap(box, VkRtAreaGrid.reach(in, k), normal, centre, cx * CELL, cy * CELL, cz * CELL, CELL) >= 0f) reaching.add(k);
                    }
                    pairs += reaching.size();
                    final int slot = out.slotOf[c];
                    final int header = out.cellsAt + c * 4;
                    if (slot < 0) {
                        assertTrue(reaching.isEmpty(), "cell " + c + " without a slot is reached by " + reaching);
                        assertEquals(0, out.data[header + 1]);
                        assertEquals(0, out.data[header + 3]);
                        continue;
                    }
                    final IntOpenHashSet own = new IntOpenHashSet();
                    for (int e = 0; e < out.held[slot]; e++) {
                        final int k = out.who[slot * PER_CELL + e];
                        assertTrue(k < in.lights, "a fold is listed on its own");
                        assertTrue(own.add(k), "listed twice");
                    }
                    assertTrue(own.size() <= PER_CELL);
                    final IntArrayList folded = out.members[slot] == null ? new IntArrayList() : out.members[slot];
                    final IntOpenHashSet foldedSet = new IntOpenHashSet(folded);
                    assertEquals(folded.size(), foldedSet.size(), "an item folded twice into one cell");
                    for (final int k : foldedSet) assertFalse(own.contains(k), "item " + k + " both listed and folded");
                    final IntOpenHashSet union = new IntOpenHashSet(own);
                    union.addAll(foldedSet);
                    assertEquals(reaching, union, "cell " + c);

                    assertEquals(own.size(), out.data[header + 1]);
                    final int first = out.data[header];
                    for (int e = 0; e < own.size(); e++) {
                        final int k = out.who[slot * PER_CELL + e];
                        final int record = out.data[out.indicesAt + first + e] * VkRtAreaGrid.LIGHT_INTS;
                        assertEquals(in.lf[k * VkRtAreaGrid.LIGHT] - ORIGIN_X, Float.intBitsToFloat(out.data[record]), 1e-4f);
                        assertEquals(in.lf[k * VkRtAreaGrid.LIGHT + 9], Float.intBitsToFloat(out.data[record + 11]), 0f);
                    }
                    final int aggregates = out.data[header + 3];
                    assertTrue(aggregates <= VkRtAreaGrid.AGGREGATES);
                    assertEquals(foldedSet.isEmpty(), aggregates == 0);
                    double power = 0, aggregatePower = 0;
                    int lights = 0;
                    for (final int k : foldedSet) power += VkRtAreaGrid.power(in, k);
                    float minX = Float.MAX_VALUE, minY = Float.MAX_VALUE, minZ = Float.MAX_VALUE, maxX = -Float.MAX_VALUE, maxY = -Float.MAX_VALUE, maxZ = -Float.MAX_VALUE;
                    for (int a = 0; a < aggregates; a++) {
                        final int at = out.aggregatesAt + (out.data[header + 2] + a) * VkRtAreaGrid.AGGREGATE_INTS;
                        aggregatePower += Float.intBitsToFloat(out.data[at + 3]);
                        lights += out.data[at + 7] >>> 24;
                        minX = Math.min(minX, Float.intBitsToFloat(out.data[at + 4]) + ORIGIN_X);
                        minY = Math.min(minY, Float.intBitsToFloat(out.data[at + 5]));
                        minZ = Math.min(minZ, Float.intBitsToFloat(out.data[at + 6]) + ORIGIN_Z);
                        maxX = Math.max(maxX, Float.intBitsToFloat(out.data[at + 8]) + ORIGIN_X);
                        maxY = Math.max(maxY, Float.intBitsToFloat(out.data[at + 9]));
                        maxZ = Math.max(maxZ, Float.intBitsToFloat(out.data[at + 10]) + ORIGIN_Z);
                        final float level = Float.intBitsToFloat(out.data[at + 11]);
                        assertTrue(level >= 0f && level <= Float.intBitsToFloat(out.data[at + 3]) * 1.0001f, "level lit power within the total");
                    }
                    assertEquals(power, aggregatePower, 1e-3 * Math.max(1.0, power), "cell " + c + ": the aggregates hold the power left out");
                    int expected = 0;
                    for (final int k : foldedSet) expected += k < in.lights ? 1 : Math.round(in.folds[(k - in.lights) * VkRtAreaGrid.FOLD + 17]);
                    assertEquals(expected, lights, "cell " + c + ": lights counted in its aggregates");
                    for (final int k : foldedSet) {
                        VkRtAreaGrid.box(in, k, box);
                        assertTrue(box[0] >= minX - 1e-3f && box[1] >= minY - 1e-3f && box[2] >= minZ - 1e-3f
                            && box[3] <= maxX + 1e-3f && box[4] <= maxY + 1e-3f && box[5] <= maxZ + 1e-3f, "item " + k + " outside its aggregates' boxes");
                    }
                    if (aggregates > 0) fullCells++;
                }
            }
        }
        // or the test proves nothing
        assertTrue(fullCells > 0, "no cell needed an aggregate");
        assertEquals(pairs, out.pairs);
        assertEquals(0L, out.lostPairs);
        assertEquals(out.pairs, out.listedPairs + out.foldedPairs);
    }
}
