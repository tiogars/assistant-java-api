package fr.tiogars.domaintemplate.api.execution;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import fr.tiogars.domaintemplate.api.support.ApiProblem;
import fr.tiogars.domaintemplate.api.support.Rows;
import tools.jackson.databind.JsonNode;

/** Shared queue of asynchronous executions (persisted in PostgreSQL, consumed by the worker). */
@Service
public class Executions {
    public static final String COLUMNS = """
            id, workspace_id, project_id, task_id, source_message_id, requested_by, kind, trigger, scheduled_for,
            state, attempt, progress, input, result, error, retry_of_execution_id, event_floor, created_at,
            started_at, finished_at, cancel_requested_at""";

    private final JdbcClient jdbc;
    private final Rows rows;

    public Executions(JdbcClient jdbc, Rows rows) {
        this.jdbc = jdbc;
        this.rows = rows;
    }

    /** Parameters of a new queued execution. */
    public record Request(UUID workspaceId, UUID projectId, UUID taskId, UUID sourceMessageId, UUID requestedBy,
            String kind, String trigger, Instant scheduledFor, JsonNode input, UUID retryOf, int attempt) {

        public static Request of(UUID workspaceId, UUID projectId, UUID requestedBy, String kind, String trigger,
                JsonNode input) {
            return new Request(workspaceId, projectId, null, null, requestedBy, kind, trigger, null, input, null, 1);
        }

        public Request forTask(UUID task, Instant scheduled) {
            return new Request(workspaceId, projectId, task, sourceMessageId, requestedBy, kind, trigger, scheduled,
                    input, retryOf, attempt);
        }

        public Request forMessage(UUID message) {
            return new Request(workspaceId, projectId, taskId, message, requestedBy, kind, trigger, scheduledFor,
                    input, retryOf, attempt);
        }

        public Request retrying(UUID previous, int nextAttempt) {
            return new Request(workspaceId, projectId, taskId, sourceMessageId, requestedBy, kind, trigger, null,
                    input, previous, nextAttempt);
        }
    }

    public UUID enqueue(Request request) {
        UUID id = UUID.randomUUID();
        insert(id, request, "");
        event(id, "state", Map.of("state", "queued"));
        return id;
    }

    /**
     * Enqueues unless a unique index refuses it (one active execution per task, one execution per scheduled
     * occurrence); returns empty instead of failing the surrounding transaction.
     */
    public Optional<UUID> enqueueUnique(Request request) {
        UUID id = UUID.randomUUID();
        if (insert(id, request, " ON CONFLICT DO NOTHING") == 0) {
            return Optional.empty();
        }
        event(id, "state", Map.of("state", "queued"));
        return Optional.of(id);
    }

    private int insert(UUID id, Request request, String conflict) {
        return jdbc.sql("""
                INSERT INTO execution (id, workspace_id, project_id, task_id, source_message_id, requested_by, kind,
                    trigger, scheduled_for, state, attempt, input, retry_of_execution_id)
                VALUES (:id, :w, :p, :t, :m, :a, :kind, :trigger, :scheduled, 'queued', :attempt,
                    CAST(:input AS jsonb), :retry)""" + conflict)
                .param("id", id).param("w", request.workspaceId()).param("p", request.projectId())
                .param("t", request.taskId()).param("m", request.sourceMessageId())
                .param("a", request.requestedBy()).param("kind", request.kind()).param("trigger", request.trigger())
                .param("scheduled", Rows.timestamp(request.scheduledFor())).param("attempt", request.attempt())
                .param("input", request.input() == null ? "{}" : request.input().toString())
                .param("retry", request.retryOf()).update();
    }

    /** Active (queued or running) execution of a task, if any (RG-10). */
    public Optional<UUID> active(UUID taskId) {
        return jdbc.sql("SELECT id FROM execution WHERE task_id = :t AND state IN ('queued', 'running')")
                .param("t", taskId).query(UUID.class).optional();
    }

