package tr.edu.iyte.gradplatform.artifact;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.imageio.ImageIO;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import tr.edu.iyte.gradplatform.model.DataType;
import tr.edu.iyte.gradplatform.model.RasterMetadata;
import tr.edu.iyte.gradplatform.plugin.raster.WindowTiff;

import static org.assertj.core.api.Assertions.*;

@SpringBootTest
class LargeRasterIntegrationTest {
    private final Path root = Path.of("target", "native-" + UUID.randomUUID()).toAbsolutePath();
    private final LocalArtifactStore store = new LocalArtifactStore(root);
    private final String run = UUID.randomUUID().toString();
    private final RasterMetadata grid = new RasterMetadata(513, 513, List.of("NDVI"), -1e10,
            32635, 465320, 4239290, 470450, 4244420);
    @Autowired ArtifactRepository repository;
    @Autowired RasterCoordinates coordinates;
    @Autowired JdbcTemplate jdbc;

    @AfterEach
    void cleanCatalogue() {
        jdbc.update("DELETE FROM artifact WHERE preview_of IN "
                + "(SELECT artifact_id FROM artifact WHERE metadata ->> 'testRun' = ?)", run);
        jdbc.update("DELETE FROM artifact WHERE metadata ->> 'testRun' = ?", run);
    }

    @Test
    void twentyMetreCentresLandOnTheEastAndSouthSideOfInternalTenMetreEdges() {
        var coarse = new RasterMetadata(300, 300, List.of("NDMI"), -1e10,
                32635, 465320, 4238420, 471320, 4244420);
        var fine = new RasterMetadata(600, 600, List.of("NDVI"), -1e10,
                32635, 465320, 4238420, 471320, 4244420);
        for (int x : List.of(0, 1, 149, 150, 255, 299)) {
            for (int y : List.of(0, 1, 149, 150, 255, 299)) {
                var centre = coordinates.centre(coarse, x, y);
                var point = coordinates.project(fine, centre.longitude(), centre.latitude());
                assertThat((point.x() - fine.west()) / 10).isEqualTo(2 * x + 1);
                assertThat((fine.north() - point.y()) / 10).isEqualTo(2 * y + 1);
                var west = coordinates.project(fine, centre.longitude() - 1e-9, centre.latitude());
                assertThat(west.x()).isLessThan(point.x());
            }
        }
    }

    @Test
    void statsCountValidZeroAndEveryReadRechecksBytesOutsideTheViewport() throws Exception {
        var service = new ArtifactService(store, repository);
        var values = new RasterValueService(service, coordinates);
        var ref = service.publish(DataType.DERIVED_RASTER, "image/tiff", Map.of("testRun", run), grid, out -> {
            out.write(WindowTiff.header(grid));
            var line = WindowTiff.row(grid);
            for (int y = 0; y < 513; y++) {
                line.clear();
                for (int x = 0; x < 513; x++) line.putDouble(y == 0 ? -1e10 : x - 256);
                out.write(line.array());
            }
        });
        var id = ref.artifactId();
        var preview = ImageIO.read(new ByteArrayInputStream(service.preview(id)));
        assertThat(preview.getWidth()).isEqualTo(512);
        assertThat(preview.getHeight()).isEqualTo(512);
        var stats = values.statistics(id);
        assertThat(stats.missing()).isEqualTo(513);
        assertThat(stats.valid()).isEqualTo(513 * 512);
        assertThat(stats.mean()).isZero();
        assertThat(stats.histogram().stream().mapToLong(Long::longValue).sum()).isEqualTo(stats.valid());
        assertThatThrownBy(() -> values.values(id)).isInstanceOf(RasterValueService.GridTooLargeException.class);
        var area = new RasterWindow(256, 511, 1, 2);
        assertThat(values.valuesWithDigest(id, area).body().values()).containsExactly(0.0, 0.0);
        var centre = coordinates.centre(grid, 512, 512);
        var pixel = values.pixel(id, centre.longitude(), centre.latitude());
        assertThat(pixel).isEqualTo(new RasterValueService.Pixel("NDVI", 512, 512, 256.0));
        assertThatIllegalArgumentException().isThrownBy(() -> store.checkSpace(Long.MAX_VALUE));
        var constrained = new ArtifactService(store, repository, Long.MAX_VALUE / 2);
        assertThatIOException().isThrownBy(() -> constrained.publish(DataType.DERIVED_RASTER, "image/tiff",
                Map.of("testRun", run), grid, out -> fail("Writer started without disk headroom")))
                .withMessageContaining("Insufficient disk space");
        assertThat(values.statistics(id)).isEqualTo(stats);

        // Corrupt only the private test copy and keep its length unchanged.
        var file = root.resolve("objects").resolve(id.value().toString());
        try (var channel = Files.newByteChannel(file, java.nio.file.StandardOpenOption.WRITE)) {
            channel.position(8192);
            channel.write(java.nio.ByteBuffer.wrap(new byte[]{1}));
        }
        assertThatThrownBy(() -> values.statistics(id)).isInstanceOf(ArtifactAccessException.class);
        assertThatThrownBy(() -> values.valuesWithDigest(id, area)).isInstanceOf(ArtifactAccessException.class);
        assertThatThrownBy(() -> values.pixel(id, centre.longitude(), centre.latitude()))
                .isInstanceOf(ArtifactAccessException.class);
    }

