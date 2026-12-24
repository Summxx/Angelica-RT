package com.gtnewhorizons.angelica.glsm.rt;

import java.util.Arrays;
import java.util.BitSet;

/** The block atlas as rays see it: a bit per texel, 1 where something is there. Sprites nobody has used yet are solid. Any thread. */
public final class AtlasHoles {
    // rows handed out at once
    public static final int BAND = 16;
    public final int width, height;
    private final int[] bits;
    private final BitSet changed = new BitSet();

    public AtlasHoles(int width, int height) {
        this.width = width;
        this.height = height;
        bits = new int[(width + 31) / 32 * height];
        Arrays.fill(bits, -1);
        changed.set(0, bands());
    }

    public int bands() {
        return (height + BAND - 1) / BAND;
    }

    public int bandInts() {
        return (width + 31) / 32 * BAND;
    }

    // argb: iconWidth x iconHeight of it, or a multiple when the file is larger
    public synchronized void sprite(int x, int y, int iconWidth, int iconHeight, int[] argb, int argbWidth, int argbHeight) {
        if (x < 0 || y < 0 || x + iconWidth > width || y + iconHeight > height || argbWidth <= 0 || argbHeight <= 0) return;
        final int row = (width + 31) / 32;
        boolean any = false;
        for (int v = 0; v < iconHeight; v++) {
            for (int u = 0; u < iconWidth; u++) {
                final int at = (y + v) * row + (x + u >> 5), bit = 1 << (x + u & 31), before = bits[at];
                // the alpha test of cutout blocks
                final boolean there = argb[v * argbHeight / iconHeight * argbWidth + u * argbWidth / iconWidth] >>> 24 >= 26;
                bits[at] = there ? before | bit : before & ~bit;
                any |= bits[at] != before;
            }
        }
        if (any) changed.set(y / BAND, (y + iconHeight - 1) / BAND + 1);
    }

    // The next band that changed, -1 without one. out: bandInts()
    public synchronized int take(int[] out) {
        final int band = changed.nextSetBit(0);
        if (band < 0) return -1;
        changed.clear(band);
        final int from = band * bandInts(), n = Math.min(bandInts(), bits.length - from);
        System.arraycopy(bits, from, out, 0, n);
        return band;
    }

    // Everything again, for a new reader
    public synchronized void all() {
        changed.set(0, bands());
    }
}
