package fr.tiogars.domaintemplate.api.conversation;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import fr.tiogars.domaintemplate.api.ai.AiClient;
import fr.tiogars.domaintemplate.api.ai.AiGate;
import fr.tiogars.domaintemplate.api.artifacts.Artifacts;
import fr.tiogars.domaintemplate.api.artifacts.DiagramSvg;
import fr.tiogars.domaintemplate.api.artifacts.PdfArtifacts;
import fr.tiogars.domaintemplate.api.content.NoteBlocks;
import fr.tiogars.domaintemplate.api.execution.ExecutionFailure;
import fr.tiogars.domaintemplate.api.execution.ExecutionHandler;
import fr.tiogars.domaintemplate.api.execution.Executions;
import fr.tiogars.domaintemplate.api.support.Rows;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Runs the quick actions of a message. The AI answers in JSON validated against a closed schema; the output
 * is either a draft, a pending note proposal or a stored artifact (PDF, presentation, sanitized SVG).
 */
@Component
public class QuickActionHandler implements ExecutionHandler {
    static final int PROPOSAL_DAYS = 30;
    private static final String TITLE = "title";
    private static final String KIND = "kind";
    private static final String INVALID = "AI_INVALID_OUTPUT";

    private final JdbcClient jdbc;
    private final AiClient ai;
    private final AiGate gate;
    private final Executions executions;
    private final Artifacts artifacts;
    private final PdfArtifacts pdf;
    private final Rows rows;

    public QuickActionHandler(JdbcClient jdbc, AiClient ai, AiGate gate, Executions executions,
            Artifacts artifacts, PdfArtifacts pdf, Rows rows) {
        this.jdbc = jdbc;
        this.ai = ai;
        this.gate = gate;
        this.executions = executions;
        this.artifacts = artifacts;
        this.pdf = pdf;
        this.rows = rows;
    }

    @Override
    public boolean supports(String kind) {
        return QuickActions.ALL.contains(kind);
    }

    @Override
    public JsonNode run(Job job) {
        Map<String, Object> message = message(job);
        String text = (String) message.get("text");
        if (!QuickActions.PDF.equals(job.kind())) {
            gate.recheck(job.workspaceId(), job.requestedBy(), AiGate.AI_PROCESSING);
        }
        ObjectNode result = rows.mapper().createObjectNode();
        result.put(KIND, job.kind());
        switch (job.kind()) {
            case QuickActions.IMPROVE -> result.put("draft_text", improve(job, text));
            case QuickActions.SUMMARY -> result.set("proposal_ids", ids(summary(job, message)));
            case QuickActions.PDF -> result.set("artifact_ids", ids(pdfArtifact(job, text)));
            case QuickActions.PRESENTATION -> result.set("artifact_ids", ids(presentation(job, text)));
            case QuickActions.DIAGRAM -> result.set("artifact_ids", ids(diagram(job, text)));
            default -> throw new ExecutionFailure("UNSUPPORTED", false, "Action inconnue.");
        }
        return result;
    }

    private Map<String, Object> message(Job job) {
        UUID messageId = UUID.fromString(job.input().path("message_id").asString());
        return jdbc.sql("""
                SELECT m.id, m.text, m.role FROM message m JOIN conversation c ON c.id = m.conversation_id
                WHERE m.id = :id AND m.workspace_id = :w AND c.deleted_at IS NULL""")
                .param("id", messageId).param("w", job.workspaceId()).query().listOfRows().stream().findFirst()
                .orElseThrow(() -> new ExecutionFailure("NOT_FOUND", false, "Message source introuvable."));
    }

    private ArrayNode ids(UUID id) {
        ArrayNode array = rows.mapper().createArrayNode();
        array.add(id.toString());
        return array;
    }

    private String improve(Job job, String text) {
        JsonNode answer = ask(job, """
                Améliore le prompt fourni par l'utilisateur : plus clair, précis et structuré, même intention.
                Réponds uniquement en JSON {"draft_text": string}.""", text, Set.of("draft_text"));
        return string(answer, "draft_text", 10_000);
    }

