package tr.edu.iyte.gradplatform.artifact;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;

@EnabledIf("supervisorInstalled")
class GdalCliTest {
    @TempDir Path directory;

    static boolean supervisorInstalled() {
        return Files.isExecutable(Path.of("/usr/bin/setpriv"));
    }

    @Test
    void recordsVersionAndExactDriversWithoutInheritingCredentials() throws IOException {
        tools("""
                test -z "$IYTE_DB_PASSWORD" && test "$GDAL_PAM_ENABLED" = NO &&
                  test "$PROJ_NETWORK" = OFF && test "$GDAL_NUM_THREADS" = 1 || exit 2
                case "$1" in
                  --version) echo 'GDAL 3.13.3 "Test"' ;;
                  --formats) printf '%s -raster- (rw)\\n' JP2OpenJPEG SENTINEL2 ENVI GTiff PNG ;;
                  *) exit 13 ;;
                esac
                """);
        var status = cli().status();
        assertThat(status.available()).isTrue();
        assertThat(status.version()).isEqualTo("3.13.3");
        assertThat(status.drivers()).containsExactly("JP2OpenJPEG", "SENTINEL2", "ENVI", "GTiff", "PNG");
    }

    @Test
    void refusesMissingToolsUnsupportedOrMixedVersionsAndLookalikeDrivers() throws IOException {
        assertThat(cli().status().reason()).isEqualTo("Missing local gdalinfo");
        tools("echo 'GDAL 3.9.1'");
        assertThat(cli().status().reason()).startsWith("Expected GDAL");
        tool("gdalinfo", "echo 'GDAL 3.13.2'");
        tool("gdal_translate", "echo 'GDAL 3.13.1'");
        assertThat(cli().status().reason()).isEqualTo("GDAL tool versions differ");
        tools("echo 'GDAL 3.13.2'; echo '  JP2OpenJPEG2 -raster-'");
        assertThat(cli().status().reason()).endsWith("JP2OpenJPEG");
    }

    @Test
    void rejectsReadOnlyOutputDriver() throws IOException {
        tools("""
                echo 'GDAL 3.13.3'
                printf '%s -raster- (rw)\\n' JP2OpenJPEG SENTINEL2 ENVI PNG
                echo 'GTiff -raster- (ro)'
                """);
        assertThat(cli().status().reason()).isEqualTo("Missing GDAL driver or required access for GTiff");
    }

    @Test
    void drainsLargeOutputButNeverDisclosesToolTextOrPaths() throws IOException {
        tools("/usr/bin/head -c 500000 /dev/zero; /usr/bin/head -c 200000 /dev/zero >&2");
        assertThatIOException().isThrownBy(() -> cli().info(directory)).withMessage("gdalinfo output limit exceeded");
        tools("echo private > partial; echo \"$PWD/private: No space left on device\" >&2; exit 7");
        assertThatIOException().isThrownBy(() -> cli().translate(directory))
                .withMessage("gdal_translate exited 7 (disk full)");
    }

    @Test
    void timeoutStopsTheOwnedHelper() throws IOException {
        tools("echo $$ > pid; exec /usr/bin/sleep 60");
        var cli = new GdalCli(directory, Duration.ofMillis(500));
        assertThatIOException().isThrownBy(() -> cli.translate(directory)).withMessage("gdal_translate timed out");
        assertExited();
    }

    @Test
    void interruptedFirstProbeDoesNotDisableGdalForTheNextCaller() throws Exception {
        tools("""
                echo 'GDAL 3.13.3'
                printf '%s -raster- (rw)\\n' JP2OpenJPEG SENTINEL2 ENVI GTiff PNG
                """);
        var cli = cli();
        var first = new FutureTask<>(() -> {
            Thread.currentThread().interrupt();
            var status = cli.status();
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
            return status;
        });
        Thread.ofPlatform().start(first);
        assertThat(first.get(5, TimeUnit.SECONDS).reason()).contains("interrupted");
        assertThat(cli.status().available()).isTrue();
    }

