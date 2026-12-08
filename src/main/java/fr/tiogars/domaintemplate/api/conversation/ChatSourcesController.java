package fr.tiogars.domaintemplate.api.conversation;

import java.util.Map;
import java.util.UUID;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import fr.tiogars.domaintemplate.api.support.Access;
import fr.tiogars.domaintemplate.api.support.ApiProblem;
import fr.tiogars.domaintemplate.api.support.Body;
import fr.tiogars.domaintemplate.api.support.Rows;
import fr.tiogars.domaintemplate.api.execution.ExecutionFailure;
import tools.jackson.databind.JsonNode;

/** Revalidates access to a citation instead of trusting a model-generated link. */
@RestController
@RequestMapping("/api/v1/workspaces/{workspaceId}/messages/{messageId}/sources")
public class ChatSourcesController {
    private final Access access;
    private final Messages messages;
    private final ChatScope scopes;
    private final ChatDocuments documents;
    private final Rows rows;

    public ChatSourcesController(Access access, Messages messages, ChatScope scopes, ChatDocuments documents, Rows rows) {
        this.access = access;
        this.messages = messages;
        this.scopes = scopes;
        this.documents = documents;
        this.rows = rows;
    }

    @GetMapping("/{index}")
    public Map<String, Object> source(@PathVariable UUID workspaceId, @PathVariable UUID messageId,
            @PathVariable int index) {
        Access.Actor actor = access.require(workspaceId, Access.EDITOR);
        Map<String, Object> message = messages.find(workspaceId, messageId);
        JsonNode sources = rows.json(message.get("sources"));
        if (index < 0 || index >= sources.size()) {
            throw ApiProblem.notFound();
        }
        JsonNode source = sources.get(index);
        ChatScope.Scope scope = scopes.request(workspaceId, (UUID) message.get("conversation_id"),
                actor.accountId(), null);
        try {
            return documents.read(scope, source.path("type").asString(), Body.uuid(source.get("id"), "id"),
                    source.has("page") ? source.path("page").asInt() : source.path("offset").asInt(0));
        } catch (ExecutionFailure failure) {
            throw new ApiProblem(422, failure.code(), failure.getMessage());
        }
    }
}
