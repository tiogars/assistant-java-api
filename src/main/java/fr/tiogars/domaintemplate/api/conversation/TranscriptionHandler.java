package fr.tiogars.domaintemplate.api.conversation;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import fr.tiogars.domaintemplate.api.ai.AiClient;
import fr.tiogars.domaintemplate.api.ai.AiGate;
import fr.tiogars.domaintemplate.api.execution.ExecutionFailure;
import fr.tiogars.domaintemplate.api.execution.ExecutionHandler;
import fr.tiogars.domaintemplate.api.execution.Executions;
import fr.tiogars.domaintemplate.api.files.FileStore;
import fr.tiogars.domaintemplate.api.support.Rows;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/** Transcribes a voice upload into a temporary text, private to its author. */
@Component
public class TranscriptionHandler implements ExecutionHandler {
    /** Rough audio bitrate used to estimate the consumed voice seconds (16 kB/s). */
    static final long BYTES_PER_SECOND = 16_000;

    private final JdbcClient jdbc;
    private final AiClient ai;
    private final AiGate gate;
    private final Executions executions;
    private final FileStore files;
    private final Rows rows;

    public TranscriptionHandler(JdbcClient jdbc, AiClient ai, AiGate gate, Executions executions, FileStore files,
            Rows rows) {
        this.jdbc = jdbc;
        this.ai = ai;
        this.gate = gate;
        this.executions = executions;
        this.files = files;
        this.rows = rows;
    }

    @Override
    public boolean supports(String kind) {
        return Transcriptions.KIND.equals(kind);
    }

    @Override
    public JsonNode run(Job job) {
        UUID id = UUID.fromString(job.input().path("transcription_id").asString());
        List<Map<String, Object>> found = jdbc.sql("""
                SELECT t.file_id, f.media_type, f.name FROM transcription t JOIN file f ON f.id = t.file_id
                WHERE t.id = :id AND f.state = 'clean' AND f.deleted_at IS NULL""")
                .param("id", id).query().listOfRows();
        if (found.isEmpty()) {
            status(id, "failed", null);
            throw new ExecutionFailure("NOT_FOUND", false, "Le son à transcrire n'est plus disponible.");
        }
        Map<String, Object> file = found.get(0);
        try {
            gate.recheck(job.workspaceId(), job.requestedBy(), AiGate.VOICE_PROCESSING);
            status(id, "running", null);
            byte[] audio = files.content((UUID) file.get("file_id"))
                    .orElseThrow(() -> new ExecutionFailure("NOT_FOUND", false, "Son purgé."));
            executions.checkCancelled(job.id());
            String text = ai.transcribe(audio, (String) file.get("media_type"), (String) file.get("name"));
            executions.checkCancelled(job.id());
            status(id, "completed", text);
            gate.consume(job.workspaceId(), AiGate.VOICE_SECONDS, Math.max(1, audio.length / BYTES_PER_SECOND));
        } catch (ExecutionFailure | Executions.CancelledException failure) {
            status(id, "failed", null);
            throw failure;
        }
        ObjectNode result = rows.mapper().createObjectNode();
        result.put("kind", Transcriptions.KIND);
        result.put("transcription_id", id.toString());
        return result;
    }

    private void status(UUID id, String status, String text) {
        jdbc.sql("UPDATE transcription SET status = :s, text = COALESCE(CAST(:t AS text), text) WHERE id = :id")
                .param("s", status).param("t", text).param("id", id).update();
    }
}
