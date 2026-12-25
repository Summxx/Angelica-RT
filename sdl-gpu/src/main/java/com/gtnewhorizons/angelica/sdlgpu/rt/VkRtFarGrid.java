package com.gtnewhorizons.angelica.sdlgpu.rt;

import com.gtnewhorizons.angelica.glsm.rt.RayTracing;

import java.util.Arrays;

/**
 * Area lights as the bounce light sees them: further than a pixel traces them. A cell lists its strongest lights, and some that stand for
 * all the others: picked by their strength, each counted as often as it takes to get the sum right. No folds: boxes that large have no
 * place light could come from.
 */
final class VkRtFarGrid {
    static final int CELL = 16;
    // times the reach pixels trace a light to, and the most, in blocks. In bounce.csh too
    static final int TIMES = 3, MOST = 64;
    private static final int LISTED = RayTracing.setting(RayTracing.BOUNCE_LAMPS_KEY, 256, 4, 2048);
    private static final int LIGHT = VkRtAreaGrid.LIGHT, LIGHT_INTS = VkRtAreaGrid.LIGHT_INTS, FOLD = VkRtAreaGrid.FOLD;

    private VkRtFarGrid() {}

    // data: lights like VkRtAreaGrid's, then first index and count per cell (uvec4), then indices: light | weight << 20
    static final class Output {
        int[] data;
        int lights, cellsAt, indicesAt, minX, minZ;
        int cellsUsed, most;
        long pairs, listed;
        char[] counts;
    }

    static int reach(int near) {
        return Math.min(MOST, near * TIMES);
    }

    // Times a light counts, 1/16 to 4096 on a log scale
    static int weight(float times) {
        return Math.max(0, Math.min(4095, Math.round(((float) (Math.log(times) / Math.log(2)) + 4f) * 256f)));
    }

    // Stays the same for a light wherever it is in the lists: it comes from its place. 0 to 1
    static float number(float x, float y, float z) {
        final int a = Float.floatToRawIntBits(x), b = Float.floatToRawIntBits(y), c = Float.floatToRawIntBits(z);
        int h = (a ^ a >>> 15) * 0x9E3779B1 + (b ^ b >>> 15) * 0x85EBCA77 + (c ^ c >>> 15) * 0xC2B2AE3D;
        h = (h ^ h >>> 16) * 747796405;
        return ((h >>> 12) + 0.5f) / (1 << 20);
    }

    static Output build(VkRtAreaGrid.Input in, int minX, int minZ, int sizeXZ, int sizeY, int originX, int originZ) {
        return build(in, minX, minZ, sizeXZ, sizeY, originX, originZ, LISTED, LISTED);
    }

