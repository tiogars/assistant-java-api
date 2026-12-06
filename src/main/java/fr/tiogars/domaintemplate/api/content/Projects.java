package fr.tiogars.domaintemplate.api.content;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import fr.tiogars.domaintemplate.api.execution.Executions;
import fr.tiogars.domaintemplate.api.support.Access;
import fr.tiogars.domaintemplate.api.support.ApiProblem;
import fr.tiogars.domaintemplate.api.support.Audit;
import fr.tiogars.domaintemplate.api.support.Body;
import fr.tiogars.domaintemplate.api.support.Http;
import fr.tiogars.domaintemplate.api.support.Rows;
import tools.jackson.databind.JsonNode;

/** Projects of a workspace: archive (read-only content) and deletion of the project with its children. */
@Service
public class Projects {
    private static final String SELECT = """
            SELECT p.id, p.workspace_id, p.name, p.description, p.archived_at, p.version, p.created_at, p.updated_at,
                (w.default_project_id = p.id) AS is_default
            FROM project p JOIN workspace w ON w.id = p.workspace_id
            WHERE p.workspace_id = :w AND p.deleted_at IS NULL""";
    private static final String NAME = "name";
    private static final String DESCRIPTION = "description";
    private static final String ARCHIVED = "archived";

    private final JdbcClient jdbc;
    private final Access access;
    private final Audit audit;
    private final Pages pages;
    private final Executions executions;

    public Projects(JdbcClient jdbc, Access access, Audit audit, Pages pages, Executions executions) {
        this.jdbc = jdbc;
        this.access = access;
        this.audit = audit;
        this.pages = pages;
        this.executions = executions;
    }

    public Map<String, Object> list(UUID workspaceId, boolean archived, Integer limit, String cursor) {
        Access.Actor actor = access.require(workspaceId, Access.READER);
        Pages.Query query = new Pages.Query(SELECT + " AND (p.archived_at IS NOT NULL) = :archived", "p.created_at",
                "p.id").param("w", workspaceId).param(ARCHIVED, archived);
        return pages.page(query, limit, cursor, "projects|" + workspaceId + "|" + archived,
                row -> view(row, actor));
    }

