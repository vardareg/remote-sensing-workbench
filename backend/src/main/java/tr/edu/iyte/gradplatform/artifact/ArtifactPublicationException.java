package tr.edu.iyte.gradplatform.artifact;

import java.io.IOException;

/** Publication failed before the plugin received a usable output reference. */
public final class ArtifactPublicationException extends IOException {
    ArtifactPublicationException(Exception cause) {
        super("Artifact publication failed", cause);
    }
}
