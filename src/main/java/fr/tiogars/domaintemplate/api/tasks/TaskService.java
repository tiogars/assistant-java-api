package fr.tiogars.domaintemplate.api.tasks;

import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.FormatStyle;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import fr.tiogars.domaintemplate.api.ai.AiGate;
import fr.tiogars.domaintemplate.api.execution.Executions;
import fr.tiogars.domaintemplate.api.support.Access;
import fr.tiogars.domaintemplate.api.support.ApiProblem;
import fr.tiogars.domaintemplate.api.support.Audit;
import fr.tiogars.domaintemplate.api.support.Body;
import fr.tiogars.domaintemplate.api.support.Http;
import fr.tiogars.domaintemplate.api.support.Rows;
import tools.jackson.databind.JsonNode;

/** Tasks, their schedule and manual runs (docs: api/taches-executions, RG-10..13). */
@Service
public class TaskService {
    public static final String MANUAL_REMINDER = "manual_reminder";
    public static final Set<String> KINDS = Set.of(MANUAL_REMINDER, "ai_summary", "ai_extract");
    public static final String EXECUTION_KIND = "task";
    static final String COLUMNS = """
            id, workspace_id, project_id, name, kind, instructions, config, enabled, schedule, next_run_at,
            run_as_account_id, version, created_at, updated_at""";
    private static final String CONFIG = "config";
    private static final String SCHEDULE = "schedule";
    private static final String LOOKBACK = "lookback_days";
    private static final DateTimeFormatter LABEL = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.FULL,
            FormatStyle.SHORT).withLocale(Locale.FRANCE);

    private final JdbcClient jdbc;
    private final Rows rows;
    private final Executions executions;
    private final AiGate aiGate;
    private final Audit audit;

    public TaskService(JdbcClient jdbc, Rows rows, Executions executions, AiGate aiGate, Audit audit) {
        this.jdbc = jdbc;
        this.rows = rows;
        this.executions = executions;
        this.aiGate = aiGate;
        this.audit = audit;
    }

    public static boolean isAi(String kind) {
        return !MANUAL_REMINDER.equals(kind);
    }

    /** Live task of the workspace or 404. */
    public Map<String, Object> load(UUID workspaceId, UUID taskId, boolean lock) {
        List<Map<String, Object>> found = jdbc.sql("SELECT " + COLUMNS + " FROM task WHERE id = :id "
                + "AND workspace_id = :w AND deleted_at IS NULL" + (lock ? " FOR UPDATE" : ""))
                .param("id", taskId).param("w", workspaceId).query().listOfRows();
        if (found.isEmpty()) {
            throw ApiProblem.notFound();
        }
        return found.get(0);
    }

    @Transactional
    public Map<String, Object> create(UUID workspaceId, Access.Actor actor, JsonNode json) {
        Body body = Body.of(json, "project_id", "name", "kind", "instructions", CONFIG, "enabled", SCHEDULE);
        UUID projectId = body.uuid("project_id", false);
        if (projectId == null) {
            projectId = jdbc.sql("SELECT default_project_id FROM workspace WHERE id = :w").param("w", workspaceId)
                    .query(UUID.class).single();
        }
        String name = body.string("name", 1, 120, true);
        String kind = body.choice("kind", KINDS, true);
        String instructions = body.string("instructions", 0, 4000, false);
        JsonNode config = config(kind, body.get(CONFIG));
        boolean enabled = !Boolean.FALSE.equals(body.bool("enabled", false));
        ScheduleCalculator.Schedule schedule = body.has(SCHEDULE) && !body.isNull(SCHEDULE)
                ? ScheduleCalculator.parse(body.get(SCHEDULE)) : null;
        requireActiveProject(workspaceId, projectId, "project_id");
        if (isAi(kind)) {
            aiGate.verdict(workspaceId, actor.accountId(), AiGate.AI_PROCESSING)
                    .filter(problem -> "AI_DISABLED".equals(problem.code())).ifPresent(problem -> {
                        throw problem;
                    });
        }
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO task (id, workspace_id, project_id, name, kind, instructions, config, enabled, schedule,
                    next_run_at, run_as_account_id, created_by)
                VALUES (:id, :w, :p, :name, :kind, :instructions, CAST(:config AS jsonb), :enabled,
                    CAST(:schedule AS jsonb), :next, :a, :a)""")
                .param("id", id).param("w", workspaceId).param("p", projectId).param("name", name)
                .param("kind", kind).param("instructions", instructions == null ? "" : instructions)
                .param("config", config.toString()).param("enabled", enabled)
                .param(SCHEDULE, schedule == null ? null : rows.text(schedule.toMap()))
                .param("next", Rows.timestamp(nextRun(enabled, schedule, Instant.now())))
                .param("a", actor.accountId()).update();
        audit.record(workspaceId, actor.accountId(), "task.create", "task", id, Map.of("kind", kind));
        return view(load(workspaceId, id, false), true);
    }

    @Transactional
    public Map<String, Object> update(UUID workspaceId, UUID taskId, long expected, Access.Actor actor,
            JsonNode json) {
        Body body = Body.of(json, "name", "kind", "instructions", CONFIG, "enabled", SCHEDULE);
        Map<String, Object> task = load(workspaceId, taskId, true);
        requireActiveProject(workspaceId, (UUID) task.get("project_id"), "project_id");
        long version = Rows.number(task.get("version"));
        if (version != expected) {
            throw Http.conflict(version);
        }
        String kind = (String) task.get("kind");
        String requestedKind = body.string("kind", 1, 64, false);
        if (requestedKind != null && !requestedKind.equals(kind)) {
            throw ApiProblem.validation("kind", "IMMUTABLE", "Le type d'une tâche ne peut pas être modifié.");
        }
        String name = body.has("name") ? body.string("name", 1, 120, true) : (String) task.get("name");
        String instructions = body.has("instructions") ? body.string("instructions", 0, 4000, false)
                : (String) task.get("instructions");
        JsonNode config = body.has(CONFIG) ? config(kind, body.get(CONFIG)) : rows.json(task.get(CONFIG));
        boolean enabled = body.has("enabled") ? body.bool("enabled", true) : (Boolean) task.get("enabled");
        ScheduleCalculator.Schedule schedule = body.has(SCHEDULE)
                ? (body.isNull(SCHEDULE) ? null : ScheduleCalculator.parse(body.get(SCHEDULE)))
                : ScheduleCalculator.stored(rows.json(task.get(SCHEDULE)));
        jdbc.sql("""
                UPDATE task SET name = :name, instructions = :instructions, config = CAST(:config AS jsonb),
                    enabled = :enabled, schedule = CAST(:schedule AS jsonb), next_run_at = :next,
                    version = version + 1, updated_at = now()
                WHERE id = :id AND version = :v""")
                .param("name", name).param("instructions", instructions == null ? "" : instructions)
                .param("config", config.toString()).param("enabled", enabled)
                .param(SCHEDULE, schedule == null ? null : rows.text(schedule.toMap()))
                .param("next", Rows.timestamp(nextRun(enabled, schedule, Instant.now())))
                .param("id", taskId).param("v", version).update();
        audit.record(workspaceId, actor.accountId(), "task.update", "task", taskId, Map.of());
        return view(load(workspaceId, taskId, false), true);
    }

    /** Suspends the task, puts it in the trash and cancels its pending work. */
    @Transactional
    public void delete(UUID workspaceId, UUID taskId, long expected, Access.Actor actor) {
        Map<String, Object> task = load(workspaceId, taskId, true);
        long version = Rows.number(task.get("version"));
        if (version != expected) {
            throw Http.conflict(version);
        }
        jdbc.sql("""
                UPDATE task SET deleted_at = now(), trash_batch = :batch, enabled = false, next_run_at = NULL,
                    version = version + 1, updated_at = now() WHERE id = :id""")
                .param("batch", UUID.randomUUID()).param("id", taskId).update();
        jdbc.sql("UPDATE execution SET cancel_requested_at = now() WHERE task_id = :t AND state = 'running'")
                .param("t", taskId).update();
        List<UUID> queued = jdbc.sql("""
                UPDATE execution SET state = 'cancelled', cancel_requested_at = now(), finished_at = now()
                WHERE task_id = :t AND state = 'queued' RETURNING id""").param("t", taskId).query(UUID.class)
                .list();
        queued.forEach(id -> executions.event(id, "state", Map.of("state", "cancelled")));
        audit.record(workspaceId, actor.accountId(), "task.delete", "task", taskId, Map.of());
    }

    /** Next three occurrences of a candidate schedule, without any write. */
    public Map<String, Object> preview(JsonNode json, Instant now) {
        Body body = Body.of(json, SCHEDULE);
        if (!body.has(SCHEDULE) || body.isNull(SCHEDULE)) {
            throw ApiProblem.validation(SCHEDULE, "REQUIRED", "Champ requis : schedule.");
        }
        ScheduleCalculator.Schedule schedule = ScheduleCalculator.parse(body.get(SCHEDULE));
        List<Map<String, Object>> occurrences = new ArrayList<>();
        Instant cursor = now;
        for (int index = 0; index < 3; index++) {
            cursor = ScheduleCalculator.next(schedule, cursor);
            ZonedDateTime local = cursor.atZone(schedule.zone());
            Map<String, Object> occurrence = new LinkedHashMap<>();
            occurrence.put("at", cursor);
            occurrence.put("local", local.toOffsetDateTime().toString());
            occurrence.put("label", LABEL.format(local) + " (" + schedule.zone().getId() + ")");
            occurrences.add(occurrence);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put(SCHEDULE, schedule.toMap());
        result.put("occurrences", occurrences);
        return result;
    }

    /** Manual run: returns the new or the already active execution (RG-10). */
    @Transactional
    public UUID run(UUID workspaceId, UUID taskId, Access.Actor actor) {
        Map<String, Object> task = load(workspaceId, taskId, true);
        if (!Boolean.TRUE.equals(task.get("enabled"))) {
            throw ApiProblem.invalidState("La tâche est suspendue.");
        }
        return enqueue(task, actor.accountId(), "manual", null, 1);
    }

    /** Enqueues a run of {@code task} or returns its active execution. */
    public UUID enqueue(Map<String, Object> task, UUID requestedBy, String trigger, UUID retryOf, int attempt) {
        UUID workspaceId = (UUID) task.get("workspace_id");
        UUID projectId = (UUID) task.get("project_id");
        UUID taskId = (UUID) task.get("id");
        requireActiveProject(workspaceId, projectId, "project_id");
        if (isAi((String) task.get("kind"))) {
            aiGate.require(workspaceId, requestedBy, AiGate.AI_PROCESSING);
        }
        Executions.Request request = new Executions.Request(workspaceId, projectId, taskId, null, requestedBy,
                EXECUTION_KIND, trigger, null, rows.mapper().createObjectNode(), retryOf, attempt);
        return executions.enqueueUnique(request).or(() -> executions.active(taskId))
                .orElseThrow(() -> ApiProblem.invalidState("Exécution concurrente ; réessayez."));
    }

    public List<Map<String, Object>> recentExecutions(UUID workspaceId, UUID taskId) {
        return jdbc.sql("SELECT " + Executions.COLUMNS + " FROM execution WHERE workspace_id = :w AND task_id = :t "
                + "ORDER BY created_at DESC, id DESC LIMIT 5")
                .param("w", workspaceId).param("t", taskId).query().listOfRows().stream().map(executions::view)
                .toList();
    }

    public Map<String, Object> view(Map<String, Object> row, boolean canEdit) {
        Map<String, Object> view = new LinkedHashMap<>();
        for (String column : List.of("id", "workspace_id", "project_id", "name", "kind", "instructions")) {
            view.put(column, row.get(column));
        }
        view.put(CONFIG, rows.json(row.get(CONFIG)));
        view.put("enabled", row.get("enabled"));
        view.put(SCHEDULE, rows.json(row.get(SCHEDULE)));
        view.put("run_as_account_id", row.get("run_as_account_id"));
        view.put("next_run_at", Rows.instant(row.get("next_run_at")));
        view.put("version", row.get("version"));
        view.put("created_at", Rows.instant(row.get("created_at")));
        view.put("updated_at", Rows.instant(row.get("updated_at")));
        view.put("capabilities", Map.of("edit", canEdit, "delete", canEdit, "run", canEdit));
        return view;
    }

    static Instant nextRun(boolean enabled, ScheduleCalculator.Schedule schedule, Instant now) {
        return enabled && schedule != null && schedule.enabled() ? ScheduleCalculator.next(schedule, now) : null;
    }

    public void validateProposal(JsonNode json, String existingKind, boolean create) {
        Body body = Body.of(json, "name", "kind", "instructions", CONFIG, "enabled", SCHEDULE);
        body.string("name", 1, 120, create);
        String kind = body.choice("kind", KINDS, create);
        if (existingKind != null && kind != null && !existingKind.equals(kind)) {
            throw ApiProblem.validation("kind", "IMMUTABLE", "Le type d'une tâche ne peut pas être modifié.");
        }
        body.string("instructions", 0, 4000, false);
        body.bool("enabled", false);
        config(kind == null ? existingKind : kind, body.get(CONFIG));
        if (body.has(SCHEDULE) && !body.isNull(SCHEDULE)) {
            ScheduleCalculator.parse(body.get(SCHEDULE));
        }
    }

    private void requireActiveProject(UUID workspaceId, UUID projectId, String path) {
        List<Map<String, Object>> project = jdbc.sql(
                "SELECT archived_at FROM project WHERE id = :p AND workspace_id = :w AND deleted_at IS NULL")
                .param("p", projectId).param("w", workspaceId).query().listOfRows();
        if (project.isEmpty()) {
            throw ApiProblem.validation(path, "NOT_FOUND", "Projet introuvable dans cet espace.");
        }
        if (project.get(0).get("archived_at") != null) {
            throw new ApiProblem(409, "PROJECT_ARCHIVED", "Le projet est archivé.");
        }
    }

    private JsonNode config(String kind, JsonNode value) {
        if (value != null && !value.isNull() && !value.isObject()) {
            throw ApiProblem.validation(CONFIG, "TYPE", "config doit être un objet.");
        }
        boolean empty = value == null || value.isNull() || value.isEmpty();
        if (!isAi(kind)) {
            if (!empty) {
                throw ApiProblem.validation(CONFIG, "INVALID", "Un rappel manuel n'accepte aucune configuration.");
            }
            return rows.mapper().createObjectNode();
        }
        if (!empty) {
            for (String name : value.propertyNames()) {
                if (!LOOKBACK.equals(name)) {
                    throw ApiProblem.validation(CONFIG + "." + name, "UNKNOWN_FIELD", "Champ inconnu : " + name + ".");
                }
            }
        }
        Long lookback = empty ? null : Body.integer(value, LOOKBACK, CONFIG + "." + LOOKBACK, 1, 90, false);
        return rows.mapper().createObjectNode().put(LOOKBACK, lookback == null ? 7 : lookback);
    }
}
