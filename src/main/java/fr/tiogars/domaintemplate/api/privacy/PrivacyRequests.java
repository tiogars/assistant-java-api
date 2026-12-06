package fr.tiogars.domaintemplate.api.privacy;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import fr.tiogars.domaintemplate.api.execution.Executions;
import fr.tiogars.domaintemplate.api.support.Access;
import fr.tiogars.domaintemplate.api.support.ApiProblem;
import fr.tiogars.domaintemplate.api.support.Audit;
import fr.tiogars.domaintemplate.api.support.Cursors;
import fr.tiogars.domaintemplate.api.support.Rows;
import tools.jackson.databind.node.ObjectNode;

/**
 * Privacy requests (export, account deletion, workspace deletion). At most one active request of a kind per
 * scope; the work itself runs as an {@code export} or {@code purge} execution.
 */
@Service
public class PrivacyRequests {
    public static final String EXPORT = "export";
    public static final String ACCOUNT_DELETION = "account_deletion";
    public static final String WORKSPACE_DELETION = "workspace_deletion";
    public static final String PURGE = "purge";
    public static final Set<String> ACCOUNT_KINDS = Set.of(EXPORT, ACCOUNT_DELETION);
    public static final Set<String> WORKSPACE_KINDS = Set.of(EXPORT, WORKSPACE_DELETION);
    public static final String ACCOUNT_CONFIRMATION = "SUPPRIMER";
    static final String COLUMNS = """
            id, account_id, workspace_id, workspace_name, kind, state, execution_id, requested_at, completed_at,
            error_code, download_expires_at, export_content IS NOT NULL AS has_export""";

    private final JdbcClient jdbc;
    private final Executions executions;
    private final Cursors cursors;
    private final Audit audit;
    private final Rows rows;

    public PrivacyRequests(JdbcClient jdbc, Executions executions, Cursors cursors, Audit audit, Rows rows) {
        this.jdbc = jdbc;
        this.executions = executions;
        this.cursors = cursors;
        this.audit = audit;
        this.rows = rows;
    }

    /** Account-scoped request (export or account deletion). */
    @Transactional
    public Map<String, Object> requestForAccount(Access.Actor actor, String kind) {
        if (ACCOUNT_DELETION.equals(kind)) {
            Long blocking = jdbc.sql("""
                    SELECT count(*) FROM membership m JOIN workspace w ON w.id = m.workspace_id
                    WHERE m.account_id = :a AND m.state = 'active' AND m.role = 'owner' AND w.kind = 'company'
                      AND w.deleted_at IS NULL
                      AND NOT EXISTS (SELECT 1 FROM membership o WHERE o.workspace_id = w.id AND o.account_id <> :a
                                      AND o.state = 'active' AND o.role = 'owner')
                      AND EXISTS (SELECT 1 FROM membership o WHERE o.workspace_id = w.id AND o.account_id <> :a
                                  AND o.state = 'active')""")
                    .param("a", actor.accountId()).query(Long.class).single();
            if (blocking > 0) {
                throw new ApiProblem(409, "LAST_OWNER",
                        "Transférez la propriété des espaces société partagés avant de supprimer le compte.");
            }
        }
        return insert(actor, null, null, kind);
    }

    /** Workspace-scoped request (full export or deletion) by an owner. */
    @Transactional
    public Map<String, Object> requestForWorkspace(UUID workspaceId, Access.Actor actor, String kind,
            String confirmation) {
        String name = jdbc.sql("SELECT name FROM workspace WHERE id = :w").param("w", workspaceId)
                .query(String.class).single();
        if (WORKSPACE_DELETION.equals(kind) && !name.equals(confirmation)) {
            throw ApiProblem.validation("confirmation", "MISMATCH", "Saisissez exactement le nom de l'espace.");
        }
        return insert(actor, workspaceId, name, kind);
    }

    private Map<String, Object> insert(Access.Actor actor, UUID workspaceId, String workspaceName, String kind) {
        reconcile();
        UUID id = UUID.randomUUID();
        try {
            jdbc.sql("""
                    INSERT INTO privacy_request (id, account_id, workspace_id, workspace_name, kind, state)
                    VALUES (:id, :a, :w, :n, :k, 'queued')""")
                    .param("id", id).param("a", actor.accountId()).param("w", workspaceId).param("n", workspaceName)
                    .param("k", kind).update();
        } catch (DuplicateKeyException duplicate) {
            throw ApiProblem.invalidState("Une demande de ce type est déjà en cours.");
        }
        ObjectNode input = rows.mapper().createObjectNode();
        input.put("privacy_request_id", id.toString());
        UUID execution = executions.enqueue(Executions.Request.of(workspaceId, null, actor.accountId(),
                EXPORT.equals(kind) ? EXPORT : PURGE, "manual", input));
        jdbc.sql("UPDATE privacy_request SET execution_id = :e WHERE id = :id").param("e", execution)
                .param("id", id).update();
        audit.record(workspaceId, actor.accountId(), "privacy_request.created", "privacy_request", id,
                Map.of("kind", kind));
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("privacy_request_id", id);
        result.put("state", "queued");
        result.put("execution_id", execution);
        return result;
    }

