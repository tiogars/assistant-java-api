package fr.tiogars.domaintemplate.domains.auth.controllers;

import java.security.Principal;
import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import fr.tiogars.domaintemplate.domains.auth.models.SessionIdentity;
import fr.tiogars.domaintemplate.domains.auth.services.AccountProfileProvider;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;

/** Exposes the current authenticated user. */
@Tag(name = "Authentication", description = "Session authentication endpoints.")
@RestController
public class AuthMeController {

    private final ObjectProvider<AccountProfileProvider> profiles;

    AuthMeController(ObjectProvider<AccountProfileProvider> profiles) {
        this.profiles = profiles;
    }

    @Operation(summary = "Current account", description = "Returns the authenticated account, its preferences, "
            + "accessible workspaces and the CSRF token (top-level username and csrf_token are stable).")
    @GetMapping("/api/v1/me")
    ResponseEntity<Map<String, Object>> me(Principal principal, CsrfToken csrf) {
        Map<String, Object> body = new LinkedHashMap<>();
        AccountProfileProvider provider = profiles.getIfAvailable();
        if (provider != null) {
            body.putAll(provider.profile(principal.getName()));
        }
        body.put("username", principal.getName());
        body.put("csrf_token", csrf.getToken());
        ResponseEntity.BodyBuilder response = ResponseEntity.ok().cacheControl(CacheControl.noStore());
        if (body.get("version") instanceof Number version) {
            response.eTag("\"" + version + "\"");
        }
        return response.body(body);
    }

    @Operation(summary = "Current user", description = "Returns the authenticated user name and CSRF token.")
    @GetMapping("/api/v1/auth/me")
    ResponseEntity<SessionIdentity> authMe(Principal principal, CsrfToken csrf) {
        return ResponseEntity.ok(new SessionIdentity(principal.getName(), csrf.getToken()));
    }

    @GetMapping("/api/v1/auth/csrf")
    Map<String, String> csrf(CsrfToken csrf) {
        return Map.of("csrf_token", csrf.getToken());
    }
}
