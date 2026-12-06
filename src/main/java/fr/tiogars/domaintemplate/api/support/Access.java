package fr.tiogars.domaintemplate.api.support;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Resolves the authenticated account (created on first use with its personal workspace) and enforces
 * workspace membership: a non-member receives 404, an insufficient role 403 INSUFFICIENT_ROLE.
 */
@Component
public class Access {
    public static final String OWNER = "owner";
    public static final String ADMIN = "admin";
    public static final String EDITOR = "editor";
    public static final String READER = "reader";
    private static final List<String> RANKS = List.of(READER, EDITOR, ADMIN, OWNER);

    private final JdbcClient jdbc;

    public Access(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** The authenticated account and, when resolved, its role in the addressed workspace. */
    public record Actor(UUID accountId, String username, String role) {
        public boolean atLeast(String minimum) {
            return RANKS.indexOf(role) >= RANKS.indexOf(minimum);
        }
    }

    public static Optional<String> username() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()
                || authentication instanceof AnonymousAuthenticationToken) {
            return Optional.empty();
        }
        return Optional.of(authentication.getName());
    }

    /** Account of the current principal, provisioned with a personal workspace on first call. */
    @Transactional
    public Actor account() {
        String username = username().orElseThrow(() -> new ApiProblem(401, "AUTHENTICATION_REQUIRED",
                "Authentification requise."));
        return account(username);
    }

    @Transactional
    public Actor account(String username) {
        Optional<UUID> existing = jdbc.sql("SELECT id FROM account WHERE username = :username")
                .param("username", username).query(UUID.class).optional();
        if (existing.isPresent()) {
            return new Actor(existing.get(), username, null);
        }
        UUID accountId = UUID.randomUUID();
        int inserted = jdbc.sql("""
                INSERT INTO account (id, username, display_name) VALUES (:id, :username, :display)
                ON CONFLICT (username) DO NOTHING""")
                .param("id", accountId).param("username", username)
                .param("display", username.length() > 80 ? username.substring(0, 80) : username).update();
        if (inserted == 0) {
            return account(username);
        }
        createWorkspace(accountId, "personal", "Espace personnel");
        return new Actor(accountId, username, null);
    }

    /** Creates a workspace with its default project and the owner membership; returns its id. */
    public UUID createWorkspace(UUID ownerId, String kind, String name) {
        UUID workspaceId = UUID.randomUUID();
        UUID projectId = UUID.randomUUID();
        jdbc.sql("INSERT INTO workspace (id, kind, name, owner_account_id) VALUES (:id, :kind, :name, :owner)")
                .param("id", workspaceId).param("kind", kind).param("name", name).param("owner", ownerId).update();
        jdbc.sql("INSERT INTO membership (workspace_id, account_id, role) VALUES (:w, :a, 'owner')")
                .param("w", workspaceId).param("a", ownerId).update();
        jdbc.sql("""
                INSERT INTO project (id, workspace_id, name, created_by) VALUES (:id, :w, 'Projet par défaut', :a)""")
                .param("id", projectId).param("w", workspaceId).param("a", ownerId).update();
        jdbc.sql("UPDATE workspace SET default_project_id = :p WHERE id = :w")
                .param("p", projectId).param("w", workspaceId).update();
        return workspaceId;
    }

    /** Requires an active membership with at least {@code minimum} role in a live workspace. */
    public Actor require(UUID workspaceId, String minimum) {
        Actor account = account();
        List<Map<String, Object>> rows = jdbc.sql("""
                SELECT m.role FROM membership m JOIN workspace w ON w.id = m.workspace_id
                WHERE m.workspace_id = :w AND m.account_id = :a AND m.state = 'active' AND w.deleted_at IS NULL""")
                .param("w", workspaceId).param("a", account.accountId()).query().listOfRows();
        if (rows.isEmpty()) {
            throw ApiProblem.notFound();
        }
        Actor actor = new Actor(account.accountId(), account.username(), (String) rows.get(0).get("role"));
        if (!actor.atLeast(minimum)) {
            throw new ApiProblem(403, "INSUFFICIENT_ROLE", "Rôle insuffisant pour cette opération.");
        }
        return actor;
    }

    public static boolean validRole(String role) {
        return RANKS.contains(role);
    }
}
