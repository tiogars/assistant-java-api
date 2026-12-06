package fr.tiogars.domaintemplate.api.tasks;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import fr.tiogars.domaintemplate.api.execution.Executions;
import fr.tiogars.domaintemplate.api.execution.Pages;
import fr.tiogars.domaintemplate.api.support.Access;
import fr.tiogars.domaintemplate.api.support.Body;
import fr.tiogars.domaintemplate.api.support.Http;
import tools.jackson.databind.JsonNode;

/** Task resources of a workspace (docs: api/taches-executions). */
@RestController
@RequestMapping("/api/v1/workspaces/{workspaceId}/tasks")
public class TaskController {
    private final TaskService tasks;
    private final Access access;
    private final Pages pages;
    private final Executions executions;

    public TaskController(TaskService tasks, Access access, Pages pages, Executions executions) {
        this.tasks = tasks;
        this.access = access;
        this.pages = pages;
        this.executions = executions;
    }

    @GetMapping
    public ResponseEntity<Map<String, Object>> list(@PathVariable UUID workspaceId,
            @RequestParam(name = "project_id", required = false) UUID projectId,
            @RequestParam(required = false) Boolean enabled, @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) String cursor) {
        Access.Actor actor = access.require(workspaceId, Access.READER);
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("w", workspaceId);
        StringBuilder sql = new StringBuilder("SELECT " + TaskService.COLUMNS
                + " FROM task WHERE workspace_id = :w AND deleted_at IS NULL");
        if (projectId != null) {
            sql.append(" AND project_id = :p");
            params.put("p", projectId);
        }
        if (enabled != null) {
            sql.append(" AND enabled = :enabled");
            params.put("enabled", enabled);
        }
        boolean canEdit = actor.atLeast(Access.EDITOR);
        return Http.ok(pages.page(sql.toString(), params, limit, cursor,
                "tasks|" + workspaceId + "|" + projectId + "|" + enabled, row -> tasks.view(row, canEdit)));
    }

    @PostMapping
    public ResponseEntity<Map<String, Object>> create(@PathVariable UUID workspaceId,
            @RequestBody(required = false) JsonNode body) {
        Access.Actor actor = access.require(workspaceId, Access.EDITOR);
        Map<String, Object> task = tasks.create(workspaceId, actor, body);
        return Http.created("/api/v1/workspaces/" + workspaceId + "/tasks/" + task.get("id"), task);
    }

    @GetMapping("/{taskId}")
    public ResponseEntity<Map<String, Object>> get(@PathVariable UUID workspaceId, @PathVariable UUID taskId) {
        Access.Actor actor = access.require(workspaceId, Access.READER);
        Map<String, Object> view = tasks.view(tasks.load(workspaceId, taskId, false), actor.atLeast(Access.EDITOR));
        view.put("recent_executions", tasks.recentExecutions(workspaceId, taskId));
        return Http.ok(view);
    }

    @PatchMapping("/{taskId}")
    public ResponseEntity<Map<String, Object>> update(@PathVariable UUID workspaceId, @PathVariable UUID taskId,
            @RequestHeader(name = "If-Match", required = false) String ifMatch,
            @RequestBody(required = false) JsonNode body) {
        Access.Actor actor = access.require(workspaceId, Access.EDITOR);
        return Http.ok(tasks.update(workspaceId, taskId, Http.ifMatch(ifMatch), actor, body));
    }

    @DeleteMapping("/{taskId}")
    public ResponseEntity<Void> delete(@PathVariable UUID workspaceId, @PathVariable UUID taskId,
            @RequestHeader(name = "If-Match", required = false) String ifMatch) {
        Access.Actor actor = access.require(workspaceId, Access.EDITOR);
        tasks.delete(workspaceId, taskId, Http.ifMatch(ifMatch), actor);
        return Http.noContent();
    }

    @PostMapping("/{taskId}/schedule-preview")
    public ResponseEntity<Map<String, Object>> preview(@PathVariable UUID workspaceId, @PathVariable UUID taskId,
            @RequestBody(required = false) JsonNode body) {
        access.require(workspaceId, Access.READER);
        tasks.load(workspaceId, taskId, false);
        return ResponseEntity.ok(tasks.preview(body, Instant.now()));
    }

    @PostMapping("/{taskId}/runs")
    public ResponseEntity<Map<String, Object>> run(@PathVariable UUID workspaceId, @PathVariable UUID taskId,
            @RequestBody(required = false) JsonNode body) {
        Body.of(body);
        Access.Actor actor = access.require(workspaceId, Access.EDITOR);
        UUID execution = tasks.run(workspaceId, taskId, actor);
        return Http.accepted("/api/v1/workspaces/" + workspaceId + "/executions/" + execution,
                executions.view(executions.find(workspaceId, execution)));
    }
}
