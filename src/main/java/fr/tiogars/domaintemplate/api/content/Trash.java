package fr.tiogars.domaintemplate.api.content;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import fr.tiogars.domaintemplate.api.support.Access;
import fr.tiogars.domaintemplate.api.support.ApiProblem;
import fr.tiogars.domaintemplate.api.support.Audit;
import fr.tiogars.domaintemplate.api.support.Rows;

/** Trash: deleted notes, projects, conversations and tasks stay restorable 30 days, then are purged. */
@Service
public class Trash {
    public static final Duration RETENTION = Duration.ofDays(30);
    private static final Logger LOG = LoggerFactory.getLogger(Trash.class);
    private static final String WINDOW = "now() - interval '30 days'";
    private static final String PROJECTS = "projects";
    private static final Map<String, String> TABLES = Map.of("notes", "note", PROJECTS, "project",
            "conversations", "conversation", "tasks", "task");
    private static final String ITEMS = """
            SELECT * FROM (
                SELECT 'notes' AS type, n.id, n.title, n.project_id, n.deleted_at AS created_at
                FROM note n JOIN project p ON p.id = n.project_id
                WHERE n.workspace_id = :w AND n.deleted_at IS NOT NULL AND p.deleted_at IS NULL
                UNION ALL
                SELECT 'projects', p.id, p.name, NULL::uuid, p.deleted_at FROM project p
                WHERE p.workspace_id = :w AND p.deleted_at IS NOT NULL
                UNION ALL
                SELECT 'conversations', c.id, c.title, c.project_id, c.deleted_at
                FROM conversation c JOIN project p ON p.id = c.project_id
                WHERE c.workspace_id = :w AND c.deleted_at IS NOT NULL AND p.deleted_at IS NULL
                UNION ALL
                SELECT 'tasks', t.id, t.name, t.project_id, t.deleted_at
                FROM task t JOIN project p ON p.id = t.project_id
                WHERE t.workspace_id = :w AND t.deleted_at IS NOT NULL AND p.deleted_at IS NULL
            ) t WHERE t.created_at > """ + WINDOW;

    private final JdbcClient jdbc;
    private final Access access;
    private final Audit audit;
    private final Pages pages;

    public Trash(JdbcClient jdbc, Access access, Audit audit, Pages pages) {
        this.jdbc = jdbc;
        this.access = access;
        this.audit = audit;
        this.pages = pages;
    }

    public Map<String, Object> list(UUID workspaceId, String type, Integer limit, String cursor) {
        access.require(workspaceId, Access.READER);
        Pages.Query query = new Pages.Query(ITEMS, "t.created_at", "t.id").param("w", workspaceId);
        if (type != null) {
            table(type);
            query = new Pages.Query(ITEMS + " AND t.type = :type", "t.created_at", "t.id").param("w", workspaceId)
                    .param("type", type);
        }
        return pages.page(query, limit, cursor, "trash|" + workspaceId + "|" + type, Trash::view);
    }

    /** Restores an object (a project with its whole deletion batch); its parent project must be live. */
    @Transactional
    public Map<String, Object> restore(UUID workspaceId, String type, UUID id) {
        Access.Actor actor = access.require(workspaceId, Access.EDITOR);
        String table = table(type);
        String parent = PROJECTS.equals(type) ? "NULL::uuid" : "project_id";
        Map<String, Object> row = jdbc.sql("SELECT trash_batch, " + parent + " AS project_id FROM " + table
                + " WHERE id = :id AND workspace_id = :w AND deleted_at > " + WINDOW + " FOR UPDATE")
                .param("id", id).param("w", workspaceId).query().listOfRows().stream().findFirst()
                .orElseThrow(ApiProblem::notFound);
        if (PROJECTS.equals(type)) {
            UUID batch = (UUID) row.get("trash_batch");
            for (String child : List.of("note", "conversation", "task")) {
                jdbc.sql("UPDATE " + child + " SET deleted_at = NULL, trash_batch = NULL, version = version + 1, "
                        + "updated_at = now() WHERE workspace_id = :w AND project_id = :p AND trash_batch = :b")
                        .param("w", workspaceId).param("p", id).param("b", batch).update();
            }
        } else {
            boolean parentLive = jdbc.sql("SELECT count(*) FROM project WHERE id = :p AND deleted_at IS NULL")
                    .param("p", row.get("project_id")).query(Long.class).single() > 0;
            if (!parentLive) {
                throw ApiProblem.invalidState("Le projet parent est dans la corbeille ; restaurez-le d'abord.")
                        .with("project_id", row.get("project_id"));
            }
        }
        jdbc.sql("UPDATE " + table + " SET deleted_at = NULL, trash_batch = NULL, version = version + 1, "
                + "updated_at = now() WHERE id = :id").param("id", id).update();
        // Restored tasks stay suspended until explicitly re-enabled.
        jdbc.sql("UPDATE task SET enabled = false, next_run_at = NULL WHERE workspace_id = :w AND (id = :id "
                + "OR project_id = :id) AND enabled").param("w", workspaceId).param("id", id).update();
        audit.record(workspaceId, actor.accountId(), table + ".restored", table, id, Map.of());
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("type", type);
        view.put("id", id);
        view.put("restored", true);
        return view;
    }

    /** Physically deletes objects kept longer than the retention; children cascade. */
    @Transactional
    public int purgeExpired() {
        int purged = 0;
        for (String table : List.of("note", "conversation", "task", "project")) {
            purged += jdbc.sql("DELETE FROM " + table + " WHERE deleted_at IS NOT NULL AND deleted_at <= " + WINDOW)
                    .update();
        }
        return purged;
    }

    private static String table(String type) {
        String table = TABLES.get(type);
        if (table == null) {
            throw ApiProblem.validation("type", "INVALID", "type doit valoir notes, projects, conversations ou tasks.");
        }
        return table;
    }

    private static Map<String, Object> view(Map<String, Object> row) {
        Instant deleted = Rows.instant(row.get("created_at"));
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("type", row.get("type"));
        view.put("id", row.get("id"));
        view.put("title", row.get("title"));
        view.put("project_id", row.get("project_id"));
        view.put("deleted_at", deleted);
        view.put("purge_at", deleted.plus(RETENTION));
        return view;
    }

    /** Scheduled purge, active with the background workers. */
    @Service
    @ConditionalOnProperty(name = "app.workers.enabled", havingValue = "true", matchIfMissing = true)
    public static class Purger {
        private final Trash trash;

        public Purger(Trash trash) {
            this.trash = trash;
        }

        @Scheduled(fixedDelayString = "${app.workers.retention-millis:3600000}")
        public void purge() {
            int purged = trash.purgeExpired();
            if (purged > 0) {
                LOG.info("Trash purge removed {} expired objects", purged);
            }
        }
    }
}
