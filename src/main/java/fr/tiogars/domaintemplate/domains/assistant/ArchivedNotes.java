package fr.tiogars.domaintemplate.domains.assistant;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import fr.tiogars.domaintemplate.api.content.NoteStore;
import fr.tiogars.domaintemplate.api.content.Pages;
import fr.tiogars.domaintemplate.api.support.Access;
import fr.tiogars.domaintemplate.api.support.ApiProblem;
import fr.tiogars.domaintemplate.api.support.Rows;

/** Read-only relational snapshots of notes in the trash; never reads the global backup. */
@RestController
@RequestMapping("/api/v1/workspaces/{workspaceId}/trash/notes/{noteId}")
public class ArchivedNotes {
    private final JdbcClient jdbc;
    private final Access access;
    private final NoteStore notes;
    private final Pages pages;
    private final Rows rows;

    public ArchivedNotes(JdbcClient jdbc, Access access, NoteStore notes, Pages pages, Rows rows) {
        this.jdbc = jdbc;
        this.access = access;
        this.notes = notes;
        this.pages = pages;
        this.rows = rows;
    }

    private Map<String, Object> require(UUID workspace, UUID note) {
        access.require(workspace, Access.READER);
        return jdbc.sql("SELECT * FROM note WHERE workspace_id = :w AND id = :n AND deleted_at IS NOT NULL")
                .param("w", workspace).param("n", note).query().listOfRows().stream().findFirst()
                .orElseThrow(ApiProblem::notFound);
    }

    @GetMapping("/snapshot")
    public Map<String, Object> snapshot(@PathVariable UUID workspaceId, @PathVariable UUID noteId) {
        return notes.view(require(workspaceId, noteId), false);
    }

    @GetMapping("/revisions")
    public Map<String, Object> revisions(@PathVariable UUID workspaceId, @PathVariable UUID noteId,
            @RequestParam(required = false) Integer limit, @RequestParam(required = false) String cursor) {
        require(workspaceId, noteId);
        var query = new Pages.Query("SELECT * FROM note_revision WHERE workspace_id = :w AND note_id = :n",
                "created_at", "id").param("w", workspaceId).param("n", noteId);
        return pages.page(query, limit, cursor, "archived-revisions|" + workspaceId + "|" + noteId, row -> {
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("revision_no", row.get("revision_no"));
            view.put("title", row.get("title"));
            view.put("blocks", rows.json(row.get("blocks")));
            view.put("project_id", row.get("project_id_snapshot"));
            view.put("category_id", row.get("category_id_snapshot"));
            view.put("tag_ids", Rows.uuids(row.get("tag_ids_snapshot")));
            view.put("created_at", Rows.instant(row.get("created_at")));
            return view;
        });
    }
}
