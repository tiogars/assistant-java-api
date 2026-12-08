package fr.tiogars.domaintemplate.api.conversation;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import fr.tiogars.domaintemplate.api.support.Access;
import fr.tiogars.domaintemplate.api.support.ApiProblem;
import fr.tiogars.domaintemplate.api.support.Audit;
import fr.tiogars.domaintemplate.api.support.Cursors;
import fr.tiogars.domaintemplate.api.support.Http;
import fr.tiogars.domaintemplate.api.support.Rows;

/** Project-scoped conversations (RG-02, RG-03, RG-17): metadata, versioned edits and trash. */
@Service
public class Conversations {
    static final String COLUMNS = """
            c.id, c.workspace_id, c.project_id, c.title, c.title_pending, c.subject, c.version, c.created_by,
            c.created_at, c.updated_at, p.archived_at, c.context_version, c.context_project_ids""";
    /** Title shown until the assistant names the conversation after the first exchange. */
    public static final String PENDING_TITLE = "Nouvelle discussion";
    private static final String FROM = " FROM conversation c JOIN project p ON p.id = c.project_id ";

    private final JdbcClient jdbc;
    private final Cursors cursors;
    private final Audit audit;

    public Conversations(JdbcClient jdbc, Cursors cursors, Audit audit) {
        this.jdbc = jdbc;
        this.cursors = cursors;
        this.audit = audit;
    }

    /** Resolves the project (default one when absent): same workspace, live and, when writing, not archived. */
    public UUID project(UUID workspaceId, UUID projectId, boolean write) {
        List<Map<String, Object>> rows = jdbc.sql("""
                SELECT p.id, p.archived_at FROM project p JOIN workspace w ON w.id = p.workspace_id
                WHERE p.workspace_id = :w AND p.deleted_at IS NULL
                  AND p.id = COALESCE(CAST(:p AS uuid), w.default_project_id)""")
                .param("w", workspaceId).param("p", projectId).query().listOfRows();
        if (rows.isEmpty()) {
            throw ApiProblem.validation("project_id", "NOT_FOUND", "Projet introuvable dans cet espace.");
        }
        if (write && rows.get(0).get("archived_at") != null) {
            throw archived();
        }
        return (UUID) rows.get(0).get("id");
    }

    public static ApiProblem archived() {
        return new ApiProblem(409, "PROJECT_ARCHIVED", "Le projet est archivé : aucune nouvelle écriture.");
    }

    @Transactional
    public Map<String, Object> create(UUID workspaceId, Access.Actor actor, UUID projectId, String title,
            String subject) {
        UUID project = project(workspaceId, projectId, true);
        UUID id = UUID.randomUUID();
        boolean pending = title == null || title.isBlank();
        jdbc.sql("""
                INSERT INTO conversation (id, workspace_id, project_id, title, title_pending, subject, created_by)
                VALUES (:id, :w, :p, :t, :tp, :s, :a)""")
                .param("id", id).param("w", workspaceId).param("p", project)
                .param("t", pending ? PENDING_TITLE : title).param("tp", pending)
                .param("s", subject).param("a", actor.accountId()).update();
        audit.record(workspaceId, actor.accountId(), "conversation.created", "conversation", id, Map.of());
        return view(find(workspaceId, id, false), actor);
    }

    public Map<String, Object> list(UUID workspaceId, Access.Actor actor, UUID projectId, String subject,
            Integer limit, String cursor) {
        int size = Cursors.limit(limit);
        String scope = "conversations|" + workspaceId + "|" + projectId + "|" + subject;
        Cursors.Position position = cursors.decode(cursor, scope);
        List<Map<String, Object>> rows = jdbc.sql("SELECT " + COLUMNS + FROM + """
                WHERE c.workspace_id = :w AND c.deleted_at IS NULL AND p.deleted_at IS NULL
                  AND (CAST(:p AS uuid) IS NULL OR c.project_id = :p)
                  AND (CAST(:s AS varchar) IS NULL OR c.subject = :s)
                  AND (CAST(:ca AS timestamptz) IS NULL OR (c.created_at, c.id) < (CAST(:ca AS timestamptz), :cid))
                ORDER BY c.created_at DESC, c.id DESC LIMIT :n""")
                .param("w", workspaceId).param("p", projectId).param("s", subject)
                .param("ca", Rows.timestamp(position.createdAt())).param("cid", position.id())
                .param("n", size + 1).query().listOfRows();
        return cursors.page(rows, size, scope, row -> view(row, actor));
    }

