package fr.tiogars.domaintemplate.api.conversation;

import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import fr.tiogars.domaintemplate.api.execution.ExecutionFailure;

/** Local extraction only; never transmits file contents to an external provider. */
@Component
public class PdfIndexing {
    private static final Logger LOG = LoggerFactory.getLogger(PdfIndexing.class);
    private final JdbcClient jdbc;
    private final ChatDocuments documents;
    private final boolean enabled;

    public PdfIndexing(JdbcClient jdbc, ChatDocuments documents, @Value("${app.workers.enabled:true}") boolean enabled) {
        this.jdbc = jdbc;
        this.documents = documents;
        this.enabled = enabled;
    }

    @Scheduled(fixedDelayString = "${app.workers.pdf-poll-millis:10000}")
    public void poll() {
        if (!enabled) {
            return;
        }
        for (Map<String, Object> file : jdbc.sql("""
                SELECT f.* FROM file f WHERE f.state = 'clean' AND f.deleted_at IS NULL
                  AND f.media_type = 'application/pdf' AND f.pdf_index_state = 'pending'
                  AND (EXISTS (SELECT 1 FROM note_file nf JOIN note n ON n.id = nf.note_id
                        JOIN project p ON p.id = n.project_id
                        WHERE nf.file_id = f.id AND n.deleted_at IS NULL AND p.deleted_at IS NULL)
                    OR EXISTS (SELECT 1 FROM message_file mf JOIN message m ON m.id = mf.message_id
                        JOIN conversation c ON c.id = m.conversation_id JOIN project p ON p.id = c.project_id
                        WHERE mf.file_id = f.id AND c.deleted_at IS NULL AND p.deleted_at IS NULL))
                ORDER BY f.created_at, f.id LIMIT 3""").query().listOfRows()) {
            try {
                documents.index(file);
            } catch (ExecutionFailure failure) {
                LOG.warn("PDF indexing {}: {}", file.get("id"), failure.code());
            }
        }
    }
}
