package tr.edu.iyte.gradplatform.workspace;

import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import tr.edu.iyte.gradplatform.workflow.PipelineDefinition;
import tr.edu.iyte.gradplatform.workspace.DraftService.*;

@Repository
class DraftRepository {
    private final JdbcTemplate jdbc;
    private final JsonMapper json;

    DraftRepository(JdbcTemplate jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    Draft read(UUID id, boolean lock) {
        // After waiting for a writer, start a fresh statement snapshot for the input rows.
        if (lock) jdbc.queryForList("SELECT project_id FROM workspace_draft WHERE project_id=? FOR UPDATE", UUID.class, id);
        // A single statement keeps the document and its bindings at the same version.
        return jdbc.query("""
                SELECT d.*, p.pipeline_id, coalesce((
                    SELECT json_agg(json_build_object('stageId', stage_id, 'portName', port_name,
                        'artifactId', artifact_id) ORDER BY stage_id, port_name)
                    FROM draft_input WHERE project_id = d.project_id), '[]') AS inputs
                FROM workspace_draft d JOIN workspace_project p USING(project_id)
                WHERE d.project_id = ?
                """, (rs, row) -> new Draft(id, rs.getString("pipeline_id"),
                rs.getLong("draft_version"), rs.getInt("schema_version"), rs.getObject("base_revision", Long.class),
                json.readValue(rs.getString("document"), PipelineDefinition.class),
                json.readValue(rs.getString("layout"), new TypeReference<>() {}),
                json.readValue(rs.getString("inputs"), new TypeReference<>() {}),
                rs.getString("provider_preference"), rs.getTimestamp("updated_at").toInstant(),
                json.readValue(rs.getString("output_labels"), new TypeReference<>() {})), id)
                .stream().findFirst().orElseThrow(WorkspaceException::missing);
    }

    void save(UUID id, Edit edit, PipelineDefinition graph, Map<String, String> labels) {
        jdbc.update("""
                UPDATE workspace_draft SET document=?::json, layout=?::jsonb, provider_preference=?,
                    output_labels=?::jsonb, draft_version=draft_version+1, updated_at=clock_timestamp() WHERE project_id=?
                """, json.writeValueAsString(graph), json.writeValueAsString(edit.layout()), edit.providerPreference(),
                json.writeValueAsString(labels), id);
        jdbc.update("DELETE FROM draft_input WHERE project_id=?", id);
        for (var input : edit.inputBindings()) {
            int count = jdbc.update("""
                    INSERT INTO draft_input(project_id,stage_id,port_name,artifact_id)
                    SELECT ?,?,?,artifact_id FROM artifact WHERE artifact_id=? AND (logical_type <> 'UPLOADED_PRODUCT'
                        OR EXISTS (SELECT 1 FROM library_item WHERE upload_id=artifact.artifact_id
                            AND product_request_id IS NOT NULL AND inspection_state='READY'))
                    """, id, input.stageId(), input.portName(), input.artifactId());
            if (count != 1) throw new WorkspaceException("INVALID_INPUT", "Choose an existing input.");
        }
        jdbc.update("UPDATE workspace_project SET updated_at=clock_timestamp() WHERE project_id=?", id);
    }

    void event(UUID id, String kind, String summary) {
        jdbc.update("""
                INSERT INTO workspace_event(event_id,project_id,created_at,kind,summary)
                VALUES (?,?,clock_timestamp(),?,?)
                """, UUID.randomUUID(), id, kind, summary);
    }

    void advance(UUID id, PipelineDefinition graph) {
        jdbc.update("UPDATE workspace_draft SET base_revision=?, document=?::json WHERE project_id=?",
                graph.revision(), json.writeValueAsString(graph), id);
    }
}
