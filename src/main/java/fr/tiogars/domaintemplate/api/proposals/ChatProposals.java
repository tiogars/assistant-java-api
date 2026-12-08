package fr.tiogars.domaintemplate.api.proposals;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import fr.tiogars.domaintemplate.api.content.NoteStore;
import fr.tiogars.domaintemplate.api.conversation.ChatScope;
import fr.tiogars.domaintemplate.api.execution.ExecutionHandler;
import fr.tiogars.domaintemplate.api.support.Access;
import fr.tiogars.domaintemplate.api.support.ApiProblem;
import fr.tiogars.domaintemplate.api.support.Body;
import fr.tiogars.domaintemplate.api.support.Http;
import fr.tiogars.domaintemplate.api.support.Rows;
import fr.tiogars.domaintemplate.api.tasks.TaskService;
import tools.jackson.databind.JsonNode;

/** Chat tools can stage validated changes, but cannot approve or execute them. */
@Service
public class ChatProposals {
    private static final Set<String> OPERATIONS = Set.of("create_note", "update_note", "trash_note",
            "create_task", "update_task");
    private final JdbcClient jdbc;
    private final Rows rows;
    private final NoteStore notes;
    private final TaskService tasks;
    private final ChatScope scopes;

    public ChatProposals(JdbcClient jdbc, Rows rows, NoteStore notes, TaskService tasks, ChatScope scopes) {
        this.jdbc = jdbc;
        this.rows = rows;
        this.notes = notes;
        this.tasks = tasks;
        this.scopes = scopes;
    }

