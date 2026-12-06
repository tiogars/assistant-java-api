package fr.tiogars.domaintemplate.api.execution;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import fr.tiogars.domaintemplate.api.notifications.Notifications;
import fr.tiogars.domaintemplate.api.support.Rows;
import tools.jackson.databind.JsonNode;

/**
 * Consumes the PostgreSQL execution queue: claims one queued execution with {@code FOR UPDATE SKIP LOCKED},
 * runs the matching {@link ExecutionHandler} outside any transaction (so that delta events are visible to SSE
 * clients while the job runs), then records the terminal state, its event and the user notification.
 */
@Component
public class ExecutionWorker {
    public static final String TASK_KIND = "task";
    public static final String NOTE_IMPROVEMENT_KIND = "note_improvement";
    private static final Logger LOG = LoggerFactory.getLogger(ExecutionWorker.class);
    private static final String STATE = "state";
    private static final String FAILED = "failed";
    private static final int MAX_PER_POLL = 20;

    private final JdbcClient jdbc;
    private final Rows rows;
    private final Executions executions;
    private final Notifications notifications;
    private final List<ExecutionHandler> handlers;
    private final TransactionTemplate transactions;
    private final boolean enabled;

    public ExecutionWorker(JdbcClient jdbc, Rows rows, Executions executions, Notifications notifications,
            List<ExecutionHandler> handlers, TransactionTemplate transactions,
            @Value("${app.workers.enabled:true}") boolean enabled) {
        this.jdbc = jdbc;
        this.rows = rows;
        this.executions = executions;
        this.notifications = notifications;
        this.handlers = List.copyOf(handlers);
        this.transactions = transactions;
        this.enabled = enabled;
    }

    @Scheduled(fixedDelayString = "${app.workers.poll-millis:1000}")
    public void poll() {
        if (!enabled) {
            return;
        }
        int processed = 0;
        while (processed < MAX_PER_POLL && runOnce()) {
            processed++;
        }
    }

    /** Claims and runs at most one queued execution; returns false when the queue is empty. */
    public boolean runOnce() {
        recoverLost();
        executions.cancelForDeletedProjects();
        if (cancelRequestedQueued()) {
            return true;
        }
        Optional<Map<String, Object>> claimed = claim("", null);
        claimed.ifPresent(this::execute);
        return claimed.isPresent();
    }

    /** Runs one specific queued execution (used by tests to stay independent of other queued work). */
    public boolean run(UUID executionId) {
        executions.cancelForDeletedProjects();
        Optional<UUID> cancelRequested = jdbc.sql("""
                SELECT id FROM execution WHERE id = :target AND state = 'queued' AND cancel_requested_at IS NOT NULL
                FOR UPDATE SKIP LOCKED""").param("target", executionId).query(UUID.class).optional();
        if (cancelRequested.isPresent()) {
            markCancelled(executionId);
            return true;
        }
        Optional<Map<String, Object>> claimed = claim(" AND id = :target", executionId);
        claimed.ifPresent(this::execute);
        return claimed.isPresent();
    }

    private Optional<Map<String, Object>> claim(String filter, UUID target) {
        JdbcClient.StatementSpec claim = jdbc.sql("""
                UPDATE execution SET state = 'running', started_at = now(), lease_until = now() + interval '15 minutes'
                WHERE id = (SELECT id FROM execution WHERE state = 'queued' AND cancel_requested_at IS NULL"""
                + filter + """
                 ORDER BY created_at, id LIMIT 1 FOR UPDATE SKIP LOCKED)
                RETURNING id, workspace_id, project_id, task_id, source_message_id, requested_by, kind, trigger,
                    input, attempt""");
        if (target != null) {
            claim = claim.param("target", target);
        }
        return claim.query().listOfRows().stream().findFirst();
    }

    private void execute(Map<String, Object> row) {
        ExecutionHandler.Job job = new ExecutionHandler.Job((UUID) row.get("id"), (UUID) row.get("workspace_id"),
                (UUID) row.get("project_id"), (UUID) row.get("task_id"), (UUID) row.get("source_message_id"),
                (UUID) row.get("requested_by"), (String) row.get("kind"), (String) row.get("trigger"),
                rows.json(row.get("input")), ((Number) row.get("attempt")).intValue());
        executions.event(job.id(), STATE, Map.of(STATE, "running"));
        dispatch(job);
    }

    private void dispatch(ExecutionHandler.Job job) {
        Optional<ExecutionHandler> handler = handlers.stream().filter(h -> h.supports(job.kind())).findFirst();
        if (handler.isEmpty()) {
            fail(job, new ExecutionFailure("UNSUPPORTED_KIND", false, "Type d'exécution non pris en charge."));
            return;
        }
        try {
            JsonNode result = handler.get().run(job);
            succeed(job, result);
        } catch (Executions.CancelledException cancelled) {
            cancel(job.id());
        } catch (ExecutionFailure failure) {
            fail(job, failure);
        } catch (RuntimeException unexpected) {
            LOG.error("Execution {} ({}) failed", job.id(), job.kind(), unexpected);
            fail(job, new ExecutionFailure("INTERNAL_ERROR", true, "Erreur interne pendant l'exécution."));
        }
    }

