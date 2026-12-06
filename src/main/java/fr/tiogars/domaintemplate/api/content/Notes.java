package fr.tiogars.domaintemplate.api.content;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import fr.tiogars.domaintemplate.api.support.Access;
import fr.tiogars.domaintemplate.api.support.ApiProblem;
import fr.tiogars.domaintemplate.api.support.Audit;
import fr.tiogars.domaintemplate.api.support.Body;
import fr.tiogars.domaintemplate.api.support.Http;
import fr.tiogars.domaintemplate.api.support.Rows;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;

/** Notes of a workspace, their revisions and restorations; every write goes through {@link NoteStore}. */
@Service
public class Notes {
    private static final String TITLE = "title";
    private static final String BLOCKS = "blocks";
    private static final String PROJECT = "project_id";
    private static final String CATEGORY = "category_id";
    private static final String TAGS = "tag_ids";
    private static final String NOTE = "note";
    private static final String SUMMARY = """
            SELECT n.id, n.workspace_id, n.project_id, n.category_id, n.title, left(n.body_text, 200) AS excerpt,
                (SELECT coalesce(array_agg(nt.tag_id ORDER BY nt.tag_id), '{}') FROM note_tag nt
                    WHERE nt.note_id = n.id) AS tag_ids,
                n.version, n.created_at, n.updated_at
            FROM note n
            WHERE n.workspace_id = :w AND n.deleted_at IS NULL""";
    private static final String REVISIONS = """
            SELECT id, revision_no, title, blocks, project_id_snapshot, category_id_snapshot, tag_ids_snapshot,
                actor_id, origin, proposal_id, created_at
            FROM note_revision WHERE workspace_id = :w AND note_id = :n""";

    private final JdbcClient jdbc;
    private final Access access;
    private final Audit audit;
    private final Pages pages;
    private final NoteStore store;
    private final Rows rows;

    public Notes(JdbcClient jdbc, Access access, Audit audit, Pages pages, NoteStore store, Rows rows) {
        this.jdbc = jdbc;
        this.access = access;
        this.audit = audit;
        this.pages = pages;
        this.store = store;
        this.rows = rows;
    }

    /** Filters of {@code GET W/notes}. */
    public record Filter(UUID projectId, UUID categoryId, UUID tagId, boolean uncategorized) {
    }

    public Map<String, Object> list(UUID workspaceId, Filter filter, Integer limit, String cursor) {
        access.require(workspaceId, Access.READER);
        if (filter.uncategorized() && filter.categoryId() != null) {
            throw ApiProblem.validation("uncategorized", "CONFLICT",
                    "uncategorized et category_id ne peuvent pas être combinés.");
        }
        StringBuilder sql = new StringBuilder(SUMMARY);
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("w", workspaceId);
        if (filter.projectId() != null) {
            sql.append(" AND n.project_id = :p");
            params.put("p", filter.projectId());
        }
        if (filter.categoryId() != null) {
            sql.append(" AND n.category_id = :c");
            params.put("c", filter.categoryId());
        }
        if (filter.uncategorized()) {
            sql.append(" AND n.category_id IS NULL");
        }
        if (filter.tagId() != null) {
            sql.append(" AND EXISTS (SELECT 1 FROM note_tag f WHERE f.note_id = n.id AND f.tag_id = :t)");
            params.put("t", filter.tagId());
        }
        Pages.Query query = new Pages.Query(sql.toString(), "n.created_at", "n.id", params);
        return pages.page(query, limit, cursor, "notes|" + workspaceId + "|" + filter, Notes::summary);
    }

    @Transactional
    public Map<String, Object> create(UUID workspaceId, JsonNode json) {
        Access.Actor actor = access.require(workspaceId, Access.EDITOR);
        Body body = Body.of(json, PROJECT, TITLE, CATEGORY, TAGS, BLOCKS);
        UUID projectId = body.uuid(PROJECT, false);
        if (projectId == null) {
            projectId = jdbc.sql("SELECT default_project_id FROM workspace WHERE id = :w").param("w", workspaceId)
                    .query(UUID.class).single();
        }
        JsonNode blocks = body.has(BLOCKS) && !body.isNull(BLOCKS) ? body.get(BLOCKS)
                : JsonNodeFactory.instance.arrayNode();
        NoteStore.NoteState state = new NoteStore.NoteState(projectId, body.uuid(CATEGORY, false), title(body),
                blocks, body.uuids(TAGS, NoteStore.MAX_TAGS));
        UUID id = store.create(workspaceId, state, actor.accountId(), "manual", null);
        return store.view(store.load(workspaceId, id, false), true);
    }

