package com.gtnewhorizons.angelica.sdlgpu.rt;

import com.gtnewhorizons.angelica.glsm.rt.AtlasHoles;
import com.gtnewhorizons.angelica.glsm.rt.RayTracing;
import com.gtnewhorizons.angelica.glsm.shader.SpirvCompiler;
import com.gtnewhorizons.angelica.gpu.compat.Lwjgl3GLCapabilitiesShim;
import com.gtnewhorizons.angelica.sdlgpu.SDLGPURenderBackend;
import com.gtnewhorizons.angelica.sdlgpu.SdlTestRig;
import com.gtnewhorizons.angelica.sdlgpu.device.Device;
import it.unimi.dsi.fastutil.objects.Reference2ReferenceOpenHashMap;
import org.embeddedt.embeddium.impl.common.util.NativeBuffer;
import org.embeddedt.embeddium.impl.render.chunk.RenderSection;
import org.embeddedt.embeddium.impl.render.chunk.compile.ChunkBuildOutput;
import org.embeddedt.embeddium.impl.render.chunk.compile.sorting.QuadPrimitiveType;
import org.embeddedt.embeddium.impl.render.chunk.data.BuiltSectionMeshParts;
import org.embeddedt.embeddium.impl.render.chunk.terrain.TerrainRenderPass;
import org.embeddedt.embeddium.impl.render.chunk.vertex.format.ChunkMeshFormats;
import org.embeddedt.embeddium.impl.render.chunk.vertex.format.impl.VanillaLikeChunkVertex;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.lwjgl.opengl.GL;
import org.lwjgl.util.shaderc.Shaderc;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.lwjgl.system.MemoryUtil.memFree;

/** Bounce light of a small made-up room, from the section's mesh to what the test pack's lookup reads. On the real GPU. */
@Tag("vkrt-device")
class VkRtBounceGpuTest {
    private static final boolean REQUIRED = Boolean.getBoolean("angelica.vkrt.test.required");
    private static final int WHITE = 0xFFFFFFFF, RED = 0xFF0000FF;
    private static final TerrainRenderPass SOLID = TerrainRenderPass.builder().name("solid").pipelineState(TerrainRenderPass.PipelineState.DEFAULT)
        .vertexType(ChunkMeshFormats.VANILLA_LIKE).primitiveType(QuadPrimitiveType.TRIANGULATED).build();

    @BeforeAll
    static void initSdl() {
        assumeTrue(VkRtShim.supported(), "no shim for this platform");
        SdlTestRig.initSdlVideo();
        // Celeritas' memory functions want OpenGL's
        GL.setCapabilities(Lwjgl3GLCapabilitiesShim.create(SDLGPURenderBackend.advertisedCapabilities()));
    }

    @Test
    void lightComesBackFromTheWallsAndNotThroughThem() throws Exception {
        rooms(false);
    }

    @Test
    void sameWhenTheChunkBuildersDecodeTheSections() throws Exception {
        rooms(true);
    }

    private static void rooms(boolean onBuilder) throws Exception {
        final Device device = new Device();
        assertTrue(device.createDevice(), "no SDL GPU device on this machine");
        try {
            VkRt.deviceCreated(device.getDevice(), device.getDriverName(), device.getDeviceName());
            final int status = VkRtShim.info().status();
            if (!REQUIRED) assumeFalse(status == 4 || status == 6, "this GPU has no ray queries");
            assertNotNull(VkRt.context(), VkRtShim.describe(status));
            final ByteBuffer lookup = lookup();
            final Game game = new Game();
            game.onBuilder = onBuilder;
            final RenderSection section = new RenderSection(null, 0, 0, 0);
            game.mode = RayTracing.PACK_TRACES | RayTracing.PACK_AREA | RayTracing.PACK_BOUNCE;
            game.frame();

            game.build(rooms(section, true));
            float[] light = new float[16];
            for (int i = 0; i < 300 && light[0] == 0f; i++) {
                game.frames(10);
                light = read(device, lookup);
            }
            game.frames(100);
            light = read(device, lookup);
            assertEquals(1234f, light[15], "the lookup did not run");
            // the lamp hangs in the ceiling and looks down: what the ceiling gets came back from the floor and the walls
            assertTrue(light[0] > 0.01f, "the ceiling is black: " + light[0]);
            assertTrue(light[4] > light[5] * 1.1f, "the red wall next to it does not show: " + light[4] + " " + light[5]);
            assertEquals(0f, light[8] + light[9] + light[10], "light in the closed room next door");

            // the lamp goes
            game.build(rooms(section, false));
            for (int i = 0; i < 300 && light[0] > 1e-5f; i++) {
                game.frames(10);
                light = read(device, lookup);
            }
            assertTrue(light[0] <= 1e-5f, "the light stays when the lamp is gone: " + light[0]);

            game.mode = RayTracing.PACK_NONE;
            game.frame();
            assertEquals(0, VkRt.packBounceLight());
            game.frames(VkRtRetired.KEEP_FRAMES);
            assertEquals(0, VkRtRetired.size(), "the old memory is never freed");
            memFree(lookup);
        } finally {
            device.destroyDevice();
        }
    }

