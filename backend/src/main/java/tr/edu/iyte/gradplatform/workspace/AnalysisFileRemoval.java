package tr.edu.iyte.gradplatform.workspace;

import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
class AnalysisFileRemoval {
    private final JdbcTemplate jdbc;

    AnalysisFileRemoval(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    // Capture ownership and dependencies before the job history is removed.
    void retire(UUID project) {
        jdbc.execute("LOCK TABLE retired_analysis IN SHARE ROW EXCLUSIVE MODE");
        jdbc.update("""
                INSERT INTO retired_analysis (artifact_id)
                SELECT DISTINCT o.artifact_id FROM project_run r JOIN stage_output o USING(job_id)
                JOIN artifact a USING(artifact_id)
                WHERE r.project_id=? AND a.logical_type NOT IN ('UPLOADED_PRODUCT','UPLOADED_GEOTIFF')
                ON CONFLICT DO NOTHING
                """, project);
        jdbc.update("""
                WITH runs AS (
                    SELECT job_id, binding FROM project_run JOIN execution_job USING(job_id)
                    JOIN execution_snapshot USING(snapshot_id) WHERE project_id=?
                ), inputs AS (
                    SELECT r.job_id, edge #>> '{target,stageId}' AS stage, o.artifact_id AS source
                    FROM runs r CROSS JOIN LATERAL json_array_elements(r.binding #> '{definition,edges}') edge
                    JOIN stage_output o ON o.job_id=r.job_id AND o.stage_id=edge #>> '{source,stageId}'
                        AND o.port_name=edge #>> '{source,portName}'
                    UNION ALL
                    SELECT r.job_id, input #>> '{target,stageId}', (ref #>> '{artifactId,value}')::uuid
                    FROM runs r CROSS JOIN LATERAL json_array_elements(r.binding #> '{definition,inputs}') input
                    CROSS JOIN LATERAL json_each(r.binding->'inputs') entry(name,ref)
                    WHERE entry.name=input->>'name' AND ref->>'type' NOT IN ('UPLOADED_GEOTIFF','UPLOADED_PRODUCT')
                )
                INSERT INTO analysis_dependency
                SELECT DISTINCT o.artifact_id, i.source FROM inputs i JOIN stage_output o
                    ON o.job_id=i.job_id AND o.stage_id=i.stage
                WHERE o.artifact_id<>i.source
                ON CONFLICT DO NOTHING
                """, project);
    }

    void collect(UUID project) {
        // Serialize with FK pins taken by new snapshots, drafts, and profile publications.
        jdbc.queryForList("""
                SELECT a.artifact_id FROM artifact a JOIN retired_analysis USING(artifact_id)
                ORDER BY a.artifact_id FOR UPDATE OF a
                """, UUID.class);
        jdbc.update("""
                INSERT INTO retired_analysis (artifact_id, interactive)
                SELECT a.artifact_id, true FROM retired_analysis r JOIN analysis_dependency d ON d.source=r.artifact_id
                JOIN artifact a ON a.artifact_id=d.consumer
                WHERE a.logical_type='SPECTRAL_PROFILE' AND a.metadata->>'preparedRasterId'=r.artifact_id::text
                ON CONFLICT DO NOTHING
                """);
        jdbc.execute("CREATE TEMP TABLE discard_analysis (id uuid PRIMARY KEY) ON COMMIT DROP");
        jdbc.update("""
                WITH RECURSIVE roots(id) AS (
                    SELECT artifact_id FROM stage_output
                    UNION ALL SELECT artifact_id FROM draft_input
                    UNION ALL SELECT artifact_id FROM snapshot_analysis_input
                    UNION ALL SELECT d.source FROM analysis_dependency d
                        WHERE NOT EXISTS (SELECT FROM retired_analysis r WHERE r.artifact_id=d.consumer)
                ), needed(id) AS (
                    SELECT r.artifact_id FROM retired_analysis r JOIN roots ON roots.id=r.artifact_id
                    UNION
                    SELECT d.source FROM needed n JOIN analysis_dependency d ON d.consumer=n.id
                )
                INSERT INTO discard_analysis
                SELECT r.artifact_id FROM retired_analysis r
                WHERE NOT EXISTS (SELECT FROM needed n WHERE n.id=r.artifact_id)
                AND NOT (r.interactive AND EXISTS (
                    SELECT FROM artifact profile JOIN needed n ON n.id::text=profile.metadata->>'preparedRasterId'
                    WHERE profile.artifact_id=r.artifact_id AND profile.logical_type='SPECTRAL_PROFILE'))
                """);
        jdbc.update("""
                INSERT INTO pending_artifact_unlink (item_id,artifact_id,storage_key)
                SELECT ?, a.artifact_id,a.storage_key FROM artifact a
                WHERE a.artifact_id IN (SELECT id FROM discard_analysis) OR a.preview_of IN (SELECT id FROM discard_analysis)
                """, project);
        jdbc.update("DELETE FROM artifact WHERE preview_of IN (SELECT id FROM discard_analysis)");
        jdbc.update("DELETE FROM artifact WHERE artifact_id IN (SELECT id FROM discard_analysis)");
    }
}
