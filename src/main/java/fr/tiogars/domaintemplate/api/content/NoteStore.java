package fr.tiogars.domaintemplate.api.content;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import fr.tiogars.domaintemplate.api.support.ApiProblem;
import fr.tiogars.domaintemplate.api.support.Http;
import fr.tiogars.domaintemplate.api.support.Rows;
import tools.jackson.databind.JsonNode;

/**
 * Single write path of notes: every change bumps the version, writes the matching revision snapshot, keeps
 * note_tag / note_file in sync and makes pending proposals on older versions stale. Used by manual edits,
 * restorations, classification removals and accepted AI proposals.
 */
@Service
public class NoteStore {
    public static final String COLUMNS = """
            id, workspace_id, project_id, category_id, title, blocks, deleted_at, created_by, version, created_at,
            updated_at""";
    public static final String UNTITLED = "Sans titre";
    public static final int MAX_TAGS = 50;

    private final JdbcClient jdbc;
    private final Rows rows;

    public NoteStore(JdbcClient jdbc, Rows rows) {
        this.jdbc = jdbc;
        this.rows = rows;
    }

    /** Complete content and classification of a note version. */
    public record NoteState(UUID projectId, UUID categoryId, String title, JsonNode blocks, List<UUID> tagIds) {
    }

    /** Live note (not in trash, project not deleted) or 404; {@code lock} adds FOR UPDATE. */
    public Map<String, Object> load(UUID workspaceId, UUID noteId, boolean lock) {
        List<Map<String, Object>> found = jdbc.sql("SELECT " + COLUMNS + " FROM note WHERE id = :id AND "
                + "workspace_id = :w AND deleted_at IS NULL" + (lock ? " FOR UPDATE" : ""))
                .param("id", noteId).param("w", workspaceId).query().listOfRows();
        if (found.isEmpty()) {
            throw ApiProblem.notFound();
        }
        return found.get(0);
    }

    public List<UUID> tagIds(UUID workspaceId, UUID noteId) {
        return jdbc.sql("SELECT tag_id FROM note_tag WHERE workspace_id = :w AND note_id = :n ORDER BY tag_id")
                .param("w", workspaceId).param("n", noteId).query(UUID.class).list();
    }

    public NoteState state(Map<String, Object> note) {
        return new NoteState((UUID) note.get("project_id"), (UUID) note.get("category_id"),
                (String) note.get("title"), rows.json(note.get("blocks")),
                tagIds((UUID) note.get("workspace_id"), (UUID) note.get("id")));
    }

