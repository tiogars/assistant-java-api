package fr.tiogars.domaintemplate.api.identity;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.session.FindByIndexNameSessionRepository;
import org.springframework.session.Session;
import org.springframework.stereotype.Service;

import fr.tiogars.domaintemplate.api.support.Access;
import fr.tiogars.domaintemplate.api.support.ApiProblem;
import fr.tiogars.domaintemplate.api.support.Audit;
import fr.tiogars.domaintemplate.domains.auth.services.SessionValidityFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;

/**
 * Server sessions (Spring Session JDBC) of the current account. Session identifiers are never exposed: the
 * API id is the SHA-256 of the session id.
 */
@Service
public class AccountSessions {
    public static final String DEVICE_LABEL = "account.deviceLabel";
    private static final Duration ABSOLUTE_LIFETIME = Duration.ofDays(7);

    private final FindByIndexNameSessionRepository<? extends Session> sessions;
    private final Access access;
    private final Audit audit;

    public AccountSessions(FindByIndexNameSessionRepository<? extends Session> sessions, Access access, Audit audit) {
        this.sessions = sessions;
        this.access = access;
        this.audit = audit;
    }

    public Map<String, Object> list(HttpServletRequest request) {
        Access.Actor actor = access.account();
        String currentId = current(request);
        List<Session> found = new ArrayList<>(sessions.findByPrincipalName(actor.username()).values());
        found.removeIf(Session::isExpired);
        found.sort(Comparator.comparing(Session::getLastAccessedTime).reversed());
        List<Map<String, Object>> items = new ArrayList<>();
        for (Session session : found) {
            items.add(view(session, session.getId().equals(currentId)));
        }
        Map<String, Object> page = new LinkedHashMap<>();
        page.put("items", items);
        page.put("next_cursor", null);
        return page;
    }

    /** Revokes one session of the account; revoking the current one logs out immediately. */
    public void revoke(HttpServletRequest request, String opaqueId) {
        Access.Actor actor = access.account();
        String currentId = current(request);
        Session target = sessions.findByPrincipalName(actor.username()).values().stream()
                .filter(session -> opaqueId(session.getId()).equals(opaqueId)).findFirst()
                .orElseThrow(ApiProblem::notFound);
        audit.record(null, actor.accountId(), "session.revoked", "session", null,
                Map.of("current", target.getId().equals(currentId)));
        if (target.getId().equals(currentId)) {
            request.getSession(false).invalidate();
            SecurityContextHolder.clearContext();
        } else {
            sessions.deleteById(target.getId());
        }
    }

    static String opaqueId(String sessionId) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(sessionId.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 unavailable", exception);
        }
    }

    /** Current session id, recording a coarse device label (browser and system only) on first sight. */
    private static String current(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        if (session == null) {
            return null;
        }
        if (session.getAttribute(DEVICE_LABEL) == null) {
            session.setAttribute(DEVICE_LABEL, deviceLabel(request.getHeader("User-Agent")));
        }
        return session.getId();
    }

    static String deviceLabel(String userAgent) {
        String agent = userAgent == null ? "" : userAgent;
        String browser = first(agent, "Edg/", "Edge", "Firefox/", "Firefox", "Chrome/", "Chrome", "Safari/",
                "Safari");
        String system = first(agent, "Windows", "Windows", "Android", "Android", "iPhone", "iOS", "Mac OS", "macOS",
                "Linux", "Linux");
        if (browser == null && system == null) {
            return "Appareil inconnu";
        }
        return (browser == null ? "Navigateur" : browser) + (system == null ? "" : " sur " + system);
    }

    private static String first(String agent, String... markerThenLabel) {
        for (int index = 0; index < markerThenLabel.length; index += 2) {
            if (agent.contains(markerThenLabel[index])) {
                return markerThenLabel[index + 1];
            }
        }
        return null;
    }

    private static Map<String, Object> view(Session session, boolean current) {
        Instant lastSeen = session.getLastAccessedTime();
        Instant expires = lastSeen.plus(session.getMaxInactiveInterval());
        if (session.getAttribute(SessionValidityFilter.LOGIN_TIME) instanceof Long login) {
            Instant absolute = Instant.ofEpochMilli(login).plus(ABSOLUTE_LIFETIME);
            expires = absolute.isBefore(expires) ? absolute : expires;
        }
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", opaqueId(session.getId()));
        view.put("current", current);
        view.put("device_label", session.getAttribute(DEVICE_LABEL) instanceof String label ? label
                : "Appareil inconnu");
        view.put("created_at", session.getCreationTime());
        view.put("last_seen_at", lastSeen);
        view.put("expires_at", expires);
        return view;
    }
}