    // A lamp that goes on and off is left alone after a while, but its last state has to show
    @Test
    void aBlinkingLampEndsUpRight() throws Exception {
        final Device device = new Device();
        assertTrue(device.createDevice(), "no SDL GPU device on this machine");
        try {
            VkRt.deviceCreated(device.getDevice(), device.getDriverName(), device.getDeviceName());
            final int status = VkRtShim.info().status();
            if (!REQUIRED) assumeFalse(status == 4 || status == 6, "this GPU has no ray queries");
            assertNotNull(VkRt.context(), VkRtShim.describe(status));
            final ByteBuffer lookup = lookup();
            final Game game = new Game();
            final RenderSection section = new RenderSection(null, 0, 0, 0);
            game.mode = RayTracing.PACK_TRACES | RayTracing.PACK_AREA | RayTracing.PACK_BOUNCE;
            game.frame();
            // the panel stays, only its glow changes: no new geometry that would show the change by itself
            for (int i = 0; i < 6; i++) {
                game.build(rooms(section, true, i % 2 == 0));
                if (i == 0) {
                    // the shaders may still be compiling
                    float first = 0f;
                    for (int wait = 0; wait < 300 && first <= 0.01f; wait++) {
                        game.frames(10);
                        first = read(device, lookup)[0];
                    }
                    assertTrue(first > 0.01f, "the first change never shows");
                }
                game.frames(300);
            }
            float[] light = read(device, lookup);
            final long start = System.nanoTime();
            while (light[0] > 1e-5f && System.nanoTime() - start < 15_000_000_000L) {
                game.frames(50);
                light = read(device, lookup);
            }
            assertEquals(1234f, light[15], "the lookup did not run");
            assertTrue(light[0] <= 1e-5f, "the light of a lamp that is off stays: " + light[0]);

            game.mode = RayTracing.PACK_NONE;
            game.frame();
            game.frames(VkRtRetired.KEEP_FRAMES);
            memFree(lookup);
        } finally {
            device.destroyDevice();
        }
    }

    // The pack asks for light, a picture later it is there; it follows the lamp, and is dark next door
    @Test
    void lampLightIsKeptOnTheSurfaces() throws Exception {
        final Device device = new Device();
        assertTrue(device.createDevice(), "no SDL GPU device on this machine");
        try {
            VkRt.deviceCreated(device.getDevice(), device.getDriverName(), device.getDeviceName());
            final int status = VkRtShim.info().status();
            if (!REQUIRED) assumeFalse(status == 4 || status == 6, "this GPU has no ray queries");
            assertNotNull(VkRt.context(), VkRtShim.describe(status));
            final ByteBuffer lookup = storedLookup();
            final Game game = new Game();
            final RenderSection section = new RenderSection(null, 0, 0, 0);
            game.mode = RayTracing.PACK_TRACES | RayTracing.PACK_AREA | RayTracing.PACK_STORED;
            game.frame();
            game.build(rooms(section, true));
            float[] light = new float[16];
            // the first lists may come without the lamp
            for (int i = 0; i < 300 && light[0] == 0f; i++) {
                game.frames(5);
                light = stored(device, lookup);
            }
            assertEquals(1234f, light[15], "the lookup did not run");
            assertEquals(1f, light[3], "the floor's light never came");
            assertEquals(1f, light[7], "the light next door never came");
            assertTrue(light[0] > 0.05f, "the floor under the lamp is dark: " + light[0]);
            assertEquals(0f, light[4], "light in the closed room next door");
            game.frames(50);
            final float lit = stored(device, lookup)[0];
            game.frames(50);
            light = stored(device, lookup);
            assertEquals(lit, light[0], 1e-6f, "the same lamp gives other light");
            assertEquals(1f, light[9], "holes in the light of the floor");
            assertTrue(light[8] < 0.05f * lit, "the light jumps on the floor: " + light[8] + " of " + lit);

            // the lamp goes
            game.build(rooms(section, false));
            for (int i = 0; i < 300 && light[0] > 0f; i++) {
                game.frames(5);
                light = stored(device, lookup);
            }
            assertEquals(0f, light[0], "the light stays when the lamp is gone");

            game.mode = RayTracing.PACK_NONE;
            game.frame();
            assertEquals(0, VkRt.packStoredLight());
            game.frames(VkRtRetired.KEEP_FRAMES);
            assertEquals(0, VkRtRetired.size(), "the old memory is never freed");
            memFree(lookup);
        } finally {
            device.destroyDevice();
        }
    }

