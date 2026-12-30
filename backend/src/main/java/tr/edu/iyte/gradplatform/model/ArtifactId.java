package tr.edu.iyte.gradplatform.model;

import java.util.Objects;
import java.util.UUID;

public record ArtifactId(UUID value) {
    public ArtifactId {
        Objects.requireNonNull(value, "value");
    }

    public static ArtifactId generate() {
        return new ArtifactId(UUID.randomUUID());
    }
}