    @Test
    void distinguishesMissingWarpFromVersionMismatch() throws IOException {
        var cli = available();
        assertThatIllegalArgumentException().isThrownBy(cli::requireWarp).withMessageContaining("Missing local gdalwarp");
        tool("gdalwarp", "echo 'GDAL 3.13.2'");
        assertThatIllegalArgumentException().isThrownBy(cli::requireWarp).withMessageContaining("versions differ");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void alignmentProbeAndReadWaitForEachOther(boolean probeFirst) throws Exception {
        queue(available(), probeFirst, "echo 'GDAL 3.13.3'", "echo 'read raster'", "read raster");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named = "workbench.gdal", matches = "true")
    void serializesRealWarpVersionAndGeoTiffInspection(boolean probeFirst) throws Exception {
        var bin = Path.of(System.getenv().getOrDefault("IYTE_GDAL_BIN", "/usr/bin"));
        var cli = new GdalCli(directory, Duration.ofSeconds(15));
        tool("gdalinfo", exec(bin.resolve("gdalinfo")));
        tool("gdal_translate", exec(bin.resolve("gdal_translate")));
        assertThat(cli.status().available()).as(cli.status().reason()).isTrue();
        queue(cli, probeFirst, exec(bin.resolve("gdalwarp")), exec(bin.resolve("gdalinfo")), "GTiff");
    }

    private static String exec(Path file) {
        return "exec '" + file.toAbsolutePath().toString().replace("'", "'\\''") + "' \"$@\"";
    }

    private GdalCli available() throws IOException {
        tools("""
                echo 'GDAL 3.13.3'
                printf '%s -raster- (rw)\\n' JP2OpenJPEG SENTINEL2 ENVI GTiff PNG
                """);
        var cli = cli();
        assertThat(cli.status().available()).isTrue();
        return cli;
    }

    private void queue(GdalCli cli, boolean probeFirst, String warp, String read, String expected) throws Exception {
        // Hold the first child before exec so both process orders are reproducible.
        var gate = """
                echo $$ > "${0%/*}/pid"
                while [ ! -f "${0%/*}/release" ]; do /usr/bin/sleep .02; done
                """;
        tool("gdalwarp", (probeFirst ? gate : "") + warp);
        tool("gdalinfo", (probeFirst ? "" : gate) + read);
        var probe = new FutureTask<Void>(() -> { cli.requireWarp(); return null; });
        var inspection = new FutureTask<>(() -> cli.info(directory, "-json",
                Path.of("src/test/resources/fixtures/green-red-nir.tif").toAbsolutePath().toString()));
        var first = probeFirst ? probe : inspection;
        var second = probeFirst ? inspection : probe;
        Thread.ofPlatform().start(first);
        try {
            await().atMost(Duration.ofSeconds(3)).until(() -> Files.exists(directory.resolve("pid")));
            Thread.ofPlatform().start(second);
            assertThatThrownBy(() -> second.get(200, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
            // Reading cached status does not contend with native processes.
            assertThat(cli.status().available()).isTrue();
            assertThat(first.isDone()).isFalse();
        } finally {
            Files.createFile(directory.resolve("release"));
            first.get(5, TimeUnit.SECONDS);
        }
        probe.get(5, TimeUnit.SECONDS);
        assertThat(inspection.get(5, TimeUnit.SECONDS)).contains(expected);
        assertExited();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void stopAndWorkerInterruptionReapTheHelper(boolean closing) throws Exception {
        tools("echo $$ > pid; exec /usr/bin/sleep 60");
        var cli = cli();
        var task = new FutureTask<>(() -> {
            assertThatIOException().isThrownBy(() -> cli.info(directory)).withMessage("GDAL operation interrupted");
            return Thread.currentThread().isInterrupted();
        });
        var worker = Thread.ofPlatform().start(task);
        await().until(() -> Files.exists(directory.resolve("pid")));
        if (closing) {
            cli.stop();
        } else {
            worker.interrupt();
        }
        assertThat(task.get(4, java.util.concurrent.TimeUnit.SECONDS)).isEqualTo(!closing);
        assertExited();
        if (closing) {
            assertThatIOException().isThrownBy(() -> cli.info(directory)).withMessage("GDAL operation interrupted");
        }
    }

    private void assertExited() throws IOException {
        long pid = Long.parseLong(Files.readString(directory.resolve("pid")).strip());
        await().until(() -> ProcessHandle.of(pid).isEmpty());
    }

    private GdalCli cli() {
        return new GdalCli(directory, Duration.ofSeconds(5));
    }

    private void tools(String script) throws IOException {
        tool("gdalinfo", script);
        tool("gdal_translate", script);
    }

    private void tool(String name, String script) throws IOException {
        var file = Files.writeString(directory.resolve(name), "#!/bin/sh\n" + script + "\n");
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rwx------"));
    }
}