    @Transactional
    public Map<String, Object> stage(ExecutionHandler.Job job, ChatScope.Scope scope, JsonNode input) {
        scopes.lock(scope);
        Body body = Body.of(input, "operation", "project_id", "target_id", "base_version", "patch", "rationale");
        String operation = body.choice("operation", OPERATIONS, true);
        UUID project = body.uuid("project_id", true);
        scopes.project(scope, project, true);
        boolean create = operation.startsWith("create_");
        boolean task = operation.endsWith("_task");
        UUID target = body.uuid("target_id", !create);
        Long version = body.integer("base_version", 1, Long.MAX_VALUE, !create);
        if (create && (target != null || version != null)) {
            throw ApiProblem.validation("target_id", "INVALID", "Une création n'a pas de cible existante.");
        }
        JsonNode patch = body.get("patch");
        JsonNode before = rows.mapper().createObjectNode();
        if (patch == null || !patch.isObject() || (patch.isEmpty() && !"trash_note".equals(operation))) {
            throw ApiProblem.validation("patch", "REQUIRED", "Un aperçu structuré est requis.");
        }
        if (task) {
            Body candidate = Body.of(patch, "name", "kind", "instructions", "config", "schedule", "enabled");
            if (create) {
                candidate.string("name", 1, 120, true);
                candidate.choice("kind", TaskService.KINDS, true);
                if (!Boolean.FALSE.equals(candidate.bool("enabled", true))) {
                    throw ApiProblem.validation("enabled", "INVALID", "Une tâche créée doit être suspendue.");
                }
            }
            if (!create) {
                Map<String, Object> existing = tasks.load(scope.workspaceId(), target, true);
                checkTarget(scope, existing, project, version);
                tasks.validateProposal(patch, (String) existing.get("kind"), false);
                var snapshot = rows.mapper().createObjectNode();
                for (String field : List.of("name", "kind", "instructions", "enabled")) {
                    snapshot.set(field, rows.mapper().valueToTree(existing.get(field)));
                }
                snapshot.set("config", rows.json(existing.get("config")));
                snapshot.set("schedule", rows.json(existing.get("schedule")));
                before = snapshot;
            } else {
                tasks.validateProposal(patch, null, true);
            }
        } else if ("trash_note".equals(operation)) {
            Body.of(patch);
            checkTarget(scope, notes.load(scope.workspaceId(), target, true), project, version);
        } else {
            Body fields = Body.of(patch, "title", "blocks", "category_id", "tag_ids");
            NoteStore.NoteState base = create
                    ? new NoteStore.NoteState(project, null, null, rows.mapper().createArrayNode(), List.of())
                    : notes.state(notes.load(scope.workspaceId(), target, true));
            if (!create) {
                checkTarget(scope, notes.load(scope.workspaceId(), target, true), project, version);
            }
            notes.check(scope.workspaceId(), new NoteStore.NoteState(project,
                    fields.has("category_id") ? fields.uuid("category_id", false) : base.categoryId(),
                    fields.has("title") ? fields.string("title", 1, 200, true) : base.title(),
                    fields.has("blocks") ? fields.get("blocks") : base.blocks(),
                    fields.has("tag_ids") ? fields.uuids("tag_ids", 50) : base.tagIds()));
        }
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO proposal (id, workspace_id, project_id, execution_id, operation, target_note_id,
                  target_task_id, base_version, patch, rationale, state, expires_at, context_version, before_snapshot)
                VALUES (:id, :w, :p, :e, :op, :note, :task, :v, CAST(:patch AS jsonb), :why,
                  'pending', :expires, :context, CAST(:before AS jsonb))""")
                .param("id", id).param("w", scope.workspaceId()).param("p", project).param("e", job.id())
                .param("op", operation).param("note", task ? null : target).param("task", task ? target : null)
                .param("v", version).param("patch", patch.toString())
                .param("why", body.string("rationale", 1, 2000, true))
                .param("expires", Rows.timestamp(Instant.now().plus(Duration.ofDays(7))))
                .param("context", scope.version()).param("before", before.toString()).update();
        return Map.of("proposal_id", id, "state", "pending", "operation", operation,
                "message", "Proposition créée. Aucune donnée modifiée avant confirmation.");
    }

    private void checkTarget(ChatScope.Scope scope, Map<String, Object> target, UUID project, long version) {
        scopes.project(scope, (UUID) target.get("project_id"), true);
        if (!project.equals(target.get("project_id"))) {
            throw ApiProblem.notFound();
        }
        if (Rows.number(target.get("version")) != version) {
            throw Http.conflict(Rows.number(target.get("version")));
        }
    }

    public void recheck(Map<String, Object> proposal, UUID actor) {
        if (proposal.get("context_version") == null) {
            return;
        }

        UUID conversation = jdbc.sql("""
                SELECT m.conversation_id FROM execution e JOIN message m ON m.id = e.source_message_id
                WHERE e.id = :id AND e.requested_by = :a AND e.state = 'succeeded'""")
                .param("id", proposal.get("execution_id"))
                .param("a", actor).query(UUID.class).optional().orElseThrow(ApiProblem::notFound);
        ChatScope.Scope scope = scopes.request((UUID) proposal.get("workspace_id"), conversation, actor,
                Rows.number(proposal.get("context_version")));
        scopes.lock(scope);
        scopes.project(scope, (UUID) proposal.get("project_id"), true);
    }

    public void lockContext(UUID workspace, UUID proposal, UUID actor) {
        List<UUID> conversations = jdbc.sql("""
                SELECT m.conversation_id FROM proposal p JOIN execution e ON e.id = p.execution_id
                JOIN message m ON m.id = e.source_message_id
                WHERE p.id = :id AND p.workspace_id = :w AND p.context_version IS NOT NULL AND e.requested_by = :a""")
                .param("id", proposal).param("w", workspace).param("a", actor).query(UUID.class).list();
        for (UUID conversation : conversations) {
            ChatScope.Scope scope = scopes.request(workspace, conversation, actor, null);
            scopes.lock(scope);
        }

    }

    public boolean ready(Map<String, Object> proposal) {
        return proposal.get("context_version") == null || jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM execution e JOIN message m ON m.id = e.source_message_id
                  JOIN conversation c ON c.id = m.conversation_id WHERE e.id = :id AND e.state = 'succeeded'
                  AND c.deleted_at IS NULL AND c.context_version = :v)""")
                .param("id", proposal.get("execution_id")).param("v", proposal.get("context_version"))
                .query(Boolean.class).single();
    }

    /** Extra operations run in ProposalService's locked acceptance transaction. */
    public Map<String, Object> apply(Map<String, Object> proposal, Access.Actor actor, Long expected) {
        UUID workspace = (UUID) proposal.get("workspace_id");
        UUID project = (UUID) proposal.get("project_id");
        String operation = (String) proposal.get("operation");
        JsonNode patch = rows.json(proposal.get("patch"));
        if ("trash_note".equals(operation)) {
            UUID note = (UUID) proposal.get("target_note_id");
            checkVersion(proposal, expected, Rows.number(notes.load(workspace, note, true).get("version")));
            notes.trash(workspace, note, expected, actor.accountId());
            return Map.of("note_id", note, "result_version", expected + 1);
        }
        Map<String, Object> result;
        if ("create_task".equals(operation)) {
            var candidate = (tools.jackson.databind.node.ObjectNode) patch.deepCopy();
            candidate.put("project_id", project.toString());
            candidate.put("enabled", false);
            result = tasks.create(workspace, actor, candidate);
        } else if ("update_task".equals(operation)) {
            UUID target = (UUID) proposal.get("target_task_id");
            Map<String, Object> task = tasks.load(workspace, target, true);
            if (!project.equals(task.get("project_id"))) {
                throw ApiProblem.notFound();
            }
            checkVersion(proposal, expected, Rows.number(task.get("version")));
            result = tasks.update(workspace, target, expected, actor, patch);
        } else {
            throw ApiProblem.invalidState("Opération de proposition non prise en charge.");
        }
        return Map.of("task_id", result.get("id"), "result_version", result.get("version"));
    }

    private static void checkVersion(Map<String, Object> proposal, Long expected, long current) {
        if (expected == null || expected != current || current != Rows.number(proposal.get("base_version"))) {
            throw new ApiProblem(409, "PROPOSAL_STALE", "La cible a changé ; demandez une nouvelle proposition.");
        }
    }
}
