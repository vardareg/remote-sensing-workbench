package tr.edu.iyte.gradplatform.execution;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public record JobDetails(UUID jobId, String pipelineId, long revision, UUID snapshotId, Provider provider,
                         String state, int progress, Instant submittedAt, Instant startedAt, Instant finishedAt,
                         Instant updatedAt, List<Stage> stages, Map<String, Output> results, ExecutionFailure failure) {
    public record Provider(String pluginId, String pluginVersion, String capability,
                           ProcessingEngineResolver.Selection selection) {}

    public record Output(UUID artifactId, String type) {}

    public record Stage(String stageId, int planPosition, String pluginId, String pluginVersion,
                        String state, int progress, Instant startedAt, Instant finishedAt, Instant updatedAt,
                        Map<String, Output> outputs, ExecutionFailure failure, String skipReason, String causalStageId) {}
}
