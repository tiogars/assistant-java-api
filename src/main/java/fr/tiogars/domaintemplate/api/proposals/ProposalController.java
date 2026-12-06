package fr.tiogars.domaintemplate.api.proposals;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import fr.tiogars.domaintemplate.api.execution.Executions;
import fr.tiogars.domaintemplate.api.execution.Pages;
import fr.tiogars.domaintemplate.api.support.Access;
import fr.tiogars.domaintemplate.api.support.ApiProblem;
import fr.tiogars.domaintemplate.api.support.Http;
import tools.jackson.databind.JsonNode;

/** Proposal routes (docs: api/propositions). */
@RestController
public class ProposalController {
    private static final String BASE = "/api/v1/workspaces/{workspaceId}";
    private static final Set<String> STATES = Set.of("pending", "accepted", "rejected", "stale", "expired");

    private final ProposalService proposals;
    private final Access access;
    private final Pages pages;
    private final Executions executions;

    public ProposalController(ProposalService proposals, Access access, Pages pages, Executions executions) {
        this.proposals = proposals;
        this.access = access;
        this.pages = pages;
        this.executions = executions;
    }

    @PostMapping(BASE + "/notes/{noteId}/proposals")
    public ResponseEntity<Map<String, Object>> generate(@PathVariable UUID workspaceId, @PathVariable UUID noteId,
            @RequestHeader(name = "If-Match", required = false) String ifMatch,
            @RequestBody(required = false) JsonNode body) {
        Access.Actor actor = access.require(workspaceId, Access.EDITOR);
        return accepted(workspaceId, proposals.generate(workspaceId, noteId, Http.ifMatch(ifMatch), actor, body));
    }

    @GetMapping(BASE + "/proposals")
    public ResponseEntity<Map<String, Object>> list(@PathVariable UUID workspaceId,
            @RequestParam(name = "project_id", required = false) UUID projectId,
            @RequestParam(required = false) String state, @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) String cursor) {
        Access.Actor actor = access.require(workspaceId, Access.READER);
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("w", workspaceId);
        params.put("me", actor.accountId());
        StringBuilder sql = new StringBuilder("SELECT " + ProposalService.COLUMNS
                + " FROM proposal WHERE workspace_id = :w" + ProposalService.VISIBLE);
        if (projectId != null) {
            sql.append(" AND project_id = :p");
            params.put("p", projectId);
        }
        if (state != null) {
            if (!STATES.contains(state)) {
                throw ApiProblem.validation("state", "ENUM", "État de proposition inconnu.");
            }
            if ("pending".equals(state)) {
                sql.append(" AND state = 'pending' AND expires_at > now()");
            } else if ("expired".equals(state)) {
                sql.append(" AND (state = 'expired' OR state = 'pending' AND expires_at <= now())");
            } else {
                sql.append(" AND state = :state");
                params.put("state", state);
            }
        }
        boolean canEdit = actor.atLeast(Access.EDITOR);
        return Http.ok(pages.page(sql.toString(), params, limit, cursor,
                "proposals|" + workspaceId + "|" + projectId + "|" + state,
                row -> proposals.view(row, canEdit, false)));
    }

    @GetMapping(BASE + "/proposals/{proposalId}")
    public ResponseEntity<Map<String, Object>> get(@PathVariable UUID workspaceId, @PathVariable UUID proposalId) {
        Access.Actor actor = access.require(workspaceId, Access.READER);
        return Http.ok(proposals.view(proposals.load(workspaceId, proposalId, actor.accountId(), false),
                actor.atLeast(Access.EDITOR), true));
    }

    @PostMapping(BASE + "/proposals/{proposalId}/accept")
    public ResponseEntity<Map<String, Object>> accept(@PathVariable UUID workspaceId, @PathVariable UUID proposalId,
            @RequestBody(required = false) JsonNode body) {
        Access.Actor actor = access.require(workspaceId, Access.EDITOR);
        return Http.ok(proposals.accept(workspaceId, proposalId, actor, body));
    }

    @PostMapping(BASE + "/proposals/{proposalId}/reject")
    public ResponseEntity<Map<String, Object>> reject(@PathVariable UUID workspaceId, @PathVariable UUID proposalId,
            @RequestBody(required = false) JsonNode body) {
        Access.Actor actor = access.require(workspaceId, Access.EDITOR);
        return Http.ok(proposals.reject(workspaceId, proposalId, actor, body));
    }

    @PostMapping(BASE + "/proposals/{proposalId}/regenerate")
    public ResponseEntity<Map<String, Object>> regenerate(@PathVariable UUID workspaceId,
            @PathVariable UUID proposalId, @RequestBody(required = false) JsonNode body) {
        Access.Actor actor = access.require(workspaceId, Access.EDITOR);
        return accepted(workspaceId, proposals.regenerate(workspaceId, proposalId, actor, body));
    }

    @PostMapping(BASE + "/proposals/{proposalId}/undo")
    public ResponseEntity<Map<String, Object>> undo(@PathVariable UUID workspaceId, @PathVariable UUID proposalId,
            @RequestBody(required = false) JsonNode body) {
        Access.Actor actor = access.require(workspaceId, Access.EDITOR);
        return Http.ok(proposals.undo(workspaceId, proposalId, actor, body));
    }

    private ResponseEntity<Map<String, Object>> accepted(UUID workspaceId, UUID execution) {
        return Http.accepted("/api/v1/workspaces/" + workspaceId + "/executions/" + execution,
                executions.view(executions.find(workspaceId, execution)));
    }
}