    static Output build(VkRtAreaGrid.Input in, int nearMinX, int nearMinZ, int sizeXZ, int sizeY, int originX, int originZ, int top, int others) {
        final int minX = nearMinX & -CELL, minZ = nearMinZ & -CELL, cells = sizeXZ * sizeY * sizeXZ, items = in.items(), keep = top + others;
        final float[] lf = Arrays.copyOf(in.lf, items * LIGHT), times = new float[items];
        final int[] li = Arrays.copyOf(in.li, items * 2);
        Arrays.fill(times, 1f);
        for (int k = 0; k < in.lights; k++) li[k * 2] = li[k * 2] & ~0xFF | reach(li[k * 2] & 0xFF);
        for (int k = 0; k < in.foldCount; k++) unfold(in.folds, k * FOLD, lf, li, times, in.lights + k);

        final int[] slotOf = new int[cells];
        Arrays.fill(slotOf, -1);
        int slots = 0;
        int[] held = new int[256], who = new int[256 * keep];
        // strength of the strongest, luck of the others
        float[] best = new float[256 * keep], rest = new float[256];
        final Output out = new Output();
        final float[] box = new float[6], normal = new float[3], centre = new float[3];
        final VkRtAreaGrid.Input all = new VkRtAreaGrid.Input(lf, li, items, in.folds, 0);
        for (int k = 0; k < items; k++) {
            final float power = lf[k * LIGHT + 9];
            if (!(power > 0f)) continue;
            VkRtAreaGrid.box(all, k, box);
            VkRtAreaGrid.normal(all, k, normal);
            VkRtAreaGrid.centre(all, k, centre);
            final int reach = li[k * 2] & 0xFF;
            final float number = number(centre[0], centre[1], centre[2]);
            final int x0 = Math.max(0, floor((box[0] - reach - minX) / CELL)), x1 = Math.min(sizeXZ - 1, floor((box[3] + reach - minX) / CELL));
            final int y0 = Math.max(0, floor((box[1] - reach) / CELL)), y1 = Math.min(sizeY - 1, floor((box[4] + reach) / CELL));
            final int z0 = Math.max(0, floor((box[2] - reach - minZ) / CELL)), z1 = Math.min(sizeXZ - 1, floor((box[5] + reach - minZ) / CELL));
            for (int cy = y0; cy <= y1; cy++) {
                for (int cz = z0; cz <= z1; cz++) {
                    for (int cx = x0; cx <= x1; cx++) {
                        final float gap = VkRtAreaGrid.gap(box, reach, normal, centre, minX + cx * CELL, cy * CELL, minZ + cz * CELL, CELL);
                        if (gap < 0f) continue;
                        out.pairs++;
                        final int c = cx + sizeXZ * (cz + sizeXZ * cy);
                        int slot = slotOf[c];
                        if (slot < 0) {
                            if (slots == held.length) {
                                held = Arrays.copyOf(held, slots * 2);
                                rest = Arrays.copyOf(rest, slots * 2);
                                who = Arrays.copyOf(who, slots * 2 * keep);
                                best = Arrays.copyOf(best, slots * 2 * keep);
                            }
                            slotOf[c] = slot = slots++;
                        }
                        final int base = slot * keep;
                        float value = power * times[k] / (1f + gap);
                        int light = k, h = held[slot];
                        float luck = number;
                        if (h < top || value > best[base + top - 1]) {
                            // among the strongest, the weakest of them falls out
                            int at = base + Math.min(h, top - 1);
                            final boolean full = h >= top;
                            final float outValue = best[at];
                            final int outLight = who[at];
                            while (at > base && best[at - 1] < value) {
                                best[at] = best[at - 1];
                                who[at] = who[at - 1];
                                at--;
                            }
                            best[at] = value;
                            who[at] = k;
                            if (!full) {
                                held[slot] = h + 1;
                                continue;
                            }
                            value = outValue;
                            light = outLight;
                            luck = number(lf[light * LIGHT], lf[light * LIGHT + 1], lf[light * LIGHT + 2]);
                        }
                        // weighted sampling without a second look (Efraimidis and Spirakis): the best of log(luck) / strength stay
                        rest[slot] += value;
                        final float key = (float) Math.log(luck) / value;
                        int at;
                        if (h < keep) {
                            at = base + h;
                            held[slot] = h + 1;
                        } else if (key > best[base + keep - 1]) {
                            at = base + keep - 1;
                        } else {
                            continue;
                        }
                        while (at > base + top && best[at - 1] < key) {
                            best[at] = best[at - 1];
                            who[at] = who[at - 1];
                            at--;
                        }
                        best[at] = key;
                        who[at] = light;
                    }
                }
            }
        }

        long listed = 0;
        for (int slot = 0; slot < slots; slot++) listed += held[slot];
        out.minX = minX;
        out.minZ = minZ;
        out.lights = items;
        out.listed = listed;
        out.cellsUsed = slots;
        out.cellsAt = items * LIGHT_INTS;
        out.indicesAt = out.cellsAt + cells * 4;
        final int[] data = out.data = new int[(int) (out.indicesAt + listed)];
        for (int k = 0; k < items; k++) VkRtAreaGrid.writeLight(data, k * LIGHT_INTS, lf, li, k, originX, originZ);
        final float[] counts = new float[keep];
        out.counts = new char[cells];
        int first = 0;
        for (int c = 0; c < cells; c++) {
            final int slot = slotOf[c];
            data[out.cellsAt + c * 4] = first;
            if (slot < 0) continue;
            final int h = held[slot], base = slot * keep;
            data[out.cellsAt + c * 4 + 1] = h;
            out.counts[c] = (char) h;
            out.most = Math.max(out.most, h);
            // how often each of the others counts: one over how likely it was, all of them together give what they stand for
            float sum = 0f;
            for (int e = top; e < h; e++) {
                final int k = who[base + e];
                final float value = strength(lf, li, times, box, normal, centre, all, k, minX, minZ, sizeXZ, c);
                counts[e] = 1f / Math.min(1f, others * value / rest[slot]);
                sum += counts[e] * value;
            }
            for (int e = 0; e < h; e++) {
                final int k = who[base + e];
                data[out.indicesAt + first + e] = k | weight(times[k] * (e < top ? 1f : counts[e] * rest[slot] / sum)) << 20;
            }
            first += h;
        }
        return out;
    }

