package fr.tiogars.domaintemplate.api.conversation;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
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
import fr.tiogars.domaintemplate.api.support.Cursors;
import fr.tiogars.domaintemplate.api.support.Rows;
import tools.jackson.databind.node.ObjectNode;

/**
 * Append-only transcript of a conversation. Posting a user message allocates its sequence number under
 * the conversation lock and queues a {@code chat} execution that fills the assistant message.
 */
@Service
public class Messages {
    public static final String CHAT = "chat";
    public static final Set<String> USER_ACTIONS = Set.of("improve_prompt");
    public static final Set<String> ASSISTANT_ACTIONS = Set.of("summary", "presentation", "pdf", "diagram");
    static final String COLUMNS = """
            m.id, m.workspace_id, m.conversation_id, m.sequence_no, m.role, m.text, m.reply_to_id, m.created_by,
            m.execution_id, m.sources, m.created_at, m.updated_at, m.context_version,
            CASE WHEN m.status IN ('queued', 'streaming') AND e.state IN ('failed', 'cancelled') THEN e.state
                 ELSE m.status END AS status,
            ARRAY(SELECT mf.file_id FROM message_file mf WHERE mf.message_id = m.id ORDER BY mf.file_id) AS file_ids
            """;
    static final String FROM = " FROM message m LEFT JOIN execution e ON e.id = m.execution_id ";
    private static final String COMPLETED = "completed";
    private static final String ASSISTANT = "assistant";

    private final JdbcClient jdbc;
    private final Conversations conversations;
    private final Executions executions;
    private final AiGate gate;
    private final Cursors cursors;
    private final Rows rows;

    public Messages(JdbcClient jdbc, Conversations conversations, Executions executions, AiGate gate,
            Cursors cursors, Rows rows) {
        this.jdbc = jdbc;
        this.conversations = conversations;
        this.executions = executions;
        this.gate = gate;
        this.cursors = cursors;
        this.rows = rows;
    }

    /** A user message to post. */
    public record Post(String text, List<UUID> fileIds, UUID replyToId) {
    }

    /** Messages in sequence order; the cursor encodes the last returned sequence number. */
    public Map<String, Object> list(UUID workspaceId, UUID conversationId, Access.Actor actor, Integer limit,
            String cursor) {
        conversations.find(workspaceId, conversationId, false);
        int size = Cursors.limit(limit);
        String scope = "messages|" + workspaceId + "|" + conversationId;
        Cursors.Position position = cursors.decode(cursor, scope);
        long after = position.first() ? 0 : position.createdAt().getEpochSecond();
        List<Map<String, Object>> found = jdbc.sql("SELECT " + COLUMNS + FROM + """
                WHERE m.workspace_id = :w AND m.conversation_id = :c AND m.sequence_no > :after
                ORDER BY m.sequence_no LIMIT :n""")
                .param("w", workspaceId).param("c", conversationId).param("after", after).param("n", size + 1)
                .query().listOfRows();
        List<Map<String, Object>> items = new ArrayList<>();
        for (int index = 0; index < Math.min(size, found.size()); index++) {
            items.add(view(found.get(index), actor));
        }
        String next = null;
        if (found.size() > size) {
            Map<String, Object> last = found.get(size - 1);
            next = cursors.encode(Instant.ofEpochSecond(Rows.number(last.get("sequence_no"))),
                    (UUID) last.get("id"), scope);
        }
        Map<String, Object> page = new LinkedHashMap<>();
        page.put("items", items);
        page.put("next_cursor", next);
        return page;
    }

