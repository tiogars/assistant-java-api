package fr.tiogars.domaintemplate.api.identity;

import java.time.DateTimeException;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import fr.tiogars.domaintemplate.api.support.Access;
import fr.tiogars.domaintemplate.api.support.ApiProblem;
import fr.tiogars.domaintemplate.api.support.Audit;
import fr.tiogars.domaintemplate.api.support.Body;
import fr.tiogars.domaintemplate.api.support.Http;
import fr.tiogars.domaintemplate.api.support.Rows;
import fr.tiogars.domaintemplate.domains.auth.services.AccountProfileProvider;
import tools.jackson.databind.JsonNode;

/** Account preferences and accessible workspaces, served by {@code GET /api/v1/me} and edited by PATCH. */
@Service
public class AccountProfiles implements AccountProfileProvider {
    private static final String DISPLAY_NAME = "display_name";
    private static final String LOCALE = "locale";
    private static final String TIMEZONE = "timezone";
    private static final String AI_ENABLED = "ai_enabled";

    private final JdbcClient jdbc;
    private final Access access;
    private final Audit audit;
    private final Workspaces workspaces;

    public AccountProfiles(JdbcClient jdbc, Access access, Audit audit, Workspaces workspaces) {
        this.jdbc = jdbc;
        this.access = access;
        this.audit = audit;
        this.workspaces = workspaces;
    }

    @Override
    @Transactional
    public Map<String, Object> profile(String username) {
        UUID accountId = access.account(username).accountId();
        Map<String, Object> row = jdbc.sql("""
                SELECT id, display_name, locale, timezone, ai_enabled, version, created_at, updated_at
                FROM account WHERE id = :id""").param("id", accountId).query().singleRow();
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", accountId);
        view.put(DISPLAY_NAME, row.get(DISPLAY_NAME));
        view.put(LOCALE, row.get(LOCALE));
        view.put(TIMEZONE, row.get(TIMEZONE));
        view.put(AI_ENABLED, row.get(AI_ENABLED));
        view.put("version", row.get("version"));
        view.put("created_at", Rows.instant(row.get("created_at")));
        view.put("updated_at", Rows.instant(row.get("updated_at")));
        view.put("personal_workspace_id", jdbc.sql("""
                SELECT id FROM workspace WHERE owner_account_id = :a AND kind = 'personal' AND deleted_at IS NULL""")
                .param("a", accountId).query(UUID.class).optional().orElse(null));
        view.put("workspaces", workspaces.all(accountId));
        return view;
    }

    /** Applies a partial update of the preferences if the account is still at {@code expected}. */
    @Transactional
    public Map<String, Object> update(long expected, JsonNode json) {
        Access.Actor actor = access.account();
        Body body = Body.of(json, DISPLAY_NAME, LOCALE, TIMEZONE, AI_ENABLED);
        Map<String, Object> current = jdbc.sql("""
                SELECT display_name, locale, timezone, ai_enabled, version FROM account WHERE id = :id FOR UPDATE""")
                .param("id", actor.accountId()).query().singleRow();
        long version = Rows.number(current.get("version"));
        if (version != expected) {
            throw Http.conflict(version);
        }
        String displayName = body.has(DISPLAY_NAME) ? body.string(DISPLAY_NAME, 1, 80, true)
                : (String) current.get(DISPLAY_NAME);
        String locale = body.has(LOCALE) ? locale(body.string(LOCALE, 2, 20, true)) : (String) current.get(LOCALE);
        String timezone = body.has(TIMEZONE) ? timezone(body.string(TIMEZONE, 1, 64, true))
                : (String) current.get(TIMEZONE);
        boolean aiEnabled = body.has(AI_ENABLED) ? body.bool(AI_ENABLED, true)
                : Boolean.TRUE.equals(current.get(AI_ENABLED));
        jdbc.sql("""
                UPDATE account SET display_name = :d, locale = :l, timezone = :t, ai_enabled = :ai,
                    version = version + 1, updated_at = now() WHERE id = :id""")
                .param("d", displayName).param("l", locale).param("t", timezone).param("ai", aiEnabled)
                .param("id", actor.accountId()).update();
        if (aiEnabled != Boolean.TRUE.equals(current.get(AI_ENABLED))) {
            audit.record(null, actor.accountId(), aiEnabled ? "account.ai_enabled" : "account.ai_disabled",
                    "account", actor.accountId(), Map.of());
        }
        return profile(actor.username());
    }

    private static String locale(String value) {
        if (!value.matches("[a-z]{2,3}(-[A-Z]{2})?")) {
            throw ApiProblem.validation(LOCALE, "INVALID", "Langue invalide (exemple : fr-FR).");
        }
        return value;
    }

    private static String timezone(String value) {
        ApiProblem invalid = ApiProblem.validation(TIMEZONE, "INVALID",
                "Fuseau horaire IANA invalide (exemple : Europe/Paris).");
        if (!"UTC".equals(value) && !value.contains("/")) {
            throw invalid;
        }
        try {
            return ZoneId.of(value).getId();
        } catch (DateTimeException exception) {
            throw invalid;
        }
    }
}
