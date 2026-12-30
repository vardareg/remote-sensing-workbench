package tr.edu.iyte.gradplatform.workspace;

import java.sql.Timestamp;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import tr.edu.iyte.gradplatform.workspace.ActivityService.*;

@Repository
class ActivityRepository {
    private final JdbcTemplate jdbc;
    private final JsonMapper json;

    ActivityRepository(JdbcTemplate jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    List<Entry> list(UUID project, String filter, Cursor cursor, int limit) {
        // Submission time stays fixed while state changes. Never expose the full execution binding.
        return jdbc.query("""
                WITH history AS (
                    SELECT j.submitted_at AS occurred, 'runs' AS kind, j.job_id::text AS key,
                           s.revision, s.binding #>> '{definition,name}' AS summary, j.state,
                           s.binding #>> '{engine,provider,value}' AS provider, r.input_names,
                           f.stage_id, f.message, r.replayed_from
                    FROM project_run r JOIN execution_job j USING(job_id)
                    JOIN execution_snapshot s USING(snapshot_id)
                    LEFT JOIN execution_failure f USING(job_id)
                    WHERE r.project_id=?
                    UNION ALL
                    SELECT v.created_at, 'versions', v.revision::text, v.revision, v.definition ->> 'name',
                           NULL, NULL, NULL, NULL, NULL, NULL
                    FROM pipeline_revision v JOIN workspace_project p USING(pipeline_id)
                    WHERE p.project_id=?
                    UNION ALL
                    SELECT created_at, 'changes', event_id::text, NULL, summary,
                           NULL, NULL, NULL, NULL, NULL, NULL
                    FROM workspace_event WHERE project_id=?
                )
                SELECT * FROM history WHERE (?='all' OR kind=?)
                  AND (occurred,kind,CASE WHEN kind='versions' THEN lpad(key, 20, '0') ELSE key END)
                      < (coalesce(?::timestamptz, 'infinity'),?,CASE WHEN ?='versions' THEN lpad(?, 20, '0') ELSE ? END)
                ORDER BY occurred DESC,kind DESC,
                         CASE WHEN kind='versions' THEN lpad(key, 20, '0') ELSE key END DESC LIMIT ?
                """, (rs, row) -> new Entry(rs.getString("kind"), rs.getString("key"),
                rs.getTimestamp("occurred").toInstant(), rs.getString("summary"),
                rs.getObject("revision", Long.class), rs.getString("state"), rs.getString("provider"),
                rs.getString("input_names") == null ? null :
                        json.readValue(rs.getString("input_names"), new TypeReference<>() {}),
                rs.getString("stage_id"), rs.getString("message"), rs.getObject("replayed_from", UUID.class)),
                project, project, project, filter, filter, cursor.time() == null ? null : Timestamp.from(cursor.time()),
                cursor.kind(), cursor.kind(), cursor.key(), cursor.key(), limit + 1);
    }
}
