package com.gtnewhorizons.angelica.sdlgpu.rt;

import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import org.joml.Matrix4f;
import org.joml.Vector4f;

import java.util.ArrayList;
import java.util.Arrays;

/**
 * For stored lamp light: tells the entity parts that stand still (chests, machines) from the ones that move. The shadows of the first are in
 * the stored light, those of the others are traced by the pixels near them. What stands still also stays while the player looks away.
 * Client thread.
 */
final class VkRtStill {
    // Corners that differ less are the same: they went through the camera's matrix, blocks
    private static final float SAME = 0.008f;
    // A place where parts keep changing counts as moving until it was quiet for so long
    private static final long QUIET_NANOS = 2_000_000_000L;
    private static final float FURTHEST = 104f;

    private static final class Part {
        float[] at;
        int[] looks;
        // low and high corner
        final float[] box = new float[6];
        long seen;
    }

    // by the place of their middle, in half blocks
    private static final Long2ObjectOpenHashMap<ArrayList<Part>> still = new Long2ObjectOpenHashMap<>();
    // by block: when something last changed there
    private static final Long2LongOpenHashMap changedAt = new Long2LongOpenHashMap();
    private static long round;
    private static int count;
    private static boolean handed;
    private static float[] moving = new float[12 * 256], box = new float[6];
    private static int[] movingPart = new int[256], movingLooks = new int[256 * VkRtEntities.LOOK];

    private VkRtStill() {}

    // seen: from the TLAS's space to the screen
    static void sort(float[] at, int[] quadPart, int[] looks, boolean[] stands, int quads, int parts, Matrix4f seen) {
        round++;
        final long now = System.nanoTime();
        float[] changes = null;
        int changed = 0, movingQuads = 0, movingParts = 0;
        for (int q = 0; q < quads; ) {
            int end = q + 1;
            while (end < quads && quadPart[end] == quadPart[q]) end++;
            bounds(at, q, end - q, box);
            boolean moves = !stands[quadPart[q]];
            if (!moves) {
                final Part known = find(at, q, end - q);
                final long block = block(box);
                if (known != null) {
                    known.seen = round;
                    System.arraycopy(looks, q * VkRtEntities.LOOK, known.looks, 0, known.looks.length);
                } else {
                    moves = now - changedAt.getOrDefault(block, now - 2 * QUIET_NANOS) < QUIET_NANOS;
                    changedAt.put(block, now);
                    if (!moves) {
                        final Part part = new Part();
                        part.at = Arrays.copyOfRange(at, q * 12, end * 12);
                        part.looks = Arrays.copyOfRange(looks, q * VkRtEntities.LOOK, end * VkRtEntities.LOOK);
                        part.seen = round;
                        System.arraycopy(box, 0, part.box, 0, 6);
                        still.computeIfAbsent(key(box, 0, 0, 0), k -> new ArrayList<>(2)).add(part);
                        count++;
                        changes = add(changes, changed++, part.box);
                    }
                }
            }
            if (moves) {
                final int n = end - q;
                if ((movingQuads + n) * 12 > moving.length) {
                    final int size = Math.max(movingPart.length * 2, movingQuads + n);
                    moving = Arrays.copyOf(moving, size * 12);
                    movingPart = Arrays.copyOf(movingPart, size);
                    movingLooks = Arrays.copyOf(movingLooks, size * VkRtEntities.LOOK);
                }
                System.arraycopy(at, q * 12, moving, movingQuads * 12, n * 12);
                System.arraycopy(looks, q * VkRtEntities.LOOK, movingLooks, movingQuads * VkRtEntities.LOOK, n * VkRtEntities.LOOK);
                Arrays.fill(movingPart, movingQuads, movingQuads + n, movingParts++);
                movingQuads += n;
            }
            q = end;
        }
        // drawn before and not now: gone, when the player looks there
        final float cx = (float) (VkRtTerrain.cameraX() - VkRtTerrain.originX()), cy = (float) VkRtTerrain.cameraY(), cz = (float) (VkRtTerrain.cameraZ() - VkRtTerrain.originZ());
        boolean fewer = false;
        for (final ObjectIterator<ArrayList<Part>> it = still.values().iterator(); it.hasNext(); ) {
            final ArrayList<Part> list = it.next();
            for (int i = list.size() - 1; i >= 0; i--) {
                final Part part = list.get(i);
                if (part.seen == round) continue;
                final float x = (part.box[0] + part.box[3]) * 0.5f, y = (part.box[1] + part.box[4]) * 0.5f, z = (part.box[2] + part.box[5]) * 0.5f;
                final float dx = x - cx, dy = y - cy, dz = z - cz;
                final boolean far = dx * dx + dy * dy + dz * dz > FURTHEST * FURTHEST;
                if (!far && !onScreen(seen, x, y, z)) continue;
                list.remove(i);
                count--;
                fewer = true;
                if (far) continue;
                changedAt.put(block(part.box), now);
                changes = add(changes, changed++, part.box);
            }
            if (list.isEmpty()) it.remove();
        }
        if (changedAt.size() > 4096) changedAt.values().removeIf((long t) -> now - t > QUIET_NANOS);
        VkRtEntities.hand(VkRtTerrain.MOVING_ONES, moving, movingPart, movingLooks, movingQuads, movingParts, null);
        VkRtSpots.moving(movingQuads > 0);
        if (changed > 0 || fewer || !handed) handStill(changes == null ? null : Arrays.copyOf(changes, changed * 6));
    }

