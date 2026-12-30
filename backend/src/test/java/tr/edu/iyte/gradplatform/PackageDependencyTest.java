package tr.edu.iyte.gradplatform;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.spi.ToolProvider;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PackageDependencyTest {
    private static final String ROOT = GradPlatformApplication.class.getPackageName();
    private final Map<String, Set<String>> graph = new TreeMap<>();

    @BeforeAll
    void inspectCompiledApplication() throws Exception {
        var classes = Path.of(GradPlatformApplication.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        var output = new StringWriter();
        var errors = new StringWriter();
        var jdeps = ToolProvider.findFirst("jdeps").orElseThrow();
        int result = jdeps.run(new PrintWriter(output), new PrintWriter(errors),
                "-verbose:package", "-filter:none", "--ignore-missing-deps", classes.toString());
        assertThat(result).as(errors.toString()).isZero();
        for (String line : output.toString().lines().toList()) {
            var parts = line.strip().split("\\s+", 4);
            if (parts.length < 3 || !parts[1].equals("->") || !inPackage(parts[0], ROOT)) continue;
            if (!parts[0].equals(parts[2])) graph.computeIfAbsent(parts[0], key -> new TreeSet<>()).add(parts[2]);
        }
        assertThat(graph).containsKeys(ROOT + ".artifact", ROOT + ".plugin.contract", ROOT + ".plugin.raster");
    }

    @ParameterizedTest
    @ValueSource(strings = {"plugin.contract", "plugin.raster"})
    void contractsAndTiffHelpersCannotReachStorageOrJdbc(String name) {
        var forbidden = reachable(ROOT + "." + name).stream().filter(target ->
                inPackage(target, ROOT + ".artifact") || inPackage(target, "java.sql")
                || inPackage(target, "javax.sql") || inPackage(target, "org.springframework.jdbc")
                || inPackage(target, "org.postgresql")).toList();
        assertThat(forbidden).as("Storage dependencies of %s", name).isEmpty();
    }

    @Test
    void applicationPackagesHaveNoDependencyCycles() {
        assertThat(graph.keySet().stream().filter(name -> reachable(name).contains(name)).toList())
                .as("Packages in dependency cycles").isEmpty();
    }

    private Set<String> reachable(String root) {
        var seen = new TreeSet<String>();
        var queue = new ArrayDeque<>(graph.get(root));
        while (!queue.isEmpty()) {
            String next = queue.removeFirst();
            if (seen.add(next)) queue.addAll(graph.getOrDefault(next, Set.of()));
        }
        return seen;
    }

    private static boolean inPackage(String name, String parent) {
        return name.equals(parent) || name.startsWith(parent + ".");
    }
}
