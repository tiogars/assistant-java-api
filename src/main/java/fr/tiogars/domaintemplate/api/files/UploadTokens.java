package fr.tiogars.domaintemplate.api.files;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.UUID;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Short-lived upload tokens: HMAC-SHA256 over the file id and the expiry, bound to one declared file. */
@Component
public class UploadTokens {
    private static final String HMAC = "HmacSHA256";

    private final byte[] key;

    public UploadTokens(@Value("${app.jwt.secret}") String secret) {
        this.key = ("upload|" + secret).getBytes(StandardCharsets.UTF_8);
    }

    public String issue(UUID fileId, Instant expiresAt) {
        String payload = fileId + "|" + expiresAt.getEpochSecond();
        return Base64.getUrlEncoder().withoutPadding().encodeToString(payload.getBytes(StandardCharsets.UTF_8))
                + "." + sign(payload);
    }

    /** True when the token was issued for {@code fileId}, is authentic and not expired. */
    public boolean valid(UUID fileId, String token, Instant now) {
        if (token == null || token.isBlank()) {
            return false;
        }
        try {
            String[] parts = token.split("\\.", 2);
            if (parts.length != 2) {
                return false;
            }
            String payload = new String(Base64.getUrlDecoder().decode(parts[0]), StandardCharsets.UTF_8);
            if (!MessageDigest.isEqual(sign(payload).getBytes(StandardCharsets.UTF_8),
                    parts[1].getBytes(StandardCharsets.UTF_8))) {
                return false;
            }
            String[] values = payload.split("\\|", 2);
            return values.length == 2 && fileId.toString().equals(values[0])
                    && now.getEpochSecond() <= Long.parseLong(values[1]);
        } catch (IllegalArgumentException exception) {
            return false;
        }
    }

    public static String hash(String token) {
        return sha256(token.getBytes(StandardCharsets.UTF_8));
    }

    public static String sha256(byte[] value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value));
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException("SHA-256 unavailable", exception);
        }
    }

    private String sign(String payload) {
        try {
            Mac mac = Mac.getInstance(HMAC);
            mac.init(new SecretKeySpec(key, HMAC));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(
                    mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException("HMAC unavailable", exception);
        }
    }
}
