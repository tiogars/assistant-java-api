package fr.tiogars.domaintemplate.api.files;

import java.io.IOException;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import fr.tiogars.domaintemplate.api.support.Access;
import fr.tiogars.domaintemplate.api.support.ApiProblem;
import fr.tiogars.domaintemplate.api.support.Body;
import fr.tiogars.domaintemplate.api.support.Http;
import jakarta.servlet.http.HttpServletRequest;
import tools.jackson.databind.JsonNode;

/** Workspace files: declare, signed upload, complete (scan), metadata, private content and trash. */
@RestController
@RequestMapping("/api/v1/workspaces/{workspaceId}/files")
public class FilesController {
    private static final String PURPOSE = "purpose";

    private final Access access;
    private final FileStore files;

    public FilesController(Access access, FileStore files) {
        this.access = access;
        this.files = files;
    }

    @PostMapping
    public ResponseEntity<Map<String, Object>> declare(@PathVariable UUID workspaceId,
            @RequestBody(required = false) JsonNode json) {
        Access.Actor actor = access.require(workspaceId, Access.EDITOR);
        Body body = Body.of(json, "name", "media_type", "size_bytes", PURPOSE);
        String name = body.string("name", 1, 255, true);
        if (name.chars().anyMatch(c -> c < 0x20 || c == '/' || c == '\\')) {
            throw ApiProblem.validation("name", "INVALID", "Nom de fichier invalide.");
        }
        String mediaType = body.string("media_type", 3, 100, true).toLowerCase(Locale.ROOT);
        long size = body.integer("size_bytes", 1, Long.MAX_VALUE, true);
        String purpose = body.choice(PURPOSE, FileStore.TYPES.keySet(), true);
        Map<String, Object> result = files.declare(workspaceId, actor,
                new FileStore.Declaration(name, mediaType, size, purpose));
        @SuppressWarnings("unchecked")
        Map<String, Object> file = (Map<String, Object>) result.get("file");
        return Http.created("/api/v1/workspaces/" + workspaceId + "/files/" + file.get("id"), result);
    }

    @PutMapping("/{fileId}/upload")
    public ResponseEntity<Void> upload(@PathVariable UUID workspaceId, @PathVariable UUID fileId,
            @RequestParam(required = false) String token, HttpServletRequest request) throws IOException {
        Access.Actor actor = access.require(workspaceId, Access.EDITOR);
        files.upload(workspaceId, fileId, actor, token, request.getContentLengthLong(), request.getInputStream());
        return Http.noContent();
    }

    @PostMapping("/{fileId}/complete")
    public ResponseEntity<Map<String, Object>> complete(@PathVariable UUID workspaceId, @PathVariable UUID fileId,
            @RequestBody(required = false) JsonNode json) {
        Access.Actor actor = access.require(workspaceId, Access.EDITOR);
        Body.of(json);
        return Http.ok(files.complete(workspaceId, fileId, actor));
    }

    @GetMapping
    public Map<String, Object> list(@PathVariable UUID workspaceId, @RequestParam(required = false) String purpose,
            @RequestParam(required = false) String state, @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) String cursor) {
        Access.Actor actor = access.require(workspaceId, Access.READER);
        return files.list(workspaceId, actor, purpose, state, limit, cursor);
    }

    @GetMapping("/{fileId}")
    public ResponseEntity<Map<String, Object>> get(@PathVariable UUID workspaceId, @PathVariable UUID fileId) {
        Access.Actor actor = access.require(workspaceId, Access.READER);
        return Http.ok(files.view(files.load(workspaceId, fileId, actor), actor));
    }

    @GetMapping("/{fileId}/content")
    public ResponseEntity<byte[]> content(@PathVariable UUID workspaceId, @PathVariable UUID fileId) {
        Access.Actor actor = access.require(workspaceId, Access.READER);
        Map<String, Object> row = files.load(workspaceId, fileId, actor);
        return Downloads.of((String) row.get("name"), (String) row.get("media_type"), files.cleanContent(row));
    }

    @DeleteMapping("/{fileId}")
    public ResponseEntity<Void> delete(@PathVariable UUID workspaceId, @PathVariable UUID fileId) {
        Access.Actor actor = access.require(workspaceId, Access.EDITOR);
        files.delete(workspaceId, fileId, actor);
        return Http.noContent();
    }
}
