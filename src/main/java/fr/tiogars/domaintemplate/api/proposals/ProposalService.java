package fr.tiogars.domaintemplate.api.proposals;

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
import fr.tiogars.domaintemplate.api.content.NoteBlocks;
import fr.tiogars.domaintemplate.api.content.NoteStore;
import fr.tiogars.domaintemplate.api.execution.ExecutionWorker;
import fr.tiogars.domaintemplate.api.execution.Executions;
import fr.tiogars.domaintemplate.api.support.Access;
import fr.tiogars.domaintemplate.api.support.ApiProblem;
import fr.tiogars.domaintemplate.api.support.Audit;
import fr.tiogars.domaintemplate.api.support.Body;
import fr.tiogars.domaintemplate.api.support.Http;
import fr.tiogars.domaintemplate.api.support.Rows;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * AI proposals (docs: api/propositions): generated asynchronously, reviewed by an editor, applied through
 * {@link NoteStore} as an {@code ai} revision and undone through a {@code restoration} revision.
 */
@Service
public class ProposalService {
    static final String COLUMNS = """
            id, workspace_id, project_id, execution_id, operation, target_note_id, base_version, patch, sources,
            rationale, confidence, state, reject_reason, reviewed_by, reviewed_at, result_note_id, result_version,
            undone_at, created_at, expires_at, target_task_id, result_task_id, context_version, before_snapshot""";
    /** Proposals born from a conversation are only visible to the conversation author. */
    static final String VISIBLE = " AND NOT EXISTS (SELECT 1 FROM execution e WHERE e.id = proposal.execution_id"
            + " AND (e.source_message_id IS NOT NULL OR e.trigger = 'quick_action') AND e.requested_by <> :me)";
    private static final String STATE = "state";
    private static final String PENDING = "pending";
    private static final String ACCEPTED = "accepted";
    private static final String UPDATE_NOTE = "update_note";
    private static final String TITLE = "title";
    private static final String BLOCKS = "blocks";
    private static final String CATEGORY_ID = "category_id";
    private static final String TAG_IDS = "tag_ids";
    private static final String NOTE_ID = "note_id";
    private static final String RESULT_VERSION = "result_version";
    private static final String TARGET = "target_note_id";
    private static final String EXPECTED = "expected_target_version";

    private final JdbcClient jdbc;
    private final Rows rows;
    private final NoteStore notes;
    private final Executions executions;
    private final AiGate aiGate;
    private final Audit audit;
    private final ChatProposals chatProposals;

    public ProposalService(JdbcClient jdbc, Rows rows, NoteStore notes, Executions executions, AiGate aiGate,
            Audit audit, ChatProposals chatProposals) {
        this.jdbc = jdbc;
        this.rows = rows;
        this.notes = notes;
        this.executions = executions;
        this.aiGate = aiGate;
        this.audit = audit;
        this.chatProposals = chatProposals;
    }

    /** {@code POST /notes/{id}/proposals}: queues the generation against the version named by If-Match. */
    @Transactional
    public UUID generate(UUID workspaceId, UUID noteId, long expectedVersion, Access.Actor actor, JsonNode json) {
        Body body = Body.of(json, "intent");
        body.choice("intent", Set.of("improve"), false);
        Map<String, Object> note = notes.load(workspaceId, noteId, true);
        long version = Rows.number(note.get("version"));
        if (version != expectedVersion) {
            throw Http.conflict(version);
        }
        return enqueue(workspaceId, (UUID) note.get("project_id"), noteId, version, actor.accountId(), null, 1);
    }

    UUID enqueue(UUID workspaceId, UUID projectId, UUID noteId, long baseVersion, UUID requestedBy, UUID retryOf,
            int attempt) {
        Boolean archived = jdbc.sql("SELECT archived_at IS NOT NULL FROM project WHERE id = :p")
                .param("p", projectId).query(Boolean.class).optional().orElse(Boolean.FALSE);
        if (archived) {
            throw new ApiProblem(409, "PROJECT_ARCHIVED", "Le projet est archivé.");
        }
        aiGate.require(workspaceId, requestedBy, AiGate.AI_PROCESSING);
        ObjectNode input = rows.mapper().createObjectNode().put(NOTE_ID, noteId.toString())
                .put("base_version", baseVersion).put("intent", "improve");
        return executions.enqueue(new Executions.Request(workspaceId, projectId, null, null, requestedBy,
                ExecutionWorker.NOTE_IMPROVEMENT_KIND, "manual", null, input, retryOf, attempt));
    }

