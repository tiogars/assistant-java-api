package fr.tiogars.domaintemplate.api.ai;

import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import fr.tiogars.domaintemplate.api.execution.ExecutionFailure;
import fr.tiogars.domaintemplate.api.support.ApiProblem;

/**
 * AI preconditions (docs: securite/ia): workspace owner authorization, account preference, current
 * versioned consent, configured provider and daily budget. Checked when work is requested and again when
 * the worker runs it.
 */
@Component
public class AiGate {
    public static final String AI_PROCESSING = "ai_processing";
    public static final String VOICE_PROCESSING = "voice_processing";
    public static final String TOKENS = "ai_tokens";
    public static final String VOICE_SECONDS = "voice_seconds";

    private final JdbcClient jdbc;
    private final AiClient client;
    private final String policyVersion;

    public AiGate(JdbcClient jdbc, AiClient client, @Value("${app.ai.policy-version:2026-01}") String policyVersion) {
        this.jdbc = jdbc;
        this.client = client;
        this.policyVersion = policyVersion;
    }

    public String policyVersion() {
        return policyVersion;
    }

    /** Request-time check: throws the API problem (403 AI_DISABLED, 503, 429 AI_BUDGET_EXCEEDED). */
    public void require(UUID workspaceId, UUID accountId, String purpose) {
        Optional<ApiProblem> problem = verdict(workspaceId, accountId, purpose);
        if (problem.isPresent()) {
            throw problem.get();
        }
    }

    /** Run-time re-check inside the worker: the same conditions become an execution failure. */
    public void recheck(UUID workspaceId, UUID accountId, String purpose) {
        Optional<ApiProblem> problem = verdict(workspaceId, accountId, purpose);
        if (problem.isPresent()) {
            ApiProblem cause = problem.get();
            throw new ExecutionFailure(cause.code(), cause.status() != 403, cause.getMessage());
        }
    }

    public Optional<ApiProblem> verdict(UUID workspaceId, UUID accountId, String purpose) {
        List<Map<String, Object>> rows = jdbc.sql("""
                SELECT w.ai_allowed, a.ai_enabled, w.ai_daily_token_budget, w.voice_daily_seconds_budget
                FROM workspace w, account a WHERE w.id = :w AND a.id = :a""")
                .param("w", workspaceId).param("a", accountId).query().listOfRows();
        if (rows.isEmpty()) {
            return Optional.of(ApiProblem.notFound());
        }
        Map<String, Object> row = rows.get(0);
        if (!Boolean.TRUE.equals(row.get("ai_allowed"))) {
            return Optional.of(disabled("L'IA n'est pas autorisée dans cet espace."));
        }
        if (!Boolean.TRUE.equals(row.get("ai_enabled"))) {
            return Optional.of(disabled("L'IA est désactivée dans vos préférences."));
        }
        if (!consented(workspaceId, accountId, purpose)) {
            return Optional.of(disabled("Consentement " + purpose + " (version " + policyVersion
                    + ") requis."));
        }
        boolean voice = VOICE_PROCESSING.equals(purpose);
        if (voice ? !client.transcriptionConfigured() : !client.configured(accountId)) {
            return Optional.of(new ApiProblem(503, "DEPENDENCY_UNAVAILABLE",
                    "Configurez votre clé Mistral ou le service de transcription requis.").retryAfter(300));
        }
        String resource = voice ? VOICE_SECONDS : TOKENS;
        long budget = ((Number) row.get(voice ? "voice_daily_seconds_budget" : "ai_daily_token_budget")).longValue();
        if (used(workspaceId, resource) >= budget) {
            return Optional.of(new ApiProblem(429, "AI_BUDGET_EXCEEDED", "Budget IA quotidien atteint.")
                    .retryAfter(secondsUntilTomorrow()));
        }
        return Optional.empty();
    }

    public boolean consented(UUID workspaceId, UUID accountId, String purpose) {
        return jdbc.sql("""
                SELECT granted AND policy_version = :v FROM consent
                WHERE workspace_id = :w AND account_id = :a AND purpose = :p
                ORDER BY created_at DESC, id DESC LIMIT 1""")
                .param("v", policyVersion).param("w", workspaceId).param("a", accountId).param("p", purpose)
                .query(Boolean.class).optional().orElse(Boolean.FALSE);
    }

    public long used(UUID workspaceId, String resource) {
        return jdbc.sql("SELECT used FROM quota_counter WHERE workspace_id = :w AND period = :d AND resource = :r")
                .param("w", workspaceId).param("d", LocalDate.now(ZoneOffset.UTC)).param("r", resource)
                .query(Long.class).optional().orElse(0L);
    }

    public void consume(UUID workspaceId, String resource, long amount) {
        if (amount <= 0) {
            return;
        }
        jdbc.sql("""
                INSERT INTO quota_counter (workspace_id, period, resource, used) VALUES (:w, :d, :r, :n)
                ON CONFLICT (workspace_id, period, resource) DO UPDATE SET used = quota_counter.used + :n""")
                .param("w", workspaceId).param("d", LocalDate.now(ZoneOffset.UTC)).param("r", resource)
                .param("n", amount).update();
    }

    private static ApiProblem disabled(String message) {
        return new ApiProblem(403, "AI_DISABLED", message);
    }

    private static long secondsUntilTomorrow() {
        ZonedDateTime now = ZonedDateTime.now(ZoneOffset.UTC);
        return Math.max(1, Duration.between(now, now.toLocalDate().plusDays(1).atStartOfDay(ZoneOffset.UTC))
                .toSeconds());
    }
}
