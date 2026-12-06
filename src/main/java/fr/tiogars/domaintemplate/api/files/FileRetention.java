package fr.tiogars.domaintemplate.api.files;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Retention of binary data: trashed files after 30 days, abandoned uploads after 24 hours, expired voice,
 * artifact and export files, expired transcriptions and expired privacy export archives.
 */
@Component
public class FileRetention {
    static final int BATCH = 200;

    private final JdbcClient jdbc;
    private final FileStore files;
    private final boolean enabled;

    public FileRetention(JdbcClient jdbc, FileStore files, @Value("${app.workers.enabled:true}") boolean enabled) {
        this.jdbc = jdbc;
        this.files = files;
        this.enabled = enabled;
    }

    @Scheduled(fixedDelayString = "${app.workers.retention-millis:3600000}", initialDelayString = "60000")
    public void scheduled() {
        if (enabled) {
            purge();
        }
    }

    /** Runs one retention pass and returns the number of purged files. */
    public int purge() {
        List<Map<String, Object>> expired = jdbc.sql("""
                SELECT id, workspace_id FROM file
                WHERE deleted_at < now() - interval '30 days'
                   OR (state = 'pending_upload' AND created_at < now() - interval '24 hours')
                   OR (purpose IN ('voice', 'artifact', 'export') AND expires_at < now())
                   OR state = 'rejected' AND updated_at < now() - interval '24 hours'
                LIMIT :n""").param("n", BATCH).query().listOfRows();
        for (Map<String, Object> row : expired) {
            files.purge((UUID) row.get("workspace_id"), (UUID) row.get("id"));
        }
        jdbc.sql("DELETE FROM transcription WHERE expires_at < now()").update();
        jdbc.sql("UPDATE privacy_request SET export_content = NULL WHERE export_content IS NOT NULL "
                + "AND download_expires_at < now()").update();
        return expired.size();
    }
}
