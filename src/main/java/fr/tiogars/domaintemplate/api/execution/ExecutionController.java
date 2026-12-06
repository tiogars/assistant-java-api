package fr.tiogars.domaintemplate.api.execution;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import fr.tiogars.domaintemplate.api.ai.AiGate;
import fr.tiogars.domaintemplate.api.support.Access;
import fr.tiogars.domaintemplate.api.support.ApiProblem;
import fr.tiogars.domaintemplate.api.support.Body;
import fr.tiogars.domaintemplate.api.support.Http;
import fr.tiogars.domaintemplate.api.support.Rows;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import tools.jackson.databind.JsonNode;

/**
 * Executions of a workspace (docs: api/taches-executions). Executions tied to a conversation message are only
 * visible to their requester, like the conversation itself.
 */
@RestController
@RequestMapping("/api/v1/workspaces/{workspaceId}/executions")
public class ExecutionController {
    private static final Set<String> STATES = Set.of("queued", "running", "succeeded", "failed", "cancelled");
    private static final Set<String> AI_KINDS = Set.of("chat", "improve_prompt", "summary", "presentation",
            "diagram");
    private static final String STATE = "state";
    private static final String VISIBLE = " AND (source_message_id IS NULL OR requested_by = :me)";

    private final JdbcClient jdbc;
    private final Rows rows;
    private final Access access;
    private final Executions executions;
    private final Pages pages;
    private final ExecutionStream stream;
    private final AiGate aiGate;
    private final List<RetryPolicy> policies;

    public ExecutionController(JdbcClient jdbc, Rows rows, Access access, Executions executions, Pages pages,
            ExecutionStream stream, AiGate aiGate, List<RetryPolicy> policies) {
        this.jdbc = jdbc;
        this.rows = rows;
        this.access = access;
        this.executions = executions;
        this.pages = pages;
        this.stream = stream;
        this.aiGate = aiGate;
        this.policies = List.copyOf(policies);
    }

    @GetMapping
    public ResponseEntity<Map<String, Object>> list(@PathVariable UUID workspaceId,
            @RequestParam(name = "task_id", required = false) UUID taskId,
            @RequestParam(required = false) String state, @RequestParam(required = false) String kind,
            @RequestParam(required = false) Integer limit, @RequestParam(required = false) String cursor) {
        Access.Actor actor = access.require(workspaceId, Access.READER);
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("w", workspaceId);
        params.put("me", actor.accountId());
        StringBuilder sql = new StringBuilder("SELECT " + Executions.COLUMNS
                + " FROM execution WHERE workspace_id = :w" + VISIBLE);
        if (taskId != null) {
            sql.append(" AND task_id = :t");
            params.put("t", taskId);
        }
        if (state != null) {
            if (!STATES.contains(state)) {
                throw ApiProblem.validation(STATE, "ENUM", "État d'exécution inconnu.");
            }
            sql.append(" AND state = :state");
            params.put(STATE, state);
        }
        if (kind != null) {
            sql.append(" AND kind = :kind");
            params.put("kind", kind);
        }
        return Http.ok(pages.page(sql.toString(), params, limit, cursor,
                "executions|" + workspaceId + "|" + taskId + "|" + state + "|" + kind, executions::view));
    }

    @GetMapping("/{executionId}")
    public ResponseEntity<Map<String, Object>> get(@PathVariable UUID workspaceId, @PathVariable UUID executionId) {
        Access.Actor actor = access.require(workspaceId, Access.READER);
        return Http.ok(executions.view(visible(workspaceId, executionId, actor)));
    }

    @GetMapping(path = "/{executionId}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter events(@PathVariable UUID workspaceId, @PathVariable UUID executionId,
            @RequestHeader(name = "Last-Event-ID", required = false) String lastEventId, HttpServletRequest request) {
        Access.Actor actor = access.require(workspaceId, Access.READER);
        Map<String, Object> execution = visible(workspaceId, executionId, actor);
        long cursor = stream.cursor(execution, lastEventId);
        HttpSession session = request.getSession(false);
        return stream.open(executionId, cursor, new ExecutionStream.Subscriber(workspaceId, actor.accountId(),
                session == null ? null : session.getId()));
    }

