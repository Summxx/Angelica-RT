package com.gtnewhorizons.angelica.sdlgpu.rt;

import com.gtnewhorizons.angelica.glsm.GLSMMatrices;
import com.gtnewhorizons.angelica.glsm.rt.RayTracing;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;

import java.util.Arrays;

import static org.lwjgl.system.MemoryUtil.*;

/** Entities for packs with angelica.rt.entities=true: one BLAS, rebuilt when something moved, a frame late. */
public final class VkRtEntities {
    // Farther parts cast nothing
    private static final float MAX_DISTANCE = 96f;
    private static final int MAX_QUADS = 1 << 16;
    // Margin around a part, rays starting inside it ignore the part
    static final float MARGIN = 0.15f;

    // Updates per second, 0 = every frame. One costs about 0.5 ms at 1080p on a laptop 3060
    private static final String RATE_KEY = RayTracing.ENTITIES_KEY + ".hz";
    private static long due;
    // frame period, smoothed over about 8 frames
    private static long lastFrame, period;
    private static boolean open;
    private static boolean full;
    private static boolean warnedFull;
    private static float[] view = new float[12 * 1024];
    private static int[] quadPart = new int[1024];
    // LOOK ints per quad: four uvs, tint, light, then the normal and a spare one filled in finish
    static final int LOOK = 6;
    private static int[] looks = new int[LOOK * 1024];
    private static boolean[] stands = new boolean[256];
    private static int quads;
    private static int parts;
    // last geometry, to skip the rebuild when nothing moved
    private static float[] last = new float[0];
    private static int lastQuads;
    private static int lastParts;
    private static int[] lastPartOf = new int[0];
    private static int[] lastLooks = new int[0];
    private static float[] tlas = new float[12 * 1024];
    private static boolean handedEmpty = true;
    private static int frameQuads, frameParts;

    private VkRtEntities() {}

    private static long interval() {
        final int hz = RayTracing.setting(RATE_KEY, 60, 0, 1000);
        return hz == 0 ? 0 : 1_000_000_000L / hz;
    }

    static void begin() {
        open = VkRt.packTraces() && VkRt.packEntities();
        quads = parts = 0;
        full = false;
    }

    public static boolean capturing() {
        return open;
    }

    // Returns the part's index, -1 when it is too far or there is no room
    // block: it belongs to a block, so it may stand still
    public static int part(float x, float y, float z, boolean block) {
        if (!open || full || x * x + y * y + z * z > MAX_DISTANCE * MAX_DISTANCE) return -1;
        if (parts == stands.length) stands = Arrays.copyOf(stands, parts * 2);
        stands[parts] = block;
        return parts++;
    }

    // Four view space corners in drawing order
    public static void quad(int part, float[] corners, int[] look) {
        if (part < 0) return;
        if (quads >= MAX_QUADS) {
            full = true;
            if (!warnedFull) {
                warnedFull = true;
                VkRt.LOG.warn("entities: more than {} quads in a frame, the rest is left out", MAX_QUADS);
            }
            return;
        }
        if ((quads + 1) * 12 > view.length) {
            view = Arrays.copyOf(view, view.length * 2);
            quadPart = Arrays.copyOf(quadPart, quadPart.length * 2);
            looks = Arrays.copyOf(looks, looks.length * 2);
        }
        System.arraycopy(corners, 0, view, quads * 12, 12);
        System.arraycopy(look, 0, looks, quads * LOOK, LOOK);
        quadPart[quads++] = part;
    }

    // Moves the frame's parts to TLAS space for the next build
    static void finish(Matrix4fc modelView) {
        if (!open) quads = parts = 0;
        open = false;
        frameQuads = quads;
        frameParts = parts;
        final long now = System.nanoTime();
        final long frame = now - lastFrame;
        lastFrame = now;
        if (frame > 0 && frame < 250_000_000L) period += (frame - period) / 8;
        // up to half a period early, evens out frame time jitter
        final long step = interval();
        final long early = Math.min(period / 2, step / 2);
        if (quads > 0 && !handedEmpty && now - due < -early) return;
        if (quads == 0) {
            if (!handedEmpty) {
                if (VkRt.packStored()) VkRtStill.sort(tlas, quadPart, looks, stands, 0, 0, seen(modelView));
                else hand(VkRtTerrain.MOVING_ONES, null, null, null, 0, 0, null);
                handedEmpty = true;
                lastQuads = lastParts = 0;
            }
            return;
        }
        final Matrix4f inverse = new Matrix4f(modelView).invert();
        final float ox = (float) (VkRtTerrain.cameraX() - VkRtTerrain.originX());
        final float oy = (float) VkRtTerrain.cameraY();
        final float oz = (float) (VkRtTerrain.cameraZ() - VkRtTerrain.originZ());
        final int n = quads * 12;
        if (tlas.length < n) tlas = new float[view.length];
        for (int i = 0; i < n; i += 3) {
            final float x = view[i], y = view[i + 1], z = view[i + 2];
            tlas[i] = inverse.m00() * x + inverse.m10() * y + inverse.m20() * z + inverse.m30() + ox;
            tlas[i + 1] = inverse.m01() * x + inverse.m11() * y + inverse.m21() * z + inverse.m31() + oy;
            tlas[i + 2] = inverse.m02() * x + inverse.m12() * y + inverse.m22() * z + inverse.m32() + oz;
        }
        if (quads == lastQuads && parts == lastParts && Arrays.equals(tlas, 0, n, last, 0, n) && Arrays.equals(quadPart, 0, quads, lastPartOf, 0, quads)
            && Arrays.equals(looks, 0, quads * LOOK, lastLooks, 0, quads * LOOK)) return;
        if (last.length < n) last = new float[tlas.length];
        System.arraycopy(tlas, 0, last, 0, n);
        if (lastPartOf.length < quads) lastPartOf = new int[quadPart.length];
        System.arraycopy(quadPart, 0, lastPartOf, 0, quads);
        if (lastLooks.length < quads * LOOK) lastLooks = new int[looks.length];
        System.arraycopy(looks, 0, lastLooks, 0, quads * LOOK);
        lastQuads = quads;
        lastParts = parts;

        if (VkRt.packStored()) {
            VkRtStill.sort(tlas, quadPart, looks, stands, quads, parts, seen(modelView));
        } else {
            hand(VkRtTerrain.MOVING_ONES, tlas, quadPart, looks, quads, parts, null);
        }
        // keeps the rate steady at any frame rate
        due = handedEmpty || now - due > step ? now + step : Math.max(due + step, now + step - early);
        handedEmpty = false;
    }

