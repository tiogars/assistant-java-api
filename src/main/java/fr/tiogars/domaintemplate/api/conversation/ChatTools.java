package fr.tiogars.domaintemplate.api.conversation;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.stereotype.Component;

import fr.tiogars.domaintemplate.api.execution.ExecutionHandler;
import fr.tiogars.domaintemplate.api.execution.ExecutionFailure;
import fr.tiogars.domaintemplate.api.proposals.ChatProposals;
import fr.tiogars.domaintemplate.api.support.ApiProblem;
import fr.tiogars.domaintemplate.api.support.Body;
import fr.tiogars.domaintemplate.api.support.Rows;
import tools.jackson.databind.JsonNode;

/** Request-local tools and server-verified references, never shared between accounts. */
@Component
public class ChatTools {
    private final ChatDocuments documents;
    private final ChatProposals proposals;
    private final Rows rows;

    public ChatTools(ChatDocuments documents, ChatProposals proposals, Rows rows) {
        this.documents = documents;
        this.proposals = proposals;
        this.rows = rows;
    }

    public record Session(List<ToolCallback> tools, List<Map<String, Object>> sources, List<UUID> proposalIds) {
    }

    public Session open(ExecutionHandler.Job job, ChatScope.Scope scope, Runnable guard) {
        List<Map<String, Object>> sources = new ArrayList<>();
        List<UUID> ids = new ArrayList<>();
        ToolCallback search = tool("search_project_data",
                "Liste ou recherche les notes, tâches, messages ou PDF des projets inclus. query vide pour lister."
                + " Pour les PDF non indexés, rechercher aussi par liste puis lire les candidats.",
                """
                {"type":"object","properties":{"type":{"type":"string","enum":["note","task","message","pdf"]},
                  "query":{"type":"string","maxLength":200},"offset":{"type":"integer","minimum":0,"maximum":10000}},
                 "required":["type","query","offset"],"additionalProperties":false}
                """, guard, input -> {
                    Body body = Body.of(input, "type", "query", "offset");
                    return documents.search(scope, body.string("type", 1, 16, true),
                            body.string("query", 0, 200, true), body.integer("offset", 0, 10000, true).intValue());
                });
        ToolCallback read = tool("read_project_data",
                "Lit une source autorisée à partir de son UUID obtenu par recherche. offset est une position"
                + " texte (0 au début), ou le numéro de page PDF (0 ou 1 pour la première).",
                """
                {"type":"object","properties":{"type":{"type":"string","enum":["note","task","message","pdf"]},
                  "id":{"type":"string","format":"uuid"},"offset":{"type":"integer","minimum":0,"maximum":100000}},
                 "required":["type","id","offset"],"additionalProperties":false}
                """, guard, input -> {
                    Body body = Body.of(input, "type", "id", "offset");
                    Map<String, Object> source = documents.read(scope, body.string("type", 1, 16, true),
                            body.uuid("id", true), body.integer("offset", 0, 100000, true).intValue());
                    source.put("source_id", "S" + (sources.size() + 1));
                    Map<String, Object> reference = new java.util.LinkedHashMap<>(source);
                    reference.remove("blocks");
                    sources.add(reference);
                    return source;
                });
        ToolCallback propose = tool("propose_project_change",
                "Prépare une proposition UNIQUEMENT sur demande explicite de l'utilisateur, sans l'appliquer."
                + " Lire la cible avant modification et utiliser sa version. patch note: title, blocks"
                + " (blocs existants avec UUID, type text/text ou checklist/items ou link/url/label), category_id,"
                + " tag_ids. trash_note: patch {}. patch tâche: name, kind (manual_reminder/ai_summary/ai_extract),"
                + " instructions, config, schedule, enabled. create_task exige enabled:false. Ne pas changer"
                + " le type d'une tâche existante. blocks_complete=false interdit de remplacer les blocs."
                + " Ne jamais approuver une proposition.",
                """
                {"type":"object","properties":{
                  "operation":{"type":"string","enum":["create_note","update_note","trash_note","create_task","update_task"]},
                  "project_id":{"type":"string","format":"uuid"},"target_id":{"type":["string","null"]},
                  "base_version":{"type":["integer","null"]},"patch":{"type":"object"},
                  "rationale":{"type":"string","maxLength":2000}},
                 "required":["operation","project_id","patch","rationale"],"additionalProperties":false}
                """, guard, input -> {
                    if (Set.of("update_note", "trash_note", "update_task").contains(input.path("operation").asString())) {
                        Map<String, Object> source = sources.stream()
                                .filter(item -> item.get("id").toString().equals(input.path("target_id").asString())
                                        && item.get("type").equals(input.path("operation").asString().endsWith("_task") ? "task" : "note")
                                        && Rows.number(item.get("version")) == input.path("base_version").asLong())
                                .findFirst().orElseThrow(() -> ApiProblem.validation("target_id", "SOURCE_REQUIRED",
                                        "Lire la cible et sa version avant de proposer sa modification."));
                        if ("update_note".equals(input.path("operation").asString())
                                && input.path("patch").has("blocks") && !Boolean.TRUE.equals(source.get("blocks_complete"))) {
                            throw ApiProblem.validation("blocks", "DOCUMENT_TOO_LARGE",
                                    "Blocs trop volumineux pour une modification fiable par le chat. Utilisez l'éditeur.");
                        }
                    }
                    Map<String, Object> proposal = proposals.stage(job, scope, input);
                    ids.add((UUID) proposal.get("proposal_id"));
                    return proposal;
                });
        return new Session(List.of(search, read, propose), sources, ids);
    }

    private ToolCallback tool(String name, String description, String schema, Runnable guard,
            Function<JsonNode, Map<String, Object>> execute) {
        ToolDefinition definition = ToolDefinition.builder().name(name).description(description).inputSchema(schema).build();
        return new ToolCallback() {
            @Override
            public ToolDefinition getToolDefinition() {
                return definition;
            }

            @Override
            public String call(String input) {
                guard.run();
                JsonNode body;
                try {
                    body = rows.mapper().readTree(input);
                } catch (tools.jackson.core.JacksonException invalid) {
                    throw new ExecutionFailure("AI_INVALID_OUTPUT", false, "Arguments d'outil JSON invalides.");
                }
                Map<String, Object> result;
                try {
                    result = execute.apply(body);
                } catch (ApiProblem problem) {
                    result = Map.of("error", Map.of("code", problem.code(), "message", problem.getMessage()));
                }
                guard.run();
                return rows.text(result);
            }
        };
    }
}