    private static float strength(float[] lf, int[] li, float[] times, float[] box, float[] normal, float[] centre, VkRtAreaGrid.Input all, int k, int minX, int minZ, int sizeXZ, int cell) {
        VkRtAreaGrid.box(all, k, box);
        VkRtAreaGrid.normal(all, k, normal);
        VkRtAreaGrid.centre(all, k, centre);
        final float gap = VkRtAreaGrid.gap(box, li[k * 2] & 0xFF, normal, centre, minX + cell % sizeXZ * CELL, cell / (sizeXZ * sizeXZ) * CELL, minZ + cell / sizeXZ % sizeXZ * CELL, CELL);
        return lf[k * LIGHT + 9] * times[k] / (1f + Math.max(gap, 0f));
    }

    // Lights a section had no room for, an eighth of it at most: one light of their mean strength that counts as often as there are
    private static void unfold(float[] folds, int g, float[] lf, int[] li, float[] times, int to) {
        final float p = folds[g], count = Math.max(1f, folds[g + 17]);
        final int f = to * LIGHT;
        if (!(p > 0f)) return;
        final float r = folds[g + 8], gr = folds[g + 9], b = folds[g + 10], brightest = Math.max(r, Math.max(gr, b));
        final float[] half = new float[3];
        for (int a = 0; a < 3; a++) {
            lf[f + a] = folds[g + 2 + a] / p;
            half[a] = Math.max(0.05f, (folds[g + 14 + a] - folds[g + 11 + a]) * 0.5f);
        }
        // the side most of them look to, U x V has to point there
        final float nx = folds[g + 5] / p, ny = folds[g + 6] / p, nz = folds[g + 7] / p, ax = Math.abs(nx), ay = Math.abs(ny), az = Math.abs(nz);
        final int dim = ax >= ay && ax >= az ? 0 : ay >= az ? 1 : 2, u = (dim + 1) % 3, v = (dim + 2) % 3;
        final float side = dim == 0 ? nx : dim == 1 ? ny : nz;
        lf[f + 3 + u] = half[u];
        lf[f + 6 + v] = side < 0f ? -half[v] : half[v];
        times[to] = count;
        // lights that look every way show a quarter of their surface to any side, a flat one with two sides shows half of it
        final int flags = Math.abs(side) > 0.5f ? 0 : VkRtAreaGrid.FLAG_OMNI;
        lf[f + 9] = p / count * (flags == 0 ? 1f : 0.5f);
        li[to * 2] = reach(VkRtAreaGrid.reach(p / count)) | 255 << 8 | 0xFFFF << 16;
        li[to * 2 + 1] = (brightest > 0f ? VkRtAreaGrid.gamma(r / brightest) | VkRtAreaGrid.gamma(gr / brightest) << 8 | VkRtAreaGrid.gamma(b / brightest) << 16 : 0xFFFFFF) | flags << 24;
    }

    private static int floor(float f) {
        final int i = (int) f;
        return f < i ? i - 1 : i;
    }
}
