package com.gtnewhorizons.angelica.sdlgpu.rt;

import it.unimi.dsi.fastutil.ints.IntArrayList;

import java.util.Arrays;

/** Area light cells. Each lists its strongest lights and folds the others into a few aggregates, none is lost. */
final class VkRtAreaGrid {
    static final int LIGHT = 10, LIGHT_INTS = 12, AGGREGATE_INTS = 16, AGGREGATES = 4;
    static final int FLAG_LEVEL = 1, FLAG_OMNI = 2;
    // Sums: power, level lit power, centre (3), normal (3), flux (3), box min (3), box max (3), lights
    static final int FOLD = 18;
    static final float[] DECODE = new float[256];

    static {
        // colours are stored as pow(linear, 1 / 2.2)
        for (int i = 0; i < 256; i++) DECODE[i] = (float) Math.pow(i / 255f, 2.2);
    }

    private VkRtAreaGrid() {}

    // Lights and folds, world space
    static final class Input {
        final float[] lf;
        final int[] li;
        final int lights;
        final float[] folds;
        final int foldCount;

        Input(float[] lf, int[] li, int lights, float[] folds, int foldCount) {
            this.lf = lf;
            this.li = li;
            this.lights = lights;
            this.folds = folds;
            this.foldCount = foldCount;
        }

        int items() {
            return lights + foldCount;
        }
    }

    // data: lights, then cell headers (first index, count, first aggregate, aggregate count), indices, aggregates
    static final class Output {
        int[] data;
        int lights, aggregates, cellsAt, indicesAt, aggregatesAt;
        int cellsUsed;
        // lost must stay 0
        long pairs, listedPairs, foldedPairs, lostPairs;
        int[] slotOf, held, who;
        IntArrayList[] members;
    }

    // min xyz, max xyz
    static void box(Input in, int k, float[] out) {
        if (k < in.lights) {
            final int f = k * LIGHT;
            for (int a = 0; a < 3; a++) {
                final float h = Math.abs(in.lf[f + 3 + a]) + Math.abs(in.lf[f + 6 + a]);
                out[a] = in.lf[f + a] - h;
                out[3 + a] = in.lf[f + a] + h;
            }
        } else {
            final int g = (k - in.lights) * FOLD;
            System.arraycopy(in.folds, g + 11, out, 0, 6);
        }
    }

    static float power(Input in, int k) {
        return k < in.lights ? in.lf[k * LIGHT + 9] : in.folds[(k - in.lights) * FOLD];
    }

    static int reach(Input in, int k) {
        return k < in.lights ? in.li[k * 2] & 0xFF : reach(power(in, k));
    }

    // Reach in blocks, 15 sqrt(power)
    static int reach(float power) {
        return Math.max(1, Math.min(31, Math.round(15f * (float) Math.sqrt(power))));
    }

    // Zero for two sided lights
    static void normal(Input in, int k, float[] out) {
        out[0] = out[1] = out[2] = 0f;
        if (k >= in.lights || (in.li[k * 2 + 1] >>> 24 & FLAG_OMNI) != 0) return;
        final int f = k * LIGHT;
        final float ux = in.lf[f + 3], uy = in.lf[f + 4], uz = in.lf[f + 5], vx = in.lf[f + 6], vy = in.lf[f + 7], vz = in.lf[f + 8];
        final float nx = uy * vz - uz * vy, ny = uz * vx - ux * vz, nz = ux * vy - uy * vx;
        final float len = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
        if (len > 0f) {
            out[0] = nx / len;
            out[1] = ny / len;
            out[2] = nz / len;
        }
    }

    // Squared distance from the box to the cell, -1 when the light doesn't reach it
    static float gap(float[] box, int reach, float[] normal, float[] centre, float bx, float by, float bz, float cell) {
        final float gx = Math.max(0f, Math.max(bx - box[3], box[0] - (bx + cell)));
        final float gy = Math.max(0f, Math.max(by - box[4], box[1] - (by + cell)));
        final float gz = Math.max(0f, Math.max(bz - box[5], box[2] - (bz + cell)));
        final float gap = gx * gx + gy * gy + gz * gz;
        if (gap >= (float) reach * reach) return -1f;
        final float nx = normal[0], ny = normal[1], nz = normal[2];
        if (nx != 0f || ny != 0f || nz != 0f) {
            final float spread = (Math.abs(nx) + Math.abs(ny) + Math.abs(nz)) * cell * 0.5f;
            if (nx * (bx + cell * 0.5f - centre[0]) + ny * (by + cell * 0.5f - centre[1]) + nz * (bz + cell * 0.5f - centre[2]) + spread <= 0f) return -1f;
        }
        return gap;
    }

