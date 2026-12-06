package fr.tiogars.domaintemplate.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import fr.tiogars.domaintemplate.api.content.NoteStore;
import fr.tiogars.domaintemplate.api.execution.ExecutionWorker;
import fr.tiogars.domaintemplate.api.execution.RetentionJob;
import fr.tiogars.domaintemplate.api.tasks.TaskScheduler;
import tools.jackson.databind.JsonNode;

/** Tasks, scheduling, executions (worker, SSE, cancel/retry), notifications, proposals and retention. */
class ExecutionApiTest extends ApiIntegrationTest {
    private static final String MANUAL = "{\"name\":\"Rappel\",\"kind\":\"manual_reminder\",\"config\":{}}";

    @Autowired
    private ExecutionWorker worker;

    @Autowired
    private TaskScheduler scheduler;

    @Autowired
    private RetentionJob retention;

    @Autowired
    private NoteStore notes;

    @Test
    void tasksCrudAndSchedulePreview() throws Exception {
        UUID w = freshWorkspace();
        Response created = call("POST", w(w) + "/tasks", """
                {"name":"Bilan","kind":"manual_reminder","config":{},"schedule":{"frequency":"weekly",
                "weekdays":[5],"local_time":"18:00","timezone":"Europe/Paris"}}""");
        assertEquals(201, created.status(), created.raw().body());
        String id = created.json().get("id").asString();
        assertNotNull(created.json().get("next_run_at").asString(null));
        assertEquals("\"1\"", created.header("ETag"));
        assertEquals(defaultProject(w).toString(), created.json().get("project_id").asString());

        Response invalid = call("POST", w(w) + "/tasks", """
                {"name":"X","kind":"manual_reminder","config":{},"schedule":{"frequency":"daily","weekdays":[1],
                "local_time":"25:00","timezone":"Mars/Olympus"}}""");
        assertEquals(422, invalid.status(), invalid.raw().body());
        assertEquals(422, call("POST", w(w) + "/tasks",
                "{\"name\":\"X\",\"kind\":\"manual_reminder\",\"config\":{\"lookback_days\":3}}").status());

        Response list = call("GET", w(w) + "/tasks?enabled=true", null);
        assertEquals(1, list.json().get("items").size());

        Response patched = call("PATCH", w(w) + "/tasks/" + id, "{\"name\":\"Bilan hebdo\",\"schedule\":null}",
                "\"1\"");
        assertEquals(200, patched.status(), patched.raw().body());
        assertTrue(patched.json().get("next_run_at").isNull());
        assertEquals(412, call("PATCH", w(w) + "/tasks/" + id, "{\"name\":\"Y\"}", "\"1\"").status());
        Response immutable = call("PATCH", w(w) + "/tasks/" + id, "{\"kind\":\"ai_summary\"}", "\"2\"");
        assertEquals("IMMUTABLE", immutable.json().get("errors").get(0).get("code").asString());

        Response preview = call("POST", w(w) + "/tasks/" + id + "/schedule-preview", """
                {"schedule":{"frequency":"daily","local_time":"02:30","timezone":"Europe/Paris"}}""");
        assertEquals(200, preview.status(), preview.raw().body());
        assertEquals(3, preview.json().get("occurrences").size());
        assertTrue(preview.json().get("occurrences").get(0).get("label").asString().contains("Europe/Paris"));

        Response got = call("GET", w(w) + "/tasks/" + id, null);
        assertTrue(got.json().get("recent_executions").isArray());
        assertEquals(204, call("DELETE", w(w) + "/tasks/" + id, null, "\"2\"").status());
        assertEquals(404, call("GET", w(w) + "/tasks/" + id, null).status());
    }