    public Map<String, Object> load(UUID workspaceId, UUID proposalId, UUID viewer, boolean lock) {
        List<Map<String, Object>> found = jdbc.sql("SELECT " + COLUMNS + " FROM proposal WHERE id = :id "
                + "AND workspace_id = :w" + VISIBLE + (lock ? " FOR UPDATE" : ""))
                .param("id", proposalId).param("w", workspaceId).param("me", viewer).query().listOfRows();
        if (found.isEmpty()) {
            throw ApiProblem.notFound();
        }
        return found.get(0);
    }

    public Map<String, Object> view(Map<String, Object> row, boolean canEdit, boolean withDiff) {
        Map<String, Object> view = new LinkedHashMap<>();
        for (String column : List.of("id", "workspace_id", "project_id", "execution_id", "operation", TARGET,
                "base_version", "rationale", "confidence", "reject_reason", "reviewed_by", "result_note_id",
                RESULT_VERSION, "target_task_id", "result_task_id", "context_version")) {
            view.put(column, row.get(column));
        }
        String state = effectiveState(row);
        view.put(STATE, state);
        view.put("patch", rows.json(row.get("patch")));
        view.put("sources", rows.json(row.get("sources")));
        view.put("reviewed_at", Rows.instant(row.get("reviewed_at")));
        view.put("undone_at", Rows.instant(row.get("undone_at")));
        view.put("created_at", Rows.instant(row.get("created_at")));
        view.put("expires_at", Rows.instant(row.get("expires_at")));
        if (withDiff) {
            String operation = (String) row.get("operation");
            JsonNode before = basePatch(row);
            ObjectNode after = rows.mapper().createObjectNode();
            before.properties().forEach(field -> after.set(field.getKey(), field.getValue()));
            rows.json(row.get("patch")).properties().forEach(field -> after.set(field.getKey(), field.getValue()));
            view.put("diff", LineDiff.diff(operation.endsWith("_task") ? before.toPrettyString() : patchText(before),
                    "trash_note".equals(operation) ? "[Mise à la corbeille]"
                            : operation.endsWith("_task") ? after.toPrettyString() : patchText(after)));
        }
        boolean pending = PENDING.equals(state);
        boolean update = UPDATE_NOTE.equals(row.get("operation"));
        boolean noteOperation = Set.of("create_note", UPDATE_NOTE).contains(row.get("operation"));
        view.put("capabilities", Map.of("accept", canEdit && pending && chatProposals.ready(row), "reject", canEdit && pending,
                "regenerate", canEdit && update && row.get("context_version") == null && !ACCEPTED.equals(state),
                "undo", canEdit && noteOperation && ACCEPTED.equals(state) && row.get("undone_at") == null));
        return view;
    }

