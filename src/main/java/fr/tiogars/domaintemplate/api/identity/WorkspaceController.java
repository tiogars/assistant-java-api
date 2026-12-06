package fr.tiogars.domaintemplate.api.identity;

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

/** Workspaces, members, invitations, consents and usage. */
@Tag(name = "Espaces", description = "Espaces de travail, membres, consentements IA et consommation.")
@RestController
public class WorkspaceController {
    private static final String BASE = "/api/v1/workspaces";
    private static final String W = BASE + "/{workspaceId}";

    private final Workspaces workspaces;
    private final Members members;
    private final Consents consents;

    public WorkspaceController(Workspaces workspaces, Members members, Consents consents) {
        this.workspaces = workspaces;
        this.members = members;
        this.consents = consents;
    }

    @Operation(summary = "Créer un espace d'entreprise", description = "Idempotency-Key requis.")
    @PostMapping(BASE)
    public ResponseEntity<Map<String, Object>> create(@RequestBody(required = false) JsonNode body) {
        Map<String, Object> view = workspaces.create(body);
        return Http.created(BASE + "/" + view.get("id"), view);
    }

    @Operation(summary = "Mes espaces")
    @GetMapping(BASE)
    public ResponseEntity<Map<String, Object>> list(@RequestParam(required = false) Integer limit,
            @RequestParam(required = false) String cursor) {
        return Http.ok(workspaces.page(limit, cursor));
    }

    @Operation(summary = "Lire un espace")
    @GetMapping(W)
    public ResponseEntity<Map<String, Object>> get(@PathVariable UUID workspaceId) {
        return Http.ok(workspaces.get(workspaceId));
    }

    @Operation(summary = "Modifier un espace", description = "ADMIN ; IA et budgets : OWNER ; If-Match requis.")
    @PatchMapping(W)
    public ResponseEntity<Map<String, Object>> update(@PathVariable UUID workspaceId,
            @RequestHeader(value = "If-Match", required = false) String ifMatch,
            @RequestBody(required = false) JsonNode body) {
        return Http.ok(workspaces.update(workspaceId, Http.ifMatch(ifMatch), body));
    }

    @Operation(summary = "Consommation et quotas", description = "OWNER.")
    @GetMapping(W + "/usage")
    public ResponseEntity<Map<String, Object>> usage(@PathVariable UUID workspaceId) {
        return Http.ok(workspaces.usage(workspaceId));
    }

    @Operation(summary = "Membres", description = "ADMIN.")
    @GetMapping(W + "/members")
    public ResponseEntity<Map<String, Object>> members(@PathVariable UUID workspaceId,
            @RequestParam(required = false) Integer limit, @RequestParam(required = false) String cursor) {
        return Http.ok(members.list(workspaceId, limit, cursor));
    }

    @Operation(summary = "Changer le rôle d'un membre", description = "Le dernier propriétaire ne peut être "
            + "rétrogradé (LAST_OWNER).")
    @PatchMapping(W + "/members/{memberId}")
    public ResponseEntity<Map<String, Object>> changeRole(@PathVariable UUID workspaceId,
            @PathVariable UUID memberId, @RequestBody(required = false) JsonNode body) {
        return Http.ok(members.changeRole(workspaceId, memberId, body));
    }

    @Operation(summary = "Retirer un membre")
    @DeleteMapping(W + "/members/{memberId}")
    public ResponseEntity<Void> revoke(@PathVariable UUID workspaceId, @PathVariable UUID memberId) {
        members.revoke(workspaceId, memberId);
        return Http.noContent();
    }

    @Operation(summary = "Inviter", description = "Indisponible avec un compte unique configuré (409).")
    @PostMapping(W + "/invitations")
    public ResponseEntity<Void> invite(@PathVariable UUID workspaceId, @RequestBody(required = false) JsonNode body) {
        members.invite(workspaceId, body);
        return Http.noContent();
    }

    @Operation(summary = "Révoquer une invitation")
    @DeleteMapping(W + "/invitations/{invitationId}")
    public ResponseEntity<Void> revokeInvitation(@PathVariable UUID workspaceId, @PathVariable UUID invitationId) {
        members.revokeInvitation(workspaceId);
        return Http.noContent();
    }

    @Operation(summary = "Accepter une invitation", description = "Indisponible avec un compte unique configuré.")
    @PostMapping("/api/v1/invitations/accept")
    public ResponseEntity<Void> accept(@RequestBody(required = false) JsonNode body) {
        members.accept(body);
        return Http.noContent();
    }

    @Operation(summary = "Mes consentements IA dans l'espace")
    @GetMapping(W + "/consents")
    public ResponseEntity<Map<String, Object>> consents(@PathVariable UUID workspaceId) {
        return Http.ok(consents.current(workspaceId));
    }

    @Operation(summary = "Accorder ou retirer un consentement", description = "Journal append-only ; accorder "
            + "exige la version de politique courante.")
    @PostMapping(W + "/consents")
    public ResponseEntity<Map<String, Object>> consent(@PathVariable UUID workspaceId,
            @RequestBody(required = false) JsonNode body) {
        return Http.created(BASE + "/" + workspaceId + "/consents", consents.record(workspaceId, body));
    }
}
