package tr.edu.iyte.gradplatform.workspace;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import tr.edu.iyte.gradplatform.workspace.ProjectRunService.*;

@Repository
class ProjectRunRepository {
    private final JdbcTemplate jdbc;

    ProjectRunRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    Optional<Ticket> find(UUID project, UUID request, Command command) {
        return jdbc.query("""
                SELECT r.*, s.pipeline_id, s.revision FROM project_run r
                JOIN execution_job j USING(job_id) JOIN execution_snapshot s USING(snapshot_id)
                WHERE r.project_id=? AND r.request_id=?
                """, (rs, row) -> {
            var stored = new Command(request, rs.getObject("draft_version", Long.class),
                    rs.getObject("replayed_from", UUID.class));
            if (command != null && !stored.equals(command)) {
                throw new WorkspaceException("REQUEST_REUSED", "Use a new request key for a different run.");
            }
            return new Ticket(rs.getObject("job_id", UUID.class), rs.getString("pipeline_id"), rs.getLong("revision"));
        }, project, request).stream().findFirst();
    }

    java.util.Map<String, String> labels(UUID project, UUID job) {
        var labels = new java.util.HashMap<String, String>();
        jdbc.query("""
                SELECT e.key, e.value FROM project_run r CROSS JOIN LATERAL jsonb_each_text(r.output_labels) e
                WHERE r.project_id=? AND r.job_id=?
                """, rs -> { labels.put(rs.getString(1), rs.getString(2)); }, project, job);
        return labels;
    }

    void requireJob(UUID project, UUID job) {
        if (!jdbc.queryForObject("SELECT EXISTS(SELECT FROM project_run WHERE project_id=? AND job_id=?)",
                Boolean.class, project, job)) throw WorkspaceException.missing();
    }

    void requireSuccessfulOutput(UUID project, UUID job, UUID layer) {
        // Results lists stage outputs. A joined index retains its own ID even when
        // the only named job result is a bundle or a threshold report.
        if (!jdbc.queryForObject("""
                SELECT EXISTS (
                    SELECT FROM project_run r
                    JOIN execution_job j USING (job_id)
                    JOIN stage_execution s USING (job_id)
                    JOIN stage_output o USING (job_id, stage_id)
                    WHERE r.project_id=? AND r.job_id=? AND o.artifact_id=?
                      AND j.state='SUCCEEDED' AND s.state='SUCCEEDED'
                )
                """, Boolean.class, project, job, layer)) throw WorkspaceException.missing();
    }

    void requireProject(UUID project) {
        if (!jdbc.queryForObject("SELECT EXISTS(SELECT FROM workspace_project WHERE project_id=?)",
                Boolean.class, project)) throw WorkspaceException.missing();
    }

    List<UUID> current(UUID project) {
        requireProject(project);
        return jdbc.queryForList("""
                SELECT r.job_id FROM project_run r JOIN execution_job j USING(job_id)
                WHERE r.project_id=? AND (j.state IN ('QUEUED','RUNNING') OR r.job_id=(
                    SELECT job_id FROM project_run WHERE project_id=? ORDER BY created_at DESC,job_id DESC LIMIT 1)
                    OR r.job_id=(SELECT previous.job_id FROM project_run previous JOIN execution_job done USING(job_id)
                        WHERE previous.project_id=? AND done.state='SUCCEEDED'
                        ORDER BY previous.created_at DESC,previous.job_id DESC LIMIT 1))
                ORDER BY r.created_at DESC,r.job_id DESC
                """, UUID.class, project, project, project);
    }
}
