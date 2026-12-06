package fr.tiogars.domaintemplate.api.content;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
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

/**
 * Categories and tags: names unique per workspace after normalization. Deleting one removes the current
 * references through new note versions (origin {@code classification}); history keeps the old identifiers.
 */
@Service
public class Classifications {
    /** The two classification tables, sharing the same columns. */
    public enum Kind {
        CATEGORY("category", "categories", true), TAG("tag", "tags", false);

        private final String table;
        private final String path;
        private final boolean colored;

        Kind(String table, String path, boolean colored) {
            this.table = table;
            this.path = path;
            this.colored = colored;
        }

        public String path() {
            return path;
        }
    }

    private static final String COLUMNS = "id, workspace_id, name, color, version, created_at, updated_at";
    private static final String NAME = "name";
    private static final String COLOR = "color";

    private final JdbcClient jdbc;
    private final Access access;
    private final Audit audit;
    private final Pages pages;
    private final NoteStore notes;

    public Classifications(JdbcClient jdbc, Access access, Audit audit, Pages pages, NoteStore notes) {
        this.jdbc = jdbc;
        this.access = access;
        this.audit = audit;
        this.pages = pages;
        this.notes = notes;
    }

    public Map<String, Object> list(Kind kind, UUID workspaceId, Integer limit, String cursor) {
        access.require(workspaceId, Access.READER);
        Pages.Query query = new Pages.Query("SELECT " + COLUMNS + " FROM " + kind.table + " WHERE workspace_id = :w",
                "created_at", "id").param("w", workspaceId);
        return pages.page(query, limit, cursor, kind.path + "|" + workspaceId, Classifications::view);
    }

    @Transactional
    public Map<String, Object> create(Kind kind, UUID workspaceId, JsonNode json) {
        access.require(workspaceId, Access.EDITOR);
        Body body = kind.colored ? Body.of(json, NAME, COLOR) : Body.of(json, NAME);
        String name = name(body);
        String color = kind.colored ? color(body) : null;
        unique(kind, workspaceId, null, name);
        UUID id = UUID.randomUUID();
        jdbc.sql("INSERT INTO " + kind.table + " (id, workspace_id, name, normalized_name, color) "
                + "VALUES (:id, :w, :n, :norm, :c)")
                .param("id", id).param("w", workspaceId).param("n", name).param("norm", normalize(name))
                .param("c", color).update();
        return view(row(kind, workspaceId, id, false));
    }

    public Map<String, Object> get(Kind kind, UUID workspaceId, UUID id) {
        access.require(workspaceId, Access.READER);
        return view(row(kind, workspaceId, id, false));
    }

    @Transactional
    public Map<String, Object> update(Kind kind, UUID workspaceId, UUID id, long expected, JsonNode json) {
        access.require(workspaceId, Access.EDITOR);
        Body body = kind.colored ? Body.of(json, NAME, COLOR) : Body.of(json, NAME);
        Map<String, Object> current = row(kind, workspaceId, id, true);
        long version = Rows.number(current.get("version"));
        if (version != expected) {
            throw Http.conflict(version);
        }
        String name = body.has(NAME) ? name(body) : (String) current.get(NAME);
        String color = body.has(COLOR) ? color(body) : (String) current.get(COLOR);
        unique(kind, workspaceId, id, name);
        jdbc.sql("UPDATE " + kind.table + " SET name = :n, normalized_name = :norm, color = :c, "
                + "version = version + 1, updated_at = now() WHERE id = :id")
                .param("n", name).param("norm", normalize(name)).param("c", color).param("id", id).update();
        return view(row(kind, workspaceId, id, false));
    }

