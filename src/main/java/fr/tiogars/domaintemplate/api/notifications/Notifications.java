package fr.tiogars.domaintemplate.api.notifications;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import fr.tiogars.domaintemplate.api.support.Rows;
import tools.jackson.databind.JsonNode;

/**
 * Account notifications of a workspace. Only identifiers are stored; the text is derived at render time
 * from the current state so that a revoked or deleted title is never revealed.
 */
@Service
public class Notifications {
    public static final String TASK_DUE = "task_due";
    public static final String TASK_COMPLETED = "task_completed";
    public static final String TASK_FAILED = "task_failed";
    public static final String TASK_MISSED = "task_missed";
    public static final String PROPOSAL_READY = "proposal_ready";
    public static final String EXECUTION_FAILED = "execution_failed";
    static final String COLUMNS = "id, workspace_id, account_id, execution_id, task_id, kind, data, read_at, "
            + "created_at";

    private final JdbcClient jdbc;
    private final Rows rows;

    public Notifications(JdbcClient jdbc, Rows rows) {
        this.jdbc = jdbc;
        this.rows = rows;
    }

    public UUID create(UUID workspaceId, UUID accountId, UUID executionId, UUID taskId, String kind,
            Map<String, Object> data) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO notification (id, workspace_id, account_id, execution_id, task_id, kind, data)
                VALUES (:id, :w, :a, :e, :t, :kind, CAST(:data AS jsonb))""")
                .param("id", id).param("w", workspaceId).param("a", accountId).param("e", executionId)
                .param("t", taskId).param("kind", kind).param("data", rows.text(data)).update();
        return id;
    }

    public Map<String, Object> view(Map<String, Object> row) {
        JsonNode data = rows.json(row.get("data"));
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", row.get("id"));
        view.put("workspace_id", row.get("workspace_id"));
        view.put("kind", row.get("kind"));
        view.put("execution_id", row.get("execution_id"));
        view.put("task_id", row.get("task_id"));
        view.put("proposal_id", data != null && data.path("proposal_id").isString()
                ? data.get("proposal_id").stringValue() : null);
        view.put("text", text((String) row.get("kind"), (UUID) row.get("workspace_id"), (UUID) row.get("task_id"),
                data));
        view.put("read_at", Rows.instant(row.get("read_at")));
        view.put("created_at", Rows.instant(row.get("created_at")));
        view.put("capabilities", Map.of("read", row.get("read_at") == null, "delete", true));
        return view;
    }

    private String text(String kind, UUID workspaceId, UUID taskId, JsonNode data) {
        String task = taskName(workspaceId, taskId);
        String named = task == null ? "" : " « " + task + " »";
        return switch (kind) {
            case TASK_DUE -> task == null ? "Rappel de tâche." : "Rappel :" + named + ".";
            case TASK_COMPLETED -> "Tâche" + named + " terminée.";
            case TASK_FAILED -> "Échec de la tâche" + named + ".";
            case TASK_MISSED -> (data == null ? 1 : data.path("count").asInt(1))
                    + " occurrence(s) manquée(s) pour la tâche" + named + ".";
            case PROPOSAL_READY -> "Une proposition est prête à être relue.";
            case EXECUTION_FAILED -> "Un traitement a échoué.";
            default -> "Notification.";
        };
    }

    private String taskName(UUID workspaceId, UUID taskId) {
        if (taskId == null) {
            return null;
        }
        List<String> names = jdbc.sql(
                "SELECT name FROM task WHERE id = :t AND workspace_id = :w AND deleted_at IS NULL")
                .param("t", taskId).param("w", workspaceId).query(String.class).list();
        return names.isEmpty() ? null : names.get(0);
    }
}
