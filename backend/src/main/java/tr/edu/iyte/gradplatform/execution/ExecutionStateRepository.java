package tr.edu.iyte.gradplatform.execution;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.json.JsonMapper;

import tr.edu.iyte.gradplatform.model.ArtifactId;
import tr.edu.iyte.gradplatform.model.DataReference;
import tr.edu.iyte.gradplatform.execution.SubmissionBinder.Binding;
import tr.edu.iyte.gradplatform.execution.SubmissionBinder.BoundStage;
import tr.edu.iyte.gradplatform.workflow.PipelineResult;
import tr.edu.iyte.gradplatform.workflow.PortReference;

import static tr.edu.iyte.gradplatform.execution.ExecutionInvariant.require;

@Repository
class ExecutionStateRepository {
    private final JdbcTemplate jdbc;
    private final JsonMapper json;

    ExecutionStateRepository(JdbcTemplate jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    void requireProjectForSubmission(UUID projectId) {
        if (jdbc.queryForList("SELECT project_id FROM workspace_project WHERE project_id=? FOR KEY SHARE",
                UUID.class, projectId).isEmpty()) {
            throw new SubmissionRejected("PROJECT_REMOVED", "project", "The project has been deleted.");
        }
    }

    void insertSnapshot(UUID snapshotId, Binding binding) {
        var definition = binding.definition();
        jdbc.update("""
                INSERT INTO execution_snapshot (snapshot_id, pipeline_id, revision, binding)
                VALUES (?, ?, ?, ?::json)
                """, snapshotId, definition.id(), definition.revision(), json.writeValueAsString(binding));
    }

    void insertJob(UUID jobId, UUID snapshotId, List<String> order) {
        jdbc.update("INSERT INTO execution_job (job_id, snapshot_id) VALUES (?, ?)", jobId, snapshotId);
        jdbc.update("""
                INSERT INTO stage_execution (job_id, stage_id, plan_position)
                SELECT ?, stage_id, position - 1
                FROM unnest(?::text[]) WITH ORDINALITY AS plan(stage_id, position)
                """, jobId, order.toArray(String[]::new));
    }

    void link(UUID job, ExecutionState.ProjectRun run, Binding binding) {
        var names = new java.util.HashMap<String, String>();
        binding.inputs().forEach((name, ref) -> names.put(name,
                ref.metadata().getOrDefault("originalFilename", name)));
        jdbc.update("""
                INSERT INTO project_run(job_id,project_id,request_id,draft_version,replayed_from,input_names,output_labels)
                VALUES (?,?,?,?,?,?::jsonb,?::jsonb)
                """, job, run.projectId(), run.requestId(), run.draftVersion(), run.replayOf(), json.writeValueAsString(names),
                json.writeValueAsString(run.labels()));
    }

    void reconcileInterruptedJobs() {
        var reason = FailureCode.PROCESS_INTERRUPTED;
        // All CTEs see the same pre-recovery stage states. Capture the active stage
        // even when its plugin is no longer installed, or leave it null between stages.
        jdbc.update("""
                WITH interrupted AS (
                    UPDATE execution_job SET state = 'FAILED', finished_at = now(), updated_at = now()
                    WHERE state IN ('QUEUED', 'RUNNING')
                    RETURNING job_id, snapshot_id
                ), causes AS (
                    SELECT j.job_id, j.snapshot_id, e.stage_id
                    FROM interrupted j LEFT JOIN stage_execution e
                        ON e.job_id = j.job_id AND e.state = 'RUNNING'
                ), closed_stages AS (
                    UPDATE stage_execution e SET
                        state = CASE WHEN e.state = 'RUNNING' THEN 'FAILED' ELSE 'SKIPPED' END,
                        skip_reason = CASE WHEN e.state = 'PENDING' THEN ? END,
                        causal_stage_id = CASE WHEN e.state = 'PENDING' THEN c.stage_id END,
                        finished_at = now(), updated_at = now()
                    FROM causes c
                    WHERE e.job_id = c.job_id AND e.state IN ('RUNNING', 'PENDING')
                )
                INSERT INTO execution_failure(job_id, stage_id, code, message, plugin_id, plugin_version)
                SELECT c.job_id, c.stage_id, ?, ?,
                       s.binding -> 'stages' -> c.stage_id -> 'plugin' ->> 'value',
                       s.binding -> 'stages' -> c.stage_id -> 'version' ->> 'value'
                FROM causes c JOIN execution_snapshot s USING (snapshot_id)
                """, reason.name(), reason.name(), reason.message);
    }

    Optional<Instant> claim(UUID jobId) {
        return jdbc.query("""
                UPDATE execution_job SET state = 'RUNNING', started_at = now(), updated_at = now()
                WHERE job_id = ? AND state = 'QUEUED'
                RETURNING started_at
                """, (rs, row) -> rs.getTimestamp(1).toInstant(), jobId).stream().findFirst();
    }

    record Unfinished(Instant startedAt, String stageId) {}

    Optional<Unfinished> lockUnfinished(UUID jobId) {
        return jdbc.query("""
                SELECT j.started_at, e.stage_id
                FROM execution_job j LEFT JOIN stage_execution e ON e.job_id=j.job_id AND e.state='RUNNING'
                WHERE j.job_id=? AND j.state IN ('QUEUED','RUNNING')
                FOR UPDATE OF j
                """, (rs, row) -> {
            var started = rs.getTimestamp(1);
            return new Unfinished(started == null ? null : started.toInstant(), rs.getString(2));
        }, jobId).stream().findFirst();
    }

    boolean failQueued(UUID jobId, FailureCode reason) {
        int changed = jdbc.update("""
                UPDATE execution_job SET state = 'FAILED', finished_at = now(), updated_at = now()
                WHERE job_id = ? AND state = 'QUEUED'
                """, jobId);
        if (changed == 0) {
            return false;
        }
        jdbc.update("""
                UPDATE stage_execution SET state = 'SKIPPED', skip_reason = ?, finished_at = now(), updated_at = now()
                WHERE job_id = ? AND state = 'PENDING'
                """, reason.name(), jobId);
        jdbc.update("""
                INSERT INTO execution_failure (job_id, code, message) VALUES (?, ?, ?)
                """, jobId, reason.name(), reason.message);
        return true;
    }

    List<String> plan(UUID jobId) {
        return jdbc.queryForList("""
                SELECT stage_id FROM stage_execution WHERE job_id = ? ORDER BY plan_position
                """, String.class, jobId);
    }

    boolean published(UUID jobId, PortReference source, DataReference expected) {
        return jdbc.queryForObject("""
                SELECT EXISTS (
                    SELECT 1 FROM stage_execution e JOIN stage_output o USING (job_id, stage_id)
                    WHERE job_id = ? AND stage_id = ? AND e.state = 'SUCCEEDED'
                        AND o.port_name = ? AND o.artifact_id = ?
                )
                """, Boolean.class, jobId, source.stageId(), source.portName(), expected.artifactId().value());
    }

    void startStage(UUID jobId, String stageId) {
        require(jdbc.update("""
                UPDATE execution_job SET updated_at = now() WHERE job_id = ? AND state = 'RUNNING'
                """, jobId) == 1, "Job is not running");
        require(jdbc.update("""
                UPDATE stage_execution SET state = 'RUNNING', started_at = now(), updated_at = now()
                WHERE job_id = ? AND stage_id = ? AND state = 'PENDING'
                AND NOT EXISTS (SELECT 1 FROM stage_execution WHERE job_id = ? AND state = 'RUNNING')
                """, jobId, stageId, jobId) == 1, "Stage cannot start");
    }

    void reportProgress(UUID jobId, String stageId, int percent) {
        int changed = jdbc.update("""
                UPDATE stage_execution SET progress = ?, updated_at = now()
                WHERE job_id = ? AND stage_id = ? AND state = 'RUNNING' AND progress < ?
                """, percent, jobId, stageId, percent);
        if (changed == 1) {
            require(jdbc.update("UPDATE execution_job SET updated_at = now() WHERE job_id = ? AND state = 'RUNNING'",
                    jobId) == 1, "Job is not running");
        }
    }

    void completeStage(UUID jobId, String stageId, Map<String, DataReference> outputs) {
        require(jdbc.update("""
                UPDATE stage_execution SET state = 'SUCCEEDED', progress = 100, finished_at = now(), updated_at = now()
                WHERE job_id = ? AND stage_id = ? AND state = 'RUNNING'
                """, jobId, stageId) == 1, "Stage is not running");
        outputs.forEach((port, ref) -> jdbc.update("""
                INSERT INTO stage_output(job_id, stage_id, port_name, artifact_id) VALUES (?, ?, ?, ?)
                """, jobId, stageId, port, ref.artifactId().value()));
        require(jdbc.update("UPDATE execution_job SET updated_at = now() WHERE job_id = ? AND state = 'RUNNING'",
                jobId) == 1, "Job is not running");
    }

    void completeJob(UUID jobId, Map<PipelineResult, ArtifactId> results) {
        for (var entry : results.entrySet()) {
            var result = entry.getKey();
            var source = result.source();
            require(jdbc.update("""
                    INSERT INTO job_result(job_id, result_name, stage_id, port_name)
                    SELECT o.job_id, ?, o.stage_id, o.port_name FROM stage_output o
                    JOIN stage_execution e USING (job_id, stage_id)
                    JOIN artifact a ON a.artifact_id = o.artifact_id
                    WHERE o.job_id = ? AND o.stage_id = ? AND o.port_name = ?
                        AND e.state = 'SUCCEEDED' AND o.artifact_id = ? AND a.logical_type = ?
                    """, result.name(), jobId, source.stageId(), source.portName(),
                    entry.getValue().value(), result.type().name()) == 1,
                    "Missing pipeline result");
        }
        require(jdbc.update("""
                UPDATE execution_job SET state = 'SUCCEEDED', finished_at = now(), updated_at = now()
                WHERE job_id = ? AND state = 'RUNNING'
                AND NOT EXISTS (SELECT 1 FROM stage_execution WHERE job_id = ? AND state <> 'SUCCEEDED')
                """, jobId, jobId) == 1, "Unfinished stages remain");
    }

    void failRunning(UUID jobId, String stageId, BoundStage bound, FailureCode reason) {
        if (jdbc.update("""
                UPDATE execution_job SET state = 'FAILED', finished_at = now(), updated_at = now()
                WHERE job_id = ? AND state = 'RUNNING'
                """, jobId) == 0) {
            return;
        }
        if (stageId != null) {
            require(jdbc.update("""
                    UPDATE stage_execution SET state = 'FAILED', finished_at = now(), updated_at = now()
                    WHERE job_id = ? AND stage_id = ? AND state = 'RUNNING'
                    """, jobId, stageId) == 1, "Failure must identify the running stage");
        }
        jdbc.update("""
                UPDATE stage_execution SET state = 'SKIPPED', finished_at = now(), updated_at = now(),
                    skip_reason = ?, causal_stage_id = ? WHERE job_id = ? AND state = 'PENDING'
                """, stageId == null ? reason.name() : "FAIL_FAST_AFTER_STAGE_FAILURE", stageId, jobId);
        jdbc.update("""
                INSERT INTO execution_failure(job_id, stage_id, code, message, plugin_id, plugin_version)
                VALUES (?, ?, ?, ?, ?, ?)
                """, jobId, stageId, reason.name(), reason.message, bound == null ? null : bound.plugin().value(),
                bound == null ? null : bound.version().value());
    }

    Optional<ExecutionFailure> failure(UUID jobId) {
        return jdbc.query("""
                SELECT code, message, occurred_at, stage_id, plugin_id, plugin_version, correlation_id
                FROM execution_failure WHERE job_id = ?
                """, (rs, row) -> new ExecutionFailure(rs.getString("code"), rs.getString("message"),
                rs.getTimestamp("occurred_at").toInstant(), rs.getString("stage_id"), rs.getString("plugin_id"),
                rs.getString("plugin_version"), rs.getString("correlation_id")), jobId).stream().findFirst();
    }

    Optional<ExecutionState.Snapshot> snapshot(UUID jobId) {
        return jdbc.query("""
                SELECT s.snapshot_id, s.created_at, s.binding
                FROM execution_job j JOIN execution_snapshot s USING (snapshot_id)
                WHERE j.job_id = ?
                """, (rs, row) -> new ExecutionState.Snapshot(rs.getObject("snapshot_id", UUID.class),
                rs.getTimestamp("created_at").toInstant(), json.readValue(rs.getString("binding"), Binding.class)),
                jobId).stream().findFirst();
    }
}
