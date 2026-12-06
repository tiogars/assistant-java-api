package fr.tiogars.domaintemplate.api.ai;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import fr.tiogars.domaintemplate.api.support.ApiProblem;

class SecretCipherTest {
    private static String key(int value) {
        byte[] bytes = new byte[32];
        Arrays.fill(bytes, (byte) value);
        return Base64.getEncoder().encodeToString(bytes);
    }

    @Test
    void ciphertextIsRandomizedAndBoundToTheAccount() {
        SecretCipher cipher = new SecretCipher(key(1), "");
        UUID account = UUID.randomUUID();
        byte[] encrypted = cipher.encrypt(account, "fake-mistral-key");
        assertEquals("fake-mistral-key", cipher.decrypt(account, cipher.keyId(), encrypted));
        assertFalse(Arrays.equals(encrypted, cipher.encrypt(account, "fake-mistral-key")));
        assertFalse(new String(encrypted, StandardCharsets.UTF_8).contains("fake-mistral-key"));
        assertThrows(ApiProblem.class, () -> cipher.decrypt(UUID.randomUUID(), cipher.keyId(), encrypted));
        encrypted[encrypted.length - 1] ^= 1;
        assertThrows(ApiProblem.class, () -> cipher.decrypt(account, cipher.keyId(), encrypted));
    }

    @Test
    void previousKeyAllowsControlledRotationButDoesNotEncryptNewSecrets() {
        UUID account = UUID.randomUUID();
        SecretCipher old = new SecretCipher(key(1), "");
        byte[] encrypted = old.encrypt(account, "fake-key");
        byte[] original = encrypted.clone();
        SecretCipher rotated = new SecretCipher(key(2), key(1));
        assertEquals("fake-key", rotated.decrypt(account, old.keyId(), encrypted));
        assertArrayEquals(original, encrypted);
        assertThrows(ApiProblem.class, () -> old.decrypt(account, rotated.keyId(),
                rotated.encrypt(account, "fake-key")));
        assertThrows(ApiProblem.class, () -> new SecretCipher(key(2), "").decrypt(account, old.keyId(), encrypted));
    }

    @Test
    void missingOrMalformedMasterKeyNeverStoresPlaintext() {
        SecretCipher missing = new SecretCipher("", "");
        assertFalse(missing.available());
        assertEquals("SECRET_STORAGE_UNAVAILABLE", assertThrows(ApiProblem.class,
                () -> missing.encrypt(UUID.randomUUID(), "fake-key")).code());
        assertThrows(IllegalStateException.class, () -> new SecretCipher("invalid", ""));
        assertThrows(IllegalStateException.class, () -> new SecretCipher("", key(1)));
    }
}