    private void succeed(ExecutionHandler.Job job, JsonNode result) {
        transactions.executeWithoutResult(status -> {
            if (!lockRunning(job.id())) {
                return;
            }
            jdbc.sql("""
                    UPDATE execution SET state = 'succeeded', result = CAST(:r AS jsonb), progress = 100,
                        finished_at = now(), lease_until = NULL WHERE id = :id""")
                    .param("r", result == null ? "{}" : result.toString()).param("id", job.id()).update();
            Map<String, Object> payload = new HashMap<>();
            payload.put(STATE, "succeeded");
            payload.put("result", result);
            executions.event(job.id(), "completed", payload);
            notifySuccess(job, result);
        });
    }

    private void fail(ExecutionHandler.Job job, ExecutionFailure failure) {
        transactions.executeWithoutResult(status -> {
            if (!lockRunning(job.id())) {
                return;
            }
            Map<String, Object> error = failure.view("job-" + job.id());
            jdbc.sql("""
                    UPDATE execution SET state = 'failed', error = CAST(:e AS jsonb), finished_at = now(),
                        lease_until = NULL WHERE id = :id""")
                    .param("e", rows.text(error)).param("id", job.id()).update();
            executions.event(job.id(), FAILED, Map.of(STATE, FAILED, "error", error));
            notifyFailure(job, error);
        });
    }

    private void cancel(UUID id) {
        transactions.executeWithoutResult(status -> {
            if (lockRunning(id)) {
                markCancelled(id);
            }
        });
    }

    private void markCancelled(UUID id) {
        jdbc.sql("UPDATE execution SET state = 'cancelled', finished_at = now(), lease_until = NULL WHERE id = :id")
                .param("id", id).update();
        executions.event(id, STATE, Map.of(STATE, "cancelled"));
    }

    private boolean lockRunning(UUID id) {
        return jdbc.sql("SELECT state FROM execution WHERE id = :id FOR UPDATE").param("id", id)
                .query(String.class).optional().filter("running"::equals).isPresent();
    }

    /** Queued executions whose cancellation was requested concurrently with an enqueue are closed here. */
    private boolean cancelRequestedQueued() {
        Optional<UUID> id = jdbc.sql("""
                SELECT id FROM execution WHERE state = 'queued' AND cancel_requested_at IS NOT NULL
                ORDER BY created_at LIMIT 1 FOR UPDATE SKIP LOCKED""").query(UUID.class).optional();
        id.ifPresent(this::markCancelled);
        return id.isPresent();
    }

    /** Executions whose worker died (lease expired) fail with a retryable error. */
    private void recoverLost() {
        List<UUID> lost = jdbc.sql("""
                UPDATE execution SET state = 'failed', finished_at = now(), lease_until = NULL,
                    error = CAST(:e AS jsonb)
                WHERE state = 'running' AND lease_until < now() RETURNING id""")
                .param("e", rows.text(Map.of("code", "WORKER_LOST", "retryable", true, "message",
                        "L'exécution a été interrompue (redémarrage du service).")))
                .query(UUID.class).list();
        for (UUID id : lost) {
            executions.event(id, FAILED, Map.of(STATE, FAILED));
        }
    }

    private void notifySuccess(ExecutionHandler.Job job, JsonNode result) {
        if (job.workspaceId() == null || job.requestedBy() == null) {
            return;
        }
        if (TASK_KIND.equals(job.kind())) {
            String kind = "manual_reminder".equals(result.path("kind").asString(""))
                    ? Notifications.TASK_DUE : Notifications.TASK_COMPLETED;
            notifications.create(job.workspaceId(), job.requestedBy(), job.id(), job.taskId(), kind, Map.of());
        } else if (NOTE_IMPROVEMENT_KIND.equals(job.kind())) {
            notifications.create(job.workspaceId(), job.requestedBy(), job.id(), null, Notifications.PROPOSAL_READY,
                    Map.of("proposal_id", result.path("proposal_id").asString("")));
        }
    }

    private void notifyFailure(ExecutionHandler.Job job, Map<String, Object> error) {
        if (job.workspaceId() == null || job.requestedBy() == null) {
            return;
        }
        if (TASK_KIND.equals(job.kind())) {
            notifications.create(job.workspaceId(), job.requestedBy(), job.id(), job.taskId(),
                    Notifications.TASK_FAILED, Map.of("code", error.get("code")));
        } else if (NOTE_IMPROVEMENT_KIND.equals(job.kind())) {
            notifications.create(job.workspaceId(), job.requestedBy(), job.id(), null,
                    Notifications.EXECUTION_FAILED, Map.of("code", error.get("code")));
        }
    }
}
