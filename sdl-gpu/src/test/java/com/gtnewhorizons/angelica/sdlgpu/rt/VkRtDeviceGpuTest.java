package com.gtnewhorizons.angelica.sdlgpu.rt;

import com.gtnewhorizons.angelica.glsm.rt.RayTracing;
import com.gtnewhorizons.angelica.sdlgpu.SdlTestRig;
import com.gtnewhorizons.angelica.sdlgpu.device.Device;
import org.embeddedt.embeddium.impl.render.chunk.compile.ChunkBuildOutput;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.lwjgl.system.MemoryUtil.memFloatBuffer;
import static org.lwjgl.system.MemoryUtil.memSet;
import static org.lwjgl.system.MemoryUtil.nmemAlloc;

/** The shim, the device it changes and the self-test, on the real GPU. Runs in vkrtDeviceTest, which turns ray tracing on. */
@Tag("vkrt-device")
class VkRtDeviceGpuTest {
    // CI has a driver with ray queries, so a skipped test there would hide a broken shim
    private static final boolean REQUIRED = Boolean.getBoolean("angelica.vkrt.test.required");

    @BeforeAll
    static void initSdl() {
        assumeTrue(VkRtShim.supported(), "no shim for this platform");
        SdlTestRig.initSdlVideo();
    }

    @Test
    void selfTestPassesAndTheDeviceCanBeRecreated() {
        for (int round = 1; round <= 2; round++) {
            final Device device = new Device();
            assertTrue(device.createDevice(), "no SDL GPU device on this machine");
            try {
                VkRt.deviceCreated(device.getDevice(), device.getDriverName(), device.getDeviceName());
                final int status = VkRtShim.info().status();
                if (!REQUIRED) assumeFalse(status == 4 || status == 6, "this GPU has no ray queries");
                assertNotNull(VkRt.context(), "round " + round + ": " + VkRtShim.describe(status) + ", see the log");
            } finally {
                device.destroyDevice();
            }
            assertNull(VkRt.context());
        }
    }

    // The frame's shaders hold the addresses when the pack changes
    @Test
    void aFrameCanStillTraceWhatThePackChangeReplaced() throws Exception {
        final Device device = new Device();
        assertTrue(device.createDevice(), "no SDL GPU device on this machine");
        try {
            VkRt.deviceCreated(device.getDevice(), device.getDriverName(), device.getDeviceName());
            final int status = VkRtShim.info().status();
            if (!REQUIRED) assumeFalse(status == 4 || status == 6, "this GPU has no ray queries");
            assertNotNull(VkRt.context(), VkRtShim.describe(status));

            final Pack pack = new Pack();
            final int with = RayTracing.PACK_TRACES | RayTracing.PACK_ENTITIES;
            // another ray traced pack, then none
            for (final int next : new int[] { RayTracing.PACK_TRACES, RayTracing.PACK_NONE }) {
                pack.mode = with;
                pack.frame();
                entity();
                for (int i = 0; i < 400 && VkRt.packTlas() == 0; i++) {
                    Thread.sleep(5);
                    pack.frame();
                }
                final long tlas = VkRt.packTlas();
                assertTrue(tlas != 0, "nothing was built");

                final String verdict = VkRtSelfTest.verdict(device.getDevice(), tlas, () -> {
                    pack.mode = next;
                    pack.frame();
                    assertEquals(0, VkRt.packTlas());
                });
                assertTrue(verdict.startsWith("PASS"), verdict);

                assertTrue(VkRtRetired.size() > 0);
                for (int i = 0; i < VkRtRetired.KEEP_FRAMES; i++) pack.frame();
                assertEquals(0, VkRtRetired.size(), "the old memory is never freed");
            }
        } finally {
            device.destroyDevice();
        }
    }

    // One quad of an entity: the self-test's triangle, and one far off
    private static void entity() {
        final long data = nmemAlloc(72), partOf = nmemAlloc(8), boxes = nmemAlloc(64);
        memFloatBuffer(data, 18).put(new float[] { 0, 0, 0, 1, 0, 0, 0, 1, 0, 50, 50, 50, 51, 50, 50, 50, 51, 50 });
        memSet(partOf, 0, 8);
        memSet(boxes, 0, 64);
        VkRtTerrain.entities(0, data, partOf, boxes, 1, 2, null);
    }

    private static final class Pack implements RayTracing.BlockLight {
        private int mode;
        private int frame;

        void frame() {
            VkRt.frame(++frame, this, 0, 0, 0);
        }

        @Override
        public int pack() {
            return mode;
        }

        @Override
        public int at(int x, int y, int z) {
            return 0;
        }

        @Override
        public Object takeGeometry(ChunkBuildOutput output) {
            return null;
        }

        @Override
        public int[] emitters(ChunkBuildOutput output) {
            return null;
        }

        @Override
        public int[] emitterIds(ChunkBuildOutput output) {
            return null;
        }

        @Override
        public boolean emission(float u0, float v0, float u1, float v1, int level, float[] out) {
            return false;
        }

        @Override
        public int listedLevel(int id) {
            return 0;
        }

        @Override
        public boolean refreshLightColors() {
            return false;
        }

        @Override
        public void startLightColors() {}

        @Override
        public int lightColor(int key) {
            return 0;
        }

        @Override
        public boolean lightColorsPending() {
            return false;
        }
    }
}
