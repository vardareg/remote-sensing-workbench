package tr.edu.iyte.gradplatform.artifact;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import javax.imageio.plugins.tiff.TIFFDirectory;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import tr.edu.iyte.gradplatform.artifact.ArtifactRepository.Entry;

import tr.edu.iyte.gradplatform.model.ArtifactId;
import tr.edu.iyte.gradplatform.model.DataReference;
import tr.edu.iyte.gradplatform.model.DataType;
import tr.edu.iyte.gradplatform.model.RasterMetadata;

import static javax.imageio.plugins.tiff.GeoTIFFTagSet.*;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
@Transactional
class CatalogueIntegrationTest {

    @Autowired
    private ArtifactRepository repository;

    @Autowired
    private JdbcTemplate jdbc;

    @Test
    void roundTripsFixtureAndKeepsPreviewOutsideWorkflowTypes(@TempDir Path directory) throws Exception {
        Path source = GeoTiffFixture.copyTo(directory);
        var raster = readFixtureMetadata(source);
        var ref = new DataReference(ArtifactId.generate(), DataType.SOURCE_RASTER, "image/tiff",
                Files.size(source), "SHA-256", GeoTiffFixture.digest(source), Map.of("sampleType", "uint16"));
        repository.insert(new Entry(ref, "internal-source", raster));

        Entry stored = repository.find(ref.artifactId()).orElseThrow();
        assertEquals(ref, stored.reference());
        assertEquals("internal-source", stored.storageKey());
        var result = stored.raster();
        assertEquals(4326, result.srid());
        assertEquals(4, result.width());
        assertEquals(3, result.height());
        assertEquals(List.of("green", "red", "NIR"), result.bandNames());
        assertEquals(65535.0, result.noData());
        assertEquals(26.60, result.west(), 1e-12);
        assertEquals(38.29, result.south(), 1e-12);
        assertEquals(26.64, result.east(), 1e-12);
        assertEquals(38.35, result.north(), 1e-12);

        var preview = insertPreview(ref.artifactId());
        assertTrue(repository.find(preview).isEmpty());
        assertEquals(ref.artifactId().value(), jdbc.queryForObject(
                "SELECT preview_of FROM artifact WHERE artifact_id = ?", UUID.class, preview.value()));
    }

    private RasterMetadata readFixtureMetadata(Path source) throws IOException {
        var image = GeoTiffFixture.read(source);
        var tags = TIFFDirectory.createFromMetadata(image.getMetadata());
        var keys = tags.getTIFFField(TAG_GEO_KEY_DIRECTORY).getAsInts();
        assertEquals(2, GeoTiffFixture.inlineKey(keys, 1024));
        assertEquals(1, GeoTiffFixture.inlineKey(keys, 1025));
        int epsg = GeoTiffFixture.inlineKey(keys, 2048);
        assertNull(tags.getTIFFField(TAG_MODEL_TRANSFORMATION));
        var origin = tags.getTIFFField(TAG_MODEL_TIE_POINT).getAsDoubles();
        var scale = tags.getTIFFField(TAG_MODEL_PIXEL_SCALE).getAsDoubles();
        var pixels = image.getRenderedImage();
        var bands = Pattern.compile("role=\"description\">([^<]+)</Item>")
                .matcher(tags.getTIFFField(42112).getAsString(0)).results().map(m -> m.group(1)).toList();
        assertEquals(pixels.getSampleModel().getNumBands(), bands.size());
        return RasterMetadata.northUp(epsg, pixels.getWidth(), pixels.getHeight(), bands,
                Double.valueOf(tags.getTIFFField(42113).getAsString(0)), origin[3], origin[4], scale[0], scale[1]);
    }

    @Test
    void rejectsProjectedSourceBeforeComputingBounds() {
        assertThrows(IllegalArgumentException.class, () ->
                RasterMetadata.northUp(3857, 4, 3, List.of("red"), null, 26.60, 38.35, 0.01, 0.02));
    }

    @Test
    void uploadHasNoRasterMetadataAndCannotOwnAPreview() {
        var ref = new DataReference(ArtifactId.generate(), DataType.UPLOADED_GEOTIFF, "image/tiff",
                730, "SHA-256", "ab".repeat(32), Map.of());
        var entry = new Entry(ref, "internal-upload", null);
        repository.insert(entry);
        assertEquals(entry, repository.find(ref.artifactId()).orElseThrow());
        assertThrows(DataIntegrityViolationException.class, () -> insertPreview(ref.artifactId()));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "SRID=4326;POLYGON((0 0,1 1,0 1,1 0,0 0))",
            "SRID=4326;POLYGON EMPTY",
            "SRID=4326;POLYGON((179 0,181 0,181 1,179 0))",
            "SRID=3857;POLYGON((0 0,1 0,1 1,0 0))"
    })
    void rejectsInvalidOrUnsupportedFootprints(String ewkt) {
        assertThrows(DataIntegrityViolationException.class, () -> jdbc.update("""
                INSERT INTO artifact (artifact_id, logical_type, media_type, size_bytes, digest_algorithm,
                    digest, storage_key, width, height, band_names, footprint)
                VALUES (?, 'SOURCE_RASTER', 'image/tiff', 730, 'SHA-256', ?, 'invalid', 4, 3, ARRAY['red'],
                    ST_GeomFromEWKT(?))
                """, ArtifactId.generate().value(), "ab".repeat(32), ewkt));
    }

    private ArtifactId insertPreview(ArtifactId parent) {
        ArtifactId id = ArtifactId.generate();
        jdbc.update("""
                INSERT INTO artifact (artifact_id, media_type, size_bytes, digest_algorithm, digest, storage_key, preview_of)
                VALUES (?, 'image/png', 42, 'SHA-256', ?, 'internal-preview', ?)
                """, id.value(), "cd".repeat(32), parent.value());
        return id;
    }
}