    /** Marks requests whose execution ended without success as failed. */
    public void reconcile() {
        jdbc.sql("""
                UPDATE privacy_request p SET state = 'failed', completed_at = now(),
                    error_code = COALESCE(e.error ->> 'code', 'CANCELLED')
                FROM execution e
                WHERE e.id = p.execution_id AND p.state IN ('queued', 'running') AND e.state IN ('failed', 'cancelled')""")
                .update();
    }

    public Map<String, Object> list(UUID accountId, UUID workspaceId, Integer limit, String cursor) {
        reconcile();
        int size = Cursors.limit(limit);
        String scope = "privacy|" + accountId + "|" + workspaceId;
        Cursors.Position position = cursors.decode(cursor, scope);
        List<Map<String, Object>> found = jdbc.sql("SELECT " + COLUMNS + " " + """
                 FROM privacy_request
                WHERE (CAST(:w AS uuid) IS NULL AND account_id = :a AND workspace_id IS NULL
                       OR workspace_id = :w)
                  AND (CAST(:ca AS timestamptz) IS NULL
                       OR (requested_at, id) < (CAST(:ca AS timestamptz), :cid))
                ORDER BY requested_at DESC, id DESC LIMIT :n""")
                .param("a", accountId).param("w", workspaceId).param("ca", Rows.timestamp(position.createdAt()))
                .param("cid", position.id()).param("n", size + 1).query().listOfRows();
        for (Map<String, Object> row : found) {
            row.put("created_at", row.get("requested_at"));
        }
        return cursors.page(found, size, scope, PrivacyRequests::view);
    }

    /** Request of the scope (account requests for /me, workspace requests for W); 404 otherwise. */
    public Map<String, Object> find(UUID accountId, UUID workspaceId, UUID id) {
        reconcile();
        List<Map<String, Object>> found = jdbc.sql("SELECT " + COLUMNS + " " + """
                 FROM privacy_request WHERE id = :id
                  AND (CAST(:w AS uuid) IS NULL AND account_id = :a AND workspace_id IS NULL OR workspace_id = :w)""")
                .param("id", id).param("a", accountId).param("w", workspaceId).query().listOfRows();
        if (found.isEmpty()) {
            throw ApiProblem.notFound();
        }
        return found.get(0);
    }

    /** ZIP of a ready export (409 when not ready, 410 EXPIRED after 24 hours). */
    public byte[] download(Map<String, Object> row) {
        if (!EXPORT.equals(row.get("kind")) || !"succeeded".equals(row.get("state"))) {
            throw ApiProblem.invalidState("L'export n'est pas prêt.");
        }
        Instant expires = Rows.instant(row.get("download_expires_at"));
        if (expires == null || expires.isBefore(Instant.now()) || !Boolean.TRUE.equals(row.get("has_export"))) {
            throw new ApiProblem(410, "EXPIRED", "Le lien de téléchargement a expiré ; demandez un nouvel export.");
        }
        return jdbc.sql("SELECT export_content FROM privacy_request WHERE id = :id").param("id", row.get("id"))
                .query((rs, index) -> rs.getBytes(1)).single();
    }

    public static Map<String, Object> view(Map<String, Object> row) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", row.get("id"));
        view.put("kind", row.get("kind"));
        view.put("state", row.get("state"));
        view.put("workspace_id", row.get("workspace_id"));
        view.put("workspace_name", row.get("workspace_name"));
        view.put("execution_id", row.get("execution_id"));
        view.put("requested_at", Rows.instant(row.get("requested_at")));
        view.put("completed_at", Rows.instant(row.get("completed_at")));
        view.put("error_code", row.get("error_code"));
        Instant expires = Rows.instant(row.get("download_expires_at"));
        view.put("download_expires_at", expires);
        view.put("capabilities", Map.of("download", "succeeded".equals(row.get("state"))
                && Boolean.TRUE.equals(row.get("has_export")) && expires != null && expires.isAfter(Instant.now())));
        return view;
    }
}
