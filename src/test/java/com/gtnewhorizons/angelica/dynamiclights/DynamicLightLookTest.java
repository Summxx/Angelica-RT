package com.gtnewhorizons.angelica.dynamiclights;

import com.gtnewhorizons.angelica.api.BlockLightProvider;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class DynamicLightLookTest {
    @Test
    void whiteLeavesTheColourToTheGame() {
        assertEquals(14, DynamicLights.look(14, BlockLightProvider.packRGB(14, 14, 14)));
    }

    @Test
    void theBrightestChannelIsFull() {
        assertEquals(12 | 15 << 4 | 255 << 8 | 127 << 16, DynamicLights.look(12, BlockLightProvider.packRGB(12, 6, 0)));
        assertEquals(15 | 15 << 4 | 255 << 24, DynamicLights.look(15, BlockLightProvider.packRGB(0, 0, 15)));
    }

    @Test
    void theLevelStaysInItsFourBits() {
        assertEquals(15, DynamicLights.look(20, BlockLightProvider.packRGB(15, 15, 15)));
    }
}