    public Map<String, Object> get(UUID workspaceId, UUID noteId) {
        Access.Actor actor = access.require(workspaceId, Access.READER);
        return store.view(store.load(workspaceId, noteId, false), actor.atLeast(Access.EDITOR));
    }

    @Transactional
    public Map<String, Object> update(UUID workspaceId, UUID noteId, long expected, JsonNode json) {
        Access.Actor actor = access.require(workspaceId, Access.EDITOR);
        Body body = Body.of(json, PROJECT, TITLE, CATEGORY, TAGS, BLOCKS);
        Map<String, Object> current = store.load(workspaceId, noteId, true);
        NoteStore.NoteState state = store.state(current);
        requireWritableProject(workspaceId, state.projectId());
        NoteStore.NoteState next = new NoteStore.NoteState(
                body.has(PROJECT) ? body.uuid(PROJECT, true) : state.projectId(),
                body.has(CATEGORY) ? body.uuid(CATEGORY, false) : state.categoryId(),
                body.has(TITLE) ? title(body) : state.title(),
                body.has(BLOCKS) ? body.get(BLOCKS) : state.blocks(),
                body.has(TAGS) ? body.uuids(TAGS, NoteStore.MAX_TAGS) : state.tagIds());
        store.update(workspaceId, noteId, expected, next, actor.accountId(), "manual", null);
        return store.view(store.load(workspaceId, noteId, false), true);
    }

    /** Moves the note to the trash (30 days) and makes pending proposals on it stale. */
    @Transactional
    public void delete(UUID workspaceId, UUID noteId) {
        Access.Actor actor = access.require(workspaceId, Access.EDITOR);
        Map<String, Object> note = store.load(workspaceId, noteId, true);
        requireWritableProject(workspaceId, (UUID) note.get(PROJECT));
        jdbc.sql("""
                UPDATE note SET deleted_at = now(), trash_batch = :b, version = version + 1, updated_at = now()
                WHERE id = :id""").param("b", UUID.randomUUID()).param("id", noteId).update();
        jdbc.sql("""
                UPDATE proposal SET state = 'stale' WHERE workspace_id = :w AND target_note_id = :n
                    AND state = 'pending'""").param("w", workspaceId).param("n", noteId).update();
        audit.record(workspaceId, actor.accountId(), "note.deleted", NOTE, noteId, Map.of());
    }

    public Map<String, Object> revisions(UUID workspaceId, UUID noteId, Integer limit, String cursor) {
        access.require(workspaceId, Access.READER);
        store.load(workspaceId, noteId, false);
        Pages.Query query = new Pages.Query(REVISIONS, "created_at", "id").param("w", workspaceId)
                .param("n", noteId);
        return pages.page(query, limit, cursor, "revisions|" + noteId, this::revision);
    }

    public Map<String, Object> revision(UUID workspaceId, UUID noteId, long number) {
        access.require(workspaceId, Access.READER);
        store.load(workspaceId, noteId, false);
        return revision(revisionRow(workspaceId, noteId, number));
    }

