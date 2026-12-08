package fr.tiogars.domaintemplate.domains.assistant;

import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import io.swagger.v3.oas.annotations.Operation;
import tools.jackson.databind.JsonNode;

@RestController
@RequestMapping(value = "/api/v1/assistant/state", produces = MediaType.APPLICATION_JSON_VALUE)
public class AssistantStateController {
    private final AssistantStateService service;

    public AssistantStateController(AssistantStateService service) {
        this.service = service;
    }

    @GetMapping
    @Operation(summary = "Read the retained legacy global Assistant backup",
            description = "Returns {state,version} and a strong ETag. Legacy aliases are not workspace authorization.")
    public ResponseEntity<AssistantStateService.StateResponse> read() {
        return response(service.read());
    }

    @PutMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    @Operation(summary = "Atomically replace Assistant state",
            description = "Legacy only; blocked after historical import (409 HISTORY_READ_ONLY). "
                    + "Complete State body; mandatory strong If-Match from GET. "
                    + "428 missing, 412 stale, 400 invalid JSON, 422 validation, 409 lifecycle conflict, 413 quota. "
                    + "History is append-only and workspace/default/archive rules are server-validated.")
    public ResponseEntity<AssistantStateService.StateResponse> replace(
            @RequestHeader(value = HttpHeaders.IF_MATCH, required = false) String ifMatch, @RequestBody JsonNode body) {
        return response(service.replace(AssistantStateService.precondition(ifMatch), body));
    }

    private ResponseEntity<AssistantStateService.StateResponse> response(AssistantStateService.StateResponse value) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .eTag("\"" + value.version() + "\"").body(value);
    }
}
