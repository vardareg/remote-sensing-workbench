package tr.edu.iyte.gradplatform.artifact;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;

class RasterWorkspaceTest {
    private final Path root = Files.createTempDirectory(Path.of("target").toAbsolutePath(), "p1-");
    private final LocalArtifactStore store = new LocalArtifactStore(root);

    RasterWorkspaceTest() throws IOException {}

    @AfterEach
    void cleanup() throws IOException {
        try (var files = Files.walk(root)) {
            for (Path file : files.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.delete(file);
            }
        }
    }

    @Test
    void cleanupSkipsActiveWorkUnmarkedFoldersLinksAndPublishedPayloads() throws IOException {
        Path saved = Files.writeString(Files.createDirectory(root.resolve("objects")).resolve("saved"), "complete");
        try (var work = store.rasterWorkspace(1)) {
            var step = work.directory();
            assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(step))).isEqualTo("rwx------");
            Path partial = Files.writeString(step.resolve("incomplete"), "part");
            Path other = Files.createDirectory(step.resolveSibling("step-" + UUID.randomUUID()));
            Files.writeString(other.resolve(".iyte-gdal-owner"), "unknown");
            Files.createSymbolicLink(step.resolveSibling("step-" + UUID.randomUUID()), root.resolve("objects"));
            Files.createSymbolicLink(step.resolve("link"), saved);
            store.recoverRasterWork();
            assertThat(partial).exists();
            assertThat(other).exists();
        }
        assertThat(saved).hasContent("complete");
    }

    @Test
    void restartReclaimsUnlockedWorkWithReusedPidAndPreservesLegacyOrUnprovenOwners() throws IOException {
        Path parent = Files.createDirectory(root.resolve(".gdal"), PosixFilePermissions.asFileAttribute(
                PosixFilePermissions.fromString("rwx------")));
        long pid = ProcessHandle.current().pid();
        Path abandoned = Files.createDirectory(parent.resolve("step-" + UUID.randomUUID()));
        Files.writeString(abandoned.resolve(".iyte-gdal-owner"), abandoned.getFileName() + "\n" + pid + "\n" + UUID.randomUUID());
        Files.createFile(abandoned.resolve(".iyte-gdal-lock"));
        Files.writeString(abandoned.resolve("partial"), "incomplete");
        Path legacy = Files.createDirectory(parent.resolve("step-" + UUID.randomUUID()));
        Files.writeString(legacy.resolve(".iyte-gdal-owner"), legacy.getFileName() + "\n" + pid);
        Path unknown = Files.createDirectory(parent.resolve("step-" + UUID.randomUUID()));
        Files.writeString(unknown.resolve(".iyte-gdal-owner"), unknown.getFileName() + "\n" + pid + "\n" + UUID.randomUUID());
        Files.createSymbolicLink(unknown.resolve(".iyte-gdal-lock"), legacy.resolve(".iyte-gdal-owner"));
        RasterWorkspace.recover(root);
        assertThat(abandoned).doesNotExist();
        assertThat(legacy).isDirectory();
        assertThat(unknown).isDirectory();
    }

    @Test
    void workerInterruptionStillCleansUpAndPreservesTheFlag() throws IOException {
        var work = store.rasterWorkspace(1);
        Files.writeString(work.directory().resolve("partial"), "unfinished");
        Thread.currentThread().interrupt();
        try {
            work.close();
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
        assertThat(root.resolve(".gdal")).isEmptyDirectory();
    }

    @Test
    void refusesReplacementStepEvenWhenItsMarkerWasCopied() throws IOException {
        var work = store.rasterWorkspace(1);
        Path step = work.directory();
        Path original = Files.move(step, step.resolveSibling("original"));
        Files.createDirectory(step);
        Files.copy(original.resolve(".iyte-gdal-owner"), step.resolve(".iyte-gdal-owner"));
        Path other = Files.writeString(step.resolve("other"), "preserve");
        assertThatIOException().isThrownBy(work::close).withMessage("Raster workspace ownership changed");
        assertThat(other).hasContent("preserve");
    }

    @Test
    void overlappingStepsCannotBothSpendTheSameFreeSpace() throws IOException {
        long budget = Files.getFileStore(root).getUsableSpace() * 3 / 4;
        try (var upload = store.rasterWorkspace(budget)) {
            assertThatIOException().isThrownBy(() -> store.rasterWorkspace(budget))
                    .withMessageStartingWith("Insufficient disk space");
            assertThatIOException().isThrownBy(() -> store.rasterWorkspace(Long.MAX_VALUE));
        }
        try (var window = store.rasterWorkspace(budget)) {
            assertThat(window.directory()).isDirectory();
        }
        assertThat(root.resolve(".gdal")).isEmptyDirectory();
    }

    @Test
    void insufficientSpaceFailsBeforeAllocatingAnOperation() {
        assertThatIOException().isThrownBy(() -> store.rasterWorkspace(Long.MAX_VALUE))
                .withMessageStartingWith("Insufficient disk space: need 9223372036854775807 bytes, available ");
        assertThat(root.resolve(".gdal")).isEmptyDirectory();
        assertThat(root.resolve("objects")).doesNotExist();
    }

    @Test
    void rejectsRedirectedScratchOrMemoryStorage(@TempDir Path temporary) throws IOException {
        Files.createSymbolicLink(root.resolve(".gdal"), temporary);
        assertThatIOException().isThrownBy(() -> store.rasterWorkspace(0));
        assertThat(temporary).isEmptyDirectory();
        if (Files.getFileStore(temporary).type().equals("tmpfs")) {
            assertThatIOException().isThrownBy(() -> new LocalArtifactStore(temporary).rasterWorkspace(0))
                    .withMessageContaining("disk-backed");
        }
    }

    @Test
    @EnabledIf("supervisorInstalled")
    void killedJvmLeavesNoHelperAndOnlyOwnedScratchIsReclaimedOnRestart() throws Exception {
        Path saved = Files.writeString(Files.createDirectory(root.resolve("objects")).resolve("saved"), "complete");
        var helper = Files.writeString(root.resolve("gdal_translate"),
                "#!/bin/sh\necho $$ > helper.pid\necho partial > output.tif\nexec /usr/bin/sleep 60\n");
        Files.setPosixFilePermissions(helper, PosixFilePermissions.fromString("rwx------"));
        var jvm = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin/java").toString(),
                "-cp", System.getProperty("java.class.path"), CrashWorker.class.getName(), root.toString())
                .inheritIO().start();
        Path step;
        long pid;
        try {
            await().atMost(Duration.ofSeconds(10)).until(() -> Files.exists(root.resolve("step")));
            step = root.resolve(".gdal").resolve(Files.readString(root.resolve("step")));
            await().until(() -> Files.exists(step.resolve("output.tif")));
            pid = Long.parseLong(Files.readString(step.resolve("helper.pid")).strip());
            assertThat(ProcessHandle.of(pid)).isPresent();
            store.recoverRasterWork();
            assertThat(step.resolve("output.tif")).exists();
        } finally {
            jvm.destroyForcibly();
            assertThat(jvm.waitFor(5, TimeUnit.SECONDS)).isTrue();
        }
        await().atMost(Duration.ofSeconds(4)).until(() -> ProcessHandle.of(pid).isEmpty());
        assertThat(jvm.exitValue()).isEqualTo(137);
        assertThat(step).isDirectory();
        new LocalArtifactStore(root).recoverRasterWork();
        assertThat(step).doesNotExist();
        assertThat(root.resolve(".gdal")).isEmptyDirectory();
        assertThat(root.resolve("objects")).isDirectoryContaining("glob:**/saved");
        assertThat(saved).hasContent("complete");
    }

    static boolean supervisorInstalled() {
        return Files.isExecutable(Path.of("/usr/bin/setpriv"));
    }

    public static class CrashWorker {
        public static void main(String[] args) throws Exception {
            Path root = Path.of(args[0]);
            try (var work = new LocalArtifactStore(root).rasterWorkspace(1024)) {
                Files.writeString(root.resolve("step"), work.directory().getFileName().toString());
                new GdalCli(root, Duration.ofSeconds(30)).translate(work.directory());
            }
        }
    }
}
