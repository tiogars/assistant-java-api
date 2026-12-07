package fr.tiogars.domaintemplate.domains.auth.controllers;

import org.springframework.http.ResponseEntity;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.csrf.HttpSessionCsrfTokenRepository;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import fr.tiogars.domaintemplate.domains.auth.models.LoginRequest;
import fr.tiogars.domaintemplate.domains.auth.models.SessionIdentity;
import fr.tiogars.domaintemplate.domains.auth.services.ConfiguredAccountService;
import fr.tiogars.domaintemplate.domains.auth.services.SessionValidityFilter;
import fr.tiogars.domaintemplate.domains.auth.services.LoginAttemptLimiter;
import fr.tiogars.domaintemplate.api.identity.AccountSessions;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/** Exposes the endpoint that authenticates users. */
@Tag(name = "Authentication", description = "Single-account session authentication endpoints.")
@RestController
public class AuthLoginController {

    private final AuthenticationManager authenticationManager;
    private final ConfiguredAccountService account;
    private final HttpSessionSecurityContextRepository contexts;
    private final HttpSessionCsrfTokenRepository tokens;
    private final LoginAttemptLimiter attempts;

    AuthLoginController(AuthenticationManager authenticationManager, ConfiguredAccountService account,
            HttpSessionSecurityContextRepository contexts, HttpSessionCsrfTokenRepository tokens,
            LoginAttemptLimiter attempts) {
        this.authenticationManager = authenticationManager;
        this.account = account;
        this.contexts = contexts;
        this.tokens = tokens;
        this.attempts = attempts;
    }

    @Operation(summary = "Login", description = "Authenticates configured credentials and creates a server session.")
    @ApiResponse(responseCode = "200", description = "Credentials are valid.",
            content = @Content(schema = @Schema(implementation = SessionIdentity.class)))
    @ApiResponse(responseCode = "401", description = "Credentials are invalid.")
    @PostMapping("/api/v1/auth/login")
    ResponseEntity<?> login(@Valid @RequestBody LoginRequest credentials,
            HttpServletRequest request, HttpServletResponse response) {
        if (!attempts.allow(request.getRemoteAddr())) {
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).body(java.util.Map.of("error", "rate_limited"));
        }
        if (!account.acceptsCredentials(credentials.username(), credentials.password())) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(java.util.Map.of("error", "unauthorized"));
        }
        try {
            var authentication = authenticationManager.authenticate(
                    UsernamePasswordAuthenticationToken.unauthenticated(credentials.username(), credentials.password()));
            if (request.getSession(false) != null) {
                request.changeSessionId();
            }
            var session = request.getSession(true);
            session.setMaxInactiveInterval(43200);
            session.setAttribute(SessionValidityFilter.LOGIN_TIME, System.currentTimeMillis());
            session.setAttribute(SessionValidityFilter.CREDENTIAL_SNAPSHOT, account.passwordHash());
            session.setAttribute(AccountSessions.DEVICE_LABEL,
                    AccountSessions.deviceLabel(request.getHeader("User-Agent")));
            var context = SecurityContextHolder.createEmptyContext();
            context.setAuthentication(authentication);
            SecurityContextHolder.setContext(context);
            contexts.saveContext(context, request, response);
            CsrfToken csrf = tokens.generateToken(request);
            tokens.saveToken(csrf, request, response);
            return ResponseEntity.ok(new SessionIdentity(authentication.getName(), csrf.getToken()));
        } catch (AuthenticationException exception) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(java.util.Map.of("error", "unauthorized"));
        }
    }
}