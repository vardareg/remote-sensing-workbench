package tr.edu.iyte.gradplatform.artifact;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.UUID;

import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import tr.edu.iyte.gradplatform.model.ArtifactId;

@Service
public class ArtifactFileCleanup {
    private final LocalArtifactStore store;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;

    ArtifactFileCleanup(LocalArtifactStore store, JdbcTemplate jdbc, TransactionTemplate transactions) {
        this.store = store;
        this.jdbc = jdbc;
        this.transactions = transactions;
    }

    public void finish(UUID item) {
        IOException failure = transactions.execute(status -> {
            var files = jdbc.query("SELECT artifact_id, storage_key FROM pending_artifact_unlink WHERE item_id=? ORDER BY artifact_id FOR UPDATE",
                    (rs, row) -> new FileKey(new ArtifactId(rs.getObject(1, UUID.class)), rs.getString(2)), item);
            IOException first = null;
            for (var file : files) {
                try {
                    store.unlink(file.id(), file.key());
                } catch (IOException failed) {
                    if (first == null) first = failed;
                    else first.addSuppressed(failed);
                    continue;
                }
                jdbc.update("DELETE FROM pending_artifact_unlink WHERE artifact_id=?", file.id().value());
            }
            return first;
        });
        // Commit successful unlinks before reporting any failures to the caller.
        if (failure != null) throw new UncheckedIOException(failure);
    }

    @EventListener(ApplicationReadyEvent.class)
    public void recover() {
        for (var item : jdbc.queryForList("SELECT DISTINCT item_id FROM pending_artifact_unlink", UUID.class)) {
            try {
                finish(item);
            } catch (UncheckedIOException failed) {
                LoggerFactory.getLogger(getClass()).warn("Pending file removal for deletion {}", item, failed);
            }
        }
    }

    private record FileKey(ArtifactId id, String key) {}
}