    @Test
    void qualityUsesVerifiedSourceCellsEvenWhenTheDamageIsOutsideTheRequestedWindow() throws Exception {
        var service = new ArtifactService(store, repository);
        var source = new RasterMetadata(513, 513, Jp2Selection.ROLES, 0.0, grid.srid(),
                grid.west(), grid.south(), grid.east(), grid.north());
        var tags = new java.util.HashMap<>(Map.of("testRun", run, "B04.offset", "-1000", "B08.offset", "-1000",
                "polygon", "465320 4239290,470450 4239290,465320 4244420"));
        var filter = new SentinelQuality.Filter(source, tags);
        var ref = service.publish(DataType.SOURCE_RASTER, "image/tiff", tags, source, out -> {
            out.write(WindowTiff.header(source));
            var line = WindowTiff.row(source);
            for (int y = 0; y < source.height(); y++) {
                line.clear();
                for (int x = 0; x < source.width(); x++) {
                    line.putShort((short) 2000).putShort((short) 3000).putShort((short) 5);
                }
                filter.apply(line.flip(), y);
                out.write(line.array());
            }
            filter.save(tags);
        });
        var id = ref.artifactId();
        var summary = QualityMask.summaries(service.metadata(id).reference()).get("NDVI");
        assertThat(summary.selected()).isEqualTo(513 * 514 / 2);
        assertThat(summary.valid()).isEqualTo(summary.selected());
        assertThat(summary.legend().get(5).label()).contains("non-vegetated");
        assertThat(service.qualityPixel(id, "NDVI", 512, 512).code()).isEqualTo(5);
        assertThat(service.qualityPixel(id, "NDVI", 512, 511).code()).isEqualTo(12);
        assertThatIllegalArgumentException().isThrownBy(() -> service.qualityPixel(id, "NDWI", 512, 512));
        var window = new RasterWindow(512, 511, 1, 2);
        assertThat(service.qualityPreview(id, "NDVI", window)).isNotEmpty();
        var file = root.resolve("objects").resolve(id.value().toString());
        try (var channel = Files.newByteChannel(file, java.nio.file.StandardOpenOption.WRITE)) {
            channel.position(8192);
            channel.write(java.nio.ByteBuffer.wrap(new byte[]{1}));
        }
        assertThatThrownBy(() -> service.qualityPixel(id, "NDVI", 512, 512)).isInstanceOf(ArtifactAccessException.class);
        assertThatThrownBy(() -> service.qualityPreview(id, "NDVI", window)).isInstanceOf(ArtifactAccessException.class);
    }

    @Test
    void truncatedOrInterruptedPublicationLeavesNoCatalogueEntryOrScratch() throws Exception {
        var service = new ArtifactService(store, repository);
        for (boolean interrupted : List.of(false, true)) {
            assertThatIOException().isThrownBy(() -> service.publish(DataType.DERIVED_RASTER, "image/tiff",
                    Map.of("testRun", run), grid, out -> {
                        out.write(WindowTiff.header(grid));
                        if (interrupted) throw new IOException("Interrupted test writer");
                    }));
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM artifact WHERE metadata ->> 'testRun' = ?",
                Integer.class, run)).isZero();
        assertThat(root.resolve("objects")).doesNotExist();
        assertThat(root.resolve(".gdal")).isEmptyDirectory();
    }
}