    static void centre(Input in, int k, float[] out) {
        if (k < in.lights) {
            System.arraycopy(in.lf, k * LIGHT, out, 0, 3);
        } else {
            final int g = (k - in.lights) * FOLD;
            final float p = in.folds[g];
            for (int a = 0; a < 3; a++) out[a] = p > 0f ? in.folds[g + 2 + a] / p : (in.folds[g + 11 + a] + in.folds[g + 14 + a]) * 0.5f;
        }
    }

    // Adds light k, moved by (ox, oy, oz)
    static void foldLight(float[] to, int g, float[] lf, int[] li, int k, float ox, float oy, float oz) {
        final int f = k * LIGHT, colorFlags = li[k * 2 + 1], flags = colorFlags >>> 24;
        final float p = lf[f + 9];
        if (!(p > 0f)) return;
        final float x = lf[f] + ox, y = lf[f + 1] + oy, z = lf[f + 2] + oz;
        to[g] += p;
        if ((flags & FLAG_LEVEL) != 0) to[g + 1] += p;
        to[g + 2] += x * p;
        to[g + 3] += y * p;
        to[g + 4] += z * p;
        if ((flags & FLAG_OMNI) == 0) {
            final float ux = lf[f + 3], uy = lf[f + 4], uz = lf[f + 5], vx = lf[f + 6], vy = lf[f + 7], vz = lf[f + 8];
            final float nx = uy * vz - uz * vy, ny = uz * vx - ux * vz, nz = ux * vy - uy * vx;
            final float len = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
            if (len > 0f) {
                to[g + 5] += nx / len * p;
                to[g + 6] += ny / len * p;
                to[g + 7] += nz / len * p;
            }
        }
        // flux: colour scaled to the light's power
        final float cr = DECODE[colorFlags & 0xFF], cg = DECODE[colorFlags >>> 8 & 0xFF], cb = DECODE[colorFlags >>> 16 & 0xFF];
        final float lum = Math.max(1e-4f, 0.2126f * cr + 0.7152f * cg + 0.0722f * cb);
        to[g + 8] += cr * p / lum;
        to[g + 9] += cg * p / lum;
        to[g + 10] += cb * p / lum;
        final float hx = Math.abs(lf[f + 3]) + Math.abs(lf[f + 6]), hy = Math.abs(lf[f + 4]) + Math.abs(lf[f + 7]), hz = Math.abs(lf[f + 5]) + Math.abs(lf[f + 8]);
        grow(to, g, x - hx, y - hy, z - hz, x + hx, y + hy, z + hz);
        to[g + 17] += 1f;
    }

    // Adds another fold, moved by (ox, oy, oz)
    static void foldFold(float[] to, int g, float[] from, int s, float ox, float oy, float oz) {
        final float p = from[s];
        if (!(p > 0f)) return;
        to[g] += p;
        to[g + 1] += from[s + 1];
        to[g + 2] += from[s + 2] + ox * p;
        to[g + 3] += from[s + 3] + oy * p;
        to[g + 4] += from[s + 4] + oz * p;
        for (int a = 5; a <= 10; a++) to[g + a] += from[s + a];
        grow(to, g, from[s + 11] + ox, from[s + 12] + oy, from[s + 13] + oz, from[s + 14] + ox, from[s + 15] + oy, from[s + 16] + oz);
        to[g + 17] += from[s + 17];
    }

    static void clear(float[] to, int g) {
        Arrays.fill(to, g, g + FOLD, 0f);
        to[g + 11] = to[g + 12] = to[g + 13] = Float.MAX_VALUE;
        to[g + 14] = to[g + 15] = to[g + 16] = -Float.MAX_VALUE;
    }

