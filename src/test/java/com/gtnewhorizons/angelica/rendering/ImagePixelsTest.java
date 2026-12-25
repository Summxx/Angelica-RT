package com.gtnewhorizons.angelica.rendering;

import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ImagePixelsTest {
    private static BufferedImage noise(int type) {
        final BufferedImage image = new BufferedImage(37, 21, type);
        final Random random = new Random(1);
        for (int y = 0; y < 21; y++) for (int x = 0; x < 37; x++) image.setRGB(x, y, random.nextInt());
        return image;
    }

    private static void same(BufferedImage image, boolean fast) {
        final int[] ours = new int[3 + 40 * 11], theirs = new int[3 + 40 * 11];
        final boolean done = ImagePixels.read(image, 5, 7, 30, 11, ours, 3, 40);
        if (!fast) {
            assertFalse(done);
            return;
        }
        assertTrue(done, "the slow way for " + image);
        image.getRGB(5, 7, 30, 11, theirs, 3, 40);
        assertArrayEquals(theirs, ours);
    }

    @Test
    void sameNumbersAsGetRGB() throws Exception {
        for (final int type : new int[] { BufferedImage.TYPE_4BYTE_ABGR, BufferedImage.TYPE_3BYTE_BGR }) {
            final BufferedImage image = noise(type);
            same(image, true);
            // as it comes from a file, and a part of a larger one
            final ByteArrayOutputStream file = new ByteArrayOutputStream();
            ImageIO.write(image, "png", file);
            same(ImageIO.read(new ByteArrayInputStream(file.toByteArray())), true);
            final BufferedImage large = new BufferedImage(64, 64, type);
            large.getSubimage(9, 13, 37, 21).setData(image.getData());
            same(large.getSubimage(9, 13, 37, 21), true);
        }
    }

    @Test
    void leavesOtherPicturesAlone() {
        same(noise(BufferedImage.TYPE_BYTE_GRAY), false);
        same(noise(BufferedImage.TYPE_BYTE_INDEXED), false);
        same(noise(BufferedImage.TYPE_4BYTE_ABGR_PRE), false);
    }
}
