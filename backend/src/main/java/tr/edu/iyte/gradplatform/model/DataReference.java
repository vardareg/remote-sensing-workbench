package tr.edu.iyte.gradplatform.model;

import java.util.Map;
import java.util.Objects;

public record DataReference(
        ArtifactId artifactId,
        DataType type,
        String mediaType,
        long sizeBytes,
        String digestAlgorithm,
        String digest,
        Map<String, String> metadata
) {
    public DataReference {
        Objects.requireNonNull(artifactId, "artifactId");
        Objects.requireNonNull(type, "type");
        if (sizeBytes < 0) {
            throw new IllegalArgumentException("Artifact size cannot be negative");
        }
        requireText(mediaType, "mediaType");
        requireText(digestAlgorithm, "digestAlgorithm");
        requireText(digest, "digest");
        metadata = Map.copyOf(metadata);
    }

    /** Archive byte size alone does not bound the decoded grid. Include directly rebound intermediates. */
    public boolean requiresLargeInputPermit() {
        return sizeBytes > (1L << 20) || origin() == DataType.UPLOADED_PRODUCT;
    }

    /** Server-published intermediate rasters retain their upload family on direct API reuse. */
    public DataType origin() {
        return metadata.containsKey("origin") ? DataType.valueOf(metadata.get("origin")) : type;
    }

    private static void requireText(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " is required");
        }
    }
}
