package fr.tiogars.domaintemplate.domains.auth.services;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import fr.tiogars.domaintemplate.config.AdminAccountProperties;

/** Verifies deployment credentials and safely detects rotation across application restarts. */
@Service
public class ConfiguredAccountService {

    private final AdminAccountProperties properties;
    private final PasswordEncoder passwords;
    private final String passwordHash;
    private final Map<String, Boolean> verifiedSnapshots = new ConcurrentHashMap<>();

    public ConfiguredAccountService(AdminAccountProperties properties, PasswordEncoder passwords) {
        if (properties.username() == null || properties.username().isBlank()
                || properties.password() == null || properties.password().isBlank()) {
            throw new IllegalArgumentException("APP_ADMIN_USERNAME and APP_ADMIN_PASSWORD must be configured");
        }
        this.properties = properties;
        this.passwords = passwords;
        this.passwordHash = passwords.encode(properties.password());
    }

    public String username() {
        return properties.username();
    }

    public String passwordHash() {
        return passwordHash;
    }

    public boolean acceptsCredentials(String username, String password) {
        return password != null
                && MessageDigest.isEqual(properties.password().getBytes(StandardCharsets.UTF_8),
                        password.getBytes(StandardCharsets.UTF_8))
                && properties.username().equals(username);
    }

    public boolean acceptsSnapshot(Object snapshot) {
        if (!(snapshot instanceof String hash)) {
            return false;
        }
        if (passwordHash.equals(hash)) {
            return true;
        }
        // Store a slow password verifier, not a fast unsalted password fingerprint, in the database.
        if (verifiedSnapshots.size() >= 128) {
            verifiedSnapshots.clear();
        }
        return verifiedSnapshots.computeIfAbsent(hash, value -> passwords.matches(properties.password(), value));
    }
}