    /**
     * Writes the content and classification of an old revision as a new version, in the note's current project.
     * Classifications deleted since then need {@code allow_missing_classification}; otherwise 409 with a preview.
     */
    @Transactional
    public Map<String, Object> restore(UUID workspaceId, UUID noteId, long expected, JsonNode json) {
        Access.Actor actor = access.require(workspaceId, Access.EDITOR);
        Body body = Body.of(json, "revision_no", "allow_missing_classification");
        long number = body.integer("revision_no", 1, Long.MAX_VALUE, true);
        Boolean allowMissing = body.bool("allow_missing_classification", false);
        Map<String, Object> current = store.load(workspaceId, noteId, true);
        long version = Rows.number(current.get("version"));
        if (version != expected) {
            throw Http.conflict(version);
        }
        requireWritableProject(workspaceId, (UUID) current.get(PROJECT));
        Map<String, Object> revision = revisionRow(workspaceId, noteId, number);
        UUID category = (UUID) revision.get("category_id_snapshot");
        UUID missingCategory = category != null && !exists("category", workspaceId, category) ? category : null;
        List<UUID> tags = new ArrayList<>();
        List<UUID> missingTags = new ArrayList<>();
        for (UUID tag : Rows.uuids(revision.get("tag_ids_snapshot"))) {
            (exists("tag", workspaceId, tag) ? tags : missingTags).add(tag);
        }
        NoteStore.NoteState next = new NoteStore.NoteState((UUID) current.get(PROJECT),
                missingCategory == null ? category : null, (String) revision.get(TITLE),
                rows.json(revision.get(BLOCKS)), tags);
        if ((missingCategory != null || !missingTags.isEmpty()) && !Boolean.TRUE.equals(allowMissing)) {
            Map<String, Object> preview = new LinkedHashMap<>();
            preview.put(TITLE, next.title());
            preview.put(PROJECT, next.projectId());
            preview.put(CATEGORY, next.categoryId());
            preview.put(TAGS, next.tagIds());
            preview.put(BLOCKS, next.blocks());
            throw ApiProblem.invalidState("Des catégories ou tags de cette révision ont été supprimés ; confirmez "
                    + "la restauration sans eux avec allow_missing_classification=true.")
                    .with("reason", "MISSING_CLASSIFICATION").with("missing_category_id", missingCategory)
                    .with("missing_tag_ids", missingTags).with("preview", preview);
        }
        store.update(workspaceId, noteId, expected, next, actor.accountId(), "restoration", null);
        audit.record(workspaceId, actor.accountId(), "note.revision_restored", NOTE, noteId,
                Map.of("revision_no", number));
        return store.view(store.load(workspaceId, noteId, false), true);
    }

    private void requireWritableProject(UUID workspaceId, UUID projectId) {
        boolean archived = jdbc.sql("SELECT archived_at IS NOT NULL FROM project WHERE id = :p AND workspace_id = :w")
                .param("p", projectId).param("w", workspaceId).query(Boolean.class).optional().orElse(false);
        if (archived) {
            throw new ApiProblem(409, "PROJECT_ARCHIVED", "Le projet est archivé.");
        }
    }

    private boolean exists(String table, UUID workspaceId, UUID id) {
        return jdbc.sql("SELECT count(*) FROM " + table + " WHERE id = :id AND workspace_id = :w").param("id", id)
                .param("w", workspaceId).query(Long.class).single() > 0;
    }

    private Map<String, Object> revisionRow(UUID workspaceId, UUID noteId, long number) {
        return jdbc.sql(REVISIONS + " AND revision_no = :no").param("w", workspaceId).param("n", noteId)
                .param("no", number).query().listOfRows().stream().findFirst().orElseThrow(ApiProblem::notFound);
    }

    private static String title(Body body) {
        String title = body.string(TITLE, 0, 200, false);
        return title == null || title.isEmpty() ? NoteStore.UNTITLED : title;
    }

    private Map<String, Object> revision(Map<String, Object> row) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("revision_no", row.get("revision_no"));
        view.put(TITLE, row.get(TITLE));
        view.put(BLOCKS, rows.json(row.get(BLOCKS)));
        view.put(PROJECT, row.get("project_id_snapshot"));
        view.put(CATEGORY, row.get("category_id_snapshot"));
        view.put(TAGS, Rows.uuids(row.get("tag_ids_snapshot")));
        view.put("actor_id", row.get("actor_id"));
        view.put("origin", row.get("origin"));
        view.put("proposal_id", row.get("proposal_id"));
        view.put("created_at", Rows.instant(row.get("created_at")));
        return view;
    }

    private static Map<String, Object> summary(Map<String, Object> row) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", row.get("id"));
        view.put("workspace_id", row.get("workspace_id"));
        view.put(PROJECT, row.get(PROJECT));
        view.put(CATEGORY, row.get(CATEGORY));
        view.put(TITLE, row.get(TITLE));
        view.put("excerpt", row.get("excerpt"));
        view.put(TAGS, Rows.uuids(row.get(TAGS)));
        view.put("version", row.get("version"));
        view.put("created_at", Rows.instant(row.get("created_at")));
        view.put("updated_at", Rows.instant(row.get("updated_at")));
        return view;
    }
}