    public void event(UUID executionId, String type, Object payload) {
        jdbc.sql("INSERT INTO execution_event (execution_id, type, payload) VALUES (:e, :t, CAST(:p AS jsonb))")
                .param("e", executionId).param("t", type).param("p", rows.text(payload)).update();
    }

    public void progress(UUID executionId, int percent) {
        jdbc.sql("UPDATE execution SET progress = :p WHERE id = :id").param("p", percent).param("id", executionId)
                .update();
        event(executionId, "progress", Map.of("progress", percent));
    }

    /** Throws when a cancellation was requested, so that the handler stops before committing a result. */
    public void checkCancelled(UUID executionId) {
        Boolean requested = jdbc.sql("""
                SELECT e.cancel_requested_at IS NOT NULL OR p.deleted_at IS NOT NULL
                FROM execution e LEFT JOIN project p ON p.id = e.project_id WHERE e.id = :id""")
                .param("id", executionId).query(Boolean.class).optional().orElse(Boolean.TRUE);
        if (requested) {
            throw new CancelledException();
        }
    }

    /**
     * Requests cancellation of every queued or running execution of a project (project moved to the trash).
     * The worker closes queued ones and running handlers stop at their next {@link #checkCancelled} call.
     */
    public int cancelForProject(UUID projectId) {
        return jdbc.sql("""
                UPDATE execution SET cancel_requested_at = now() WHERE project_id = :p
                    AND state IN ('queued', 'running') AND cancel_requested_at IS NULL""")
                .param("p", projectId).update();
    }

    /** Same as {@link #cancelForProject} for every project currently in the trash. */
    public int cancelForDeletedProjects() {
        return jdbc.sql("""
                UPDATE execution e SET cancel_requested_at = now() FROM project p
                WHERE p.id = e.project_id AND p.deleted_at IS NOT NULL
                    AND e.state IN ('queued', 'running') AND e.cancel_requested_at IS NULL""").update();
    }

    public Map<String, Object> find(UUID workspaceId, UUID executionId) {
        List<Map<String, Object>> found = jdbc.sql("SELECT " + COLUMNS
                + " FROM execution WHERE id = :id AND workspace_id = :w")
                .param("id", executionId).param("w", workspaceId).query().listOfRows();
        if (found.isEmpty()) {
            throw ApiProblem.notFound();
        }
        return found.get(0);
    }

    public Map<String, Object> view(Map<String, Object> row) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", row.get("id"));
        view.put("workspace_id", row.get("workspace_id"));
        view.put("project_id", row.get("project_id"));
        view.put("task_id", row.get("task_id"));
        view.put("source_message_id", row.get("source_message_id"));
        view.put("kind", row.get("kind"));
        view.put("trigger", row.get("trigger"));
        view.put("state", row.get("state"));
        view.put("attempt", row.get("attempt"));
        view.put("progress", row.get("progress"));
        view.put("result", rows.json(row.get("result")));
        view.put("error", rows.json(row.get("error")));
        view.put("retry_of_execution_id", row.get("retry_of_execution_id"));
        view.put("scheduled_for", Rows.instant(row.get("scheduled_for")));
        view.put("created_at", Rows.instant(row.get("created_at")));
        view.put("started_at", Rows.instant(row.get("started_at")));
        view.put("finished_at", Rows.instant(row.get("finished_at")));
        view.put("cancel_requested_at", Rows.instant(row.get("cancel_requested_at")));
        String state = (String) row.get("state");
        boolean active = "queued".equals(state) || "running".equals(state);
        view.put("capabilities", Map.of("cancel", active && row.get("cancel_requested_at") == null,
                "retry", "failed".equals(state) || "cancelled".equals(state)));
        return view;
    }

    /** Signals a cooperative cancellation to the worker. */
    public static class CancelledException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public CancelledException() {
            super("cancelled");
        }
    }
}