    @Transactional
    public UUID create(UUID workspaceId, NoteState state, UUID actorId, String origin, UUID proposalId) {
        NoteBlocks.Validated validated = check(workspaceId, state);
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO note (id, workspace_id, project_id, category_id, title, blocks, body_text, created_by)
                VALUES (:id, :w, :p, :c, :t, CAST(:b AS jsonb), :text, :a)""")
                .param("id", id).param("w", workspaceId).param("p", state.projectId())
                .param("c", state.categoryId()).param("t", state.title()).param("b", state.blocks().toString())
                .param("text", validated.plainText()).param("a", actorId).update();
        associate(workspaceId, id, state, validated);
        revision(workspaceId, id, 1, state, actorId, origin, proposalId);
        return id;
    }

    /** Writes a new version if the note is still at {@code expectedVersion}; returns the new version. */
    @Transactional
    public long update(UUID workspaceId, UUID noteId, long expectedVersion, NoteState state, UUID actorId,
            String origin, UUID proposalId) {
        Map<String, Object> current = load(workspaceId, noteId, true);
        long version = Rows.number(current.get("version"));
        if (version != expectedVersion) {
            throw Http.conflict(version);
        }
        NoteBlocks.Validated validated = check(workspaceId, state, !"classification".equals(origin));
        long next = version + 1;
        jdbc.sql("""
                UPDATE note SET project_id = :p, category_id = :c, title = :t, blocks = CAST(:b AS jsonb),
                    body_text = :text, version = :next, updated_at = now() WHERE id = :id""")
                .param("p", state.projectId()).param("c", state.categoryId()).param("t", state.title())
                .param("b", state.blocks().toString()).param("text", validated.plainText()).param("next", next)
                .param("id", noteId).update();
        jdbc.sql("DELETE FROM note_tag WHERE workspace_id = :w AND note_id = :n").param("w", workspaceId)
                .param("n", noteId).update();
        jdbc.sql("DELETE FROM note_file WHERE workspace_id = :w AND note_id = :n").param("w", workspaceId)
                .param("n", noteId).update();
        associate(workspaceId, noteId, state, validated);
        revision(workspaceId, noteId, next, state, actorId, origin, proposalId);
        jdbc.sql("""
                UPDATE proposal SET state = 'stale' WHERE workspace_id = :w AND target_note_id = :n
                    AND state = 'pending'""")
                .param("w", workspaceId).param("n", noteId).update();
        return next;
    }

    /** Validates title, blocks, limits and same-workspace references (project, category, tags, files). */
    public NoteBlocks.Validated check(UUID workspaceId, NoteState state) {
        return check(workspaceId, state, true);
    }

    /**
     * Same as {@link #check(UUID, NoteState)}; {@code enforceArchived=false} lets a classification removal update
     * notes of archived projects.
     */
    public NoteBlocks.Validated check(UUID workspaceId, NoteState state, boolean enforceArchived) {
        if (state.title() == null || state.title().isBlank() || state.title().length() > 200) {
            throw ApiProblem.validation("title", "LENGTH", "Le titre doit contenir entre 1 et 200 caractères.");
        }
        NoteBlocks.Validated validated = NoteBlocks.validate(state.blocks(), "blocks");
        if (state.tagIds().size() > MAX_TAGS) {
            throw ApiProblem.validation("tag_ids", "TOO_MANY", "50 tags maximum.");
        }
        List<Map<String, Object>> project = jdbc.sql(
                "SELECT archived_at FROM project WHERE id = :p AND workspace_id = :w AND deleted_at IS NULL")
                .param("p", state.projectId()).param("w", workspaceId).query().listOfRows();
        if (project.isEmpty()) {
            throw ApiProblem.validation("project_id", "NOT_FOUND", "Projet introuvable dans cet espace.");
        }
        if (enforceArchived && project.get(0).get("archived_at") != null) {
            throw new ApiProblem(409, "PROJECT_ARCHIVED", "Le projet est archivé.");
        }
        if (state.categoryId() != null && count("category", workspaceId, List.of(state.categoryId())) != 1) {
            throw ApiProblem.validation("category_id", "NOT_FOUND", "Catégorie introuvable dans cet espace.");
        }
        if (count("tag", workspaceId, state.tagIds()) != state.tagIds().size()) {
            throw ApiProblem.validation("tag_ids", "NOT_FOUND", "Tag introuvable dans cet espace.");
        }
        if (!validated.fileIds().isEmpty()) {
            long clean = jdbc.sql("""
                    SELECT count(*) FROM file WHERE workspace_id = :w AND id IN (:ids) AND state = 'clean'
                        AND deleted_at IS NULL AND purpose IN ('attachment', 'artifact')""")
                    .param("w", workspaceId).param("ids", List.copyOf(validated.fileIds())).query(Long.class)
                    .single();
            if (clean != validated.fileIds().size()) {
                throw ApiProblem.validation("blocks", "FILE_UNAVAILABLE",
                        "Un fichier référencé est absent, non vérifié ou d'un autre espace.");
            }
        }
        return validated;
    }

    public Map<String, Object> view(Map<String, Object> note, boolean canEdit) {
        UUID workspaceId = (UUID) note.get("workspace_id");
        UUID noteId = (UUID) note.get("id");
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", noteId);
        view.put("workspace_id", workspaceId);
        view.put("project_id", note.get("project_id"));
        view.put("category_id", note.get("category_id"));
        view.put("title", note.get("title"));
        view.put("blocks", rows.json(note.get("blocks")));
        view.put("tag_ids", tagIds(workspaceId, noteId));
        view.put("version", note.get("version"));
        view.put("created_at", Rows.instant(note.get("created_at")));
        view.put("updated_at", Rows.instant(note.get("updated_at")));
        view.put("capabilities", Map.of("edit", canEdit, "delete", canEdit, "propose", canEdit));
        return view;
    }

    @Transactional
    public void trash(UUID workspaceId, UUID noteId, long expected, UUID actor) {
        Map<String, Object> note = load(workspaceId, noteId, true);
        if (Rows.number(note.get("version")) != expected) {
            throw Http.conflict(Rows.number(note.get("version")));
        }
        List<Map<String, Object>> projects = jdbc.sql("""
                SELECT archived_at FROM project WHERE id = :p AND workspace_id = :w AND deleted_at IS NULL""")
                .param("p", note.get("project_id")).param("w", workspaceId).query().listOfRows();
        if (projects.isEmpty()) {
            throw ApiProblem.notFound();
        }
        if (projects.get(0).get("archived_at") != null) {
            throw new ApiProblem(409, "PROJECT_ARCHIVED", "Le projet est archivé.");
        }
        jdbc.sql("""
                UPDATE note SET deleted_at = now(), trash_batch = :b, version = version + 1, updated_at = now()
                WHERE id = :id""").param("b", UUID.randomUUID()).param("id", noteId).update();
        jdbc.sql("""
                UPDATE proposal SET state = 'stale' WHERE workspace_id = :w AND target_note_id = :n
                AND state = 'pending'""").param("w", workspaceId).param("n", noteId).update();
    }

    private long count(String table, UUID workspaceId, List<UUID> ids) {
        if (ids.isEmpty()) {
            return 0;
        }
        return jdbc.sql("SELECT count(*) FROM " + table + " WHERE workspace_id = :w AND id IN (:ids)")
                .param("w", workspaceId).param("ids", ids).query(Long.class).single();
    }

    private void associate(UUID workspaceId, UUID noteId, NoteState state, NoteBlocks.Validated validated) {
        for (UUID tag : state.tagIds()) {
            jdbc.sql("INSERT INTO note_tag (workspace_id, note_id, tag_id) VALUES (:w, :n, :t)")
                    .param("w", workspaceId).param("n", noteId).param("t", tag).update();
        }
        for (UUID file : validated.fileIds()) {
            jdbc.sql("INSERT INTO note_file (workspace_id, note_id, file_id) VALUES (:w, :n, :f)")
                    .param("w", workspaceId).param("n", noteId).param("f", file).update();
        }
    }

    private void revision(UUID workspaceId, UUID noteId, long number, NoteState state, UUID actorId, String origin,
            UUID proposalId) {
        jdbc.sql("""
                INSERT INTO note_revision (id, workspace_id, note_id, revision_no, title, blocks, project_id_snapshot,
                    category_id_snapshot, tag_ids_snapshot, actor_id, origin, proposal_id, created_at)
                VALUES (:id, :w, :n, :no, :t, CAST(:b AS jsonb), :p, :c, :tags, :a, :origin, :proposal, :at)""")
                .param("id", UUID.randomUUID()).param("w", workspaceId).param("n", noteId).param("no", number)
                .param("t", state.title()).param("b", state.blocks().toString()).param("p", state.projectId())
                .param("c", state.categoryId()).param("tags", state.tagIds().toArray(new UUID[0]))
                .param("a", actorId).param("origin", origin).param("proposal", proposalId)
                .param("at", Rows.timestamp(Instant.now())).update();
    }
}
