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

/** Projects, categories and tags of a workspace. */
@Tag(name = "Projets et classement", description = "Projets, archivage, catégories et tags.")
@RestController
public class ProjectController {
    private static final String W = "/api/v1/workspaces/{workspaceId}";
    private static final String IF_MATCH = "If-Match";

    private final Projects projects;
    private final Classifications classifications;

    public ProjectController(Projects projects, Classifications classifications) {
        this.projects = projects;
        this.classifications = classifications;
    }

    @Operation(summary = "Projets", description = "archived=false par défaut.")
    @GetMapping(W + "/projects")
    public ResponseEntity<Map<String, Object>> projects(@PathVariable UUID workspaceId,
            @RequestParam(defaultValue = "false") boolean archived, @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) String cursor) {
        return Http.ok(projects.list(workspaceId, archived, limit, cursor));
    }

    @Operation(summary = "Créer un projet")
    @PostMapping(W + "/projects")
    public ResponseEntity<Map<String, Object>> createProject(@PathVariable UUID workspaceId,
            @RequestBody(required = false) JsonNode body) {
        Map<String, Object> view = projects.create(workspaceId, body);
        return Http.created("/api/v1/workspaces/" + workspaceId + "/projects/" + view.get("id"), view);
    }

    @Operation(summary = "Lire un projet")
    @GetMapping(W + "/projects/{projectId}")
    public ResponseEntity<Map<String, Object>> project(@PathVariable UUID workspaceId, @PathVariable UUID projectId) {
        return Http.ok(projects.get(workspaceId, projectId));
    }

    @Operation(summary = "Modifier, archiver ou désarchiver un projet", description = "If-Match requis.")
    @PatchMapping(W + "/projects/{projectId}")
    public ResponseEntity<Map<String, Object>> updateProject(@PathVariable UUID workspaceId,
            @PathVariable UUID projectId, @RequestHeader(value = IF_MATCH, required = false) String ifMatch,
            @RequestBody(required = false) JsonNode body) {
        return Http.ok(projects.update(workspaceId, projectId, Http.ifMatch(ifMatch), body));
    }

    @Operation(summary = "Supprimer un projet", description = "Hors projet par défaut ; enfants en corbeille.")
    @DeleteMapping(W + "/projects/{projectId}")
    public ResponseEntity<Void> deleteProject(@PathVariable UUID workspaceId, @PathVariable UUID projectId) {
        projects.delete(workspaceId, projectId);
        return Http.noContent();
    }

    @Operation(summary = "Catégories ou tags", description = "kind = categories ou tags.")
    @GetMapping(W + "/{kind:categories|tags}")
    public ResponseEntity<Map<String, Object>> classifications(@PathVariable UUID workspaceId,
            @PathVariable String kind, @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) String cursor) {
        return Http.ok(classifications.list(kind(kind), workspaceId, limit, cursor));
    }

    @Operation(summary = "Créer une catégorie ou un tag", description = "{name} ; catégorie : color #RRGGBB.")
    @PostMapping(W + "/{kind:categories|tags}")
    public ResponseEntity<Map<String, Object>> createClassification(@PathVariable UUID workspaceId,
            @PathVariable String kind, @RequestBody(required = false) JsonNode body) {
        Map<String, Object> view = classifications.create(kind(kind), workspaceId, body);
        return Http.created("/api/v1/workspaces/" + workspaceId + "/" + kind + "/" + view.get("id"), view);
    }

    @Operation(summary = "Lire une catégorie ou un tag")
    @GetMapping(W + "/{kind:categories|tags}/{id}")
    public ResponseEntity<Map<String, Object>> classification(@PathVariable UUID workspaceId,
            @PathVariable String kind, @PathVariable UUID id) {
        return Http.ok(classifications.get(kind(kind), workspaceId, id));
    }

    @Operation(summary = "Renommer une catégorie ou un tag", description = "If-Match requis.")
    @PatchMapping(W + "/{kind:categories|tags}/{id}")
    public ResponseEntity<Map<String, Object>> updateClassification(@PathVariable UUID workspaceId,
            @PathVariable String kind, @PathVariable UUID id,
            @RequestHeader(value = IF_MATCH, required = false) String ifMatch,
            @RequestBody(required = false) JsonNode body) {
        return Http.ok(classifications.update(kind(kind), workspaceId, id, Http.ifMatch(ifMatch), body));
    }

    @Operation(summary = "Supprimer une catégorie ou un tag", description = "Références courantes retirées par "
            + "nouvelles versions ; notes conservées.")
    @DeleteMapping(W + "/{kind:categories|tags}/{id}")
    public ResponseEntity<Void> deleteClassification(@PathVariable UUID workspaceId, @PathVariable String kind,
            @PathVariable UUID id) {
        classifications.delete(kind(kind), workspaceId, id);
        return Http.noContent();
    }

    private static Classifications.Kind kind(String path) {
        return "categories".equals(path) ? Classifications.Kind.CATEGORY : Classifications.Kind.TAG;
    }
}
