package fr.tiogars.domaintemplate.api.conversation;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import fr.tiogars.domaintemplate.api.execution.ExecutionFailure;
import fr.tiogars.domaintemplate.api.support.Access;
import fr.tiogars.domaintemplate.api.support.ApiProblem;
import fr.tiogars.domaintemplate.api.support.Http;
import fr.tiogars.domaintemplate.api.support.Rows;

/** Server-owned, versioned project boundary of every chat and tool invocation. */
@Service
public class ChatScope {
    public static final int MAX_ADDITIONAL_PROJECTS = 5;
    private final JdbcClient jdbc;
    private final Conversations conversations;

    public ChatScope(JdbcClient jdbc, Conversations conversations) {
        this.jdbc = jdbc;
        this.conversations = conversations;
    }

    public record Scope(UUID workspaceId, UUID conversationId, UUID actorId, long version, List<UUID> projects) {
    }

    public Scope require(UUID workspace, UUID conversation, UUID actor, Long expected) {
        boolean member = jdbc.sql("""
                SELECT count(*) > 0 FROM membership m JOIN workspace w ON w.id = m.workspace_id
                WHERE m.workspace_id = :w AND m.account_id = :a AND m.state = 'active'
                  AND m.role IN ('owner', 'admin', 'editor') AND w.deleted_at IS NULL""")
                .param("w", workspace).param("a", actor).query(Boolean.class).single();
        if (!member) {
            throw new ExecutionFailure("INSUFFICIENT_ROLE", false, "Accès à la discussion retiré.");
        }
        Map<String, Object> row = conversations.find(workspace, conversation, false);
        long version = Rows.number(row.get("context_version"));
        if (expected != null && version != expected) {
            throw new ExecutionFailure("CHAT_CONTEXT_CHANGED", false,
                    "Les projets inclus ont changé. Envoyez une nouvelle demande.");
        }
        List<UUID> projects = new ArrayList<>();
        projects.add((UUID) row.get("project_id"));
        projects.addAll(Rows.uuids(row.get("context_project_ids")));
        long live = jdbc.sql("""
                SELECT count(*) FROM project WHERE workspace_id = :w AND id IN (:p) AND deleted_at IS NULL""")
                .param("w", workspace).param("p", projects).query(Long.class).single();
        if (live != projects.size()) {
            throw new ExecutionFailure("CHAT_PROJECT_UNAVAILABLE", false, "Un projet inclus n'est plus disponible.");
        }
        return new Scope(workspace, conversation, actor, version, List.copyOf(projects));
    }

    public Scope request(UUID workspace, UUID conversation, UUID actor, Long expected) {
        try {
            return require(workspace, conversation, actor, expected);
        } catch (ExecutionFailure failure) {
            throw new ApiProblem("INSUFFICIENT_ROLE".equals(failure.code()) ? 403 : 409,
                    failure.code(), failure.getMessage());
        }
    }

    public void project(Scope scope, UUID project, boolean write) {
        if (!scope.projects().contains(project)) {
            throw ApiProblem.notFound();
        }
        conversations.project(scope.workspaceId(), project, write);
    }

    public void lock(Scope scope) {
        conversations.find(scope.workspaceId(), scope.conversationId(), true);
        request(scope.workspaceId(), scope.conversationId(), scope.actorId(), scope.version());
    }

    public List<Map<String, Object>> describe(Scope scope) {
        return jdbc.sql("SELECT id, name, archived_at IS NOT NULL AS read_only FROM project WHERE id IN (:ids)")
                .param("ids", scope.projects()).query().listOfRows();
    }

    @Transactional
    public Map<String, Object> change(UUID workspace, UUID conversation, Access.Actor actor, long expected,
            List<UUID> additional) {
        Map<String, Object> row = conversations.find(workspace, conversation, true);
        if (Rows.number(row.get("version")) != expected) {
            throw Http.conflict(Rows.number(row.get("version")));
        }
        if (additional.size() > MAX_ADDITIONAL_PROJECTS || additional.contains(row.get("project_id"))) {
            throw ApiProblem.validation("context_project_ids", "INVALID", "Cinq projets supplémentaires maximum.");
        }
        additional.forEach(id -> conversations.project(workspace, id, false));
        if (!new java.util.HashSet<>(additional).equals(
                new java.util.HashSet<>(Rows.uuids(row.get("context_project_ids"))))) {
            jdbc.sql("""
                    UPDATE conversation SET context_project_ids = CAST(:p AS uuid[]),
                      context_version = context_version + 1, version = version + 1, updated_at = now()
                    WHERE id = :c""").param("p", array(additional)).param("c", conversation).update();
            jdbc.sql("""
                    UPDATE execution SET cancel_requested_at = now()
                    WHERE source_message_id IN (SELECT id FROM message WHERE conversation_id = :c)
                      AND state IN ('queued', 'running')""").param("c", conversation).update();
            jdbc.sql("""
                    UPDATE proposal SET state = 'stale' WHERE state = 'pending' AND execution_id IN
                    (SELECT e.id FROM execution e JOIN message m ON m.id = e.source_message_id
                     WHERE m.conversation_id = :c)""").param("c", conversation).update();
        }
        return conversations.view(conversations.find(workspace, conversation, false), actor);
    }

    public static String array(List<UUID> ids) {
        return "{" + ids.stream().map(UUID::toString).collect(java.util.stream.Collectors.joining(",")) + "}";
    }
}