    /** Stores the user message and the queued assistant message, then queues the chat execution. */
    @Transactional
    public Map<String, Object> post(UUID workspaceId, UUID conversationId, Access.Actor actor, Post post) {
        Map<String, Object> conversation = conversations.find(workspaceId, conversationId, true);
        if (conversation.get("archived_at") != null) {
            throw Conversations.archived();
        }
        gate.require(workspaceId, actor.accountId(), AiGate.AI_PROCESSING);
        Long active = jdbc.sql("SELECT count(*)" + FROM + """
                WHERE m.conversation_id = :c AND m.role = 'assistant' AND m.status IN ('queued', 'streaming')
                  AND (e.state IS NULL OR e.state IN ('queued', 'running'))""")
                .param("c", conversationId).query(Long.class).single();
        if (active > 0) {
            throw ApiProblem.invalidState("Une réponse est en cours de génération ; attendez-la ou annulez-la.");
        }
        if (post.replyToId() != null) {
            Long found = jdbc.sql("SELECT count(*) FROM message WHERE id = :id AND conversation_id = :c")
                    .param("id", post.replyToId()).param("c", conversationId).query(Long.class).single();
            if (found == 0) {
                throw ApiProblem.validation("reply_to_id", "NOT_FOUND", "Message cité introuvable.");
            }
        }
        checkFiles(workspaceId, post.fileIds());
        long sequence = jdbc.sql("SELECT COALESCE(MAX(sequence_no), 0) FROM message WHERE conversation_id = :c")
                .param("c", conversationId).query(Long.class).single();
        UUID userMessage = insert(workspaceId, conversationId, sequence + 1, "user", post.text(), COMPLETED,
                post.replyToId(), actor.accountId());
        for (UUID file : post.fileIds()) {
            jdbc.sql("INSERT INTO message_file (workspace_id, message_id, file_id) VALUES (:w, :m, :f)")
                    .param("w", workspaceId).param("m", userMessage).param("f", file).update();
        }
        UUID assistantMessage = insert(workspaceId, conversationId, sequence + 2, ASSISTANT, "", "queued",
                userMessage, null);
        ObjectNode input = rows.mapper().createObjectNode();
        input.put("conversation_id", conversationId.toString());
        input.put("assistant_message_id", assistantMessage.toString());
        input.put("context_version", Rows.number(conversation.get("context_version")));
        List<UUID> projects = new ArrayList<>();
        projects.add((UUID) conversation.get("project_id"));
        projects.addAll(Rows.uuids(conversation.get("context_project_ids")));
        jdbc.sql("""
                UPDATE message SET context_version = :v, context_project_ids = CAST(:p AS uuid[])
                WHERE id IN (:ids)""").param("v", conversation.get("context_version"))
                .param("p", ChatScope.array(projects)).param("ids", List.of(userMessage, assistantMessage)).update();
        UUID execution = executions.enqueue(Executions.Request.of(workspaceId,
                (UUID) conversation.get("project_id"), actor.accountId(), CHAT, "manual", input)
                .forMessage(userMessage));
        jdbc.sql("UPDATE message SET execution_id = :e WHERE id = :id").param("e", execution)
                .param("id", assistantMessage).update();
        jdbc.sql("UPDATE conversation SET updated_at = now() WHERE id = :c").param("c", conversationId).update();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("message", view(find(workspaceId, userMessage), actor));
        result.put("assistant_message", view(find(workspaceId, assistantMessage), actor));
        result.put("execution", executions.view(executions.find(workspaceId, execution)));
        return result;
    }

    private void checkFiles(UUID workspaceId, List<UUID> fileIds) {
        if (fileIds.isEmpty()) {
            return;
        }
        Long clean = jdbc.sql("""
                SELECT count(*) FROM file WHERE workspace_id = :w AND id IN (:ids) AND state = 'clean'
                  AND purpose = 'attachment' AND deleted_at IS NULL""")
                .param("w", workspaceId).param("ids", fileIds).query(Long.class).single();
        if (clean != fileIds.size()) {
            throw ApiProblem.validation("file_ids", "FILE_UNAVAILABLE",
                    "Chaque pièce jointe doit être un fichier propre (analysé) de cet espace.");
        }
    }

