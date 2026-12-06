package fr.tiogars.domaintemplate.api.content;

import java.util.Map;
import java.util.UUID;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import fr.tiogars.domaintemplate.api.support.Http;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import tools.jackson.databind.JsonNode;

/** Notes, revisions, trash and search of a workspace. */
@Tag(name = "Notes", description = "Notes, révisions, corbeille et recherche.")
@RestController
public class NoteController {
    private static final String W = "/api/v1/workspaces/{workspaceId}";
    private static final String NOTE = W + "/notes/{noteId}";
    private static final String IF_MATCH = "If-Match";

    private final Notes notes;
    private final Trash trash;
    private final Search search;

    public NoteController(Notes notes, Trash trash, Search search) {
        this.notes = notes;
        this.trash = trash;
        this.search = search;
    }

    @Operation(summary = "Notes", description = "Filtres project_id, category_id, tag_id, uncategorized.")
    @GetMapping(W + "/notes")
    public ResponseEntity<Map<String, Object>> list(@PathVariable UUID workspaceId,
            @RequestParam(name = "project_id", required = false) UUID projectId,
            @RequestParam(name = "category_id", required = false) UUID categoryId,
            @RequestParam(name = "tag_id", required = false) UUID tagId,
            @RequestParam(defaultValue = "false") boolean uncategorized,
            @RequestParam(required = false) Integer limit, @RequestParam(required = false) String cursor) {
        return Http.ok(notes.list(workspaceId, new Notes.Filter(projectId, categoryId, tagId, uncategorized), limit,
                cursor));
    }

    @Operation(summary = "Créer une note", description = "project_id omis : projet par défaut ; titre vide : "
            + "« Sans titre ».")
    @PostMapping(W + "/notes")
    public ResponseEntity<Map<String, Object>> create(@PathVariable UUID workspaceId,
            @RequestBody(required = false) JsonNode body) {
        Map<String, Object> view = notes.create(workspaceId, body);
        return Http.created("/api/v1/workspaces/" + workspaceId + "/notes/" + view.get("id"), view);
    }

    @Operation(summary = "Lire une note")
    @GetMapping(NOTE)
    public ResponseEntity<Map<String, Object>> get(@PathVariable UUID workspaceId, @PathVariable UUID noteId) {
        return Http.ok(notes.get(workspaceId, noteId));
    }

    @Operation(summary = "Modifier une note", description = "If-Match requis ; crée une révision.")
    @PatchMapping(NOTE)
    public ResponseEntity<Map<String, Object>> update(@PathVariable UUID workspaceId, @PathVariable UUID noteId,
            @RequestHeader(value = IF_MATCH, required = false) String ifMatch,
            @RequestBody(required = false) JsonNode body) {
        return Http.ok(notes.update(workspaceId, noteId, Http.ifMatch(ifMatch), body));
    }

    @Operation(summary = "Mettre une note à la corbeille")
    @DeleteMapping(NOTE)
    public ResponseEntity<Void> delete(@PathVariable UUID workspaceId, @PathVariable UUID noteId) {
        notes.delete(workspaceId, noteId);
        return Http.noContent();
    }

    @Operation(summary = "Révisions d'une note")
    @GetMapping(NOTE + "/revisions")
    public ResponseEntity<Map<String, Object>> revisions(@PathVariable UUID workspaceId, @PathVariable UUID noteId,
            @RequestParam(required = false) Integer limit, @RequestParam(required = false) String cursor) {
        return Http.ok(notes.revisions(workspaceId, noteId, limit, cursor));
    }

    @Operation(summary = "Lire une révision")
    @GetMapping(NOTE + "/revisions/{revisionNo}")
    public ResponseEntity<Map<String, Object>> revision(@PathVariable UUID workspaceId, @PathVariable UUID noteId,
            @PathVariable long revisionNo) {
        return Http.ok(notes.revision(workspaceId, noteId, revisionNo));
    }

    @Operation(summary = "Restaurer une révision", description = "If-Match requis ; 409 avec aperçu si un "
            + "classement a disparu, sauf allow_missing_classification=true.")
    @PostMapping(NOTE + "/restore-revision")
    public ResponseEntity<Map<String, Object>> restore(@PathVariable UUID workspaceId, @PathVariable UUID noteId,
            @RequestHeader(value = IF_MATCH, required = false) String ifMatch,
            @RequestBody(required = false) JsonNode body) {
        return Http.ok(notes.restore(workspaceId, noteId, Http.ifMatch(ifMatch), body));
    }

    @Operation(summary = "Corbeille", description = "type = notes, projects, conversations ou tasks ; 30 jours.")
    @GetMapping(W + "/trash")
    public ResponseEntity<Map<String, Object>> trash(@PathVariable UUID workspaceId,
            @RequestParam(required = false) String type, @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) String cursor) {
        return Http.ok(trash.list(workspaceId, type, limit, cursor));
    }

    @Operation(summary = "Restaurer depuis la corbeille", description = "Le projet parent doit être actif.")
    @PostMapping(W + "/trash/{type}/{id}/restore")
    public ResponseEntity<Map<String, Object>> restoreTrash(@PathVariable UUID workspaceId, @PathVariable String type,
            @PathVariable UUID id) {
        return Http.ok(trash.restore(workspaceId, type, id));
    }

    @Operation(summary = "Recherche plein texte", description = "q 2–200 caractères ; filtres project_id, type "
            + "(note, message), tag_id.")
    @GetMapping(W + "/search")
    public ResponseEntity<Map<String, Object>> search(@PathVariable UUID workspaceId,
            @RequestParam(required = false) String q,
            @RequestParam(name = "project_id", required = false) UUID projectId,
            @RequestParam(required = false) String type, @RequestParam(name = "tag_id", required = false) UUID tagId,
            @RequestParam(required = false) Integer limit, @RequestParam(required = false) String cursor) {
        return Http.ok(search.search(workspaceId, new Search.Criteria(q, projectId, type, tagId), limit, cursor));
    }
}