    @Transactional(noRollbackFor = ApiProblem.class)
    public Map<String, Object> accept(UUID workspaceId, UUID proposalId, Access.Actor actor, JsonNode json) {
        Body body = Body.of(json, EXPECTED);
        Long expected = body.isNull(EXPECTED) ? null : body.integer(EXPECTED, 1, Long.MAX_VALUE, false);
        chatProposals.lockContext(workspaceId, proposalId, actor.accountId());
        Map<String, Object> proposal = load(workspaceId, proposalId, actor.accountId(), true);
        String state = effectiveState(proposal);
        if (ACCEPTED.equals(state)) {
            return acceptance(proposal);
        }
        requirePending(proposal, state);
        chatProposals.recheck(proposal, actor.accountId());
        if (Set.of("trash_note", "create_task", "update_task").contains(proposal.get("operation"))) {
            Map<String, Object> applied = chatProposals.apply(proposal, actor, expected);
            jdbc.sql("""
                    UPDATE proposal SET state = 'accepted', reviewed_by = :a, reviewed_at = now(),
                      result_note_id = :n, result_task_id = :t, result_version = :v WHERE id = :id""")
                    .param("a", actor.accountId()).param("n", applied.get("note_id"))
                    .param("t", applied.get("task_id")).param("v", applied.get("result_version"))
                    .param("id", proposalId).update();
            audit.record(workspaceId, actor.accountId(), "proposal.accept", "proposal", proposalId, Map.of());
            return acceptance(load(workspaceId, proposalId, actor.accountId(), false));
        }
        JsonNode patch = rows.json(proposal.get("patch"));
        UUID noteId;
        long version;
        if (UPDATE_NOTE.equals(proposal.get("operation"))) {
            noteId = (UUID) proposal.get(TARGET);
            long base = Rows.number(proposal.get("base_version"));
            if (expected == null) {
                throw ApiProblem.validation(EXPECTED, "REQUIRED", "Version cible attendue requise.");
            }
            Long current = currentVersion(workspaceId, noteId);
            if (current == null || current != base) {
                markStale(proposalId);
                throw new ApiProblem(409, "PROPOSAL_STALE",
                        "La ressource ou le contexte a changé ; demandez une nouvelle proposition.");
            }
            if (expected != base) {
                throw Http.conflict(current);
            }
            NoteStore.NoteState before = notes.state(notes.load(workspaceId, noteId, true));
            version = notes.update(workspaceId, noteId, base, apply(before, patch), actor.accountId(), "ai",
                    proposalId);
        } else if ("create_note".equals(proposal.get("operation"))) {
            NoteStore.NoteState empty = new NoteStore.NoteState((UUID) proposal.get("project_id"), null, null,
                    rows.mapper().createArrayNode(), List.of());
            noteId = notes.create(workspaceId, apply(empty, patch), actor.accountId(), "ai", proposalId);
            version = 1;
        } else {
            throw ApiProblem.invalidState("Opération de proposition inconnue.");
        }
        jdbc.sql("""
                UPDATE proposal SET state = 'accepted', reviewed_by = :a, reviewed_at = now(), result_note_id = :n,
                    result_version = :v WHERE id = :id""")
                .param("a", actor.accountId()).param("n", noteId).param("v", version).param("id", proposalId)
                .update();
        audit.record(workspaceId, actor.accountId(), "proposal.accept", "proposal", proposalId,
                Map.of(NOTE_ID, noteId.toString(), RESULT_VERSION, version));
        return acceptance(load(workspaceId, proposalId, actor.accountId(), false));
    }

    @Transactional
    public Map<String, Object> reject(UUID workspaceId, UUID proposalId, Access.Actor actor, JsonNode json) {
        Body body = Body.of(json, "reason");
        String reason = body.string("reason", 0, 500, false);
        Map<String, Object> proposal = load(workspaceId, proposalId, actor.accountId(), true);
        String state = effectiveState(proposal);
        if (!"rejected".equals(state)) {
            requirePending(proposal, state);
            jdbc.sql("""
                    UPDATE proposal SET state = 'rejected', reject_reason = :r, reviewed_by = :a, reviewed_at = now()
                    WHERE id = :id""")
                    .param("r", reason).param("a", actor.accountId()).param("id", proposalId).update();
            audit.record(workspaceId, actor.accountId(), "proposal.reject", "proposal", proposalId, Map.of());
        }
        return view(load(workspaceId, proposalId, actor.accountId(), false), true, false);
    }

