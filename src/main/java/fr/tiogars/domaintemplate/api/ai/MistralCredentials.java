package fr.tiogars.domaintemplate.api.ai;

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
import tools.jackson.databind.JsonNode;

/** Write-only account credential. No secret is included in API, audit, execution or export views. */
@Service
public class MistralCredentials {
    public static final String DEFAULT_MODEL = "mistral-small-latest";
    private final JdbcClient jdbc;
    private final SecretCipher cipher;
    private final Access access;
    private final Audit audit;

    public MistralCredentials(JdbcClient jdbc, SecretCipher cipher, Access access, Audit audit) {
        this.jdbc = jdbc;
        this.cipher = cipher;
        this.access = access;
        this.audit = audit;
    }

    @Transactional
    public Map<String, Object> get() {
        UUID accountId = access.account().accountId();
        provision(accountId);
        return view(row(accountId, false));
    }

    @Transactional
    public Map<String, Object> save(long expected, JsonNode json) {
        UUID accountId = access.account().accountId();
        Body body = Body.of(json, "api_key", "model");
        String secret = body.string("api_key", 1, 512, true);
        if (!secret.matches("[\\x21-\\x7e]+")) {
            throw ApiProblem.validation("api_key", "INVALID", "La clé doit être un jeton sans espace.");
        }
        String model = body.string("model", 1, 120, true);
        if (!model.matches("[a-zA-Z0-9][a-zA-Z0-9._:-]*")) {
            throw ApiProblem.validation("model", "INVALID", "Identifiant de modèle invalide.");
        }
        provision(accountId);
        checkVersion(row(accountId, true), expected);
        byte[] encrypted = cipher.encrypt(accountId, secret);
        jdbc.sql("""
                UPDATE mistral_credential SET encrypted_key = :key, encryption_key_id = :kid, model = :model,
                    version = version + 1, updated_at = now() WHERE account_id = :a""")
                .param("key", encrypted).param("kid", cipher.keyId()).param("model", model).param("a", accountId)
                .update();
        audit.record(null, accountId, "mistral.credential_saved", "account", accountId, Map.of());
        return view(row(accountId, false));
    }

    @Transactional
    public Map<String, Object> delete(long expected) {
        UUID accountId = access.account().accountId();
        provision(accountId);
        checkVersion(row(accountId, true), expected);
        // Retain the version tombstone to prevent stale writes after deletion/recreation.
        jdbc.sql("""
                UPDATE mistral_credential SET encrypted_key = NULL, encryption_key_id = NULL,
                    version = version + 1, updated_at = now() WHERE account_id = :a""")
                .param("a", accountId).update();
        audit.record(null, accountId, "mistral.credential_deleted", "account", accountId, Map.of());
        return view(row(accountId, false));
    }

    public boolean configured(UUID accountId) {
        return cipher.available() && jdbc.sql("""
                SELECT count(*) > 0 FROM mistral_credential WHERE account_id = :a AND encrypted_key IS NOT NULL""")
                .param("a", accountId).query(Boolean.class).single();
    }

    /** Decrypted only at the point of use; this type intentionally has no secret-bearing toString. */
    public static final class Credential {
        private final String apiKey;
        private final String model;

        Credential(String apiKey, String model) {
            this.apiKey = apiKey;
            this.model = model;
        }

        public String apiKey() {
            return apiKey;
        }

        public String model() {
            return model;
        }
    }

    public Credential require(UUID accountId) {
        Map<String, Object> row = jdbc.sql("""
                SELECT encrypted_key, encryption_key_id, model FROM mistral_credential WHERE account_id = :a""")
                .param("a", accountId).query().listOfRows().stream().findFirst().orElse(Map.of());
        if (row.get("encrypted_key") == null) {
            throw new ApiProblem(503, "DEPENDENCY_UNAVAILABLE", "Configurez votre clé Mistral dans les paramètres.");
        }
        return new Credential(cipher.decrypt(accountId, (String) row.get("encryption_key_id"),
                (byte[]) row.get("encrypted_key")), (String) row.get("model"));
    }

    private void provision(UUID accountId) {
        jdbc.sql("INSERT INTO mistral_credential (account_id) VALUES (:a) ON CONFLICT DO NOTHING")
                .param("a", accountId).update();
    }

    private Map<String, Object> row(UUID accountId, boolean lock) {
        return jdbc.sql("""
                SELECT encrypted_key IS NOT NULL AS configured, model, version, updated_at
                FROM mistral_credential WHERE account_id = :a""" + (lock ? " FOR UPDATE" : ""))
                .param("a", accountId).query().singleRow();
    }

    private Map<String, Object> view(Map<String, Object> row) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("provider", "mistral");
        view.put("configured", row.get("configured"));
        view.put("storage_available", cipher.available());
        view.put("model", row.get("model"));
        view.put("version", row.get("version"));
        view.put("updated_at", Rows.instant(row.get("updated_at")));
        return view;
    }

    private static void checkVersion(Map<String, Object> row, long expected) {
        long version = Rows.number(row.get("version"));
        if (version != expected) {
            throw Http.conflict(version);
        }
    }
}
