package tr.edu.iyte.gradplatform.execution;

import java.time.Instant;

/** Persisted root cause shared by a job and its failing stage, if any. */
public record ExecutionFailure(String code, String message, Instant occurredAt, String stageId,
                               String pluginId, String pluginVersion, String correlationId) {}
