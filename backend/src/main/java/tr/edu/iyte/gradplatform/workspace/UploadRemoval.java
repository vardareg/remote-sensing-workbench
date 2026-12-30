package tr.edu.iyte.gradplatform.workspace;

import java.io.UncheckedIOException;
import java.util.UUID;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tr.edu.iyte.gradplatform.artifact.ArtifactFileCleanup;

@Service
public class UploadRemoval {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final ArtifactFileCleanup files;

    UploadRemoval(JdbcTemplate jdbc, TransactionTemplate transactions, ArtifactFileCleanup files) {
        this.jdbc = jdbc;
        this.transactions = transactions;
        this.files = files;
    }

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void delete(UUID item) {
        try {
            transactions.executeWithoutResult(status -> removeCatalogue(item));
        } catch (DataIntegrityViolationException conflict) {
            throw new WorkspaceException("UPLOAD_IN_USE", "A stored reference requires this upload.");
        }
        try {
            files.finish(item);
        } catch (UncheckedIOException failed) {
            throw new WorkspaceException("STORAGE_UNAVAILABLE",
                    "File cleanup is pending. Check disk permissions and retry deletion or restart the server.");
        }
    }

    private void removeCatalogue(UUID item) {
        var uploads = jdbc.query("""
                SELECT a.artifact_id, l.inspection_state FROM library_item l JOIN artifact a ON a.artifact_id=l.upload_id
                WHERE l.item_id=? AND a.logical_type IN ('UPLOADED_GEOTIFF','UPLOADED_PRODUCT') FOR UPDATE OF l,a
                """, (rs, row) -> {
            if ("PENDING".equals(rs.getString(2))) {
                throw new WorkspaceException("INSPECTION_BUSY", "Wait for package inspection to finish.");
            }
            return rs.getObject(1, UUID.class);
        }, item);
        if (uploads.isEmpty()) return; // Repeated DELETE also retries any outstanding unlinks.
        var upload = uploads.getFirst();
        var blockers = jdbc.queryForList("""
                SELECT 'project ' || p.display_name FROM workspace_project p
                WHERE p.creation_command->>'itemId'=? OR p.creation_command->'inputs' @> jsonb_build_array(jsonb_build_object('itemId', ?::text))
                   OR EXISTS (SELECT FROM draft_input d WHERE d.project_id=p.project_id AND d.artifact_id=?)
                UNION ALL
                SELECT 'run ' || j.job_id FROM snapshot_upload s JOIN execution_job j USING (snapshot_id)
                WHERE s.upload_id=?
                LIMIT 1
                """, String.class, item.toString(), item.toString(), upload, upload);
        if (!blockers.isEmpty()) throw new WorkspaceException("UPLOAD_IN_USE", "This upload is used by " + blockers.getFirst() + ".");
        jdbc.update("""
                INSERT INTO pending_artifact_unlink (item_id, artifact_id, storage_key)
                SELECT ?, artifact_id, storage_key FROM artifact WHERE artifact_id=? OR product_preview_of=?
                """, item, upload, upload);
        jdbc.update("DELETE FROM library_item WHERE item_id=?", item);
        jdbc.update("DELETE FROM artifact WHERE product_preview_of=?", upload);
        jdbc.update("DELETE FROM artifact WHERE artifact_id=?", upload);
    }
}