    private static void handStill(float[] changes) {
        int quads = 0;
        for (final ArrayList<Part> list : still.values()) for (final Part part : list) quads += part.at.length / 12;
        final float[] at = new float[quads * 12];
        final int[] partOf = new int[quads], looks = new int[quads * VkRtEntities.LOOK];
        int q = 0, number = 0;
        for (final ArrayList<Part> list : still.values()) {
            for (final Part part : list) {
                final int n = part.at.length / 12;
                System.arraycopy(part.at, 0, at, q * 12, part.at.length);
                System.arraycopy(part.looks, 0, looks, q * VkRtEntities.LOOK, part.looks.length);
                Arrays.fill(partOf, q, q + n, number++);
                q += n;
            }
        }
        VkRtEntities.hand(VkRtTerrain.STILL_ONES, at, partOf, looks, quads, number, changes);
        handed = true;
    }

    private static float[] add(float[] changes, int n, float[] box) {
        if (changes == null) changes = new float[6 * 8];
        if (changes.length < (n + 1) * 6) changes = Arrays.copyOf(changes, changes.length * 2);
        System.arraycopy(box, 0, changes, n * 6, 6);
        return changes;
    }

    private static boolean onScreen(Matrix4f seen, float x, float y, float z) {
        final Vector4f p = seen.transform(new Vector4f(x, y, z, 1f));
        // its edges may still be there when the middle is not, and the other way round
        return p.w > 0.5f && Math.abs(p.x) < 0.9f * p.w && Math.abs(p.y) < 0.9f * p.w;
    }

    private static Part find(float[] at, int q, int quads) {
        // the middle may lie on an edge between two places
        for (int i = 0; i < 8; i++) {
            final long key = key(box, (i & 1) != 0 ? SAME : -SAME, (i & 2) != 0 ? SAME : -SAME, (i & 4) != 0 ? SAME : -SAME);
            final ArrayList<Part> list = still.get(key);
            if (list == null) continue;
            for (final Part part : list) if (part.at.length == quads * 12 && part.seen != round && same(part.at, at, q * 12)) return part;
        }
        return null;
    }

    private static boolean same(float[] a, float[] b, int from) {
        for (int i = 0; i < a.length; i++) if (Math.abs(a[i] - b[from + i]) > SAME) return false;
        return true;
    }

    private static void bounds(float[] at, int q, int quads, float[] out) {
        for (int a = 0; a < 3; a++) {
            float lo = Float.MAX_VALUE, hi = -Float.MAX_VALUE;
            for (int i = q * 12 + a; i < (q + quads) * 12; i += 3) {
                lo = Math.min(lo, at[i]);
                hi = Math.max(hi, at[i]);
            }
            out[a] = lo;
            out[3 + a] = hi;
        }
    }

    private static long key(float[] box, float dx, float dy, float dz) {
        return pack(box[0] + box[3] + dx, box[1] + box[4] + dy, box[2] + box[5] + dz);
    }

    private static long block(float[] box) {
        return pack((box[0] + box[3]) * 0.5f, (box[1] + box[4]) * 0.5f, (box[2] + box[5]) * 0.5f);
    }

    private static long pack(float x, float y, float z) {
        return (long) ((int) Math.floor(x) & 0x1FFFFF) << 42 | (long) ((int) Math.floor(y) & 0x1FFFFF) << 21 | (int) Math.floor(z) & 0x1FFFFF;
    }

    static int size() {
        return count;
    }

    static void reset() {
        still.clear();
        changedAt.clear();
        count = 0;
        handed = false;
    }
}