    @Test
    void schedulerCatchesUpOnlyTheLatestOccurrenceAcrossDst() throws Exception {
        UUID w = freshWorkspace();
        Response created = call("POST", w(w) + "/tasks", """
                {"name":"Matin","kind":"manual_reminder","config":{},"schedule":{"frequency":"daily",
                "local_time":"08:00","timezone":"Europe/Paris"}}""");
        UUID taskId = UUID.fromString(created.json().get("id").asString());
        // Outage from Friday 27 March 2026 08:00 Paris (CET) until Sunday 29 March 11:00 (CEST).
        jdbc.update("UPDATE task SET next_run_at = ? WHERE id = ?",
                Timestamp.from(Instant.parse("2026-03-27T07:00:00Z")), taskId);
        scheduler.tick(Instant.parse("2026-03-29T09:00:00Z"));

        List<UUID> queued = jdbc.queryForList("SELECT id FROM execution WHERE task_id = ? AND state = 'queued' "
                + "AND scheduled_for = ?", UUID.class, taskId, Timestamp.from(Instant.parse("2026-03-29T06:00:00Z")));
        assertEquals(1, queued.size());
        assertEquals(2, jdbc.queryForObject("SELECT count(*) FROM execution WHERE task_id = ? AND state = 'failed' "
                + "AND error->>'code' = 'OCCURRENCE_MISSED'", Integer.class, taskId));
        assertEquals(Instant.parse("2026-03-30T06:00:00Z"), jdbc.queryForObject(
                "SELECT next_run_at FROM task WHERE id = ?", Timestamp.class, taskId).toInstant());

        assertTrue(worker.run(queued.get(0)));
        Response notifications = call("GET", w(w) + "/notifications", null);
        List<String> kinds = notifications.json().get("items").valueStream().map(n -> n.get("kind").asString())
                .toList();
        assertTrue(kinds.contains("task_due"), kinds.toString());
        assertTrue(kinds.contains("task_missed"), kinds.toString());

        scheduler.tick(Instant.parse("2026-03-29T09:00:00Z"));
        assertEquals(3, jdbc.queryForObject("SELECT count(*) FROM execution WHERE task_id = ?", Integer.class,
                taskId));
    }

