package fr.tiogars.domaintemplate.api.tasks;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import fr.tiogars.domaintemplate.api.execution.Executions;
import fr.tiogars.domaintemplate.api.notifications.Notifications;
import fr.tiogars.domaintemplate.api.support.Rows;

/**
 * Turns due schedules into executions (RG-11/12): after an outage, only the latest occurrence younger than
 * 24 h is caught up; older ones (and one refused because a run is still active) are recorded as missed.
 * Archived projects keep their schedule suspended (RG-03).
 */
@Component
public class TaskScheduler {
    static final int MAX_MISSED_RECORDED = 20;
    private static final Duration CATCH_UP = Duration.ofHours(24);

    private final JdbcClient jdbc;
    private final Rows rows;
    private final Executions executions;
    private final Notifications notifications;
    private final boolean enabled;

    public TaskScheduler(JdbcClient jdbc, Rows rows, Executions executions, Notifications notifications,
            @Value("${app.workers.enabled:true}") boolean enabled) {
        this.jdbc = jdbc;
        this.rows = rows;
        this.executions = executions;
        this.notifications = notifications;
        this.enabled = enabled;
    }

    @Scheduled(fixedDelayString = "${app.workers.scheduler-millis:30000}")
    public void scheduled() {
        if (enabled) {
            tick(Instant.now());
        }
    }

    /** Processes every schedule due at {@code now}; returns the number of executions enqueued. */
    @Transactional
    public int tick(Instant now) {
        List<Map<String, Object>> due = jdbc.sql("""
                SELECT t.id, t.workspace_id, t.project_id, t.schedule, t.next_run_at, t.run_as_account_id,
                    p.archived_at
                FROM task t JOIN project p ON p.id = t.project_id
                WHERE t.next_run_at <= :now AND t.deleted_at IS NULL AND t.enabled AND p.deleted_at IS NULL
                ORDER BY t.next_run_at LIMIT 200 FOR UPDATE OF t SKIP LOCKED""")
                .param("now", Rows.timestamp(now)).query().listOfRows();
        int enqueued = 0;
        for (Map<String, Object> task : due) {
            enqueued += process(task, now);
        }
        return enqueued;
    }

    private int process(Map<String, Object> task, Instant now) {
        UUID taskId = (UUID) task.get("id");
        ScheduleCalculator.Schedule schedule = ScheduleCalculator.stored(rows.json(task.get("schedule")));
        Instant next = TaskService.nextRun(true, schedule, now);
        jdbc.sql("UPDATE task SET next_run_at = :next WHERE id = :id").param("next", Rows.timestamp(next))
                .param("id", taskId).update();
        if (schedule == null || !schedule.enabled() || task.get("archived_at") != null) {
            return 0;
        }
        Instant first = Rows.instant(task.get("next_run_at"));
        List<Instant> occurrences = new ArrayList<>();
        occurrences.add(first);
        occurrences.addAll(ScheduleCalculator.between(schedule, first, now, MAX_MISSED_RECORDED + 1));
        Instant latest = occurrences.remove(occurrences.size() - 1);
        UUID runAs = (UUID) task.get("run_as_account_id");
        Optional<UUID> execution = Optional.empty();
        if (Duration.between(latest, now).compareTo(CATCH_UP) < 0) {
            execution = executions.enqueueUnique(new Executions.Request((UUID) task.get("workspace_id"),
                    (UUID) task.get("project_id"), taskId, null, runAs, TaskService.EXECUTION_KIND, "schedule",
                    latest, rows.mapper().createObjectNode(), null, 1));
        }
        if (execution.isEmpty()) {
            occurrences.add(latest);
        }
        List<Instant> missed = occurrences.size() > MAX_MISSED_RECORDED
                ? occurrences.subList(occurrences.size() - MAX_MISSED_RECORDED, occurrences.size()) : occurrences;
        int recorded = 0;
        for (Instant occurrence : missed) {
            recorded += missed(task, occurrence);
        }
        if (recorded > 0) {
            notifications.create((UUID) task.get("workspace_id"), runAs, null, taskId, Notifications.TASK_MISSED,
                    Map.of("count", recorded));
        }
        return execution.isPresent() ? 1 : 0;
    }

    private int missed(Map<String, Object> task, Instant occurrence) {
        return jdbc.sql("""
                INSERT INTO execution (id, workspace_id, project_id, task_id, requested_by, kind, trigger,
                    scheduled_for, state, error, finished_at)
                VALUES (:id, :w, :p, :t, :a, :kind, 'schedule', :at, 'failed', CAST(:error AS jsonb), now())
                ON CONFLICT DO NOTHING""")
                .param("id", UUID.randomUUID()).param("w", task.get("workspace_id"))
                .param("p", task.get("project_id")).param("t", task.get("id"))
                .param("a", task.get("run_as_account_id")).param("kind", TaskService.EXECUTION_KIND)
                .param("at", Rows.timestamp(occurrence))
                .param("error", rows.text(Map.of("code", "OCCURRENCE_MISSED", "retryable", false, "message",
                        "Occurrence manquée : le service était indisponible ou une exécution était active.")))
                .update();
    }
}
