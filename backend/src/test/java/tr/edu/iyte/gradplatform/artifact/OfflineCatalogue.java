package tr.edu.iyte.gradplatform.artifact;

import java.util.Map;
import java.util.UUID;

import tr.edu.iyte.gradplatform.model.ArtifactId;
import tr.edu.iyte.gradplatform.model.DataReference;
import tr.edu.iyte.gradplatform.model.DataType;

/** In-memory resolution only. Do not include a file scan in graph construction timings. */
public final class OfflineCatalogue extends ArtifactService {
    public static final ArtifactId FILE = new ArtifactId(new UUID(0L, 10L));
    public static final ArtifactId PRODUCT = new ArtifactId(new UUID(0L, 20L));
    public static final DataReference TIFF = new DataReference(FILE, DataType.UPLOADED_GEOTIFF, "image/tiff",
            582, "SHA-256", "fixture", Map.of());
    public static final DataReference ARCHIVE = new DataReference(PRODUCT, DataType.UPLOADED_PRODUCT, "application/zip",
            1000, "SHA-256", "fixture", Map.of());

    public int resolutions;

    public OfflineCatalogue() {
        super(null, null);
    }

    @Override
    public DataReference resolve(ArtifactId id, DataType requiredType) {
        resolutions++;
        var ref = FILE.equals(id) ? TIFF : ARCHIVE;
        if (!ref.artifactId().equals(id) || ref.type() != requiredType) throw new AssertionError("Unexpected input");
        return ref;
    }
}
