package tr.edu.iyte.gradplatform.workspace;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.json.JsonMapper;

import tr.edu.iyte.gradplatform.workflow.PipelineDefinition;
import tr.edu.iyte.gradplatform.workspace.ProjectService.*;

@Repository
class ProjectRepository {
    private static final String SUMMARY = """
            SELECT p.project_id, p.pipeline_id, p.display_name, p.project_version, p.created_at, p.updated_at,
                   p.creation_command->>'workflowMode' AS mode,
                   (SELECT j.job_id FROM project_run r JOIN execution_job j USING(job_id)
                    WHERE r.project_id = p.project_id AND j.state = 'SUCCEEDED'
                    ORDER BY r.created_at DESC, r.job_id DESC LIMIT 1) AS last_success,
                   (SELECT count(*) FROM project_run r JOIN execution_job j USING(job_id)
                    WHERE r.project_id = p.project_id AND j.state IN ('RUNNING','QUEUED')) AS active
            FROM workspace_project p
            """;
    private final JdbcTemplate jdbc;
    private final JsonMapper json;

    private final AnalysisFileRemoval analysisFiles;

    ProjectRepository(JdbcTemplate jdbc, JsonMapper json, AnalysisFileRemoval analysisFiles) {
        this.analysisFiles = analysisFiles;
        this.jdbc = jdbc;
        this.json = json;
    }

    private Summary summary(ResultSet rs, int row) throws SQLException {
        return new Summary(rs.getObject("project_id", UUID.class), rs.getString("pipeline_id"),
                rs.getString("display_name"), rs.getLong("project_version"), rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant(), rs.getObject("last_success", UUID.class), rs.getLong("active"), rs.getString("mode"));
    }

    Page<Card> list(String q, Page.Cursor cursor, int limit) {
        var rows = jdbc.query("WITH page AS (" + SUMMARY + """
                WHERE strpos(lower(p.display_name), lower(?)) > 0
                  AND (p.updated_at,p.project_id) < (coalesce(?::timestamptz,'infinity'),?::uuid)
                ORDER BY p.updated_at DESC, p.project_id DESC LIMIT ?
                )
                SELECT page.*, d.document, sources.first_name, sources.first_id, sources.total
                FROM page JOIN workspace_draft d USING (project_id)
                CROSS JOIN LATERAL (
                    SELECT (array_agg(l.display_name ORDER BY (i.stage_id = 'ingest-before') DESC,i.stage_id,i.port_name))[1] AS first_name,
                           (array_agg(l.item_id ORDER BY (i.stage_id = 'ingest-before') DESC,i.stage_id,i.port_name))[1] AS first_id, count(DISTINCT i.artifact_id) AS total
                    FROM draft_input i LEFT JOIN library_item l ON l.upload_id = i.artifact_id
                    WHERE i.project_id = page.project_id
                ) sources
                ORDER BY page.updated_at DESC, page.project_id DESC
                """, (rs, row) -> Card.from(summary(rs, row), rs.getString("first_name"), rs.getInt("total"), rs.getObject("first_id", UUID.class),
                        json.readValue(rs.getString("document"), PipelineDefinition.class)),
                q, cursor.timestamp(), cursor.id(), limit + 1);
        return Page.of(rows, limit, card -> card.project().updatedAt(), card -> card.project().projectId());
    }

