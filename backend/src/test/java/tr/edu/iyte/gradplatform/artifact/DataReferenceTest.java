package tr.edu.iyte.gradplatform.artifact;

import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

import tr.edu.iyte.gradplatform.model.ArtifactId;
import tr.edu.iyte.gradplatform.model.DataReference;
import tr.edu.iyte.gradplatform.model.DataType;

import static org.junit.jupiter.api.Assertions.*;

class DataReferenceTest {

    private final ArtifactId id = ArtifactId.generate();

    @Test
    void snapshotsGeographicMetadataAndPreventsMutationThroughAccessor() {
        var metadata = new HashMap<>(Map.of("crs", "EPSG:4326"));
        var reference = new DataReference(id, DataType.SOURCE_RASTER, "image/tiff",
                42L, "SHA-256", "ab".repeat(32), metadata);

        metadata.clear();

        assertEquals(Map.of("crs", "EPSG:4326"), reference.metadata());
        assertThrows(UnsupportedOperationException.class, () -> reference.metadata().put("crs", "EPSG:3857"));
        assertEquals(new DataReference(new ArtifactId(id.value()), DataType.SOURCE_RASTER, "image/tiff",
                42L, "SHA-256", "ab".repeat(32), Map.of("crs", "EPSG:4326")), reference);
    }

    @Test
    void rejectsMissingIdentityTypeOrMetadata() {
        assertThrows(NullPointerException.class, () -> new ArtifactId(null));
        assertThrows(NullPointerException.class, () -> new DataReference(null, DataType.RESULT_BUNDLE,
                "application/json", 1, "SHA-256", "ab".repeat(32), Map.of()));
        assertThrows(NullPointerException.class, () -> new DataReference(id, null,
                "application/json", 1, "SHA-256", "ab".repeat(32), Map.of()));
        assertThrows(NullPointerException.class, () -> new DataReference(id, DataType.RESULT_BUNDLE,
                "application/json", 1, "SHA-256", "ab".repeat(32), null));
    }

    @Test
    void rejectsNegativeSizeOrIncompleteRepresentation() {
        assertThrows(IllegalArgumentException.class, () -> new DataReference(id, DataType.SOURCE_RASTER,
                "image/tiff", -1, "SHA-256", "ab".repeat(32), Map.of()));
        assertThrows(IllegalArgumentException.class, () -> new DataReference(id, DataType.SOURCE_RASTER,
                " ", 1, "SHA-256", "ab".repeat(32), Map.of()));
        assertThrows(IllegalArgumentException.class, () -> new DataReference(id, DataType.SOURCE_RASTER,
                "image/tiff", 1, "", "ab".repeat(32), Map.of()));
        assertThrows(IllegalArgumentException.class, () -> new DataReference(id, DataType.SOURCE_RASTER,
                "image/tiff", 1, "SHA-256", null, Map.of()));
    }
}