    // What the player sees: the parts in there are all that are left of what was drawn before
    private static Matrix4f seen(Matrix4fc modelView) {
        final float ox = (float) (VkRtTerrain.cameraX() - VkRtTerrain.originX()), oy = (float) VkRtTerrain.cameraY(), oz = (float) (VkRtTerrain.cameraZ() - VkRtTerrain.originZ());
        return new Matrix4f(GLSMMatrices.getProjectionMatrix()).mul(modelView).translate(-ox, -oy, -oz);
    }

    // Gives the geometry to the next build. No quads: there is none any more
    static void hand(int kind, float[] tlas, int[] quadPart, int[] looks, int quads, int parts, float[] changes) {
        if (quads == 0) {
            VkRtTerrain.entities(kind, 0, 0, 0, 0, 0, changes);
            return;
        }
        // 6 float3 per quad, a part index per triangle, two vec4 per part (min + margin, max), then two uvec4 per quad (its look)
        final long data = nmemAlloc(quads * 72L);
        final long partOf = nmemAlloc(quads * 8L);
        final long boxes = nmemAlloc((parts + quads) * 32L);
        if (data == 0 || partOf == 0 || boxes == 0) {
            if (data != 0) nmemFree(data);
            if (partOf != 0) nmemFree(partOf);
            if (boxes != 0) nmemFree(boxes);
            return;
        }
        for (int p = 0; p < parts; p++) {
            final long box = boxes + p * 32L;
            memPutFloat(box, Float.MAX_VALUE);
            memPutFloat(box + 4, Float.MAX_VALUE);
            memPutFloat(box + 8, Float.MAX_VALUE);
            memPutFloat(box + 12, MARGIN);
            memPutFloat(box + 16, -Float.MAX_VALUE);
            memPutFloat(box + 20, -Float.MAX_VALUE);
            memPutFloat(box + 24, -Float.MAX_VALUE);
            memPutFloat(box + 28, 0f);
        }
        for (int q = 0; q < quads; q++) {
            final int base = q * 12;
            final long dst = data + q * 72L;
            for (int v = 0; v < 6; v++) {
                final int c = v < 3 ? v : (v == 3 ? 0 : v - 2);
                memPutFloat(dst + v * 12L, tlas[base + c * 3]);
                memPutFloat(dst + v * 12L + 4, tlas[base + c * 3 + 1]);
                memPutFloat(dst + v * 12L + 8, tlas[base + c * 3 + 2]);
            }
            final int p = quadPart[q];
            memPutInt(partOf + q * 8L, p);
            memPutInt(partOf + q * 8L + 4, p);
            final long box = boxes + p * 32L;
            for (int c = 0; c < 4; c++) {
                for (int a = 0; a < 3; a++) {
                    final float value = tlas[base + c * 3 + a];
                    if (value < memGetFloat(box + a * 4L)) memPutFloat(box + a * 4L, value);
                    if (value > memGetFloat(box + 16 + a * 4L)) memPutFloat(box + 16 + a * 4L, value);
                }
            }
        }
        // where the looks start
        memPutFloat(boxes + 28, parts);
        for (int q = 0; q < quads; q++) {
            final long look = boxes + (parts + q) * 32L;
            for (int i = 0; i < LOOK; i++) memPutInt(look + i * 4L, looks[q * LOOK + i]);
            memPutInt(look + 24, normal(tlas, q * 12));
            memPutInt(look + 28, 0);
        }
        VkRtTerrain.entities(kind, data, partOf, boxes, quads, parts + quads, changes);
    }

    // snorm8 x y z of a quad in tlas
    private static int normal(float[] tlas, int q) {
        final float ax = tlas[q + 3] - tlas[q], ay = tlas[q + 4] - tlas[q + 1], az = tlas[q + 5] - tlas[q + 2];
        final float bx = tlas[q + 6] - tlas[q], by = tlas[q + 7] - tlas[q + 1], bz = tlas[q + 8] - tlas[q + 2];
        final float x = ay * bz - az * by, y = az * bx - ax * bz, z = ax * by - ay * bx;
        final float scale = 127f / Math.max((float) Math.sqrt(x * x + y * y + z * z), 1e-9f);
        return Math.round(x * scale) & 0xFF | (Math.round(y * scale) & 0xFF) << 8 | (Math.round(z * scale) & 0xFF) << 16;
    }

    static String stats() {
        return frameParts + " parts, " + frameQuads + " quads";
    }

    static void reset() {
        open = false;
        quads = parts = lastQuads = lastParts = 0;
        handedEmpty = true;
        VkRtStill.reset();
    }
}