    @PostMapping("/{executionId}/cancel")
    @Transactional
    public ResponseEntity<Map<String, Object>> cancel(@PathVariable UUID workspaceId,
            @PathVariable UUID executionId, @RequestBody(required = false) JsonNode body) {
        Body.of(body);
        Access.Actor actor = access.require(workspaceId, Access.READER);
        Map<String, Object> execution = lock(workspaceId, executionId, actor);
        String state = (String) execution.get(STATE);
        if ("queued".equals(state)) {
            jdbc.sql("""
                    UPDATE execution SET state = 'cancelled', cancel_requested_at = now(), finished_at = now()
                    WHERE id = :id""").param("id", executionId).update();
            executions.event(executionId, STATE, Map.of(STATE, "cancelled"));
        } else if ("running".equals(state)) {
            jdbc.sql("UPDATE execution SET cancel_requested_at = coalesce(cancel_requested_at, now()) WHERE id = :id")
                    .param("id", executionId).update();
        } else {
            throw ApiProblem.invalidState("L'exécution est terminée.");
        }
        return Http.ok(executions.view(executions.find(workspaceId, executionId)));
    }

    @PostMapping("/{executionId}/retry")
    @Transactional
    public ResponseEntity<Map<String, Object>> retry(@PathVariable UUID workspaceId,
            @PathVariable UUID executionId, @RequestBody(required = false) JsonNode body) {
        Body.of(body);
        Access.Actor actor = access.require(workspaceId, Access.READER);
        Map<String, Object> previous = lock(workspaceId, executionId, actor);
        String state = (String) previous.get(STATE);
        boolean retryable = "cancelled".equals(state)
                || "failed".equals(state) && rows.json(previous.get("error")).path("retryable").asBoolean(false);
        if (!retryable) {
            throw ApiProblem.invalidState("Seule une exécution annulée ou en échec temporaire peut être relancée.");
        }
        String kind = (String) previous.get("kind");
        UUID created = policies.stream().filter(policy -> policy.supports(kind)).findFirst()
                .map(policy -> policy.retry(previous, actor))
                .orElseGet(() -> requeue(previous, actor));
        return Http.accepted("/api/v1/workspaces/" + workspaceId + "/executions/" + created,
                executions.view(executions.find(workspaceId, created)));
    }

    private UUID requeue(Map<String, Object> previous, Access.Actor actor) {
        String kind = (String) previous.get("kind");
        if (AI_KINDS.contains(kind)) {
            aiGate.require((UUID) previous.get("workspace_id"), actor.accountId(), AiGate.AI_PROCESSING);
        } else if ("transcription".equals(kind)) {
            aiGate.require((UUID) previous.get("workspace_id"), actor.accountId(), AiGate.VOICE_PROCESSING);
        }
        return executions.enqueue(new Executions.Request((UUID) previous.get("workspace_id"),
                (UUID) previous.get("project_id"), (UUID) previous.get("task_id"),
                (UUID) previous.get("source_message_id"), actor.accountId(), kind, "manual", null,
                rows.json(previous.get("input")), (UUID) previous.get("id"),
                ((Number) previous.get("attempt")).intValue() + 1));
    }

    /** Cancel and retry need editor rights, or being the requester of the execution. */
    private Map<String, Object> lock(UUID workspaceId, UUID executionId, Access.Actor actor) {
        Map<String, Object> execution = visible(workspaceId, executionId, actor);
        if (!actor.atLeast(Access.EDITOR) && !actor.accountId().equals(execution.get("requested_by"))) {
            throw new ApiProblem(403, "INSUFFICIENT_ROLE", "Rôle insuffisant.");
        }
        jdbc.sql("SELECT id FROM execution WHERE id = :id FOR UPDATE").param("id", executionId).query().listOfRows();
        return executions.find(workspaceId, executionId);
    }

    private Map<String, Object> visible(UUID workspaceId, UUID executionId, Access.Actor actor) {
        Map<String, Object> execution = executions.find(workspaceId, executionId);
        if (execution.get("source_message_id") != null
                && !actor.accountId().equals(execution.get("requested_by"))) {
            throw ApiProblem.notFound();
        }
        return execution;
    }
}
