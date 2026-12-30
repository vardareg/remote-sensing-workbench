package tr.edu.iyte.gradplatform.artifact;

import java.io.IOException;

public final class ArtifactAccessException extends IOException {
    public enum Reason {
        NOT_FOUND, TYPE_MISMATCH, CONFLICTING_REFERENCE, MISSING_PAYLOAD,
        INVALID_STORAGE_KEY, SIZE_MISMATCH, DIGEST_MISMATCH, UNSUPPORTED_DIGEST, READ_FAILED
    }

    private final Reason reason;

    ArtifactAccessException(Reason reason) {
        super("Artifact access failed: " + reason);
        this.reason = reason;
    }

    public Reason reason() {
        return reason;
    }
}
