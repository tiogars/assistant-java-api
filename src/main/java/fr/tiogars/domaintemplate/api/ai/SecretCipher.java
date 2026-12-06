package fr.tiogars.domaintemplate.api.ai;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.UUID;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import fr.tiogars.domaintemplate.api.support.ApiProblem;

/** Authenticated encryption; master keys are supplied independently of the database and JWT secret. */
@Component
public class SecretCipher {
    private static final int NONCE_BYTES = 12;
    private final SecureRandom random = new SecureRandom();
    private final SecretKeySpec current;
    private final SecretKeySpec previous;
    private final String currentId;
    private final String previousId;

    public SecretCipher(@Value("${app.ai.encryption-key:}") String current,
            @Value("${app.ai.previous-encryption-key:}") String previous) {
        this.current = key(current);
        this.previous = key(previous);
        if (this.current == null && this.previous != null) {
            throw new IllegalStateException("Active AI encryption key is required during rotation.");
        }
        this.currentId = id(this.current);
        this.previousId = id(this.previous);
    }

    public boolean available() {
        return current != null;
    }

    public String keyId() {
        return currentId;
    }

    public byte[] encrypt(UUID accountId, String secret) {
        if (!available()) {
            throw unavailable();
        }
        byte[] nonce = new byte[NONCE_BYTES];
        random.nextBytes(nonce);
        try {
            Cipher cipher = cipher(Cipher.ENCRYPT_MODE, current, nonce, accountId);
            byte[] encrypted = cipher.doFinal(secret.getBytes(StandardCharsets.UTF_8));
            return ByteBuffer.allocate(nonce.length + encrypted.length).put(nonce).put(encrypted).array();
        } catch (GeneralSecurityException exception) {
            throw unavailable();
        }
    }

    public String decrypt(UUID accountId, String keyId, byte[] envelope) {
        SecretKeySpec key = currentId != null && currentId.equals(keyId) ? current
                : previousId != null && previousId.equals(keyId) ? previous : null;
        if (key == null || envelope == null || envelope.length < NONCE_BYTES + 16) {
            throw unavailable();
        }
        ByteBuffer bytes = ByteBuffer.wrap(envelope);
        byte[] nonce = new byte[NONCE_BYTES];
        bytes.get(nonce);
        byte[] encrypted = new byte[bytes.remaining()];
        bytes.get(encrypted);
        try {
            return new String(cipher(Cipher.DECRYPT_MODE, key, nonce, accountId).doFinal(encrypted),
                    StandardCharsets.UTF_8);
        } catch (GeneralSecurityException exception) {
            throw unavailable();
        }
    }

    private static Cipher cipher(int mode, SecretKeySpec key, byte[] nonce, UUID accountId)
            throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, key, new GCMParameterSpec(128, nonce));
        cipher.updateAAD(("mistral:v1:" + accountId).getBytes(StandardCharsets.UTF_8));
        return cipher;
    }

    private static SecretKeySpec key(String encoded) {
        if (encoded.isBlank()) {
            return null;
        }
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(encoded);
        } catch (IllegalArgumentException exception) {
            throw new IllegalStateException("AI encryption key must be Base64 encoding of 32 random bytes.");
        }
        if (bytes.length != 32) {
            throw new IllegalStateException("AI encryption key must be Base64 encoding of 32 random bytes.");
        }
        return new SecretKeySpec(bytes, "AES");
    }

    private static String id(SecretKeySpec key) {
        if (key == null) {
            return null;
        }
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(key.getEncoded()));
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException("SHA-256 unavailable.");
        }
    }

    private static ApiProblem unavailable() {
        return new ApiProblem(503, "SECRET_STORAGE_UNAVAILABLE",
                "Le chiffrement des clés IA est indisponible. Contactez l'exploitant.");
    }
}
