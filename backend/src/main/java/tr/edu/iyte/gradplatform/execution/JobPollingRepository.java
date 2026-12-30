package tr.edu.iyte.gradplatform.execution;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import tr.edu.iyte.gradplatform.execution.JobDetails.*;

@Repository
public class JobPollingRepository {
    private final JdbcTemplate jdbc;
    private final ExecutionStateRepository executions;

    JobPollingRepository(JdbcTemplate jdbc, ExecutionStateRepository executions) {
        this.jdbc = jdbc;
        this.executions = executions;
    }

    // Keep all queries on the same committed view even if the worker finishes mid-poll.
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Optional<JobDetails> find(UUID jobId) {
        return executions.snapshot(jobId).map(snapshot -> details(jobId, snapshot));
    }

    private JobDetails details(UUID jobId, ExecutionState.Snapshot snapshot) {
        var binding = snapshot.binding();
        var provider = binding.engine().map(engine -> new Provider(engine.provider().value(),
                engine.version().value(), engine.capability().value(), engine.selection())).orElse(null);
        var failure = executions.failure(jobId).orElse(null);
        var outputs = new HashMap<String, Map<String, Output>>();
        var results = new HashMap<String, Output>();
        jdbc.query("""
                SELECT o.stage_id, o.port_name, o.artifact_id, a.logical_type, r.result_name
                FROM stage_output o JOIN artifact a USING (artifact_id)
                LEFT JOIN job_result r USING (job_id, stage_id, port_name)
                WHERE o.job_id = ?
                """, rs -> {
            var output = new Output(rs.getObject("artifact_id", UUID.class), rs.getString("logical_type"));
            outputs.computeIfAbsent(rs.getString("stage_id"), key -> new HashMap<>())
                    .put(rs.getString("port_name"), output);
            var result = rs.getString("result_name");
            if (result != null) {
                results.put(result, output);
            }
        }, jobId);

        var stages = jdbc.query("""
                SELECT stage_id, plan_position, state, progress, started_at, finished_at, updated_at,
                       skip_reason, causal_stage_id
                FROM stage_execution WHERE job_id = ? ORDER BY plan_position
                """, (rs, row) -> {
            var id = rs.getString("stage_id");
            var plugin = binding.stages().get(id);
            return new Stage(id, rs.getInt("plan_position"), plugin.plugin().value(), plugin.version().value(),
                    rs.getString("state"), rs.getInt("progress"), instant(rs, "started_at"), instant(rs, "finished_at"),
                    instant(rs, "updated_at"), Map.copyOf(outputs.getOrDefault(id, Map.of())),
                    failure != null && id.equals(failure.stageId()) ? failure : null,
                    rs.getString("skip_reason"), rs.getString("causal_stage_id"));
        }, jobId);
        long total = stages.stream().mapToLong(Stage::progress).sum();
        return jdbc.queryForObject("""
                SELECT state, submitted_at, started_at, finished_at, updated_at FROM execution_job WHERE job_id = ?
                """, (rs, row) -> {
            var state = rs.getString("state");
            boolean succeeded = state.equals("SUCCEEDED");
            int progress = succeeded ? 100 : Math.min(99, (int) (total / stages.size()));
            return new JobDetails(jobId, binding.definition().id(), binding.definition().revision(), snapshot.id(),
                    provider, state, progress, instant(rs, "submitted_at"), instant(rs, "started_at"),
                    instant(rs, "finished_at"), instant(rs, "updated_at"), List.copyOf(stages),
                    succeeded ? Map.copyOf(results) : Map.of(), failure);
        }, jobId);
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        var timestamp = rs.getTimestamp(column);
        return timestamp == null ? null : timestamp.toInstant();
    }
}
