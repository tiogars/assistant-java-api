package fr.tiogars.domaintemplate.api.conversation;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import fr.tiogars.domaintemplate.api.ai.AiGate;
import fr.tiogars.domaintemplate.api.execution.Executions;
import fr.tiogars.domaintemplate.api.files.FileStore;
import fr.tiogars.domaintemplate.api.support.Access;
import fr.tiogars.domaintemplate.api.support.ApiProblem;
import fr.tiogars.domaintemplate.api.support.Rows;
import tools.jackson.databind.node.ObjectNode;

/** Temporary, author-private transcriptions of voice uploads. */
@Service
public class Transcriptions {
    public static final String KIND = "transcription";

    private final JdbcClient jdbc;
    private final FileStore files;
    private final Executions executions;
    private final AiGate gate;
    private final Rows rows;

    public Transcriptions(JdbcClient jdbc, FileStore files, Executions executions, AiGate gate, Rows rows) {
        this.jdbc = jdbc;
        this.files = files;
        this.executions = executions;
        this.gate = gate;
        this.rows = rows;
    }

    @Transactional
    public Map<String, Object> create(UUID workspaceId, Access.Actor actor, UUID fileId) {
        Map<String, Object> file = files.load(workspaceId, fileId, actor);
        if (!FileStore.VOICE.equals(file.get("purpose")) || !actor.accountId().equals(file.get("account_id"))) {
            throw ApiProblem.validation("file_id", "INVALID_PURPOSE", "Le fichier doit être un son vocal déposé par vous.");
        }
        if (!FileStore.CLEAN.equals(file.get("state"))) {
            throw ApiProblem.invalidState("Le son n'est pas encore analysé ou a été refusé.");
        }
        gate.require(workspaceId, actor.accountId(), AiGate.VOICE_PROCESSING);
        Instant expires = Rows.instant(file.get("expires_at"));
        if (expires == null) {
            expires = Instant.now().plus(FileStore.TEMPORARY);
        }
        UUID id = UUID.randomUUID();
        ObjectNode input = rows.mapper().createObjectNode();
        input.put("transcription_id", id.toString());
        UUID execution = executions.enqueue(Executions.Request.of(workspaceId, null, actor.accountId(), KIND,
                "manual", input));
        jdbc.sql("""
                INSERT INTO transcription (id, workspace_id, account_id, file_id, status, execution_id, expires_at)
                VALUES (:id, :w, :a, :f, 'queued', :e, :exp)""")
                .param("id", id).param("w", workspaceId).param("a", actor.accountId()).param("f", fileId)
                .param("e", execution).param("exp", Rows.timestamp(expires)).update();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("execution_id", execution);
        result.put("state", "queued");
        result.put("transcription_id", id);
        return result;
    }

    /** The author's transcription; any other account gets 404. */
    public Map<String, Object> find(UUID workspaceId, UUID id, UUID accountId) {
        List<Map<String, Object>> found = jdbc.sql("""
                SELECT t.id, t.workspace_id, t.file_id, t.text, t.execution_id, t.expires_at, t.created_at,
                    CASE WHEN t.status IN ('queued', 'running') AND e.state IN ('failed', 'cancelled') THEN 'failed'
                         ELSE t.status END AS status
                FROM transcription t LEFT JOIN execution e ON e.id = t.execution_id
                WHERE t.id = :id AND t.workspace_id = :w AND t.account_id = :a AND t.expires_at > now()""")
                .param("id", id).param("w", workspaceId).param("a", accountId).query().listOfRows();
        if (found.isEmpty()) {
            throw ApiProblem.notFound();
        }
        return found.get(0);
    }

    @Transactional
    public void delete(UUID workspaceId, UUID id, UUID accountId) {
        Map<String, Object> row = find(workspaceId, id, accountId);
        if (row.get("file_id") != null) {
            files.purge(workspaceId, (UUID) row.get("file_id"));
        }
        jdbc.sql("DELETE FROM transcription WHERE id = :id").param("id", id).update();
    }

    public static Map<String, Object> view(Map<String, Object> row) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", row.get("id"));
        view.put("workspace_id", row.get("workspace_id"));
        view.put("file_id", row.get("file_id"));
        view.put("status", row.get("status"));
        view.put("text", row.get("text"));
        view.put("execution_id", row.get("execution_id"));
        view.put("expires_at", Rows.instant(row.get("expires_at")));
        view.put("created_at", Rows.instant(row.get("created_at")));
        view.put("capabilities", Map.of("delete", true));
        return view;
    }
}
