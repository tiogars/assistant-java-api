package fr.tiogars.domaintemplate.api.privacy;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.session.FindByIndexNameSessionRepository;
import org.springframework.session.Session;
import org.springframework.stereotype.Component;

import fr.tiogars.domaintemplate.api.execution.ExecutionFailure;
import fr.tiogars.domaintemplate.api.execution.ExecutionHandler;
import fr.tiogars.domaintemplate.api.files.FileStore;
import fr.tiogars.domaintemplate.api.support.Audit;
import fr.tiogars.domaintemplate.api.support.Rows;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/** Runs privacy requests: ZIP exports (account or workspace) and account or workspace deletion. */
@Component
public class PrivacyHandler implements ExecutionHandler {
    private final JdbcClient jdbc;
    private final ExportArchive archive;
    private final FileStore files;
    private final Audit audit;
    private final Rows rows;
    private final ObjectProvider<FindByIndexNameSessionRepository<? extends Session>> sessions;

    public PrivacyHandler(JdbcClient jdbc, ExportArchive archive, FileStore files, Audit audit, Rows rows,
            ObjectProvider<FindByIndexNameSessionRepository<? extends Session>> sessions) {
        this.jdbc = jdbc;
        this.archive = archive;
        this.files = files;
        this.audit = audit;
        this.rows = rows;
        this.sessions = sessions;
    }

    @Override
    public boolean supports(String kind) {
        return PrivacyRequests.EXPORT.equals(kind) || PrivacyRequests.PURGE.equals(kind);
    }

    @Override
    public JsonNode run(Job job) {
        UUID id = UUID.fromString(job.input().path("privacy_request_id").asString());
        Map<String, Object> request = jdbc.sql("""
                SELECT account_id, workspace_id, kind FROM privacy_request WHERE id = :id AND state IN ('queued', 'running')""")
                .param("id", id).query().listOfRows().stream().findFirst()
                .orElseThrow(() -> new ExecutionFailure("NOT_FOUND", false, "Demande introuvable ou terminée."));
        jdbc.sql("UPDATE privacy_request SET state = 'running' WHERE id = :id").param("id", id).update();
        UUID accountId = (UUID) request.get("account_id");
        UUID workspaceId = (UUID) request.get("workspace_id");
        String kind = (String) request.get("kind");
        switch (kind) {
            case PrivacyRequests.EXPORT -> export(id, accountId, workspaceId);
            case PrivacyRequests.WORKSPACE_DELETION -> purgeWorkspace(workspaceId, job.id());
            case PrivacyRequests.ACCOUNT_DELETION -> purgeAccount(accountId, job.id());
            default -> throw new ExecutionFailure("UNSUPPORTED", false, "Type de demande inconnu.");
        }
        jdbc.sql("UPDATE privacy_request SET state = 'succeeded', completed_at = now() WHERE id = :id")
                .param("id", id).update();
        audit.record(workspaceId, accountId, "privacy_request.succeeded", "privacy_request", id,
                Map.of("kind", kind));
        ObjectNode result = rows.mapper().createObjectNode();
        result.put("kind", job.kind());
        result.put("privacy_request_id", id.toString());
        return result;
    }

    private void export(UUID id, UUID accountId, UUID workspaceId) {
        byte[] zip;
        try {
            zip = workspaceId == null ? archive.account(accountId) : archive.workspace(workspaceId);
        } catch (IOException exception) {
            throw new ExecutionFailure("EXPORT_FAILED", true, "Construction de l'archive impossible.");
        }
        jdbc.sql("UPDATE privacy_request SET export_content = :c, download_expires_at = :exp WHERE id = :id")
                .param("c", zip).param("exp", Rows.timestamp(Instant.now().plus(FileStore.TEMPORARY)))
                .param("id", id).update();
    }

    /**
     * Closes the workspace: soft deletion, memberships revoked, binary contents purged, other executions cancelled.
     * The rows stay until the retention job, so the running execution is not cascaded away.
     */
    void purgeWorkspace(UUID workspaceId, UUID executionId) {
        jdbc.sql("UPDATE workspace SET deleted_at = COALESCE(deleted_at, now()), storage_used_bytes = 0, "
                + "storage_reserved_bytes = 0, updated_at = now() WHERE id = :w").param("w", workspaceId).update();
        jdbc.sql("UPDATE membership SET state = 'revoked' WHERE workspace_id = :w").param("w", workspaceId).update();
        jdbc.sql("DELETE FROM file_content WHERE file_id IN (SELECT id FROM file WHERE workspace_id = :w)")
                .param("w", workspaceId).update();
        jdbc.sql("UPDATE file SET state = 'expired', deleted_at = COALESCE(deleted_at, now()) WHERE workspace_id = :w")
                .param("w", workspaceId).update();
        jdbc.sql("""
                UPDATE execution SET cancel_requested_at = COALESCE(cancel_requested_at, now())
                WHERE workspace_id = :w AND id <> :e AND state IN ('queued', 'running')""")
                .param("w", workspaceId).param("e", executionId).update();
        jdbc.sql("UPDATE task SET enabled = false, next_run_at = NULL WHERE workspace_id = :w")
                .param("w", workspaceId).update();
    }

    private void purgeAccount(UUID accountId, UUID executionId) {
        List<UUID> owned = jdbc.sql("""
                SELECT w.id FROM workspace w JOIN membership m ON m.workspace_id = w.id
                WHERE m.account_id = :a AND m.state = 'active' AND m.role = 'owner' AND w.deleted_at IS NULL
                  AND NOT EXISTS (SELECT 1 FROM membership o WHERE o.workspace_id = w.id AND o.account_id <> :a
                                  AND o.state = 'active')""")
                .param("a", accountId).query(UUID.class).list();
        for (UUID workspaceId : owned) {
            purgeWorkspace(workspaceId, executionId);
        }
        String username = jdbc.sql("SELECT username FROM account WHERE id = :a").param("a", accountId)
                .query(String.class).single();
        FindByIndexNameSessionRepository<? extends Session> repository = sessions.getIfAvailable();
        if (repository != null) {
            for (String sessionId : repository.findByPrincipalName(username).keySet()) {
                repository.deleteById(sessionId);
            }
        }
        jdbc.sql("UPDATE membership SET state = 'revoked' WHERE account_id = :a").param("a", accountId).update();
        jdbc.sql("DELETE FROM consent WHERE account_id = :a").param("a", accountId).update();
        jdbc.sql("DELETE FROM mistral_credential WHERE account_id = :a").param("a", accountId).update();
        jdbc.sql("DELETE FROM notification WHERE account_id = :a").param("a", accountId).update();
        jdbc.sql("DELETE FROM transcription WHERE account_id = :a").param("a", accountId).update();
        List<Map<String, Object>> voices = jdbc.sql("SELECT workspace_id, id FROM file WHERE account_id = :a AND purpose = 'voice'")
                .param("a", accountId).query().listOfRows();
        for (Map<String, Object> voice : voices) {
            files.purge((UUID) voice.get("workspace_id"), (UUID) voice.get("id"));
        }
        jdbc.sql("""
                UPDATE account SET username = :u, display_name = 'Compte supprimé', ai_enabled = false,
                    version = version + 1, updated_at = now() WHERE id = :a""")
                .param("u", "deleted-" + accountId).param("a", accountId).update();
    }
}
