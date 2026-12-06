package fr.tiogars.domaintemplate.api.execution;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import fr.tiogars.domaintemplate.api.support.ApiProblem;
import fr.tiogars.domaintemplate.api.support.Rows;
import jakarta.annotation.PreDestroy;

/**
 * Server-sent events of one execution: replays the retained events after {@code Last-Event-ID}, then polls
 * new ones until a terminal event. Session and membership are re-checked every 30 s; a revocation closes the
 * stream.
 */
@Component
public class ExecutionStream {
    static final Set<String> TERMINAL_STATES = Set.of("succeeded", "failed", "cancelled");
    private static final Duration TIMEOUT = Duration.ofMinutes(30);
    private static final Duration RECHECK = Duration.ofSeconds(30);
    private static final long POLL_MILLIS = 300;

    private final JdbcClient jdbc;
    private final Rows rows;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    public ExecutionStream(JdbcClient jdbc, Rows rows) {
        this.jdbc = jdbc;
        this.rows = rows;
    }

    /** Subscriber identity captured on the request thread. */
    public record Subscriber(UUID workspaceId, UUID accountId, String sessionId) {
    }

    /** Validates the cursor against the purge floor before the response is committed. */
    public long cursor(Map<String, Object> execution, String lastEventId) {
        long cursor = 0;
        if (lastEventId != null && !lastEventId.isBlank()) {
            try {
                cursor = Long.parseLong(lastEventId.strip());
            } catch (NumberFormatException exception) {
                throw ApiProblem.validation("Last-Event-ID", "INVALID_CURSOR", "Identifiant d'événement invalide.");
            }
            if (cursor < 0) {
                throw ApiProblem.validation("Last-Event-ID", "INVALID_CURSOR", "Identifiant d'événement invalide.");
            }
        }
        long floor = Rows.number(execution.get("event_floor"));
        if (cursor > 0 && cursor < floor) {
            throw new ApiProblem(409, "EVENT_CURSOR_EXPIRED",
                    "Les événements demandés ont expiré ; rechargez l'exécution.");
        }
        return cursor;
    }

    public SseEmitter open(UUID executionId, long cursor, Subscriber subscriber) {
        SseEmitter emitter = new SseEmitter(TIMEOUT.toMillis());
        executor.execute(() -> stream(emitter, executionId, cursor, subscriber));
        return emitter;
    }

    @PreDestroy
    void shutdown() {
        executor.shutdownNow();
    }

    private void stream(SseEmitter emitter, UUID executionId, long start, Subscriber subscriber) {
        long last = start;
        Instant deadline = Instant.now().plus(TIMEOUT);
        Instant nextCheck = Instant.now().plus(RECHECK);
        try {
            while (Instant.now().isBefore(deadline)) {
                List<Map<String, Object>> events = jdbc.sql("""
                        SELECT id, type, payload FROM execution_event WHERE execution_id = :e AND id > :last
                        ORDER BY id LIMIT 100""").param("e", executionId).param("last", last).query().listOfRows();
                boolean terminal = false;
                for (Map<String, Object> event : events) {
                    last = Rows.number(event.get("id"));
                    String type = (String) event.get("type");
                    String payload = rows.text(rows.json(event.get("payload")));
                    emitter.send(SseEmitter.event().id(Long.toString(last)).name(type).data(payload));
                    terminal |= isTerminal(type, rows.json(event.get("payload")).path("state").asString(""));
                }
                if (terminal || events.isEmpty() && finished(executionId)) {
                    break;
                }
                if (Instant.now().isAfter(nextCheck)) {
                    if (!authorized(subscriber)) {
                        break;
                    }
                    nextCheck = Instant.now().plus(RECHECK);
                }
                if (events.isEmpty()) {
                    Thread.sleep(POLL_MILLIS);
                }
            }
            emitter.complete();
        } catch (IOException | IllegalStateException disconnected) {
            emitter.completeWithError(disconnected);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            emitter.complete();
        } catch (DataAccessException failure) {
            emitter.completeWithError(failure);
        }
    }

    private static boolean isTerminal(String type, String state) {
        return "completed".equals(type) || "failed".equals(type) || TERMINAL_STATES.contains(state);
    }

    private boolean finished(UUID executionId) {
        return jdbc.sql("SELECT state FROM execution WHERE id = :id").param("id", executionId).query(String.class)
                .optional().map(TERMINAL_STATES::contains).orElse(Boolean.TRUE);
    }

    private boolean authorized(Subscriber subscriber) {
        Boolean member = jdbc.sql("""
                SELECT count(*) > 0 FROM membership
                WHERE workspace_id = :w AND account_id = :a AND state = 'active'""")
                .param("w", subscriber.workspaceId()).param("a", subscriber.accountId()).query(Boolean.class)
                .single();
        return member && sessionAlive(subscriber.sessionId());
    }

    private boolean sessionAlive(String sessionId) {
        if (sessionId == null) {
            return true;
        }
        try {
            return jdbc.sql("SELECT count(*) > 0 FROM spring_session WHERE session_id = :s AND expiry_time > :now")
                    .param("s", sessionId).param("now", System.currentTimeMillis()).query(Boolean.class).single();
        } catch (DataAccessException unavailable) {
            return true;
        }
    }
}