    /** Marks the proposal stale and queues a new generation on the current note version. */
    @Transactional
    public UUID regenerate(UUID workspaceId, UUID proposalId, Access.Actor actor, JsonNode json) {
        Body.of(json);
        Map<String, Object> proposal = load(workspaceId, proposalId, actor.accountId(), true);
        String state = effectiveState(proposal);
        if (!UPDATE_NOTE.equals(proposal.get("operation")) || ACCEPTED.equals(state)) {
            throw ApiProblem.invalidState("Seule une proposition de modification non acceptée se régénère.");
        }
        if (proposal.get("context_version") != null) {
            throw ApiProblem.invalidState("Demandez une nouvelle proposition dans la discussion.");
        }
        UUID noteId = (UUID) proposal.get(TARGET);
        Map<String, Object> note = notes.load(workspaceId, noteId, false);
        UUID execution = enqueue(workspaceId, (UUID) note.get("project_id"), noteId,
                Rows.number(note.get("version")), actor.accountId(), null, 1);
        if (PENDING.equals(state)) {
            markStale(proposalId);
        }
        return execution;
    }

    /** Restores the note as it was before the acceptance (new revision) or trashes the created note. */
    @Transactional
    public Map<String, Object> undo(UUID workspaceId, UUID proposalId, Access.Actor actor, JsonNode json) {
        Body body = Body.of(json, EXPECTED);
        long expected = body.integer(EXPECTED, 1, Long.MAX_VALUE, true);
        Map<String, Object> proposal = load(workspaceId, proposalId, actor.accountId(), true);
        if (!Set.of("create_note", UPDATE_NOTE).contains(proposal.get("operation"))) {
            throw ApiProblem.invalidState("Utilisez la restauration de la ressource pour cette opération.");
        }
        chatProposals.recheck(proposal, actor.accountId());
        if (!ACCEPTED.equals(proposal.get(STATE)) || proposal.get("undone_at") != null) {
            throw ApiProblem.invalidState("Seule une proposition acceptée et non annulée peut être annulée.");
        }
        UUID noteId = (UUID) proposal.get("result_note_id");
        long resultVersion = Rows.number(proposal.get(RESULT_VERSION));
        Map<String, Object> note = notes.load(workspaceId, noteId, true);
        long current = Rows.number(note.get("version"));
        if (current != expected || current != resultVersion) {
            throw Http.conflict(current);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put(NOTE_ID, noteId);
        if (UPDATE_NOTE.equals(proposal.get("operation"))) {
            long version = notes.update(workspaceId, noteId, current,
                    revision(workspaceId, noteId, Rows.number(proposal.get("base_version"))), actor.accountId(),
                    "restoration", proposalId);
            result.put("version", version);
        } else {
            jdbc.sql("UPDATE note SET deleted_at = now(), trash_batch = :b WHERE id = :id")
                    .param("b", UUID.randomUUID()).param("id", noteId).update();
            result.put("deleted", true);
        }
        jdbc.sql("UPDATE proposal SET undone_at = now() WHERE id = :id").param("id", proposalId).update();
        audit.record(workspaceId, actor.accountId(), "proposal.undo", "proposal", proposalId,
                Map.of(NOTE_ID, noteId.toString()));
        result.put("proposal", view(load(workspaceId, proposalId, actor.accountId(), false), true, false));
        return result;
    }

    static String effectiveState(Map<String, Object> row) {
        String state = (String) row.get(STATE);
        Instant expires = Rows.instant(row.get("expires_at"));
        return PENDING.equals(state) && expires != null && !expires.isAfter(Instant.now()) ? "expired" : state;
    }

    private static void requirePending(Map<String, Object> proposal, String state) {
        if ("stale".equals(state)) {
            throw new ApiProblem(409, "PROPOSAL_STALE", "La note a changé depuis la proposition ; régénérez-la.");
        }
        if (!PENDING.equals(state)) {
            throw ApiProblem.invalidState("La proposition est " + state + ".")
                    .with("proposal_state", state).with("proposal_id", proposal.get("id"));
        }
    }

    private Map<String, Object> acceptance(Map<String, Object> proposal) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put(STATE, ACCEPTED);
        result.put(NOTE_ID, proposal.get("result_note_id"));
        result.put("task_id", proposal.get("result_task_id"));
        result.put(RESULT_VERSION, proposal.get(RESULT_VERSION));
        result.put("proposal_id", proposal.get("id"));
        return result;
    }

    private void markStale(UUID proposalId) {
        jdbc.sql("UPDATE proposal SET state = 'stale' WHERE id = :id AND state = 'pending'").param("id", proposalId)
                .update();
    }