    private static void grow(float[] to, int g, float x0, float y0, float z0, float x1, float y1, float z1) {
        to[g + 11] = Math.min(to[g + 11], x0);
        to[g + 12] = Math.min(to[g + 12], y0);
        to[g + 13] = Math.min(to[g + 13], z0);
        to[g + 14] = Math.max(to[g + 14], x1);
        to[g + 15] = Math.max(to[g + 15], y1);
        to[g + 16] = Math.max(to[g + 16], z1);
    }

    static void writeLight(int[] data, int at, float[] lf, int[] li, int k, int originX, int originZ) {
        final int f = k * LIGHT;
        data[at] = Float.floatToRawIntBits(lf[f] - originX);
        data[at + 1] = Float.floatToRawIntBits(lf[f + 1]);
        data[at + 2] = Float.floatToRawIntBits(lf[f + 2] - originZ);
        data[at + 3] = li[k * 2];
        data[at + 4] = Float.floatToRawIntBits(lf[f + 3]);
        data[at + 5] = Float.floatToRawIntBits(lf[f + 4]);
        data[at + 6] = Float.floatToRawIntBits(lf[f + 5]);
        data[at + 7] = li[k * 2 + 1];
        data[at + 8] = Float.floatToRawIntBits(lf[f + 6]);
        data[at + 9] = Float.floatToRawIntBits(lf[f + 7]);
        data[at + 10] = Float.floatToRawIntBits(lf[f + 8]);
        data[at + 11] = Float.floatToRawIntBits(lf[f + 9]);
    }

    // Centre, power | box min, colour and lights << 24 | box max, level lit power | normal, 0
    static void writeAggregate(int[] data, int at, float[] fold, int g, int originX, int originZ) {
        final float p = fold[g];
        final float r = fold[g + 8], gr = fold[g + 9], b = fold[g + 10], top = Math.max(r, Math.max(gr, b));
        final int color = top > 0f ? gamma(r / top) | gamma(gr / top) << 8 | gamma(b / top) << 16 : 0xFFFFFF;
        data[at] = Float.floatToRawIntBits(fold[g + 2] / p - originX);
        data[at + 1] = Float.floatToRawIntBits(fold[g + 3] / p);
        data[at + 2] = Float.floatToRawIntBits(fold[g + 4] / p - originZ);
        data[at + 3] = Float.floatToRawIntBits(p);
        data[at + 4] = Float.floatToRawIntBits(fold[g + 11] - originX);
        data[at + 5] = Float.floatToRawIntBits(fold[g + 12]);
        data[at + 6] = Float.floatToRawIntBits(fold[g + 13] - originZ);
        data[at + 7] = color | Math.min(255, Math.round(fold[g + 17])) << 24;
        data[at + 8] = Float.floatToRawIntBits(fold[g + 14] - originX);
        data[at + 9] = Float.floatToRawIntBits(fold[g + 15]);
        data[at + 10] = Float.floatToRawIntBits(fold[g + 16] - originZ);
        data[at + 11] = Float.floatToRawIntBits(fold[g + 1]);
        data[at + 12] = Float.floatToRawIntBits(fold[g + 5] / p);
        data[at + 13] = Float.floatToRawIntBits(fold[g + 6] / p);
        data[at + 14] = Float.floatToRawIntBits(fold[g + 7] / p);
        data[at + 15] = 0;
    }

    static int gamma(float linear) {
        return Math.max(0, Math.min(255, Math.round((float) Math.pow(Math.max(linear, 0f), 1 / 2.2) * 255f)));
    }

