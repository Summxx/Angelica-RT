package com.gtnewhorizons.angelica.sdlgpu.rt;

import com.gtnewhorizons.angelica.glsm.shader.SpirvCompiler;
import org.junit.jupiter.api.Test;
import org.lwjgl.util.shaderc.Shaderc;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.lwjgl.system.MemoryUtil.memFree;

/** Relaxed Vulkan rules lose the TLAS unless a sampler is read inside its constructor. */
class RayQuerySpirvTest {
    private static SpirvCompiler.Result compile(String address) {
        return SpirvCompiler.compile("""
            #version 460
            #extension GL_EXT_ray_query : require
            #extension GL_ARB_gpu_shader_int64 : require
            uniform ivec2 tlas;
            uniform sampler2D anchor;
            layout(location = 0) out vec4 color;
            void main() {
                rayQueryEXT rq;
                uint64_t address = packUint2x32(uvec2(tlas));
                rayQueryInitializeEXT(rq, accelerationStructureEXT(%s), 0u, 0xFFu, vec3(0.0), 0.0, vec3(0.0, 0.0, 1.0), 10.0);
                while (rayQueryProceedEXT(rq)) {}
                color = texture(anchor, vec2(0.0)) + vec4(float(rayQueryGetIntersectionTypeEXT(rq, true)));
            }
            """.formatted(address), Shaderc.shaderc_fragment_shader, "tlas", SpirvCompiler.Options.vulkanForced460Core(), false);
    }

    @Test
    void theDocumentedWayCompiles() {
        final SpirvCompiler.Result result = compile("address + uint64_t(textureSize(anchor, 0).x & 0)");
        assertNotNull(result.spirv(), result.error());
        memFree(result.spirv());
    }

    @Test
    void aLostStructureIsAnError() {
        assertNull(compile("address").spirv());
    }
}
