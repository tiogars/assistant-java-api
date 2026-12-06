package fr.tiogars.domaintemplate.api.privacy;

import java.util.Map;
import java.util.UUID;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import fr.tiogars.domaintemplate.api.files.Downloads;
import fr.tiogars.domaintemplate.api.support.Access;
import fr.tiogars.domaintemplate.api.support.ApiProblem;
import fr.tiogars.domaintemplate.api.support.Body;
import fr.tiogars.domaintemplate.api.support.Http;
import fr.tiogars.domaintemplate.api.support.Reauth;
import jakarta.servlet.http.HttpServletRequest;
import tools.jackson.databind.JsonNode;

/** Privacy requests of the account ({@code /me}) and of a workspace (owner only), with recent reauthentication. */
@RestController
public class PrivacyController {
    private static final String ME = "/api/v1/me/privacy-requests";
    private static final String WORKSPACE = "/api/v1/workspaces/{workspaceId}/privacy-requests";
    private static final String CONFIRMATION = "confirmation";
    private static final String ZIP = "application/zip";

    private final Access access;
    private final PrivacyRequests requests;

    public PrivacyController(Access access, PrivacyRequests requests) {
        this.access = access;
        this.requests = requests;
    }

    @PostMapping(ME)
    public ResponseEntity<Map<String, Object>> requestForAccount(@RequestBody(required = false) JsonNode json,
            HttpServletRequest request) {
        Access.Actor actor = access.account();
        Body body = Body.of(json, "kind", CONFIRMATION);
        String kind = body.choice("kind", PrivacyRequests.ACCOUNT_KINDS, true);
        String confirmation = body.string(CONFIRMATION, 1, 200, false);
        if (PrivacyRequests.ACCOUNT_DELETION.equals(kind)
                && !PrivacyRequests.ACCOUNT_CONFIRMATION.equals(confirmation)) {
            throw ApiProblem.validation(CONFIRMATION, "MISMATCH", "Saisissez SUPPRIMER pour confirmer.");
        }
        Reauth.require(request);
        Map<String, Object> result = requests.requestForAccount(actor, kind);
        return Http.accepted(ME + "/" + result.get("privacy_request_id"), result);
    }

    @GetMapping(ME)
    public Map<String, Object> listForAccount(@RequestParam(required = false) Integer limit,
            @RequestParam(required = false) String cursor) {
        return requests.list(access.account().accountId(), null, limit, cursor);
    }

    @GetMapping(ME + "/{requestId}")
    public ResponseEntity<Map<String, Object>> getForAccount(@PathVariable UUID requestId) {
        return Http.ok(PrivacyRequests.view(requests.find(access.account().accountId(), null, requestId)));
    }

    @GetMapping(ME + "/{requestId}/download")
    public ResponseEntity<byte[]> downloadForAccount(@PathVariable UUID requestId, HttpServletRequest request) {
        Map<String, Object> row = requests.find(access.account().accountId(), null, requestId);
        Reauth.require(request);
        return Downloads.of("export-compte.zip", ZIP, requests.download(row));
    }

    @PostMapping(WORKSPACE)
    public ResponseEntity<Map<String, Object>> requestForWorkspace(@PathVariable UUID workspaceId,
            @RequestBody(required = false) JsonNode json, HttpServletRequest request) {
        Access.Actor actor = access.require(workspaceId, Access.OWNER);
        Body body = Body.of(json, "kind", CONFIRMATION);
        String kind = body.choice("kind", PrivacyRequests.WORKSPACE_KINDS, true);
        String confirmation = body.string(CONFIRMATION, 1, 200, false);
        Reauth.require(request);
        Map<String, Object> result = requests.requestForWorkspace(workspaceId, actor, kind, confirmation);
        return Http.accepted("/api/v1/workspaces/" + workspaceId + "/privacy-requests/"
                + result.get("privacy_request_id"), result);
    }

    @GetMapping(WORKSPACE)
    public Map<String, Object> listForWorkspace(@PathVariable UUID workspaceId,
            @RequestParam(required = false) Integer limit, @RequestParam(required = false) String cursor) {
        Access.Actor actor = access.require(workspaceId, Access.OWNER);
        return requests.list(actor.accountId(), workspaceId, limit, cursor);
    }

    @GetMapping(WORKSPACE + "/{requestId}")
    public ResponseEntity<Map<String, Object>> getForWorkspace(@PathVariable UUID workspaceId,
            @PathVariable UUID requestId) {
        Access.Actor actor = access.require(workspaceId, Access.OWNER);
        return Http.ok(PrivacyRequests.view(requests.find(actor.accountId(), workspaceId, requestId)));
    }

    @GetMapping(WORKSPACE + "/{requestId}/download")
    public ResponseEntity<byte[]> downloadForWorkspace(@PathVariable UUID workspaceId, @PathVariable UUID requestId,
            HttpServletRequest request) {
        Access.Actor actor = access.require(workspaceId, Access.OWNER);
        Map<String, Object> row = requests.find(actor.accountId(), workspaceId, requestId);
        Reauth.require(request);
        return Downloads.of("export-espace.zip", ZIP, requests.download(row));
    }
}