    private static float[] stored(Device device, ByteBuffer lookup) {
        final long address = VkRt.packStoredLight();
        return address == 0 ? new float[16] : VkRtSelfTest.trace(device.getDevice(), address, lookup, () -> {});
    }

    private static ByteBuffer storedLookup() throws Exception {
        final String pack = Files.readString(Path.of(System.getProperty("angelica.test.packs", "../shaderpacks"), "AngelicaRT-test/shaders/lib/spots.glsl"));
        final String source = """
            #version 460
            #extension GL_ARB_gpu_shader_int64 : require
            #extension GL_EXT_buffer_reference : require
            layout(local_size_x = 1) in;
            layout(set = 2, binding = 0, std140) uniform Params { uvec2 address; uvec2 pad; } params;
            layout(set = 1, binding = 0, std430) buffer Results { vec4 r[4]; } results;
            #define ANGELICA_RT_STORED_LIGHT
            #define angelica_rtStored ivec2(params.address)
            const float LAMP_MIN = 0.0, LAMP_POWER = 1.0;
            """ + pack.replace("uniform ivec2 angelica_rtStored;", "") + """
            void main() {
                vec3 light;
                bool known = spotLight(true, vec3(6.3, 4.01, 6.2), vec3(0.0, 1.0, 0.0), 0.01, 1.0, 0.01, light);
                results.r[0] = vec4(light, known ? 1.0 : 0.0);
                known = spotLight(true, vec3(13.3, 4.01, 6.2), vec3(0.0, 1.0, 0.0), 0.01, 1.0, 0.01, light);
                results.r[1] = vec4(light, known ? 1.0 : 0.0);
                // from one end of the floor to the other, over the edges of the tiles
                vec3 last = vec3(-1.0);
                float jump = 0.0, all = 1.0;
                for (int i = 0; i < 700; i++) {
                    if (!spotLight(true, vec3(2.5 + 0.01 * float(i), 4.01, 6.2), vec3(0.0, 1.0, 0.0), 0.01, 1.0, 0.01, light)) all = 0.0;
                    if (i > 0) jump = max(jump, abs(light.r - last.r));
                    last = light;
                }
                results.r[2] = vec4(jump, all, 0.0, 0.0);
                results.r[3] = vec4(1234.0);
            }
            """;
        final SpirvCompiler.Result compiled = SpirvCompiler.compile(source, Shaderc.shaderc_compute_shader, "stored_lookup", SpirvCompiler.Options.vulkanForced460Core(), false);
        assertNotNull(compiled.spirv(), compiled.error());
        return compiled.spirv();
    }

    private static float[] read(Device device, ByteBuffer lookup) {
        final long address = VkRt.packBounceLight();
        return address == 0 ? new float[16] : VkRtSelfTest.trace(device.getDevice(), address, lookup, () -> {});
    }

    // The test pack's own code
    private static ByteBuffer lookup() throws Exception {
        final String pack = Files.readString(Path.of(System.getProperty("angelica.test.packs", "../shaderpacks"), "AngelicaRT-test/shaders/lib/bounce.glsl"));
        final String source = """
            #version 460
            #extension GL_ARB_gpu_shader_int64 : require
            #extension GL_EXT_buffer_reference : require
            layout(local_size_x = 1) in;
            layout(set = 2, binding = 0, std140) uniform Params { uvec2 address; uvec2 pad; } params;
            layout(set = 1, binding = 0, std430) buffer Results { vec4 r[4]; } results;
            #define ANGELICA_RT_BOUNCE
            #define angelica_rtBounce ivec2(params.address)
            """ + pack.replace("uniform ivec2 angelica_rtBounce;", "") + """
            void main() {
                results.r[0] = vec4(bounceLight(vec3(8.5, 8.0, 8.5), vec3(0.0, -1.0, 0.0)), 0.0);
                results.r[1] = vec4(bounceLight(vec3(2.5, 8.0, 5.5), vec3(0.0, -1.0, 0.0)), 0.0);
                results.r[2] = vec4(bounceLight(vec3(12.5, 4.0, 5.5), vec3(0.0, 1.0, 0.0)), 0.0);
                results.r[3] = vec4(1234.0);
            }
            """;
        final SpirvCompiler.Result compiled = SpirvCompiler.compile(source, Shaderc.shaderc_compute_shader, "bounce_lookup", SpirvCompiler.Options.vulkanForced460Core(), false);
        assertNotNull(compiled.spirv(), compiled.error());
        return compiled.spirv();
    }

