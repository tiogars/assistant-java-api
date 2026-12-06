package fr.tiogars.domaintemplate.api.conversation;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import fr.tiogars.domaintemplate.api.ai.AiGate;
import fr.tiogars.domaintemplate.api.execution.Executions;
import fr.tiogars.domaintemplate.api.support.Access;
import fr.tiogars.domaintemplate.api.support.ApiProblem;
import fr.tiogars.domaintemplate.api.support.Body;
import fr.tiogars.domaintemplate.api.support.Rows;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/** Validates and queues the quick actions available on a message. */
@Service
public class QuickActions {
    public static final String IMPROVE = "improve_prompt";
    public static final String SUMMARY = "summary";
    public static final String PRESENTATION = "presentation";
    public static final String PDF = "pdf";
    public static final String DIAGRAM = "diagram";
    public static final Set<String> ALL = Set.of(IMPROVE, SUMMARY, PRESENTATION, PDF, DIAGRAM);
    static final int DEFAULT_SLIDES = 5;

    private final Messages messages;
    private final Executions executions;
    private final AiGate gate;
    private final Rows rows;

    public QuickActions(Messages messages, Executions executions, AiGate gate, Rows rows) {
        this.messages = messages;
        this.executions = executions;
        this.gate = gate;
        this.rows = rows;
    }

    @Transactional
    public Map<String, Object> request(UUID workspaceId, UUID messageId, Access.Actor actor, Body body) {
        String action = body.choice("action", ALL, true);
        ObjectNode options = options(action, body.has("options") ? body.get("options") : null);
        Map<String, Object> message = messages.find(workspaceId, messageId);
        if (message.get("archived_at") != null) {
            throw Conversations.archived();
        }
        boolean user = "user".equals(message.get("role"));
        if (IMPROVE.equals(action) != user) {
            throw ApiProblem.validation("action", "INVALID_TARGET", IMPROVE.equals(action)
                    ? "Cette action cible un message utilisateur."
                    : "Cette action cible une réponse de l'assistant.");
        }
        if (!user && !"completed".equals(message.get("status"))) {
            throw ApiProblem.invalidState("La réponse de l'assistant n'est pas terminée.");
        }
        if (!PDF.equals(action)) {
            gate.require(workspaceId, actor.accountId(), AiGate.AI_PROCESSING);
        }
        ObjectNode input = rows.mapper().createObjectNode();
        input.put("message_id", messageId.toString());
        input.set("options", options);
        UUID execution = executions.enqueue(Executions.Request.of(workspaceId, (UUID) message.get("project_id"),
                actor.accountId(), action, "quick_action", input).forMessage(messageId));
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("execution_id", execution);
        result.put("state", "queued");
        return result;
    }

    private ObjectNode options(String action, JsonNode raw) {
        ObjectNode options = rows.mapper().createObjectNode();
        options.put("language", "fr");
        if (raw == null || raw.isNull()) {
            if (PRESENTATION.equals(action)) {
                options.put("slides", DEFAULT_SLIDES);
            }
            return options;
        }
        if (!raw.isObject()) {
            throw ApiProblem.validation("options", "INVALID_TYPE", "options doit être un objet.");
        }
        Body parsed = Body.of(raw, PRESENTATION.equals(action) ? new String[] {"language", "slides"}
                : new String[] {"language"});
        parsed.choice("language", Set.of("fr"), false);
        if (PRESENTATION.equals(action)) {
            Long slides = parsed.integer("slides", 3, 10, false);
            options.put("slides", slides == null ? DEFAULT_SLIDES : slides.intValue());
        }
        return options;
    }
}