    void delete(UUID id) {
        // Draft edits and run preparation lock the draft before updating the project.
        jdbc.queryForList("SELECT project_id FROM workspace_draft WHERE project_id=? FOR UPDATE", UUID.class, id);
        var pipelines = jdbc.queryForList("SELECT pipeline_id FROM workspace_project WHERE project_id=? FOR UPDATE", String.class, id);
        if (pipelines.isEmpty()) return;
        String pipeline = pipelines.getFirst();
        if (Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT FROM project_run JOIN execution_job USING (job_id)
                               WHERE project_id=? AND state IN ('QUEUED','RUNNING'))
                """, Boolean.class, id))) {
            throw new WorkspaceException("PROJECT_CONFLICT", "Wait for this project's active runs to finish before deleting it.");
        }
        analysisFiles.retire(id);
        var jobs = jdbc.queryForList("DELETE FROM project_run WHERE project_id=? RETURNING job_id", UUID.class, id);
        if (!jobs.isEmpty()) {
            Object jobIds = jobs.toArray(UUID[]::new);
            jdbc.update("DELETE FROM execution_failure WHERE job_id=ANY(?::uuid[])", jobIds);
            jdbc.update("DELETE FROM job_result WHERE job_id=ANY(?::uuid[])", jobIds);
            jdbc.update("DELETE FROM stage_output WHERE job_id=ANY(?::uuid[])", jobIds);
            jdbc.update("DELETE FROM stage_execution WHERE job_id=ANY(?::uuid[])", jobIds);
            jdbc.update("""
                    WITH removed AS (DELETE FROM execution_job WHERE job_id=ANY(?::uuid[]) RETURNING snapshot_id)
                    DELETE FROM execution_snapshot WHERE snapshot_id IN (SELECT snapshot_id FROM removed)
                    """, jobIds);
        }
        jdbc.update("DELETE FROM workspace_event WHERE project_id=?", id);
        jdbc.update("DELETE FROM draft_input WHERE project_id=?", id);
        jdbc.update("DELETE FROM workspace_draft WHERE project_id=?", id);
        jdbc.update("""
                DELETE FROM pipeline_revision p WHERE pipeline_id=? AND NOT EXISTS (
                    SELECT FROM execution_snapshot s WHERE s.pipeline_id=p.pipeline_id AND s.revision=p.revision)
                """, pipeline);
        jdbc.update("DELETE FROM workspace_project WHERE project_id=?", id);
        analysisFiles.collect(id);
    }

    Summary get(UUID id) {
        return jdbc.query(SUMMARY + " WHERE p.project_id = ?", this::summary, id)
                .stream().findFirst().orElseThrow(WorkspaceException::missing);
    }

    Optional<UUID> replay(Create command) {
        return jdbc.query("""
                SELECT project_id, creation_command = ?::jsonb AS matches
                FROM workspace_project WHERE client_request_id = ?
                """, (rs, row) -> {
            if (!rs.getBoolean("matches")) {
                throw new WorkspaceException("REQUEST_REUSED", "Start a new request for a different project.");
            }
            return rs.getObject("project_id", UUID.class);
        }, json.writeValueAsString(command), command.clientRequestId()).stream().findFirst();
    }

    // Use the same library-item / artifact lock order as UploadRemoval.
    // A project can have multiple dated readers for a single inspected item.
    void lockSources(List<LibraryService.Item> sources) {
        var items = sources.stream().map(LibraryService.Item::itemId).toArray(UUID[]::new);
        var locked = jdbc.query("""
                SELECT l.item_id, l.upload_id FROM library_item l JOIN artifact a ON a.artifact_id=l.upload_id
                WHERE l.item_id=ANY(?::uuid[]) AND l.inspection_state='READY'
                    AND a.logical_type IN ('UPLOADED_GEOTIFF','UPLOADED_PRODUCT')
                ORDER BY l.item_id FOR SHARE OF l,a
                """, (rs, row) -> Map.entry(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class)), (Object) items);
        for (var source : sources) {
            if (!locked.contains(Map.entry(source.itemId(), source.uploadId()))) {
                throw new WorkspaceException("INVALID_INPUT", "A selected upload is no longer available. Choose a ready input.");
            }
        }
    }

    boolean insert(UUID id, Create command, PipelineDefinition document, java.util.Map<String, UUID> uploads, String preference) {
        int inserted = jdbc.update("""
                INSERT INTO workspace_project(project_id,pipeline_id,display_name,client_request_id,creation_command)
                VALUES (?, ?, ?, ?, ?::jsonb) ON CONFLICT(client_request_id) DO NOTHING
                """, id, document.id(), command.displayName(), command.clientRequestId(), json.writeValueAsString(command));
        if (inserted == 0) return false;
        jdbc.update("INSERT INTO workspace_draft(project_id,schema_version,document,provider_preference) VALUES (?,1,?::json,?)",
                id, json.writeValueAsString(document), preference);
        for (var input : document.inputs()) {
            jdbc.update("INSERT INTO draft_input VALUES (?, ?, ?, ?)", id,
                    input.target().stageId(), input.target().portName(), uploads.get(input.name()));
        }
        event(id, "CREATED", "Project created");
        return true;
    }

    Draft draft(UUID id) {
        return jdbc.query("""
                SELECT d.*, (SELECT artifact_id FROM draft_input i WHERE d.project_id = i.project_id
                  AND stage_id IN ('ingest','ingest-before') AND port_name = 'upload'
                  ORDER BY (stage_id = 'ingest-before') DESC LIMIT 1) AS artifact_id FROM workspace_draft d
                WHERE d.project_id = ?
                """, (rs, row) -> new Draft(rs.getLong("draft_version"), rs.getInt("schema_version"),
                rs.getObject("base_revision", Long.class), json.readValue(rs.getString("document"), PipelineDefinition.class),
                rs.getObject("artifact_id", UUID.class)), id).stream().findFirst().orElseThrow(WorkspaceException::missing);
    }

    void rename(UUID id, String name, long version) {
        if (jdbc.update("""
                UPDATE workspace_project SET display_name = ?, project_version = project_version + 1,
                    updated_at = clock_timestamp() WHERE project_id = ? AND project_version = ?
                """, name, id, version) == 0) {
            get(id);
            throw new WorkspaceException("PROJECT_CONFLICT", "Project changed. Reload before renaming.");
        }
        event(id, "RENAMED", "Project renamed");
    }

    private void event(UUID id, String kind, String summary) {
        jdbc.update("INSERT INTO workspace_event(event_id,project_id,kind,summary) VALUES (?,?,?,?)",
                UUID.randomUUID(), id, kind, summary);
    }
}
