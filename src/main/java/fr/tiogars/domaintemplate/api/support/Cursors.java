package fr.tiogars.domaintemplate.api.support;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Opaque keyset cursors signed with HMAC-SHA256 and bound to the route and its filters. A cursor holds
 * the (created_at, id) of the last returned item; lists are sorted by created_at DESC, id DESC.
 */
@Component
public class Cursors {
    public static final int DEFAULT_LIMIT = 20;
    public static final int MAX_LIMIT = 100;

    private final byte[] key;

    public Cursors(@Value("${app.jwt.secret}") String secret) {
        this.key = secret.getBytes(StandardCharsets.UTF_8);
    }

    /** Position decoded from a cursor; {@code null} fields mean "first page". */
    public record Position(Instant createdAt, UUID id) {
        public boolean first() {
            return createdAt == null;
        }
    }

    public static int limit(Integer requested) {
        if (requested == null) {
            return DEFAULT_LIMIT;
        }
        if (requested < 1 || requested > MAX_LIMIT) {
            throw ApiProblem.validation("limit", "RANGE", "limit doit être compris entre 1 et 100.");
        }
        return requested;
    }

    public Position decode(String cursor, String scope) {
        if (cursor == null || cursor.isBlank()) {
            return new Position(null, null);
        }
        try {
            String[] parts = cursor.split("\\.", 2);
            String payload = new String(Base64.getUrlDecoder().decode(parts[0]), StandardCharsets.UTF_8);
            if (parts.length != 2 || !MessageDigest.isEqual(sign(scope + "|" + payload).getBytes(
                    StandardCharsets.UTF_8), parts[1].getBytes(StandardCharsets.UTF_8))) {
                throw invalid();
            }
            String[] values = payload.split("\\|", 2);
            return new Position(Instant.parse(values[0]), UUID.fromString(values[1]));
        } catch (IllegalArgumentException | java.time.format.DateTimeParseException
                | ArrayIndexOutOfBoundsException exception) {
            throw invalid();
        }
    }

    public String encode(Instant createdAt, UUID id, String scope) {
        String payload = createdAt + "|" + id;
        return Base64.getUrlEncoder().withoutPadding().encodeToString(payload.getBytes(StandardCharsets.UTF_8))
                + "." + sign(scope + "|" + payload);
    }

    /**
     * Builds the {items, next_cursor} envelope from rows fetched with {@code limit + 1}; rows must expose
     * created_at and id.
     */
    public Map<String, Object> page(List<Map<String, Object>> rows, int limit, String scope,
            Function<Map<String, Object>, Map<String, Object>> view) {
        List<Map<String, Object>> items = new ArrayList<>();
        for (int index = 0; index < Math.min(limit, rows.size()); index++) {
            items.add(view.apply(rows.get(index)));
        }
        String next = null;
        if (rows.size() > limit) {
            Map<String, Object> last = rows.get(limit - 1);
            next = encode(Rows.instant(last.get("created_at")), (UUID) last.get("id"), scope);
        }
        Map<String, Object> page = new java.util.LinkedHashMap<>();
        page.put("items", items);
        page.put("next_cursor", next);
        return page;
    }

    private static ApiProblem invalid() {
        return new ApiProblem(400, "INVALID_CURSOR", "Curseur invalide ou lié à d'autres filtres.");
    }

    private String sign(String value) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(
                    mac.doFinal(value.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException("HMAC unavailable", exception);
        }
    }
}
