package tr.edu.iyte.gradplatform.plugin.contract;

import java.util.Objects;
import java.util.UUID;
import java.util.function.IntConsumer;

public final class ExecutionContext {
    private final UUID jobId;
    private final ArtifactAccess artifacts;
    private final IntConsumer progress;
    private int lastReported;

    ExecutionContext(UUID jobId, ArtifactAccess artifacts, IntConsumer progress) {
        this.jobId = jobId;
        this.artifacts = Objects.requireNonNull(artifacts, "artifacts");
        this.progress = Objects.requireNonNull(progress, "progress");
    }

    /** Job identity is assigned at admission, never supplied by workflow parameters. */
    public UUID requireJobId() {
        if (jobId == null) throw new IllegalStateException("This operation requires a job.");
        return jobId;
    }

    public ArtifactAccess artifacts() {
        return artifacts;
    }

    public synchronized void reportProgress(int percent) {
        if (percent < 1 || percent > 99 || percent < lastReported) {
            throw new IllegalArgumentException("Plugin progress must be nondecreasing and within 1–99");
        }
        if (percent > lastReported) {
            progress.accept(percent);
            lastReported = percent;
        }
    }
}
