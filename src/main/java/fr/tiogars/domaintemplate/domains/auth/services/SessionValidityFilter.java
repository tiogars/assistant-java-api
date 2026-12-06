package fr.tiogars.domaintemplate.domains.auth.services;

import java.io.IOException;
import java.time.Duration;

import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;

/** Rejects expired sessions and sessions issued for obsolete deployment credentials. */
public class SessionValidityFilter extends OncePerRequestFilter {

    public static final String LOGIN_TIME = "account.loginTime";
    public static final String CREDENTIAL_SNAPSHOT = "account.credentialSnapshot";
    private static final long ABSOLUTE_LIFETIME = Duration.ofDays(7).toMillis();

    private final ConfiguredAccountService account;

    public SessionValidityFilter(ConfiguredAccountService account) {
        this.account = account;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication != null && authentication.isAuthenticated()) {
            HttpSession session = request.getSession(false);
            if (session == null || !account.username().equals(authentication.getName())
                    || !(session.getAttribute(LOGIN_TIME) instanceof Long issued)
                    || issued > System.currentTimeMillis()
                    || System.currentTimeMillis() - issued >= ABSOLUTE_LIFETIME
                    || !account.acceptsSnapshot(session.getAttribute(CREDENTIAL_SNAPSHOT))) {
                if (session != null) {
                    session.invalidate();
                }
                SecurityContextHolder.clearContext();
            }
        }
        chain.doFilter(request, response);
    }
}
