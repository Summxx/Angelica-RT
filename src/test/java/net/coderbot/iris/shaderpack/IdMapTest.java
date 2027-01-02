package net.coderbot.iris.shaderpack;

import com.google.common.collect.ImmutableList;
import net.coderbot.iris.shaderpack.include.AbsolutePackPath;
import net.coderbot.iris.shaderpack.include.IncludeGraph;
import net.coderbot.iris.shaderpack.option.ShaderPackOptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;

class IdMapTest {
    @TempDir
    Path root;

    private IdMap parse(String blockProperties) throws IOException {
        Files.writeString(root.resolve("final.fsh"), "void main() {}\n");
        Files.writeString(root.resolve("block.properties"), blockProperties);
        final IncludeGraph graph = new IncludeGraph(root, ImmutableList.of(AbsolutePackPath.fromAbsolutePath("/final.fsh")));
        return new IdMap(root, true, new ShaderPackOptions(graph, Map.of(), new Properties(), Map.of()), List.of(new StringPair("MC_VERSION", "10710")));
    }

    private static List<String> names(IdMap idMap, int id) {
        return idMap.getBlockProperties().get(id).stream().map(entry -> entry.id().getName()).toList();
    }

    @Test
    void directiveInsideAListKeepsTheRest() throws IOException {
        final IdMap idMap = parse("block.1 = \\\n#if MC_VERSION < 11300\nflowing_water \\\n#endif\n#if MC_VERSION >= 11300\nkelp \\\n#endif\nwater\n");

        assertEquals(List.of("flowing_water", "water"), names(idMap, 1));
    }

    @Test
    void strayBackslashKeepsTheNextEntry() throws IOException {
        final IdMap idMap = parse("block.1 = stone \\\n# comment\nblock.2 = dirt\n");

        assertEquals(List.of("stone"), names(idMap, 1));
        assertEquals(List.of("dirt"), names(idMap, 2));
    }
}
