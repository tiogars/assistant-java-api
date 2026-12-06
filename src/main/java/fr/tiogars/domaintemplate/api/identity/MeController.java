package fr.tiogars.domaintemplate.api.identity;

import java.security.Principal;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.http.ResponseEntity;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import fr.tiogars.domaintemplate.api.support.Access;
import fr.tiogars.domaintemplate.api.support.ApiProblem;
import fr.tiogars.domaintemplate.api.support.Audit;
import fr.tiogars.domaintemplate.api.support.Body;
import fr.tiogars.domaintemplate.api.support.Http;
import fr.tiogars.domaintemplate.api.support.Reauth;
import fr.tiogars.domaintemplate.domains.auth.services.ConfiguredAccountService;
import fr.tiogars.domaintemplate.domains.auth.services.LoginAttemptLimiter;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import tools.jackson.databind.JsonNode;

/** Account preferences, sessions, security settings and re-authentication of the current account. */
@Tag(name = "Identité", description = "Compte courant, sessions et réauthentification.")
@RestController
public class MeController {
    private final AccountProfiles profiles;
    private final AccountSessions sessions;
    private final ConfiguredAccountService credentials;
    private final LoginAttemptLimiter attempts;
    private final Access access;
    private final Audit audit;

    public MeController(AccountProfiles profiles, AccountSessions sessions, ConfiguredAccountService credentials,
            LoginAttemptLimiter attempts, Access access, Audit audit) {
        this.profiles = profiles;
        this.sessions = sessions;
        this.credentials = credentials;
        this.attempts = attempts;
        this.access = access;
        this.audit = audit;
    }

    @Operation(summary = "Modifier mes préférences", description = "display_name, locale, timezone, ai_enabled ; "
            + "If-Match requis.")
    @PatchMapping("/api/v1/me")
    public ResponseEntity<Map<String, Object>> update(@RequestHeader(value = "If-Match", required = false) String ifMatch,
            @RequestBody(required = false) JsonNode body, Principal principal, CsrfToken csrf) {
        Map<String, Object> view = new LinkedHashMap<>(profiles.update(Http.ifMatch(ifMatch), body));
        view.put("username", principal.getName());
        view.put("csrf_token", csrf.getToken());
        return Http.ok(view);
    }

    @Operation(summary = "Mes sessions", description = "Sessions actives, dernière activité et session courante.")
    @GetMapping("/api/v1/me/sessions")
    public ResponseEntity<Map<String, Object>> sessions(HttpServletRequest request) {
        return Http.ok(sessions.list(request));
    }

    @Operation(summary = "Révoquer une session")
    @DeleteMapping("/api/v1/me/sessions/{sessionId}")
    public ResponseEntity<Void> revoke(@PathVariable String sessionId, HttpServletRequest request) {
        sessions.revoke(request, sessionId);
        return Http.noContent();
    }

    @Operation(summary = "Paramètres de sécurité", description = "Compte configuré : ni MFA ni portail de "
            + "récupération ; le mot de passe est fourni par l'exploitant.")
    @GetMapping("/api/v1/me/security-settings")
    public ResponseEntity<Map<String, Object>> securitySettings() {
        access.account();
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("authentication", "configured_credentials");
        view.put("portal_url", null);
        view.put("mfa_available", false);
        view.put("recovery_available", false);
        view.put("reauthentication_window_seconds", Reauth.WINDOW.toSeconds());
        view.put("message", "Identifiant et mot de passe sont définis par l'exploitant du serveur "
                + "(APP_ADMIN_USERNAME / APP_ADMIN_PASSWORD) ; MFA et récupération ne sont pas disponibles.");
        return Http.ok(view);
    }

    @Operation(summary = "Réauthentification", description = "Confirme le mot de passe ; valable 5 minutes pour "
            + "les opérations sensibles.")
    @PostMapping("/api/v1/auth/reauthenticate")
    public ResponseEntity<Map<String, Object>> reauthenticate(@RequestBody(required = false) JsonNode body,
            Principal principal, HttpServletRequest request) {
        Access.Actor actor = access.account();
        String password = Body.of(body, "password").string("password", 1, 1000, true);
        if (!attempts.allow(request.getRemoteAddr())) {
            throw new ApiProblem(429, "RATE_LIMITED", "Trop de tentatives ; réessayez plus tard.").retryAfter(300);
        }
        if (!credentials.acceptsCredentials(principal.getName(), password)) {
            audit.record(null, actor.accountId(), "account.reauthentication_failed", "account", actor.accountId(),
                    Map.of());
            throw new ApiProblem(403, "INVALID_CREDENTIALS", "Mot de passe incorrect.");
        }
        Reauth.mark(request);
        audit.record(null, actor.accountId(), "account.reauthenticated", "account", actor.accountId(), Map.of());
        Instant now = Instant.now();
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("reauthenticated_at", now);
        view.put("valid_until", now.plus(Reauth.WINDOW));
        return Http.ok(view);
    }
}