    // Cell index: x + gridXZ * (z + gridXZ * y)
    static Output build(Input in, int minX, int minZ, int gridXZ, int gridY, int cell, int perCell, int originX, int originZ, boolean track) {
        final int cells = gridXZ * gridY * gridXZ;
        final int[] slotOf = new int[cells];
        Arrays.fill(slotOf, -1);
        int slots = 0;
        int[] held = new int[1024], who = new int[1024 * perCell];
        float[] best = new float[1024 * perCell];
        // eight octant folds per slot, and which ones are used
        float[] octants = new float[1024 * 8 * FOLD];
        byte[] used = new byte[1024];
        IntArrayList[] members = track ? new IntArrayList[1024] : null;
        long pairs = 0;
        final long[] foldCount = new long[1];
        final float[] box = new float[6], normal = new float[3], centre = new float[3], other = new float[3];
        for (int k = 0; k < in.items(); k++) {
            box(in, k, box);
            normal(in, k, normal);
            centre(in, k, centre);
            final float power = power(in, k);
            if (!(power > 0f)) continue;
            final int reach = reach(in, k);
            final boolean own = k < in.lights;
            final int x0 = Math.max(0, (int) Math.floor((box[0] - reach - minX) / cell)), x1 = Math.min(gridXZ - 1, (int) Math.floor((box[3] + reach - minX) / cell));
            final int y0 = Math.max(0, (int) Math.floor((box[1] - reach) / cell)), y1 = Math.min(gridY - 1, (int) Math.floor((box[4] + reach) / cell));
            final int z0 = Math.max(0, (int) Math.floor((box[2] - reach - minZ) / cell)), z1 = Math.min(gridXZ - 1, (int) Math.floor((box[5] + reach - minZ) / cell));
            for (int cy = y0; cy <= y1; cy++) {
                for (int cz = z0; cz <= z1; cz++) {
                    for (int cx = x0; cx <= x1; cx++) {
                        final float bx = minX + cx * cell, by = cy * cell, bz = minZ + cz * cell;
                        final float gap = gap(box, reach, normal, centre, bx, by, bz, cell);
                        if (gap < 0f) continue;
                        pairs++;
                        final int c = cx + gridXZ * (cz + gridXZ * cy);
                        int slot = slotOf[c];
                        if (slot < 0) {
                            if (slots == held.length) {
                                final int size = slots * 2;
                                held = Arrays.copyOf(held, size);
                                used = Arrays.copyOf(used, size);
                                best = Arrays.copyOf(best, size * perCell);
                                who = Arrays.copyOf(who, size * perCell);
                                octants = Arrays.copyOf(octants, size * 8 * FOLD);
                                if (track) members = Arrays.copyOf(members, size);
                            }
                            slot = slots++;
                            slotOf[c] = slot;
                        }
                        if (!own) {
                            fold(in, k, slot, bx + cell * 0.5f, by + cell * 0.5f, bz + cell * 0.5f, octants, used, members, other, foldCount);
                            continue;
                        }
                        final float value = power / (1f + gap);
                        final int base = slot * perCell, h = held[slot];
                        int at;
                        if (h < perCell) {
                            at = base + h;
                            held[slot] = h + 1;
                        } else if (value > best[base + perCell - 1]) {
                            // takes the place of the weakest, which goes into the aggregates
                            at = base + perCell - 1;
                            fold(in, who[at], slot, bx + cell * 0.5f, by + cell * 0.5f, bz + cell * 0.5f, octants, used, members, other, foldCount);
                        } else {
                            fold(in, k, slot, bx + cell * 0.5f, by + cell * 0.5f, bz + cell * 0.5f, octants, used, members, other, foldCount);
                            continue;
                        }
                        // strongest first
                        while (at > base && best[at - 1] < value) {
                            best[at] = best[at - 1];
                            who[at] = who[at - 1];
                            at--;
                        }
                        best[at] = value;
                        who[at] = k;
                    }
                }
            }
        }

        // merge the weakest octants until AGGREGATES are left
        final int[] aggregateCount = new int[slots];
        float[] merged = new float[Math.max(1, slots) * AGGREGATES * FOLD];
        int aggregates = 0;
        final float[] scratch = new float[8 * FOLD];
        for (int slot = 0; slot < slots; slot++) {
            int n = 0;
            for (int o = 0; o < 8; o++) {
                if ((used[slot] & 1 << o) == 0) continue;
                System.arraycopy(octants, (slot * 8 + o) * FOLD, scratch, n * FOLD, FOLD);
                n++;
            }
            while (n > AGGREGATES) {
                int weakest = 0;
                for (int a = 1; a < n; a++) if (scratch[a * FOLD] < scratch[weakest * FOLD]) weakest = a;
                int nearest = -1;
                float closest = Float.MAX_VALUE;
                for (int a = 0; a < n; a++) {
                    if (a == weakest) continue;
                    final float d = distance2(scratch, weakest * FOLD, a * FOLD);
                    if (d < closest) {
                        closest = d;
                        nearest = a;
                    }
                }
                foldFold(scratch, nearest * FOLD, scratch, weakest * FOLD, 0f, 0f, 0f);
                System.arraycopy(scratch, (n - 1) * FOLD, scratch, weakest * FOLD, FOLD);
                n--;
            }
            System.arraycopy(scratch, 0, merged, slot * AGGREGATES * FOLD, n * FOLD);
            aggregateCount[slot] = n;
            aggregates += n;
        }

        // lights at least one cell lists
        final int[] index = new int[in.lights];
        Arrays.fill(index, -1);
        long indexTotal = 0;
        for (int slot = 0; slot < slots; slot++) {
            final int h = held[slot];
            for (int e = 0; e < h; e++) index[who[slot * perCell + e]] = 0;
            indexTotal += h;
        }
        int lights = 0;
        for (int k = 0; k < in.lights; k++) if (index[k] == 0) index[k] = lights++;
        final Output out = new Output();
        out.cellsAt = lights * LIGHT_INTS;
        out.indicesAt = out.cellsAt + cells * 4;
        // uvec4, so 16 byte aligned
        out.aggregatesAt = (int) ((out.indicesAt + indexTotal + 3) & ~3L);
        final int[] data = new int[out.aggregatesAt + aggregates * AGGREGATE_INTS];
        for (int k = 0; k < in.lights; k++) {
            if (index[k] < 0) continue;
            writeLight(data, index[k] * LIGHT_INTS, in.lf, in.li, k, originX, originZ);
        }
        int first = 0, firstAggregate = 0;
        for (int c = 0; c < cells; c++) {
            final int slot = slotOf[c], header = out.cellsAt + c * 4;
            data[header] = first;
            data[header + 2] = firstAggregate;
            if (slot < 0) continue;
            final int h = held[slot];
            for (int e = 0; e < h; e++) data[out.indicesAt + first + e] = index[who[slot * perCell + e]];
            data[header + 1] = h;
            first += h;
            final int n = aggregateCount[slot];
            for (int a = 0; a < n; a++) {
                writeAggregate(data, out.aggregatesAt + (firstAggregate + a) * AGGREGATE_INTS, merged, (slot * AGGREGATES + a) * FOLD, originX, originZ);
            }
            data[header + 3] = n;
            firstAggregate += n;
        }
        out.data = data;
        out.lights = lights;
        out.aggregates = aggregates;
        out.cellsUsed = slots;
        out.pairs = pairs;
        out.listedPairs = indexTotal;
        out.foldedPairs = foldCount[0];
        out.lostPairs = pairs - indexTotal - foldCount[0];
        out.slotOf = slotOf;
        out.held = held;
        out.who = who;
        out.members = members;
        return out;
    }

    private static void fold(Input in, int k, int slot, float cx, float cy, float cz, float[] octants, byte[] used, IntArrayList[] members, float[] centre,
                             long[] foldCount) {
        foldCount[0]++;
        centre(in, k, centre);
        final int o = (centre[0] >= cx ? 1 : 0) | (centre[1] >= cy ? 2 : 0) | (centre[2] >= cz ? 4 : 0);
        final int g = (slot * 8 + o) * FOLD;
        if ((used[slot] & 1 << o) == 0) {
            clear(octants, g);
            used[slot] |= (byte) (1 << o);
        }
        if (k < in.lights) foldLight(octants, g, in.lf, in.li, k, 0f, 0f, 0f);
        else foldFold(octants, g, in.folds, (k - in.lights) * FOLD, 0f, 0f, 0f);
        if (members != null) {
            if (members[slot] == null) members[slot] = new IntArrayList();
            members[slot].add(k);
        }
    }

    private static float distance2(float[] folds, int a, int b) {
        final float pa = folds[a], pb = folds[b];
        float d = 0f;
        for (int i = 2; i <= 4; i++) {
            final float x = folds[a + i] / pa - folds[b + i] / pb;
            d += x * x;
        }
        return d;
    }
}
