package tr.edu.iyte.gradplatform.workflow;

import java.util.Optional;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.json.JsonMapper;
import tr.edu.iyte.gradplatform.plugin.contract.CalculationPolicy;

@Repository
class PipelineRevisionRepository {
    private final JdbcTemplate jdbc;
    private final JsonMapper json;

    PipelineRevisionRepository(JdbcTemplate jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    boolean projectOwns(String id) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT FROM workspace_project WHERE pipeline_id = ?)", Boolean.class, id));
    }

    long latestRevision(String id) {
        return jdbc.queryForObject("""
                SELECT COALESCE(MAX(revision), 0) FROM pipeline_revision WHERE pipeline_id = ?
                """, Long.class, id);
    }

    // Writers that observed the same base compete for exactly the same key.
    // The losing insert never updates the winning definition.
    boolean insert(PipelineDefinition definition) {
        return jdbc.update("""
                INSERT INTO pipeline_revision (pipeline_id, revision, definition)
                VALUES (?, ?, ?::json)
                ON CONFLICT (pipeline_id, revision) DO NOTHING
                """, definition.id(), definition.revision(), json.writeValueAsString(definition)) == 1;
    }

    Optional<PipelineRevisionService.Revision> find(String id, long revision) {
        return jdbc.query("""
                SELECT definition, calculation_policy FROM pipeline_revision WHERE pipeline_id = ? AND revision = ?
                """, (rs, row) -> new PipelineRevisionService.Revision(
                        json.readValue(rs.getString("definition"), PipelineDefinition.class),
                        CalculationPolicy.valueOf(rs.getString("calculation_policy"))),
                id, revision).stream().findFirst();
    }
}