    // A room from 2 4 2 to 10 8 10, its wall at x = 2 red, with a lamp in the ceiling, and a dark one from 11 4 2 to 15 8 10
    private static ChunkBuildOutput rooms(RenderSection section, boolean lamp) {
        return rooms(section, lamp, true);
    }

    private static ChunkBuildOutput rooms(RenderSection section, boolean lamp, boolean glows) {
        final NativeBuffer data = new NativeBuffer(512 * 4 * VanillaLikeChunkVertex.STRIDE);
        final ByteBuffer out = data.getDirectBuffer().order(ByteOrder.nativeOrder());
        room(out, 2, 10, RED);
        room(out, 11, 15, WHITE);
        if (lamp) for (int x = 5; x < 7; x++) for (int z = 5; z < 7; z++) face(out, 3, x, 7.99f, z, WHITE, glows);
        final NativeBuffer exact = new NativeBuffer(out.position());
        exact.getDirectBuffer().put(out.flip());
        data.free();
        final var meshes = new Reference2ReferenceOpenHashMap<TerrainRenderPass, BuiltSectionMeshParts>();
        meshes.put(SOLID, new BuiltSectionMeshParts(exact, null, null, null));
        return new ChunkBuildOutput(section, null, meshes, 0);
    }

    private static void room(ByteBuffer out, int x0, int x1, int wall) {
        for (int z = 2; z < 10; z++) {
            for (int x = x0; x < x1; x++) {
                face(out, 2, x, 4, z, WHITE, false);
                face(out, 3, x, 8, z, WHITE, false);
            }
            for (int y = 4; y < 8; y++) {
                face(out, 0, x0, y, z, wall, false);
                face(out, 1, x1, y, z, WHITE, false);
            }
        }
        for (int x = x0; x < x1; x++) {
            for (int y = 4; y < 8; y++) {
                face(out, 4, x, y, 2, WHITE, false);
                face(out, 5, x, y, 10, WHITE, false);
            }
        }
    }

    // A block face whose low corner is x y z. side: where it looks, +x -x +y -y +z -z
    private static void face(ByteBuffer out, int side, float x, float y, float z, int color, boolean lamp) {
        final float[][] corners = switch (side >> 1) {
            case 0 -> new float[][] { { 0, 0, 0 }, { 0, 1, 0 }, { 0, 1, 1 }, { 0, 0, 1 } };
            case 1 -> new float[][] { { 0, 0, 0 }, { 0, 0, 1 }, { 1, 0, 1 }, { 1, 0, 0 } };
            default -> new float[][] { { 0, 0, 0 }, { 1, 0, 0 }, { 1, 1, 0 }, { 0, 1, 0 } };
        };
        final float at = lamp ? 0.5f : 0f;
        for (int i = 0; i < 4; i++) {
            final int c = (side & 1) == 0 ? i : 3 - i;
            out.putFloat(x + corners[c][0]).putFloat(y + corners[c][1]).putFloat(z + corners[c][2]).putInt(color);
            out.putFloat(at + ((c == 1 || c == 2) ? 0.25f : 0f)).putFloat(at + (c >= 2 ? 0.25f : 0f)).putInt(0).putInt(0);
        }
    }

    private static final class Game implements RayTracing.BlockLight {
        private int mode;
        private int frame;
        private boolean onBuilder;
        private Object prepared;

        void build(ChunkBuildOutput output) throws InterruptedException {
            if (onBuilder) {
                final Thread builder = new Thread(() -> prepared = VkRt.prepareSection(output, this));
                builder.start();
                builder.join();
                assertNotNull(prepared, "the builder left the section to the client thread");
            }
            VkRt.sectionBuilt(output, this);
            assertNull(prepared, "not taken");
        }

        void frame() {
            VkRt.frame(++frame, this, 6, 6, 6);
        }

        void frames(int n) throws InterruptedException {
            for (int i = 0; i < n; i++) {
                frame();
                Thread.sleep(1);
            }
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
            final Object made = prepared;
            prepared = null;
            return made;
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
            if (u0 < 0.4f) return false;
            final float[] glow = { u0, v0, u1, v1, 1f, 1f, 1f, 1f, 0f };
            System.arraycopy(glow, 0, out, 0, 9);
            return true;
        }

        private final AtlasHoles holes = new AtlasHoles(64, 64);

        @Override
        public AtlasHoles holes() {
            return holes;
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
