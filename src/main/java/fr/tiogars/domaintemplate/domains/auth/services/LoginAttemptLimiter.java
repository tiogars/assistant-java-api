package fr.tiogars.domaintemplate.domains.auth.services;

import java.time.Clock;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/** Bounds login attempts per remote address without an unbounded in-memory address registry. */
@Service
public class LoginAttemptLimiter {

    private static final long WINDOW = Duration.ofMinutes(5).toMillis();
    private static final int MAX_ADDRESSES = 2048;
    private final Map<String, Attempts> addresses = new LinkedHashMap<>();
    private final Clock clock;

    @Autowired
    public LoginAttemptLimiter() {
        this(Clock.systemUTC());
    }

    LoginAttemptLimiter(Clock clock) {
        this.clock = clock;
    }

    public synchronized boolean allow(String address) {
        long now = clock.millis();
        addresses.entrySet().removeIf(entry -> now - entry.getValue().started >= WINDOW);
        Attempts attempts = addresses.get(address);
        if (attempts == null) {
            if (addresses.size() >= MAX_ADDRESSES) {
                // Fail closed rather than evicting an address an attacker is deliberately exhausting.
                return false;
            }
            attempts = new Attempts(now);
            addresses.put(address, attempts);
        }
        return ++attempts.count <= 10;
    }

    private static final class Attempts {
        private final long started;
        private int count;

        private Attempts(long started) {
            this.started = started;
        }
    }
}