    /** Live conversation of the workspace, optionally locked; 404 otherwise. */
    public Map<String, Object> find(UUID workspaceId, UUID conversationId, boolean lock) {
        List<Map<String, Object>> rows = jdbc.sql("SELECT " + COLUMNS + FROM
                + "WHERE c.id = :id AND c.workspace_id = :w AND c.deleted_at IS NULL AND p.deleted_at IS NULL"
                + (lock ? " FOR UPDATE OF c" : ""))
                .param("id", conversationId).param("w", workspaceId).query().listOfRows();
        if (rows.isEmpty()) {
            throw ApiProblem.notFound();
        }
        return rows.get(0);
    }

    @Transactional
    public Map<String, Object> update(UUID workspaceId, Access.Actor actor, UUID conversationId, long expected,
            Map<String, Object> changes) {
        Map<String, Object> row = find(workspaceId, conversationId, true);
        long current = Rows.number(row.get("version"));
        if (current != expected) {
            throw Http.conflict(current);
        }
        String title = changes.containsKey("title") ? (String) changes.get("title") : (String) row.get("title");
        String subject = changes.containsKey("subject") ? (String) changes.get("subject")
                : (String) row.get("subject");
        jdbc.sql("""
                UPDATE conversation SET title = :t, subject = :s, version = version + 1, updated_at = now(),
                    title_pending = title_pending AND NOT :renamed
                WHERE id = :id AND version = :v""")
                .param("t", title).param("s", subject).param("renamed", changes.containsKey("title"))
                .param("id", conversationId).param("v", expected).update();
        return view(find(workspaceId, conversationId, false), actor);
    }

    /** Whether the conversation still awaits a title generated by the assistant. */
    public boolean titlePending(UUID conversationId) {
        return jdbc.sql("SELECT title_pending FROM conversation WHERE id = :id AND deleted_at IS NULL")
                .param("id", conversationId).query(Boolean.class).optional().orElse(false);
    }

    /** Stores the generated title unless the user named the conversation meanwhile. */
    public void nameAutomatically(UUID conversationId, String title) {
        jdbc.sql("""
                UPDATE conversation SET title = :t, title_pending = false, version = version + 1, updated_at = now()
                WHERE id = :id AND title_pending""")
                .param("t", title).param("id", conversationId).update();
    }

    @Transactional
    public void delete(UUID workspaceId, Access.Actor actor, UUID conversationId, Long expected) {
        Map<String, Object> row = find(workspaceId, conversationId, true);
        long current = Rows.number(row.get("version"));
        if (expected != null && current != expected) {
            throw Http.conflict(current);
        }
        jdbc.sql("""
                UPDATE conversation SET deleted_at = now(), trash_batch = :b, version = version + 1,
                    updated_at = now() WHERE id = :id""")
                .param("b", UUID.randomUUID()).param("id", conversationId).update();
        audit.record(workspaceId, actor.accountId(), "conversation.deleted", "conversation", conversationId,
                Map.of());
    }

    public Map<String, Object> view(Map<String, Object> row, Access.Actor actor) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", row.get("id"));
        view.put("workspace_id", row.get("workspace_id"));
        view.put("project_id", row.get("project_id"));
        view.put("context_version", Rows.number(row.get("context_version")));
        view.put("context_project_ids", Rows.uuids(row.get("context_project_ids")));
        view.put("title", row.get("title"));
        view.put("title_pending", Boolean.TRUE.equals(row.get("title_pending")));
        view.put("subject", row.get("subject"));
        view.put("version", Rows.number(row.get("version")));
        view.put("created_by", row.get("created_by"));
        view.put("created_at", Rows.instant(row.get("created_at")));
        view.put("updated_at", Rows.instant(row.get("updated_at")));
        boolean editor = actor.atLeast(Access.EDITOR);
        view.put("capabilities", Map.of("edit", editor, "delete", editor,
                "post_message", editor && row.get("archived_at") == null));
        return view;
    }
}
