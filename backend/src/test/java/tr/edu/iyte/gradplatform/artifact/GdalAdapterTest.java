package tr.edu.iyte.gradplatform.artifact;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;
import tr.edu.iyte.gradplatform.model.ArtifactId;
import tr.edu.iyte.gradplatform.model.RasterMetadata;
import tr.edu.iyte.gradplatform.plugin.raster.WindowTiff;

import static org.assertj.core.api.Assertions.*;

class GdalAdapterTest {
    private static final RasterGrid GRID = new RasterGrid(32635, 1000, 2000, 10, 2, 2);
    private final Path root = Files.createTempDirectory(Path.of("target").toAbsolutePath(), "gdal-");
    private final LocalArtifactStore store = new LocalArtifactStore(root);
    private final byte[] bytes = {1, 0, 2, 0};
    private final String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA3-256").digest(bytes));
    private final Jp2Selection selection = new Jp2Selection(List.of(
            member("B04", sha), member("B08", sha), member("SCL", sha)));

    GdalAdapterTest() throws Exception {}

    @Test
    @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named = "workbench.gdal", matches = "true")
    void alignsValidNeighboursButNeverFillsTheNearestCloud() throws IOException {
        var cli = new GdalCli(Path.of(System.getenv().getOrDefault("IYTE_GDAL_BIN", "/usr/bin")), Duration.ofSeconds(30));
        cli.requireWarp();
        var adapter = new GdalAdapter(store, cli, JsonMapper.builder().build());
        var bands = List.of("red", "NIR");
        var input = new RasterMetadata(4, 2, bands, -1e10, 32635, 400000, 4200000, 400040, 4200020);
        var target = new RasterMetadata(3, 2, bands, -1e10, 32635, 400002, 4200000, 400032, 4200020);
        var bytes = new java.io.ByteArrayOutputStream();
        adapter.align(input, target, new CellSelection(null, null), output -> {
            output.write(WindowTiff.header(input));
            var row = WindowTiff.row(input);
            for (double v : new double[]{1, 2, 3, -1e10, -1e10, 6, 7, 8}) row.putDouble(v);
            output.write(row.array());
            output.write(row.array());
        }, bytes);
        var stream = new java.io.ByteArrayInputStream(bytes.toByteArray());
        WindowTiff.checkHeader(stream, target);
        for (int y = 0; y < 2; y++) {
            var row = WindowTiff.row(target);
            WindowTiff.read(stream, row);
            for (double v : new double[]{1.4, 2, 3, -1e10, -1e10, 6.4}) {
                assertThat(row.getDouble()).isCloseTo(v, within(1e-9));
            }
        }
    }

    @AfterEach
    void cleanup() throws IOException {
        try (var files = Files.walk(root)) {
            for (Path file : files.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.delete(file);
            }
        }
    }

    @Test
    void verifiesThePinnedFileAndEachSelectedMember() throws Exception {
        var archive = archive();
        var invalid = new BoundRaster(() -> new ArtifactRepository.Payload(archive.id(), archive.storageKey(),
                archive.sizeBytes(), archive.digestAlgorithm(), "00".repeat(32)));
        try (var work = store.rasterWorkspace(1)) {
            assertThatIOException().isThrownBy(() -> store.verifiedZip(work, invalid))
                    .withMessageContaining("DIGEST_MISMATCH");
        }
        try (var work = store.rasterWorkspace(1);
             var zip = store.verifiedZip(work, new BoundRaster(() -> archive))) {
            var wrong = new Jp2Selection(List.of(member("B04", "ff".repeat(32)),
                    member("B08", sha), member("SCL", sha)));
            assertThatIOException().isThrownBy(() -> wrong.materialize(zip, work.directory()))
                    .withMessage("JP2 digest mismatch");
        }
        assertThat(root.resolve(".gdal")).isEmptyDirectory();
        assertThat(root.resolve("objects").resolve(archive.storageKey())).isRegularFile();
    }

    @Test
    void rejectsEscapingNamesWrongRolesMissingAndMixedGranules() {
        var band = member("B04", sha);
        for (String name : List.of("../" + band.entry(), "/vsicurl/remote", "file:/a.jp2",
                member("B08", sha).entry(), band.entry().replace(".jp2", ".vrt"))) {
            assertThatIllegalArgumentException().isThrownBy(() ->
                    new Jp2Selection.Member("B04", name, 4, sha, GRID));
        }
        var other = new Jp2Selection.Member("B04", band.entry().replace("A.SAFE", "B.SAFE"), 4, sha, GRID);
        assertThatIllegalArgumentException().isThrownBy(() -> new Jp2Selection(List.of(band)));
        assertThatIllegalArgumentException().isThrownBy(() ->
                new Jp2Selection(List.of(other, member("B08", sha), member("SCL", sha))));
    }

    @ParameterizedTest
    @ValueSource(strings = {"timeout", "disk", "grid", "truncated", "sidecar"})
    @EnabledIf("supervisorInstalled")
    void failedOperationNeverPublishesOrTouchesExistingObjects(String fault) throws Exception {
        var archive = archive();
        var existing = Files.writeString(root.resolve("objects").resolve("published"), "kept");
        String info = """
                echo '{"driverShortName":"JP2OpenJPEG","files":["B04.jp2"],"size":[2,2],"geoTransform":[1000,10,0,2000,0,-10],
                "stac":{"proj:epsg":32635},"bands":[{"type":"UInt16"}]}'
                """;
        tool("gdalinfo", switch (fault) {
            case "grid" -> info.replace("32635", "32634");
            case "sidecar" -> info.replace("B04.jp2", "B04.jp2\",\"B04.jp2.aux.xml");
            default -> info;
        });
        tool("gdal_translate", "echo incomplete > grid.tif\n" + switch (fault) {
            case "timeout" -> "exec /usr/bin/sleep 60";
            case "disk" -> "echo 'No space left on device' >&2; exit 28";
            default -> "echo bad > B04.hdr";
        });
        var cli = new GdalCli(root, Duration.ofMillis(600));
        var adapter = new GdalAdapter(store, cli, JsonMapper.builder().build());
        var error = catchThrowable(() -> adapter.prepare(new BoundRaster(() -> archive), selection, GRID,
                (x, y, w, h, planes) -> fail("Visited incomplete raster")));
        assertThat(error).isInstanceOf(IOException.class).hasMessage(switch (fault) {
            case "timeout" -> "gdal_translate timed out";
            case "disk" -> "gdal_translate exited 28 (disk full)";
            case "grid" -> "Unexpected raster driver, dimensions or CRS";
            case "sidecar" -> "Expected a standalone raster without sidecars";
            default -> "Unexpected ENVI layout";
        });
        assertThat(existing).hasContent("kept");
        assertThat(root.resolve(".gdal")).isEmptyDirectory();
        try (var files = Files.list(root.resolve("objects"))) {
            assertThat(files.count()).isEqualTo(2);
        }
    }

    @Test
    @EnabledIf("supervisorInstalled")
    void contradictoryProductGridIsUnsupportedAndHelperFailureIsRetryable() throws Exception {
        tool("gdalinfo", """
                echo '{"driverShortName":"JP2OpenJPEG","files":["member.jp2"],"size":[2,2],
                "geoTransform":[1000,10,0,2000,0,-10],"stac":{"proj:epsg":32634},"bands":[{"type":"UInt16"}]}'
                """);
        tool("gdal_translate", "exit 1");
        var adapter = new GdalAdapter(store, new GdalCli(root, Duration.ofSeconds(2)), JsonMapper.builder().build());
        var image = new SentinelProduct.Image("B04", GRID, false);
        assertThatThrownBy(() -> adapter.checkMember(root, image))
                .isInstanceOf(UnsupportedProduct.class).hasMessage("INVALID_GRID");
        tool("gdalinfo", "exit 7");
        assertThatThrownBy(() -> adapter.checkMember(root, image))
                .isInstanceOf(IOException.class).hasMessage("gdalinfo exited 7");
    }

    static boolean supervisorInstalled() {
        return Files.isExecutable(Path.of("/usr/bin/setpriv"));
    }

    private void tool(String name, String body) throws IOException {
        var file = Files.writeString(root.resolve(name), """
                #!/bin/sh
                case "$1" in
                --version) echo 'GDAL 3.13.3'; exit 0 ;;
                --formats) printf '%s -raster- (rw)\\n' JP2OpenJPEG SENTINEL2 ENVI GTiff PNG; exit 0 ;;
                esac
                """ + body + "\n");
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rwx------"));
    }

    private Jp2Selection.Member member(String role, String digest) {
        var grid = role.equals("SCL") ? new RasterGrid(32635, 1000, 2000, 20, 1, 1) : GRID;
        String path = "A.SAFE/GRANULE/L2A/IMG_DATA/R%dm/T_%s_%dm.jp2"
                .formatted(grid.spacing(), role, grid.spacing());
        return new Jp2Selection.Member(role, path, bytes.length, digest, grid);
    }

    private ArtifactRepository.Payload archive() throws IOException {
        var id = ArtifactId.generate();
        try (var staged = store.stage(out -> {
            try (var zip = new ZipOutputStream(out)) {
                var crc = new CRC32();
                crc.update(bytes);
                for (var member : selection.members()) {
                    var entry = new ZipEntry(member.entry());
                    entry.setMethod(ZipEntry.STORED);
                    entry.setSize(bytes.length);
                    entry.setCrc(crc.getValue());
                    zip.putNextEntry(entry);
                    zip.write(bytes);
                    zip.closeEntry();
                }
            }
        })) {
            return new ArtifactRepository.Payload(id, staged.finish(id), staged.sizeBytes(),
                    PayloadDigest.ALGORITHM, staged.sha256());
        }
    }
}