    @Transactional
    public Map<String, Object> create(UUID workspaceId, JsonNode json) {
        Access.Actor actor = access.require(workspaceId, Access.EDITOR);
        Body body = Body.of(json, NAME, DESCRIPTION);
        String name = body.string(NAME, 1, 120, true);
        String description = body.string(DESCRIPTION, 0, 2000, false);
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO project (id, workspace_id, name, description, created_by) VALUES (:id, :w, :n, :d, :a)""")
                .param("id", id).param("w", workspaceId).param("n", name)
                .param("d", description == null ? "" : description).param("a", actor.accountId()).update();
        return view(row(workspaceId, id, false), actor);
    }

    public Map<String, Object> get(UUID workspaceId, UUID projectId) {
        Access.Actor actor = access.require(workspaceId, Access.READER);
        return view(row(workspaceId, projectId, false), actor);
    }

    @Transactional
    public Map<String, Object> update(UUID workspaceId, UUID projectId, long expected, JsonNode json) {
        Access.Actor actor = access.require(workspaceId, Access.EDITOR);
        Body body = Body.of(json, NAME, DESCRIPTION, ARCHIVED);
        Map<String, Object> current = row(workspaceId, projectId, true);
        long version = Rows.number(current.get("version"));
        if (version != expected) {
            throw Http.conflict(version);
        }
        String name = body.has(NAME) ? body.string(NAME, 1, 120, true) : (String) current.get(NAME);
        String description = body.has(DESCRIPTION) ? body.string(DESCRIPTION, 0, 2000, true)
                : (String) current.get(DESCRIPTION);
        boolean wasArchived = current.get("archived_at") != null;
        boolean archived = body.has(ARCHIVED) ? body.bool(ARCHIVED, true) : wasArchived;
        if (archived && !wasArchived && Boolean.TRUE.equals(current.get("is_default"))) {
            throw ApiProblem.invalidState("Le projet par défaut ne peut pas être archivé ; choisissez d'abord un "
                    + "autre projet par défaut.");
        }
        jdbc.sql("""
                UPDATE project SET name = :n, description = :d,
                    archived_at = CASE WHEN :archived THEN coalesce(archived_at, now()) END,
                    version = version + 1, updated_at = now() WHERE id = :id""")
                .param("n", name).param("d", description).param(ARCHIVED, archived).param("id", projectId).update();
        if (archived != wasArchived) {
            audit.record(workspaceId, actor.accountId(), archived ? "project.archived" : "project.unarchived",
                    "project", projectId, Map.of());
        }
        return view(row(workspaceId, projectId, false), actor);
    }

    /** Moves the project and its live notes, conversations and tasks to the trash as one batch. */
    @Transactional
    public void delete(UUID workspaceId, UUID projectId) {
        Access.Actor actor = access.require(workspaceId, Access.EDITOR);
        Map<String, Object> current = row(workspaceId, projectId, true);
        if (Boolean.TRUE.equals(current.get("is_default"))) {
            throw ApiProblem.invalidState("Le projet par défaut ne peut pas être supprimé.");
        }
        UUID batch = UUID.randomUUID();
        for (String table : List.of("note", "conversation")) {
            jdbc.sql("UPDATE " + table + " SET deleted_at = now(), trash_batch = :b WHERE workspace_id = :w "
                    + "AND project_id = :p AND deleted_at IS NULL")
                    .param("b", batch).param("w", workspaceId).param("p", projectId).update();
        }
        jdbc.sql("""
                UPDATE task SET deleted_at = now(), trash_batch = :b, enabled = false, next_run_at = NULL
                WHERE workspace_id = :w AND project_id = :p AND deleted_at IS NULL""")
                .param("b", batch).param("w", workspaceId).param("p", projectId).update();
        jdbc.sql("""
                UPDATE project SET deleted_at = now(), trash_batch = :b, version = version + 1, updated_at = now()
                WHERE id = :id""").param("b", batch).param("id", projectId).update();
        jdbc.sql("""
                UPDATE proposal SET state = 'stale' WHERE workspace_id = :w AND state = 'pending'
                    AND (project_id = :p OR target_note_id IN (SELECT id FROM note WHERE project_id = :p))""")
                .param("w", workspaceId).param("p", projectId).update();
        int cancelled = executions.cancelForProject(projectId);
        audit.record(workspaceId, actor.accountId(), "project.deleted", "project", projectId,
                Map.of("trash_batch", batch.toString(), "executions_cancelled", cancelled));
    }

    private Map<String, Object> row(UUID workspaceId, UUID projectId, boolean lock) {
        List<Map<String, Object>> found = jdbc.sql(SELECT + " AND p.id = :id" + (lock ? " FOR UPDATE OF p" : ""))
                .param("w", workspaceId).param("id", projectId).query().listOfRows();
        if (found.isEmpty()) {
            throw ApiProblem.notFound();
        }
        return found.get(0);
    }

    private static Map<String, Object> view(Map<String, Object> row, Access.Actor actor) {
        boolean edit = actor.atLeast(Access.EDITOR);
        boolean isDefault = Boolean.TRUE.equals(row.get("is_default"));
        boolean archived = row.get("archived_at") != null;
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", row.get("id"));
        view.put("workspace_id", row.get("workspace_id"));
        view.put(NAME, row.get(NAME));
        view.put(DESCRIPTION, row.get(DESCRIPTION));
        view.put(ARCHIVED, archived);
        view.put("archived_at", Rows.instant(row.get("archived_at")));
        view.put("is_default", isDefault);
        view.put("version", row.get("version"));
        view.put("created_at", Rows.instant(row.get("created_at")));
        view.put("updated_at", Rows.instant(row.get("updated_at")));
        view.put("capabilities", Map.of("edit", edit, "edit_content", edit && !archived, "archive",
                edit && !isDefault, "delete", edit && !isDefault));
        return view;
    }
}
