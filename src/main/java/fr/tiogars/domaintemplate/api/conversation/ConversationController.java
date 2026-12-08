package fr.tiogars.domaintemplate.api.conversation;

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

import fr.tiogars.domaintemplate.api.support.Access;
import fr.tiogars.domaintemplate.api.support.ApiProblem;
import fr.tiogars.domaintemplate.api.support.Body;
import fr.tiogars.domaintemplate.api.support.Http;
import tools.jackson.databind.JsonNode;

/** Conversations, their messages and the quick actions on a message. */
@RestController
@RequestMapping("/api/v1/workspaces/{workspaceId}")
public class ConversationController {
    private static final String TITLE = "title";
    private static final String SUBJECT = "subject";
    private static final String IF_MATCH = "If-Match";

    private final Access access;
    private final Conversations conversations;
    private final Messages messages;
    private final QuickActions quickActions;
    private final ChatScope scope;

    public ConversationController(Access access, Conversations conversations, Messages messages,
            QuickActions quickActions, ChatScope scope) {
        this.access = access;
        this.conversations = conversations;
        this.messages = messages;
        this.quickActions = quickActions;
        this.scope = scope;
    }

    @GetMapping("/conversations")
    public Map<String, Object> list(@PathVariable UUID workspaceId,
            @RequestParam(name = "project_id", required = false) UUID projectId,
            @RequestParam(required = false) String subject, @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) String cursor) {
        Access.Actor actor = access.require(workspaceId, Access.READER);
        return conversations.list(workspaceId, actor, projectId, subject, limit, cursor);
    }

    @PostMapping("/conversations")
    public ResponseEntity<Map<String, Object>> create(@PathVariable UUID workspaceId,
            @RequestBody(required = false) JsonNode json) {
        Access.Actor actor = access.require(workspaceId, Access.EDITOR);
        Body body = Body.of(json, "project_id", TITLE, SUBJECT);
        UUID projectId = body.uuid("project_id", false);
        String title = body.string(TITLE, 0, 200, false);
        String subject = body.string(SUBJECT, 1, 80, false);
        Map<String, Object> created = conversations.create(workspaceId, actor, projectId, title, subject);
        return Http.created("/api/v1/workspaces/" + workspaceId + "/conversations/" + created.get("id"), created);
    }

    @GetMapping("/conversations/{conversationId}")
    public ResponseEntity<Map<String, Object>> get(@PathVariable UUID workspaceId,
            @PathVariable UUID conversationId) {
        Access.Actor actor = access.require(workspaceId, Access.READER);
        return Http.ok(conversations.view(conversations.find(workspaceId, conversationId, false), actor));
    }

    @PatchMapping("/conversations/{conversationId}")
    public ResponseEntity<Map<String, Object>> update(@PathVariable UUID workspaceId,
            @PathVariable UUID conversationId, @RequestHeader(name = IF_MATCH, required = false) String ifMatch,
            @RequestBody(required = false) JsonNode json) {
        Access.Actor actor = access.require(workspaceId, Access.EDITOR);
        long expected = Http.ifMatch(ifMatch);
        Body body = Body.of(json, TITLE, SUBJECT, "context_project_ids");
        if (body.has("context_project_ids")) {
            if (body.has(TITLE) || body.has(SUBJECT)) {
                throw ApiProblem.validation("", "INVALID", "Modifiez le contexte séparément du titre.");
            }
            return Http.ok(scope.change(workspaceId, conversationId, actor, expected,
                    body.uuids("context_project_ids", ChatScope.MAX_ADDITIONAL_PROJECTS)));
        }
        Map<String, Object> changes = new LinkedHashMap<>();
        if (body.has(TITLE)) {
            changes.put(TITLE, body.string(TITLE, 1, 200, true));
        }
        if (body.has(SUBJECT)) {
            changes.put(SUBJECT, body.isNull(SUBJECT) ? null : body.string(SUBJECT, 1, 80, true));
        }
        if (changes.isEmpty()) {
            throw ApiProblem.validation("", "EMPTY", "Aucune modification fournie.");
        }
        return Http.ok(conversations.update(workspaceId, actor, conversationId, expected, changes));
    }

    @DeleteMapping("/conversations/{conversationId}")
    public ResponseEntity<Void> delete(@PathVariable UUID workspaceId, @PathVariable UUID conversationId,
            @RequestHeader(name = IF_MATCH, required = false) String ifMatch) {
        Access.Actor actor = access.require(workspaceId, Access.EDITOR);
        conversations.delete(workspaceId, actor, conversationId, Http.optionalIfMatch(ifMatch));
        return Http.noContent();
    }

    @GetMapping("/conversations/{conversationId}/messages")
    public Map<String, Object> messages(@PathVariable UUID workspaceId, @PathVariable UUID conversationId,
            @RequestParam(required = false) Integer limit, @RequestParam(required = false) String cursor) {
        Access.Actor actor = access.require(workspaceId, Access.READER);
        return messages.list(workspaceId, conversationId, actor, limit, cursor);
    }

    @PostMapping("/conversations/{conversationId}/messages")
    public ResponseEntity<Map<String, Object>> post(@PathVariable UUID workspaceId,
            @PathVariable UUID conversationId, @RequestBody(required = false) JsonNode json) {
        Access.Actor actor = access.require(workspaceId, Access.EDITOR);
        Body body = Body.of(json, "text", "file_ids", "reply_to_id");
        Messages.Post post = new Messages.Post(body.string("text", 1, 10_000, true), body.uuids("file_ids", 10),
                body.uuid("reply_to_id", false));
        Map<String, Object> result = messages.post(workspaceId, conversationId, actor, post);
        @SuppressWarnings("unchecked")
        Map<String, Object> execution = (Map<String, Object>) result.get("execution");
        return Http.accepted("/api/v1/workspaces/" + workspaceId + "/executions/" + execution.get("id"), result);
    }

    @PostMapping("/messages/{messageId}/quick-actions")
    public ResponseEntity<Map<String, Object>> quickAction(@PathVariable UUID workspaceId,
            @PathVariable UUID messageId, @RequestBody(required = false) JsonNode json) {
        Access.Actor actor = access.require(workspaceId, Access.EDITOR);
        Map<String, Object> result = quickActions.request(workspaceId, messageId, actor,
                Body.of(json, "action", "options"));
        return Http.accepted("/api/v1/workspaces/" + workspaceId + "/executions/" + result.get("execution_id"),
                result);
    }
}
