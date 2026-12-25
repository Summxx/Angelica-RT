package net.coderbot.iris.pipeline.transform;

import net.coderbot.iris.shaderpack.StringPair;
import net.coderbot.iris.shaderpack.preprocessor.JcppProcessor;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/** The ray traced test pack goes through the same parser as in the game. What that one doesn't know can keep it busy for ever. */
class RtTestPackParsesTest {

    private static final Path SHADERS = root().resolve("shaderpacks/AngelicaRT-test/shaders");
    private static final Pattern INCLUDE = Pattern.compile("(?m)^\\s*#include\\s+\"([^\"]+)\".*$");
    private static final List<String> MACROS = List.of("ANGELICA_RT", "ANGELICA_RT_LIGHTS", "ANGELICA_RT_AREA_LIGHTS", "ANGELICA_RT_ENTITIES", "ANGELICA_RT_ENTITY_TEXTURES", "ANGELICA_RT_BOUNCE", "ANGELICA_RT_STORED_LIGHT");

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

    private static Path root() {
        Path p = Path.of("").toAbsolutePath();
        while (p != null && !Files.isDirectory(p.resolve("shaderpacks/AngelicaRT-test"))) p = p.getParent();
        return p;
    }

    static Stream<String> passes() throws IOException {
        try (Stream<Path> files = Files.list(SHADERS)) {
            return files.map(f -> f.getFileName().toString()).filter(n -> n.matches("(deferred|composite|final)\\d*\\.fsh")).sorted().toList().stream();
        }
    }

    private static String read(Path file) throws IOException {
        final Matcher m = INCLUDE.matcher(Files.readString(file));
        final StringBuilder out = new StringBuilder();
        while (m.find()) m.appendReplacement(out, Matcher.quoteReplacement(read(m.group(1).startsWith("/") ? SHADERS.resolve(m.group(1).substring(1)) : file.resolveSibling(m.group(1)))));
        return m.appendTail(out).toString();
    }

    @ParameterizedTest
    @MethodSource("passes")
    void parses(String name) throws IOException {
        final List<StringPair> defines = new ArrayList<>();
        for (String macro : MACROS) defines.add(new StringPair(macro, ""));
        final String fragment = JcppProcessor.glslPreprocessSource(read(SHADERS.resolve(name)), defines);
        final String vertex = Files.readString(SHADERS.resolve(name.replace(".fsh", ".vsh")));
        assertTimeoutPreemptively(Duration.ofSeconds(10), () -> assertNotNull(TransformPatcher.patchComposite(vertex, null, fragment).get(PatchShaderType.FRAGMENT)));
    }
}
