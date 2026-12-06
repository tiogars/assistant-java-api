package fr.tiogars.domaintemplate.api.notifications;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import fr.tiogars.domaintemplate.api.execution.Pages;
import fr.tiogars.domaintemplate.api.support.Access;
import fr.tiogars.domaintemplate.api.support.ApiProblem;
import fr.tiogars.domaintemplate.api.support.Body;
import fr.tiogars.domaintemplate.api.support.Http;
import tools.jackson.databind.JsonNode;

/** Notifications of the current account in a workspace (docs: api/taches-executions). */
@RestController
@RequestMapping("/api/v1/workspaces/{workspaceId}/notifications")
public class NotificationController {
    private final JdbcClient jdbc;
    private final Access access;
    private final Pages pages;
    private final Notifications notifications;

    public NotificationController(JdbcClient jdbc, Access access, Pages pages, Notifications notifications) {
        this.jdbc = jdbc;
        this.access = access;
        this.pages = pages;
        this.notifications = notifications;
    }

    @GetMapping
    public ResponseEntity<Map<String, Object>> list(@PathVariable UUID workspaceId,
            @RequestParam(required = false) Boolean unread, @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) String cursor) {
        Access.Actor actor = access.require(workspaceId, Access.READER);
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("w", workspaceId);
        params.put("a", actor.accountId());
        String sql = "SELECT " + Notifications.COLUMNS + " FROM notification WHERE workspace_id = :w "
                + "AND account_id = :a" + (Boolean.TRUE.equals(unread) ? " AND read_at IS NULL" : "");
        return Http.ok(pages.page(sql, params, limit, cursor, "notifications|" + workspaceId + "|"
                + actor.accountId() + "|" + unread, notifications::view));
    }

    @PostMapping("/{notificationId}/read")
    public ResponseEntity<Map<String, Object>> read(@PathVariable UUID workspaceId,
            @PathVariable UUID notificationId, @RequestBody(required = false) JsonNode body) {
        Body.of(body);
        Access.Actor actor = access.require(workspaceId, Access.READER);
        jdbc.sql("""
                UPDATE notification SET read_at = coalesce(read_at, now())
                WHERE id = :id AND workspace_id = :w AND account_id = :a""")
                .param("id", notificationId).param("w", workspaceId).param("a", actor.accountId()).update();
        return Http.ok(notifications.view(load(workspaceId, notificationId, actor)));
    }

    @PostMapping("/read-all")
    public ResponseEntity<Map<String, Object>> readAll(@PathVariable UUID workspaceId,
            @RequestBody(required = false) JsonNode body) {
        Body.of(body);
        Access.Actor actor = access.require(workspaceId, Access.READER);
        int updated = jdbc.sql("""
                UPDATE notification SET read_at = now()
                WHERE workspace_id = :w AND account_id = :a AND read_at IS NULL""")
                .param("w", workspaceId).param("a", actor.accountId()).update();
        return Http.ok(new LinkedHashMap<>(Map.of("updated", updated)));
    }

    @DeleteMapping("/{notificationId}")
    public ResponseEntity<Void> delete(@PathVariable UUID workspaceId, @PathVariable UUID notificationId) {
        Access.Actor actor = access.require(workspaceId, Access.READER);
        int deleted = jdbc.sql("DELETE FROM notification WHERE id = :id AND workspace_id = :w AND account_id = :a")
                .param("id", notificationId).param("w", workspaceId).param("a", actor.accountId()).update();
        if (deleted == 0) {
            throw ApiProblem.notFound();
        }
        return Http.noContent();
    }

    private Map<String, Object> load(UUID workspaceId, UUID notificationId, Access.Actor actor) {
        List<Map<String, Object>> found = jdbc.sql("SELECT " + Notifications.COLUMNS
                + " FROM notification WHERE id = :id AND workspace_id = :w AND account_id = :a")
                .param("id", notificationId).param("w", workspaceId).param("a", actor.accountId()).query()
                .listOfRows();
        if (found.isEmpty()) {
            throw ApiProblem.notFound();
        }
        return found.get(0);
    }
}
