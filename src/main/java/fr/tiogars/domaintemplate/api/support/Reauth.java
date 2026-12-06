package fr.tiogars.domaintemplate.api.support;

import java.time.Duration;

import fr.tiogars.domaintemplate.domains.auth.services.SessionValidityFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;

/**
 * Recent re-authentication (less than 5 minutes) required for full export, export download and account or
 * workspace deletion. Login and {@code POST /api/v1/auth/reauthenticate} both refresh the timestamp.
 */
public final class Reauth {
    public static final String REAUTH_TIME = "account.reauthTime";
    public static final Duration WINDOW = Duration.ofMinutes(5);

    private Reauth() {
    }

    public static void mark(HttpServletRequest request) {
        request.getSession().setAttribute(REAUTH_TIME, System.currentTimeMillis());
    }

    public static void require(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        long last = 0;
        if (session != null) {
            last = Math.max(millis(session.getAttribute(SessionValidityFilter.LOGIN_TIME)),
                    millis(session.getAttribute(REAUTH_TIME)));
        }
        if (System.currentTimeMillis() - last > WINDOW.toMillis()) {
            throw new ApiProblem(403, "REAUTHENTICATION_REQUIRED",
                    "Confirmez votre mot de passe (POST /api/v1/auth/reauthenticate) puis réessayez.");
        }
    }

    private static long millis(Object value) {
        return value instanceof Long time ? time : 0L;
    }
}
