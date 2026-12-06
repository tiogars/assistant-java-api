package fr.tiogars.domaintemplate.api.execution;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import fr.tiogars.domaintemplate.api.support.Rows;

/**
 * Applies the retention periods of docs: conception/donnees/retention for non-binary data. Files, uploads,
 * transcriptions and privacy export archives (and their quota accounting) belong to
 * {@link fr.tiogars.domaintemplate.api.files.FileRetention}.
 */
@Component
public class RetentionJob {
    static final Duration TRASH = Duration.ofDays(30);
    static final Duration REVIEWED_PROPOSALS = Duration.ofDays(30);
    static final Duration EXECUTIONS = Duration.ofDays(90);
    static final Duration NOTIFICATIONS = Duration.ofDays(30);
    static final Duration AUDIT = Duration.ofDays(180);
    static final Duration EVENTS = Duration.ofMinutes(15);
    private static final String LIMIT = "limit";

    private final JdbcClient jdbc;
    private final boolean enabled;

    public RetentionJob(JdbcClient jdbc, @Value("${app.workers.enabled:true}") boolean enabled) {
        this.jdbc = jdbc;
        this.enabled = enabled;
    }

    @Scheduled(fixedDelayString = "${app.workers.retention-millis:3600000}")
    public void scheduled() {
        if (enabled) {
            purge(Instant.now());
        }
    }

    /** Runs every retention rule as of {@code now}; returns the number of rows affected per rule. */
    @Transactional
    public Map<String, Integer> purge(Instant now) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        Map<String, Object> at = Map.of("now", Rows.timestamp(now), "trash", Rows.timestamp(now.minus(TRASH)));
        for (String table : List.of("note", "task", "conversation", "project")) {
            counts.put("trash_" + table, update("DELETE FROM " + table + " WHERE deleted_at < :trash", at));
        }
        counts.put("proposals_expired", update(
                "UPDATE proposal SET state = 'expired' WHERE state = 'pending' AND expires_at <= :now", at));
        counts.put("proposals_purged", update("""
                DELETE FROM proposal WHERE state IN ('rejected', 'stale', 'expired')
                    AND coalesce(reviewed_at, expires_at, created_at) < :limit""",
                Map.of(LIMIT, Rows.timestamp(now.minus(REVIEWED_PROPOSALS)))));
        counts.put("executions", update("""
                DELETE FROM execution e WHERE e.state IN ('succeeded', 'failed', 'cancelled')
                    AND coalesce(e.finished_at, e.created_at) < :limit
                    AND NOT EXISTS (SELECT 1 FROM artifact a WHERE a.execution_id = e.id)""",
                Map.of(LIMIT, Rows.timestamp(now.minus(EXECUTIONS)))));
        counts.put("notifications", update("DELETE FROM notification WHERE created_at < :limit",
                Map.of(LIMIT, Rows.timestamp(now.minus(NOTIFICATIONS)))));
        counts.put("audit", update("DELETE FROM audit_event WHERE created_at < :limit",
                Map.of(LIMIT, Rows.timestamp(now.minus(AUDIT)))));
        counts.put("idempotency", update("DELETE FROM idempotency_record WHERE expires_at <= :now", at));
        counts.put("execution_events", update("""
                WITH gone AS (
                    DELETE FROM execution_event WHERE created_at < :limit RETURNING execution_id, id)
                UPDATE execution e SET event_floor = GREATEST(e.event_floor, g.floor)
                FROM (SELECT execution_id, max(id) AS floor FROM gone GROUP BY execution_id) g
                WHERE e.id = g.execution_id""", Map.of(LIMIT, Rows.timestamp(now.minus(EVENTS)))));
        return counts;
    }

    private int update(String sql, Map<String, Object> params) {
        JdbcClient.StatementSpec statement = jdbc.sql(sql);
        for (Map.Entry<String, Object> entry : params.entrySet()) {
            if (sql.contains(":" + entry.getKey())) {
                statement = statement.param(entry.getKey(), entry.getValue());
            }
        }
        return statement.update();
    }
}