    @Test
    void runNowWorkerNotificationsAndEvents() throws Exception {
        UUID w = freshWorkspace();
        String taskId = call("POST", w(w) + "/tasks", MANUAL).json().get("id").asString();
        Response run = call("POST", w(w) + "/tasks/" + taskId + "/runs", "{}");
        assertEquals(202, run.status(), run.raw().body());
        assertEquals("queued", run.json().get("state").asString());
        String executionId = run.json().get("id").asString();
        assertTrue(run.header("Location").endsWith("/executions/" + executionId));
        assertEquals(executionId, call("POST", w(w) + "/tasks/" + taskId + "/runs", "{}").json().get("id")
                .asString(), "one active execution per task");

        assertTrue(worker.run(UUID.fromString(executionId)));
        Response execution = call("GET", w(w) + "/executions/" + executionId, null);
        assertEquals("succeeded", execution.json().get("state").asString());
        assertEquals("manual_reminder", execution.json().get("result").get("kind").asString());
        assertEquals(1, call("GET", w(w) + "/executions?task_id=" + taskId + "&state=succeeded", null).json()
                .get("items").size());

        HttpResponse<String> events = client.send(HttpRequest.newBuilder(URI.create(url(w(w) + "/executions/"
                + executionId + "/events"))).header("Accept", "text/event-stream").timeout(Duration.ofSeconds(10))
                .GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, events.statusCode());
        assertTrue(events.body().contains("event:state"), events.body());
        assertTrue(events.body().contains("event:completed"), events.body());
        jdbc.update("UPDATE execution SET event_floor = 1000000000 WHERE id = ?", UUID.fromString(executionId));
        HttpResponse<String> expired = client.send(HttpRequest.newBuilder(URI.create(url(w(w) + "/executions/"
                + executionId + "/events"))).header("Accept", "text/event-stream, application/problem+json")
                .header("Last-Event-ID", "1").timeout(Duration.ofSeconds(10)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(409, expired.statusCode());
        assertTrue(expired.body().contains("EVENT_CURSOR_EXPIRED"), expired.body());

        Response unread = call("GET", w(w) + "/notifications?unread=true", null);
        JsonNode notification = unread.json().get("items").get(0);
        assertEquals("task_due", notification.get("kind").asString());
        assertEquals(executionId, notification.get("execution_id").asString());
        Response read = call("POST", w(w) + "/notifications/" + notification.get("id").asString() + "/read", "{}");
        assertEquals(200, read.status(), read.raw().body());
        assertFalse(read.json().get("read_at").isNull());
        assertEquals(0, call("GET", w(w) + "/notifications?unread=true", null).json().get("items").size());
        assertEquals(200, call("POST", w(w) + "/notifications/read-all", "{}").status());
        assertEquals(204, call("DELETE", w(w) + "/notifications/" + notification.get("id").asString(), null)
                .status());
        assertEquals(0, call("GET", w(w) + "/notifications", null).json().get("items").size());
    }

    @Test
    void cancelAndRetryRules() throws Exception {
        UUID w = freshWorkspace();
        String taskId = call("POST", w(w) + "/tasks", MANUAL).json().get("id").asString();
        String first = call("POST", w(w) + "/tasks/" + taskId + "/runs", "{}").json().get("id").asString();
        Response cancelled = call("POST", w(w) + "/executions/" + first + "/cancel", "{}");
        assertEquals(200, cancelled.status(), cancelled.raw().body());
        assertEquals("cancelled", cancelled.json().get("state").asString());
        assertEquals("INVALID_STATE", call("POST", w(w) + "/executions/" + first + "/cancel", "{}").code());

        Response retry = call("POST", w(w) + "/executions/" + first + "/retry", "{}");
        assertEquals(202, retry.status(), retry.raw().body());
        assertEquals(2, retry.json().get("attempt").asInt());
        assertEquals(first, retry.json().get("retry_of_execution_id").asString());
        String second = retry.json().get("id").asString();
        assertTrue(worker.run(UUID.fromString(second)));
        assertEquals("INVALID_STATE", call("POST", w(w) + "/executions/" + second + "/retry", "{}").code());

        UUID failed = UUID.randomUUID();
        jdbc.update("INSERT INTO execution (id, workspace_id, project_id, task_id, requested_by, kind, trigger, "
                + "state, error) VALUES (?, ?, ?, ?, ?, 'task', 'schedule', 'failed', "
                + "'{\"code\":\"OCCURRENCE_MISSED\",\"retryable\":false}'::jsonb)", failed, w, defaultProject(w),
                UUID.fromString(taskId), accountId());
        assertEquals("INVALID_STATE", call("POST", w(w) + "/executions/" + failed + "/retry", "{}").code());
        assertEquals(404, call("GET", w(w) + "/executions/" + UUID.randomUUID(), null).status());
    }

    @Test
    void aiTasksAndProposalsRequireConsent() throws Exception {
        UUID w = freshWorkspace();
        Response task = call("POST", w(w) + "/tasks",
                "{\"name\":\"Résumé\",\"kind\":\"ai_summary\",\"config\":{\"lookback_days\":7}}");
        assertEquals(403, task.status(), task.raw().body());
        assertEquals("AI_DISABLED", task.code());
        UUID note = note(w, "Note");
        Response generate = call("POST", w(w) + "/notes/" + note + "/proposals", "{\"intent\":\"improve\"}", "\"1\"");
        assertEquals(403, generate.status(), generate.raw().body());
        assertEquals("AI_DISABLED", generate.code());
        assertEquals(412, call("POST", w(w) + "/notes/" + note + "/proposals", "{}", "\"9\"").status());
    }

    @Test
    void proposalAcceptUndoAndReject() throws Exception {
        UUID w = freshWorkspace();
        UUID note = note(w, "Brouillon");
        UUID proposal = proposal(w, note, 1, "Version propre");

        Response got = call("GET", w(w) + "/proposals/" + proposal, null);
        assertEquals(200, got.status(), got.raw().body());
        assertEquals("pending", got.json().get("state").asString());
        assertTrue(got.json().get("diff").toString().contains("Version propre"));
        assertEquals(1, call("GET", w(w) + "/proposals?state=pending", null).json().get("items").size());

        assertEquals(412, call("POST", w(w) + "/proposals/" + proposal + "/accept",
                "{\"expected_target_version\":2}").status());
        Response accepted = call("POST", w(w) + "/proposals/" + proposal + "/accept",
                "{\"expected_target_version\":1}");
        assertEquals(200, accepted.status(), accepted.raw().body());
        assertEquals(2, accepted.json().get("result_version").asInt());
        assertEquals(accepted.json(), call("POST", w(w) + "/proposals/" + proposal + "/accept",
                "{\"expected_target_version\":1}").json(), "accepting twice returns the same result");
        assertEquals("Version propre", jdbc.queryForObject("SELECT title FROM note WHERE id = ?", String.class, note));
        assertEquals("ai", jdbc.queryForObject("SELECT origin FROM note_revision WHERE note_id = ? AND revision_no = 2",
                String.class, note));
        assertEquals("INVALID_STATE", call("POST", w(w) + "/proposals/" + proposal + "/reject", "{}").code());

        Response undone = call("POST", w(w) + "/proposals/" + proposal + "/undo", "{\"expected_target_version\":2}");
        assertEquals(200, undone.status(), undone.raw().body());
        assertEquals(3, undone.json().get("version").asInt());
        assertEquals("Brouillon", jdbc.queryForObject("SELECT title FROM note WHERE id = ?", String.class, note));

        UUID stale = proposal(w, note, 1, "Trop tard");
        Response staleAccept = call("POST", w(w) + "/proposals/" + stale + "/accept", "{\"expected_target_version\":3}");
        assertEquals("PROPOSAL_STALE", staleAccept.code(), staleAccept.raw().body());
        assertEquals("stale", jdbc.queryForObject("SELECT state FROM proposal WHERE id = ?", String.class, stale));

        UUID rejected = proposal(w, note, 3, "Non merci");
        Response reject = call("POST", w(w) + "/proposals/" + rejected + "/reject", "{\"reason\":\"Hors sujet\"}");
        assertEquals("rejected", reject.json().get("state").asString());
        assertEquals("Hors sujet", reject.json().get("reject_reason").asString());
        assertEquals(200, call("POST", w(w) + "/proposals/" + rejected + "/reject", "{}").status());
    }

    @Test
    void projectDeletionCancelsItsExecutions() throws Exception {
        UUID w = freshWorkspace();
        String project = call("POST", w(w) + "/projects", "{\"name\":\"Éphémère\"}").json().get("id").asString();
        String taskId = call("POST", w(w) + "/tasks", "{\"name\":\"Rappel\",\"kind\":\"manual_reminder\","
                + "\"project_id\":\"" + project + "\",\"config\":{}}").json().get("id").asString();
        String execution = call("POST", w(w) + "/tasks/" + taskId + "/runs", "{}").json().get("id").asString();
        Response deleted = call("DELETE", w(w) + "/projects/" + project, null);
        assertEquals(204, deleted.status(), deleted.raw().body());
        assertTrue(worker.run(UUID.fromString(execution)));
        assertEquals("cancelled", jdbc.queryForObject("SELECT state FROM execution WHERE id = ?", String.class,
                UUID.fromString(execution)));
    }

    @Test
    void createNoteProposalAcceptAndUndo() throws Exception {
        UUID w = freshWorkspace();
        UUID proposal = UUID.randomUUID();
        jdbc.update("INSERT INTO proposal (id, workspace_id, project_id, execution_id, operation, patch, sources, "
                + "rationale, state, expires_at) VALUES (?, ?, ?, ?, 'create_note', ?::jsonb, '[]', 'Synthèse', "
                + "'pending', now() + interval '7 days')", proposal, w, defaultProject(w), UUID.randomUUID(),
                "{\"title\":\"Synthèse\",\"blocks\":[{\"id\":\"" + UUID.randomUUID()
                        + "\",\"type\":\"text\",\"text\":\"Résumé\"}]}");
        Response accepted = call("POST", w(w) + "/proposals/" + proposal + "/accept",
                "{\"expected_target_version\":null}");
        assertEquals(200, accepted.status(), accepted.raw().body());
        UUID created = UUID.fromString(accepted.json().get("note_id").asString());
        assertEquals(1, accepted.json().get("result_version").asInt());
        Response undone = call("POST", w(w) + "/proposals/" + proposal + "/undo", "{\"expected_target_version\":1}");
        assertEquals(200, undone.status(), undone.raw().body());
        assertNotNull(jdbc.queryForObject("SELECT deleted_at FROM note WHERE id = ?", Timestamp.class, created));
    }

    @Test
    void retentionPurgesExpiredData() throws Exception {
        UUID w = freshWorkspace();
        UUID project = defaultProject(w);
        UUID trashed = note(w, "Corbeille");
        jdbc.update("UPDATE note SET deleted_at = now() - interval '31 days' WHERE id = ?", trashed);
        UUID kept = note(w, "Récente");
        jdbc.update("UPDATE note SET deleted_at = now() - interval '2 days' WHERE id = ?", kept);
        UUID expiring = proposal(w, kept, 1, "Expirée");
        jdbc.update("UPDATE proposal SET expires_at = now() - interval '1 minute' WHERE id = ?", expiring);
        UUID old = UUID.randomUUID();
        jdbc.update("INSERT INTO execution (id, workspace_id, project_id, requested_by, kind, trigger, state, "
                + "created_at, finished_at) VALUES (?, ?, ?, ?, 'note_improvement', 'manual', 'succeeded', "
                + "now() - interval '100 days', now() - interval '100 days')", old, w, project, accountId());
        UUID recent = UUID.randomUUID();
        jdbc.update("INSERT INTO execution (id, workspace_id, project_id, requested_by, kind, trigger, state) "
                + "VALUES (?, ?, ?, ?, 'note_improvement', 'manual', 'succeeded')", recent, w, project, accountId());
        jdbc.update("INSERT INTO execution_event (execution_id, type, payload, created_at) VALUES "
                + "(?, 'delta', '{}', now() - interval '20 minutes'), (?, 'completed', '{}', now())", recent, recent);
        long purgedEvent = jdbc.queryForObject("SELECT min(id) FROM execution_event WHERE execution_id = ?",
                Long.class, recent);
        UUID notification = UUID.randomUUID();
        jdbc.update("INSERT INTO notification (id, workspace_id, account_id, kind, data, created_at) VALUES "
                + "(?, ?, ?, 'task_due', '{}', now() - interval '40 days')", notification, w, accountId());

        retention.purge(Instant.now());

        assertEquals(0, count("note", trashed));
        assertEquals(1, count("note", kept));
        assertEquals("expired", jdbc.queryForObject("SELECT state FROM proposal WHERE id = ?", String.class,
                expiring));
        assertEquals(0, count("execution", old));
        assertEquals(1, count("execution", recent));
        assertEquals(0, count("notification", notification));
        assertEquals(purgedEvent, jdbc.queryForObject("SELECT event_floor FROM execution WHERE id = ?", Long.class,
                recent));
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM execution_event WHERE execution_id = ?",
                Integer.class, recent));
    }