    private UUID insert(UUID workspaceId, UUID conversationId, long sequence, String role, String text,
            String status, UUID replyTo, UUID createdBy) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO message (id, workspace_id, conversation_id, sequence_no, role, text, status, reply_to_id,
                    created_by) VALUES (:id, :w, :c, :seq, :role, :text, :status, :reply, :by)""")
                .param("id", id).param("w", workspaceId).param("c", conversationId).param("seq", sequence)
                .param("role", role).param("text", text).param("status", status).param("reply", replyTo)
                .param("by", createdBy).update();
        return id;
    }

    /** Message of a live conversation of the workspace; 404 otherwise. */
    public Map<String, Object> find(UUID workspaceId, UUID messageId) {
        List<Map<String, Object>> found = jdbc.sql("SELECT " + COLUMNS + ", c.project_id, p.archived_at" + FROM
                + """
                JOIN conversation c ON c.id = m.conversation_id JOIN project p ON p.id = c.project_id
                WHERE m.id = :id AND m.workspace_id = :w AND c.deleted_at IS NULL AND p.deleted_at IS NULL""")
                .param("id", messageId).param("w", workspaceId).query().listOfRows();
        if (found.isEmpty()) {
            throw ApiProblem.notFound();
        }
        return found.get(0);
    }

    /** Completed messages of the conversation up to {@code sequence}, oldest first (at most {@code max}). */
    public List<Map<String, Object>> history(UUID conversationId, long sequence, int max) {
        List<Map<String, Object>> found = new ArrayList<>(jdbc.sql("""
                SELECT m.role, m.text FROM message m JOIN conversation c ON c.id = m.conversation_id
                WHERE m.conversation_id = :c AND m.sequence_no <= :s AND m.context_version = c.context_version
                  AND m.status = 'completed' AND m.text <> ''
                ORDER BY m.sequence_no DESC LIMIT :n""")
                .param("c", conversationId).param("s", sequence).param("n", max).query().listOfRows());
        java.util.Collections.reverse(found);
        return found;
    }

    public void setStatus(UUID messageId, String status, String text) {
        jdbc.sql("""
                UPDATE message SET status = :s, text = COALESCE(CAST(:t AS text), text), updated_at = now()
                WHERE id = :id AND status IN ('queued', 'streaming')""")
                .param("s", status).param("t", text).param("id", messageId).update();
    }

    public Map<String, Object> view(Map<String, Object> row, Access.Actor actor) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", row.get("id"));
        view.put("workspace_id", row.get("workspace_id"));
        view.put("conversation_id", row.get("conversation_id"));
        view.put("sequence_no", Rows.number(row.get("sequence_no")));
        view.put("role", row.get("role"));
        view.put("text", row.get("text"));
        view.put("status", row.get("status"));
        view.put("sources", rows.json(row.get("sources")));
        view.put("context_version", row.get("context_version"));
        view.put("file_ids", Rows.uuids(row.get("file_ids")));
        view.put("reply_to_id", row.get("reply_to_id"));
        view.put("execution_id", row.get("execution_id"));
        view.put("proposal_ids", row.get("execution_id") == null ? List.of() : jdbc.sql("""
                SELECT p.id FROM proposal p JOIN execution e ON e.id = p.execution_id
                WHERE p.execution_id = :e AND e.requested_by = :a ORDER BY p.created_at, p.id""")
                .param("e", row.get("execution_id")).param("a", actor.accountId()).query(UUID.class).list());
        view.put("created_at", Rows.instant(row.get("created_at")));
        boolean editor = actor.atLeast(Access.EDITOR);
        Set<String> actions = Set.of();
        if (editor && "user".equals(row.get("role"))) {
            actions = USER_ACTIONS;
        } else if (editor && COMPLETED.equals(row.get("status"))) {
            actions = ASSISTANT_ACTIONS;
        }
        view.put("capabilities", Map.of("quick_actions", actions.stream().sorted().toList()));
        return view;
    }
}
