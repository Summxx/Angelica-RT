package net.coderbot.iris.pipeline.transform;

import net.coderbot.iris.shaderpack.StringPair;
import net.coderbot.iris.shaderpack.preprocessor.JcppProcessor;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/** The parser can hang on syntax it doesn't know, hence the time limit. */
class RayTracingExamplesParseTest {

    private static final List<String> MACROS = List.of("ANGELICA_RT", "ANGELICA_RT_ENTITIES", "ANGELICA_RT_ENTITY_TEXTURES", "ANGELICA_RT_BOUNCE", "ANGELICA_RT_STORED_LIGHT");
    private static final String VERTEX = """
        #version 330 compatibility
        void main() {
            gl_Position = ftransform();
        }
        """;

    private static int savedGlsl;

    @BeforeAll
    static void pinGlsl() {
        TransformTestSupport.clearCaches();
        savedGlsl = TransformTestSupport.pinGlslVersion(460);
    }

    @AfterAll
    static void restoreGlsl() {
        TransformTestSupport.restoreGlslVersion(savedGlsl);
    }

    private static Path docs() {
        Path p = Path.of("").toAbsolutePath();
        while (p != null && !Files.isDirectory(p.resolve("docs/ray-tracing"))) p = p.getParent();
        return p.resolve("docs/ray-tracing");
    }

    @Test
    void parses() throws IOException {
        final Path docs = docs();
        final String source = """
            #version 330 compatibility
            uniform sampler2D depthtex0;
            uniform sampler2D colortex4;
            #define RT_ANCHOR depthtex0
            #define RT_ATLAS colortex4
            const float LAMP_MIN = 0.0, LAMP_POWER = 1.0;
            """ + Files.readString(docs.resolve("rt.glsl")) + Files.readString(docs.resolve("bounce.glsl")) + Files.readString(docs.resolve("spots.glsl")) + """
            /* DRAWBUFFERS:0 */
            layout(location = 0) out vec4 color;
            void main() {
                vec3 light;
                bool known = spotLight(true, rtPosition(vec3(0.0)), vec3(0.0, 1.0, 0.0), 0.01, 1.0, 0.01, light);
                color = vec4(known ? light : vec3(0.0), 1.0);
            }
            """;
        final List<StringPair> defines = new ArrayList<>();
        for (String macro : MACROS) defines.add(new StringPair(macro, ""));
        final String fragment = JcppProcessor.glslPreprocessSource(source, defines);
        assertTimeoutPreemptively(Duration.ofSeconds(10), () -> assertNotNull(TransformPatcher.patchComposite(VERTEX, null, fragment).get(PatchShaderType.FRAGMENT)));
    }
}