    private UUID summary(Job job, Map<String, Object> message) {
        JsonNode answer = ask(job, """
                Résume la réponse fournie sous forme de note. Réponds uniquement en JSON
                {"title": string (200 max), "summary": string}.""", (String) message.get("text"),
                Set.of(TITLE, "summary"));
        ObjectNode block = rows.mapper().createObjectNode();
        block.put("id", UUID.randomUUID().toString());
        block.put("type", "text");
        block.put("text", string(answer, "summary", NoteBlocks.MAX_BODY));
        ObjectNode patch = rows.mapper().createObjectNode();
        patch.put(TITLE, string(answer, TITLE, 200));
        patch.putArray("blocks").add(block);
        ArrayNode sources = rows.mapper().createArrayNode();
        sources.addObject().put("type", "message").put("message_id", message.get("id").toString())
                .put("label", "Réponse de l'assistant");
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO proposal (id, workspace_id, project_id, execution_id, operation, patch, sources,
                    rationale, state, expires_at)
                VALUES (:id, :w, :p, :e, 'create_note', CAST(:patch AS jsonb), CAST(:sources AS jsonb), :r,
                    'pending', :exp)""")
                .param("id", id).param("w", job.workspaceId()).param("p", job.projectId()).param("e", job.id())
                .param("patch", patch.toString()).param("sources", sources.toString())
                .param("r", "Résumé de la réponse sélectionnée.")
                .param("exp", Rows.timestamp(Instant.now().plus(PROPOSAL_DAYS, ChronoUnit.DAYS))).update();
        return id;
    }

    /** PDF of the selected message, without AI. */
    public UUID pdfArtifact(Job job, String text) {
        try {
            byte[] content = pdf.document("Réponse de l'assistant", text);
            return artifacts.store(job.workspaceId(), job.id(), job.requestedBy(),
                    new Artifacts.Output("pdf", "reponse.pdf", "application/pdf", content));
        } catch (IOException exception) {
            throw new ExecutionFailure("RENDER_FAILED", false, "Génération du PDF impossible.");
        }
    }

    private UUID presentation(Job job, String text) {
        int slides = job.input().path("options").path("slides").asInt(QuickActions.DEFAULT_SLIDES);
        JsonNode answer = ask(job, """
                Transforme la réponse fournie en présentation de %d diapositives. Réponds uniquement en JSON
                {"title": string, "slides": [{"title": string, "bullets": [string]}]} (6 puces maximum).
                """.formatted(slides), text, Set.of(TITLE, "slides"));
        JsonNode list = answer.get("slides");
        if (list == null || !list.isArray() || list.isEmpty() || list.size() > 10) {
            throw invalid();
        }
        List<PdfArtifacts.Slide> parsed = new ArrayList<>();
        for (JsonNode slide : list.values()) {
            closed(slide, Set.of(TITLE, "bullets"));
            JsonNode bullets = slide.get("bullets");
            if (bullets == null || !bullets.isArray() || bullets.size() > 6) {
                throw invalid();
            }
            List<String> items = new ArrayList<>();
            for (JsonNode bullet : bullets.values()) {
                if (!bullet.isString()) {
                    throw invalid();
                }
                items.add(limit(bullet.stringValue(), 300));
            }
            parsed.add(new PdfArtifacts.Slide(string(slide, TITLE, 200), items));
        }
        return presentationArtifact(job, string(answer, TITLE, 200), parsed);
    }

    /** Renders and stores a presentation from already validated slides. */
    public UUID presentationArtifact(Job job, String title, List<PdfArtifacts.Slide> slides) {
        try {
            byte[] content = pdf.presentation(title, slides);
            return artifacts.store(job.workspaceId(), job.id(), job.requestedBy(),
                    new Artifacts.Output(QuickActions.PRESENTATION, "presentation.pdf", "application/pdf", content));
        } catch (IOException exception) {
            throw new ExecutionFailure("RENDER_FAILED", false, "Génération de la présentation impossible.");
        }
    }

    private UUID diagram(Job job, String text) {
        JsonNode answer = ask(job, """
                Représente la réponse fournie sous forme de diagramme. Réponds uniquement en JSON
                {"title": string, "nodes": [{"id": string, "label": string}],
                 "edges": [{"from": string, "to": string, "label": string}]} (20 nœuds, 40 liens maximum).""",
                text, Set.of(TITLE, "nodes", "edges"));
        JsonNode nodes = answer.get("nodes");
        JsonNode edges = answer.get("edges");
        if (nodes == null || !nodes.isArray() || nodes.isEmpty() || nodes.size() > 20 || edges == null
                || !edges.isArray() || edges.size() > 40) {
            throw invalid();
        }
        List<DiagramSvg.Node> parsedNodes = new ArrayList<>();
        for (JsonNode node : nodes.values()) {
            closed(node, Set.of("id", "label"));
            parsedNodes.add(new DiagramSvg.Node(string(node, "id", 64), string(node, "label", 200)));
        }
        List<DiagramSvg.Edge> parsedEdges = new ArrayList<>();
        for (JsonNode edge : edges.values()) {
            closed(edge, Set.of("from", "to", "label"));
            String label = edge.path("label").isString() ? limit(edge.get("label").stringValue(), 200) : "";
            parsedEdges.add(new DiagramSvg.Edge(string(edge, "from", 64), string(edge, "to", 64), label));
        }
        return diagramArtifact(job, string(answer, TITLE, 200), parsedNodes, parsedEdges);
    }

    /** Renders and stores a sanitized SVG diagram from already validated nodes and edges. */
    public UUID diagramArtifact(Job job, String title, List<DiagramSvg.Node> nodes, List<DiagramSvg.Edge> edges) {
        byte[] content = DiagramSvg.render(title, nodes, edges).getBytes(StandardCharsets.UTF_8);
        return artifacts.store(job.workspaceId(), job.id(), job.requestedBy(),
                new Artifacts.Output(QuickActions.DIAGRAM, "diagramme.svg", "image/svg+xml", content));
    }

    private JsonNode ask(Job job, String instruction, String text, Set<String> fields) {
        executions.checkCancelled(job.id());
        List<AiClient.Message> prompt = List.of(new AiClient.Message("system", ChatHandler.SYSTEM + "\n" + instruction),
                new AiClient.Message("user", text));
        AiClient.Completion completion = ai.complete(job.requestedBy(), prompt, true);
        gate.consume(job.workspaceId(), AiGate.TOKENS, completion.tokens());
        executions.checkCancelled(job.id());
        JsonNode answer;
        try {
            answer = rows.mapper().readTree(completion.text());
        } catch (JacksonException exception) {
            throw invalid();
        }
        closed(answer, fields);
        return answer;
    }

    private static void closed(JsonNode node, Set<String> fields) {
        if (node == null || !node.isObject()) {
            throw invalid();
        }
        for (String name : node.propertyNames()) {
            if (!fields.contains(name)) {
                throw invalid();
            }
        }
    }

    private static String string(JsonNode node, String field, int max) {
        JsonNode value = node.get(field);
        if (value == null || !value.isString() || value.stringValue().isBlank()) {
            throw invalid();
        }
        return limit(value.stringValue(), max);
    }

    private static String limit(String value, int max) {
        return value.length() > max ? value.substring(0, max) : value;
    }

    private static ExecutionFailure invalid() {
        return new ExecutionFailure(INVALID, true, "La réponse de l'IA ne respecte pas le format attendu.");
    }
}