    private Long currentVersion(UUID workspaceId, UUID noteId) {
        return jdbc.sql("SELECT version FROM note WHERE id = :id AND workspace_id = :w AND deleted_at IS NULL")
                .param("id", noteId).param("w", workspaceId).query(Long.class).optional().orElse(null);
    }

    /** Applies the patch fields (title, blocks, category_id, tag_ids) present in the proposal. */
    private NoteStore.NoteState apply(NoteStore.NoteState base, JsonNode patch) {
        String title = patch.path(TITLE).isString() ? patch.get(TITLE).stringValue() : base.title();
        JsonNode blocks = patch.has(BLOCKS) ? patch.get(BLOCKS) : base.blocks();
        UUID category = base.categoryId();
        if (patch.has(CATEGORY_ID)) {
            category = patch.get(CATEGORY_ID).isNull() ? null : Body.uuid(patch.get(CATEGORY_ID), CATEGORY_ID);
        }
        List<UUID> tags = base.tagIds();
        if (patch.path(TAG_IDS).isArray()) {
            tags = new ArrayList<>();
            for (JsonNode tag : patch.get(TAG_IDS).values()) {
                tags.add(Body.uuid(tag, TAG_IDS));
            }
        }
        return new NoteStore.NoteState(base.projectId(), category,
                title == null || title.isBlank() ? NoteStore.UNTITLED : title, blocks, tags);
    }

    /** Note state of revision {@code revisionNo}, dropping tags and category deleted since. */
    private NoteStore.NoteState revision(UUID workspaceId, UUID noteId, long revisionNo) {
        Map<String, Object> revision = jdbc.sql("""
                SELECT r.title, r.blocks, r.project_id_snapshot,
                    (SELECT c.id FROM category c WHERE c.id = r.category_id_snapshot) AS category_id,
                    ARRAY(SELECT t.id FROM tag t WHERE t.id = ANY (r.tag_ids_snapshot) ORDER BY t.id) AS tag_ids
                FROM note_revision r WHERE r.workspace_id = :w AND r.note_id = :n AND r.revision_no = :v""")
                .param("w", workspaceId).param("n", noteId).param("v", revisionNo).query().listOfRows().stream()
                .findFirst().orElseThrow(() -> ApiProblem.invalidState("Révision d'origine introuvable."));
        Map<String, Object> note = notes.load(workspaceId, noteId, false);
        return new NoteStore.NoteState((UUID) note.get("project_id"), (UUID) revision.get(CATEGORY_ID),
                (String) revision.get(TITLE), rows.json(revision.get(BLOCKS)), Rows.uuids(revision.get(TAG_IDS)));
    }

    private JsonNode basePatch(Map<String, Object> proposal) {
        if (((String) proposal.get("operation")).endsWith("_task")) {
            return rows.json(proposal.get("before_snapshot"));
        }
        if (!Set.of(UPDATE_NOTE, "trash_note").contains(proposal.get("operation"))) {
            return rows.mapper().createObjectNode();
        }
        return jdbc.sql("""
                SELECT title, blocks FROM note_revision WHERE workspace_id = :w AND note_id = :n
                    AND revision_no = :v""")
                .param("w", proposal.get("workspace_id")).param("n", proposal.get(TARGET))
                .param("v", proposal.get("base_version")).query().listOfRows().stream().findFirst()
                .map(revision -> {
                    ObjectNode before = rows.mapper().createObjectNode();
                    before.put(TITLE, (String) revision.get(TITLE));
                    before.set(BLOCKS, rows.json(revision.get(BLOCKS)));
                    return before;
                }).orElse(rows.mapper().createObjectNode());
    }

    private String patchText(JsonNode patch) {
        return text(patch.path(TITLE).asString(""), patch.get(BLOCKS));
    }

    private static String text(String title, JsonNode blocks) {
        String body;
        try {
            body = blocks == null ? "" : NoteBlocks.validate(blocks, BLOCKS).plainText();
        } catch (ApiProblem invalid) {
            body = "";
        }
        return (title == null ? "" : title) + "\n" + body.stripTrailing();
    }
}