    /** Writes a new version of every live note referencing it, then deletes the classification. */
    @Transactional
    public void delete(Kind kind, UUID workspaceId, UUID id) {
        Access.Actor actor = access.require(workspaceId, Access.EDITOR);
        row(kind, workspaceId, id, true);
        String referencing = kind == Kind.CATEGORY
                ? "SELECT id, version FROM note WHERE workspace_id = :w AND category_id = :c AND deleted_at IS NULL"
                : """
                SELECT n.id, n.version FROM note n JOIN note_tag nt ON nt.note_id = n.id
                WHERE n.workspace_id = :w AND nt.tag_id = :c AND n.deleted_at IS NULL""";
        List<Map<String, Object>> affected = jdbc.sql(referencing + " ORDER BY id FOR UPDATE")
                .param("w", workspaceId).param("c", id).query().listOfRows();
        for (Map<String, Object> note : affected) {
            UUID noteId = (UUID) note.get("id");
            NoteStore.NoteState state = notes.state(notes.load(workspaceId, noteId, true));
            List<UUID> tags = new ArrayList<>(state.tagIds());
            tags.remove(id);
            NoteStore.NoteState next = new NoteStore.NoteState(state.projectId(),
                    kind == Kind.CATEGORY ? null : state.categoryId(), state.title(), state.blocks(), tags);
            notes.update(workspaceId, noteId, Rows.number(note.get("version")), next, actor.accountId(),
                    "classification", null);
        }
        jdbc.sql("DELETE FROM " + kind.table + " WHERE id = :id").param("id", id).update();
        audit.record(workspaceId, actor.accountId(), kind.table + ".deleted", kind.table, id,
                Map.of("notes_updated", affected.size()));
    }

    /** NFKC, trimmed, inner whitespace collapsed and lower-cased (root locale). */
    static String normalize(String name) {
        return Normalizer.normalize(name, Normalizer.Form.NFKC).strip().replaceAll("\\s+", " ")
                .toLowerCase(Locale.ROOT);
    }

    private static String name(Body body) {
        String name = body.string(NAME, 1, 60, true).replaceAll("\\s+", " ");
        if (normalize(name).isEmpty()) {
            throw ApiProblem.validation(NAME, "LENGTH", "Le nom doit contenir entre 1 et 60 caractères.");
        }
        return name;
    }

    private static String color(Body body) {
        String color = body.string(COLOR, 7, 7, false);
        if (color != null && !color.matches("#[0-9a-fA-F]{6}")) {
            throw ApiProblem.validation(COLOR, "INVALID", "Couleur attendue au format #RRGGBB.");
        }
        return color == null ? null : color.toLowerCase(Locale.ROOT);
    }

    private void unique(Kind kind, UUID workspaceId, UUID self, String name) {
        boolean taken = jdbc.sql("SELECT count(*) FROM " + kind.table + " WHERE workspace_id = :w "
                + "AND normalized_name = :norm AND id IS DISTINCT FROM CAST(:self AS uuid)")
                .param("w", workspaceId).param("norm", normalize(name)).param("self", self).query(Long.class)
                .single() > 0;
        if (taken) {
            throw ApiProblem.validation(NAME, "DUPLICATE", "Ce nom existe déjà dans l'espace.");
        }
    }

    private Map<String, Object> row(Kind kind, UUID workspaceId, UUID id, boolean lock) {
        List<Map<String, Object>> found = jdbc.sql("SELECT " + COLUMNS + " FROM " + kind.table
                + " WHERE id = :id AND workspace_id = :w" + (lock ? " FOR UPDATE" : ""))
                .param("id", id).param("w", workspaceId).query().listOfRows();
        if (found.isEmpty()) {
            throw ApiProblem.notFound();
        }
        return found.get(0);
    }

    private static Map<String, Object> view(Map<String, Object> row) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", row.get("id"));
        view.put("workspace_id", row.get("workspace_id"));
        view.put(NAME, row.get(NAME));
        view.put(COLOR, row.get(COLOR));
        view.put("version", row.get("version"));
        view.put("created_at", Rows.instant(row.get("created_at")));
        view.put("updated_at", Rows.instant(row.get("updated_at")));
        return view;
    }
}
