package fr.tiogars.domaintemplate.api.artifacts;

import java.util.Map;
import java.util.UUID;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import fr.tiogars.domaintemplate.api.files.Downloads;
import fr.tiogars.domaintemplate.api.support.Access;
import fr.tiogars.domaintemplate.api.support.Http;

/** Read access to execution artifacts and their private, sandboxed download. */
@RestController
@RequestMapping("/api/v1/workspaces/{workspaceId}/artifacts")
public class ArtifactsController {
    private final Access access;
    private final Artifacts artifacts;

    public ArtifactsController(Access access, Artifacts artifacts) {
        this.access = access;
        this.artifacts = artifacts;
    }

    @GetMapping
    public Map<String, Object> list(@PathVariable UUID workspaceId,
            @RequestParam(name = "execution_id", required = false) UUID executionId,
            @RequestParam(required = false) String kind, @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) String cursor) {
        access.require(workspaceId, Access.READER);
        return artifacts.list(workspaceId, executionId, kind, limit, cursor);
    }

    @GetMapping("/{artifactId}")
    public ResponseEntity<Map<String, Object>> get(@PathVariable UUID workspaceId, @PathVariable UUID artifactId) {
        access.require(workspaceId, Access.READER);
        return Http.ok(Artifacts.view(artifacts.find(workspaceId, artifactId)));
    }

    @GetMapping("/{artifactId}/download")
    public ResponseEntity<byte[]> download(@PathVariable UUID workspaceId, @PathVariable UUID artifactId) {
        access.require(workspaceId, Access.READER);
        Map<String, Object> row = artifacts.find(workspaceId, artifactId);
        return Downloads.of((String) row.get("name"), (String) row.get("media_type"), artifacts.content(row));
    }
}
