package com.gtnewhorizons.angelica.sdlgpu.rt;

import com.gtnewhorizons.angelica.glsm.rt.RayTracing;
import com.gtnewhorizons.angelica.sdlgpu.SdlTestRig;
import com.gtnewhorizons.angelica.sdlgpu.device.Device;
import it.unimi.dsi.fastutil.objects.Reference2ReferenceMap;
import it.unimi.dsi.fastutil.objects.Reference2ReferenceOpenHashMap;
import org.embeddedt.embeddium.impl.common.util.NativeBuffer;
import org.embeddedt.embeddium.impl.render.chunk.RenderSection;
import org.embeddedt.embeddium.impl.render.chunk.compile.ChunkBuildOutput;
import org.embeddedt.embeddium.impl.render.chunk.compile.sorting.QuadPrimitiveType;
import org.embeddedt.embeddium.impl.render.chunk.data.BuiltSectionMeshParts;
import org.embeddedt.embeddium.impl.render.chunk.terrain.TerrainRenderPass;
import org.embeddedt.embeddium.impl.render.chunk.terrain.material.Material;
import org.embeddedt.embeddium.impl.render.chunk.terrain.material.parameters.AlphaCutoffParameter;
import org.embeddedt.embeddium.impl.render.chunk.vertex.format.ChunkMeshFormats;
import org.embeddedt.embeddium.impl.render.chunk.vertex.format.ChunkVertexEncoder;
import org.embeddedt.embeddium.impl.render.chunk.vertex.format.ChunkVertexLayout;
import org.embeddedt.embeddium.impl.render.chunk.vertex.format.ChunkVertexType;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.lwjgl.system.MemoryUtil.memAddress;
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

    // A solid quad in the way of the self-test's rays and a leaf next to them, in both vertex formats
    @Test
    void sectionsAreDecodedAndTraced() throws Exception {
        final Device device = new Device();
        assertTrue(device.createDevice(), "no SDL GPU device on this machine");
        try {
            VkRt.deviceCreated(device.getDevice(), device.getDriverName(), device.getDeviceName());
            final int status = VkRtShim.info().status();
            if (!REQUIRED) assumeFalse(status == 4 || status == 6, "this GPU has no ray queries");
            assertNotNull(VkRt.context(), VkRtShim.describe(status));

            final Pack pack = new Pack();
            for (final ChunkVertexType format : new ChunkVertexType[] { ChunkMeshFormats.QUAD_RELATIVE, ChunkMeshFormats.VANILLA_LIKE }) {
                pack.mode = RayTracing.PACK_TRACES;
                pack.frame();
                final Reference2ReferenceMap<TerrainRenderPass, BuiltSectionMeshParts> meshes = new Reference2ReferenceOpenHashMap<>();
                mesh(meshes, "solid", format, 0, 0, 0, 1, 0, 0, 0, 1, 0, -1, 1, 0);
                mesh(meshes, "cutout", format, 8, 8, 8, 9, 8, 8, 9, 9, 8, 8, 9, 8);
                final ChunkBuildOutput output = new ChunkBuildOutput(new RenderSection(null, 0, 0, 0), null, meshes, 1);
                VkRt.sectionBuilt(output, pack);
                output.delete();
                for (int i = 0; i < 400 && VkRt.packTlas() == 0; i++) {
                    Thread.sleep(5);
                    pack.frame();
                }
                assertTrue(VkRt.stats(RayTracing.PACK_TRACES).startsWith("1 sections, 0k triangles,"), VkRt.stats(RayTracing.PACK_TRACES));
                final String verdict = VkRtSelfTest.verdict(device.getDevice(), VkRt.packTlas(), () -> {});
                assertTrue(verdict.startsWith("PASS"), format.getClass().getSimpleName() + ": " + verdict);
                pack.mode = RayTracing.PACK_NONE;
                pack.frame();
            }
        } finally {
            device.destroyDevice();
        }
    }

    private static void mesh(Reference2ReferenceMap<TerrainRenderPass, BuiltSectionMeshParts> meshes, String name, ChunkVertexType format, float... corners) {
        final TerrainRenderPass pass = TerrainRenderPass.builder().name(name).pipelineState(TerrainRenderPass.PipelineState.DEFAULT)
            .fragmentDiscard(true).vertexType(format).primitiveType(QuadPrimitiveType.TRIANGULATED).build();
        final ChunkVertexEncoder.Vertex[] quad = ChunkVertexEncoder.Vertex.uninitializedQuad();
        for (int c = 0; c < 4; c++) {
            quad[c].x = corners[c * 3];
            quad[c].y = corners[c * 3 + 1];
            quad[c].z = corners[c * 3 + 2];
        }
        final ChunkVertexLayout layout = format.getLayout();
        final NativeBuffer buffer = new NativeBuffer(4 * layout.vertex().getStride() + (layout.header() == null ? 0 : layout.header().format().getStride()));
        format.createEncoder().writePrimitive(memAddress(buffer.getDirectBuffer()), new Material(pass, AlphaCutoffParameter.HALF, true), quad, 0);
        meshes.put(pass, new BuiltSectionMeshParts(buffer, null, null, Map.of()));
    }

    // What the arena hands out never overlaps, and comes back whole
    @Test
    void theArenaReusesWhatWasFreed() {
        final Device device = new Device();
        assertTrue(device.createDevice(), "no SDL GPU device on this machine");
        try {
            VkRt.deviceCreated(device.getDevice(), device.getDriverName(), device.getDeviceName());
            final int status = VkRtShim.info().status();
            if (!REQUIRED) assumeFalse(status == 4 || status == 6, "this GPU has no ray queries");
            final VkRtArena arena = new VkRtArena(VkRt.context(), VkRtBuffer.STORAGE);
            final Random random = new Random(1);
            final TreeMap<Long, Long> live = new TreeMap<>();
            final Set<Long> buffers = new HashSet<>();
            for (int i = 0; i < 5000; i++) {
                if (!live.isEmpty() && random.nextInt(100) < 48) {
                    final Long at = live.keySet().stream().skip(random.nextInt(live.size())).findFirst().get();
                    arena.free(at, live.remove(at));
                    continue;
                }
                final long size = 1 + random.nextInt(1 << 20), at = arena.alloc(size);
                final Map.Entry<Long, Long> below = live.floorEntry(at), above = live.ceilingEntry(at);
                assertTrue(below == null || below.getKey() + below.getValue() <= at, "overlaps the one before");
                assertTrue(above == null || at + size <= above.getKey(), "overlaps the one after");
                live.put(at, size);
                buffers.add(arena.buffer(at));
            }
            live.forEach(arena::free);
            assertEquals(0, arena.usedBytes());
            assertTrue(buffers.contains(arena.buffer(arena.alloc(32L << 20))), "the free ranges were not joined, a whole block needs new memory");
            arena.destroy();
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

        @Override
        public int dynamicLights(double[] at, int[] looks) {
            return 0;
        }
    }
}
