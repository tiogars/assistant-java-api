package fr.tiogars.domaintemplate.api.conversation;

import java.util.Map;
import java.util.UUID;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import fr.tiogars.domaintemplate.api.support.Access;
import fr.tiogars.domaintemplate.api.support.Body;
import fr.tiogars.domaintemplate.api.support.Http;
import tools.jackson.databind.JsonNode;

/** Voice transcriptions: queued from an uploaded voice file, readable and purgeable by the author only. */
@RestController
@RequestMapping("/api/v1/workspaces/{workspaceId}/transcriptions")
public class TranscriptionController {
    private final Access access;
    private final Transcriptions transcriptions;

    public TranscriptionController(Access access, Transcriptions transcriptions) {
        this.access = access;
        this.transcriptions = transcriptions;
    }

    @PostMapping
    public ResponseEntity<Map<String, Object>> create(@PathVariable UUID workspaceId,
            @RequestBody(required = false) JsonNode json) {
        Access.Actor actor = access.require(workspaceId, Access.EDITOR);
        UUID fileId = Body.of(json, "file_id").uuid("file_id", true);
        Map<String, Object> result = transcriptions.create(workspaceId, actor, fileId);
        return Http.accepted("/api/v1/workspaces/" + workspaceId + "/transcriptions/"
                + result.get("transcription_id"), result);
    }

    @GetMapping("/{transcriptionId}")
    public ResponseEntity<Map<String, Object>> get(@PathVariable UUID workspaceId,
            @PathVariable UUID transcriptionId) {
        Access.Actor actor = access.require(workspaceId, Access.READER);
        return Http.ok(Transcriptions.view(transcriptions.find(workspaceId, transcriptionId, actor.accountId())));
    }

    @DeleteMapping("/{transcriptionId}")
    public ResponseEntity<Void> delete(@PathVariable UUID workspaceId, @PathVariable UUID transcriptionId) {
        Access.Actor actor = access.require(workspaceId, Access.READER);
        transcriptions.delete(workspaceId, transcriptionId, actor.accountId());
        return Http.noContent();
    }
}
