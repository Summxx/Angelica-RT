package com.gtnewhorizons.angelica.rendering;

import java.awt.color.ColorSpace;
import java.awt.image.BufferedImage;
import java.awt.image.ColorModel;
import java.awt.image.ComponentColorModel;
import java.awt.image.DataBufferByte;
import java.awt.image.PixelInterleavedSampleModel;
import java.awt.image.Raster;

/**
 * BufferedImage.getRGB goes through several calls and an array for each single pixel. The texture of a machine is loaded when the
 * first one comes into view, so that stops the game for up to 100 ms. Pictures from PNG files are plain bytes: the same numbers in one go.
 */
public final class ImagePixels {
    private ImagePixels() {}

    /** Like image.getRGB. False when it is another kind of picture, and nothing was written */
    public static boolean read(BufferedImage image, int x, int y, int width, int height, int[] out, int offset, int stride) {
        final ColorModel colors = image.getColorModel();
        final Raster raster = image.getRaster();
        if (!(colors instanceof ComponentColorModel) || !(raster.getSampleModel() instanceof PixelInterleavedSampleModel layout) || !(raster.getDataBuffer() instanceof DataBufferByte buffer)) return false;
        final int bands = layout.getNumBands();
        if (bands != 3 && bands != 4 || colors.hasAlpha() != (bands == 4) || colors.isAlphaPremultiplied() || !colors.getColorSpace().equals(ColorSpace.getInstance(ColorSpace.CS_sRGB))) return false;
        for (int band = 0; band < bands; band++) if (colors.getComponentSize(band) != 8) return false;
        if (x < 0 || y < 0 || x + width > image.getWidth() || y + height > image.getHeight() || buffer.getNumBanks() != 1) return false;

        final byte[] data = buffer.getData();
        final int[] at = layout.getBandOffsets();
        final int step = layout.getPixelStride(), row = layout.getScanlineStride();
        final int r = at[0], g = at[1], b = at[2], a = bands == 4 ? at[3] : -1;
        final int start = buffer.getOffset() + (y - raster.getSampleModelTranslateY()) * row + (x - raster.getSampleModelTranslateX()) * step;
        for (int j = 0; j < height; j++) {
            int from = start + j * row, to = offset + j * stride;
            for (final int end = to + width; to < end; to++, from += step) {
                final int alpha = a < 0 ? 0xFF000000 : data[from + a] << 24;
                out[to] = alpha | (data[from + r] & 0xFF) << 16 | (data[from + g] & 0xFF) << 8 | data[from + b] & 0xFF;
            }
        }
        return true;
    }
}