    private int count(String table, UUID id) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table + " WHERE id = ?", Integer.class, id);
    }

    private UUID note(UUID workspaceId, String title) {
        return notes.create(workspaceId, new NoteStore.NoteState(defaultProject(workspaceId), null, title,
                mapper.readTree("[{\"id\":\"" + UUID.randomUUID() + "\",\"type\":\"text\",\"text\":\"Ligne une\\n"
                        + "ligne deux\"}]"), List.of()), accountId(), "manual", null);
    }

    private UUID proposal(UUID workspaceId, UUID noteId, long baseVersion, String title) {
        UUID id = UUID.randomUUID();
        String blocks = jdbc.queryForObject("SELECT blocks::text FROM note WHERE id = ?", String.class, noteId);
        jdbc.update("INSERT INTO proposal (id, workspace_id, project_id, execution_id, operation, target_note_id, "
                + "base_version, patch, sources, rationale, confidence, state, expires_at) VALUES (?, ?, ?, ?, "
                + "'update_note', ?, ?, ?::jsonb, '[]', 'Clarté', 0.8, 'pending', now() + interval '7 days')", id,
                workspaceId, defaultProject(workspaceId), UUID.randomUUID(), noteId, baseVersion,
                "{\"title\":\"" + title + "\",\"blocks\":" + blocks + "}");
        return id;
    }
}
