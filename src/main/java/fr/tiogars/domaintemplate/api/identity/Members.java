package fr.tiogars.domaintemplate.api.identity;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import fr.tiogars.domaintemplate.api.content.Pages;
import fr.tiogars.domaintemplate.api.support.Access;
import fr.tiogars.domaintemplate.api.support.ApiProblem;
import fr.tiogars.domaintemplate.api.support.Audit;
import fr.tiogars.domaintemplate.api.support.Body;
import fr.tiogars.domaintemplate.api.support.Rows;
import tools.jackson.databind.JsonNode;

/**
 * Memberships: listing, role changes and revocation with the role matrix of conception/securite (an
 * administrator manages readers/editors only) and the last-owner protection under a workspace lock.
 * Invitations are refused: this server authenticates a single configured account.
 */
@Service
public class Members {
    private static final String ROLE = "role";
    private static final Set<String> PRIVILEGED = Set.of(Access.OWNER, Access.ADMIN);
    private static final String SINGLE_ACCOUNT = "Les invitations ne sont pas disponibles : ce serveur n'accepte "
            + "qu'un seul compte configuré (APP_ADMIN_USERNAME).";

    private final JdbcClient jdbc;
    private final Access access;
    private final Audit audit;
    private final Pages pages;

    public Members(JdbcClient jdbc, Access access, Audit audit, Pages pages) {
        this.jdbc = jdbc;
        this.access = access;
        this.audit = audit;
        this.pages = pages;
    }

    public Map<String, Object> list(UUID workspaceId, Integer limit, String cursor) {
        access.require(workspaceId, Access.ADMIN);
        Pages.Query query = new Pages.Query("""
                SELECT m.account_id AS id, m.workspace_id, m.role, m.state, m.created_at, a.display_name
                FROM membership m JOIN account a ON a.id = m.account_id WHERE m.workspace_id = :w""",
                "m.created_at", "m.account_id").param("w", workspaceId);
        return pages.page(query, limit, cursor, "members|" + workspaceId, Members::view);
    }

    @Transactional
    public Map<String, Object> changeRole(UUID workspaceId, UUID memberId, JsonNode json) {
        Access.Actor actor = access.require(workspaceId, Access.ADMIN);
        String role = Body.of(json, ROLE).choice(ROLE, Set.of(Access.OWNER, Access.ADMIN, Access.EDITOR,
                Access.READER), true);
        lockWorkspace(workspaceId);
        Map<String, Object> member = member(workspaceId, memberId);
        String previous = (String) member.get(ROLE);
        if ((PRIVILEGED.contains(previous) || PRIVILEGED.contains(role)) && !actor.atLeast(Access.OWNER)) {
            throw new ApiProblem(403, "INSUFFICIENT_ROLE",
                    "Seul un propriétaire nomme ou modifie un administrateur ou un propriétaire.");
        }
        if (Access.OWNER.equals(previous) && !Access.OWNER.equals(role)) {
            requireAnotherOwner(workspaceId);
        }
        jdbc.sql("UPDATE membership SET role = :r WHERE workspace_id = :w AND account_id = :a")
                .param("r", role).param("w", workspaceId).param("a", memberId).update();
        audit.record(workspaceId, actor.accountId(), "member.role_changed", "membership", memberId,
                Map.of("from", previous, "to", role));
        return view(member(workspaceId, memberId));
    }

    @Transactional
    public void revoke(UUID workspaceId, UUID memberId) {
        Access.Actor actor = access.require(workspaceId, Access.READER);
        boolean self = actor.accountId().equals(memberId);
        if (!self && !actor.atLeast(Access.ADMIN)) {
            throw new ApiProblem(403, "INSUFFICIENT_ROLE", "Rôle insuffisant pour retirer un membre.");
        }
        lockWorkspace(workspaceId);
        Map<String, Object> member = member(workspaceId, memberId);
        String role = (String) member.get(ROLE);
        if (!self && PRIVILEGED.contains(role) && !actor.atLeast(Access.OWNER)) {
            throw new ApiProblem(403, "INSUFFICIENT_ROLE",
                    "Seul un propriétaire retire un administrateur ou un propriétaire.");
        }
        if (Access.OWNER.equals(role)) {
            requireAnotherOwner(workspaceId);
        }
        jdbc.sql("UPDATE membership SET state = 'revoked' WHERE workspace_id = :w AND account_id = :a")
                .param("w", workspaceId).param("a", memberId).update();
        audit.record(workspaceId, actor.accountId(), "member.revoked", "membership", memberId, Map.of(ROLE, role));
    }

    /** {@code POST W/invitations}: validated, then refused (single configured account). */
    public void invite(UUID workspaceId, JsonNode json) {
        access.require(workspaceId, Access.ADMIN);
        Body body = Body.of(json, "email", ROLE);
        String email = body.string("email", 3, 254, true);
        if (!email.matches("[^@\\s]+@[^@\\s]+\\.[^@\\s]+")) {
            throw ApiProblem.validation("email", "INVALID", "Adresse email invalide.");
        }
        body.choice(ROLE, Set.of(Access.ADMIN, Access.EDITOR, Access.READER), true);
        boolean personal = jdbc.sql("SELECT kind = 'personal' FROM workspace WHERE id = :w")
                .param("w", workspaceId).query(Boolean.class).single();
        throw ApiProblem.invalidState(personal ? "Un espace personnel n'accepte pas d'invitation." : SINGLE_ACCOUNT);
    }

    /** {@code DELETE W/invitations/{id}}: no invitation can exist, so always 404 for an administrator. */
    public void revokeInvitation(UUID workspaceId) {
        access.require(workspaceId, Access.ADMIN);
        throw ApiProblem.notFound();
    }

    /** {@code POST /invitations/accept}: refused without revealing whether a token exists. */
    public void accept(JsonNode json) {
        access.account();
        Body.of(json, "token").string("token", 1, 500, true);
        throw ApiProblem.invalidState(SINGLE_ACCOUNT);
    }

    private void lockWorkspace(UUID workspaceId) {
        jdbc.sql("SELECT id FROM workspace WHERE id = :w FOR UPDATE").param("w", workspaceId).query(UUID.class)
                .single();
    }

    private Map<String, Object> member(UUID workspaceId, UUID memberId) {
        List<Map<String, Object>> found = jdbc.sql("""
                SELECT m.account_id AS id, m.workspace_id, m.role, m.state, m.created_at, a.display_name
                FROM membership m JOIN account a ON a.id = m.account_id
                WHERE m.workspace_id = :w AND m.account_id = :a AND m.state = 'active'""")
                .param("w", workspaceId).param("a", memberId).query().listOfRows();
        if (found.isEmpty()) {
            throw ApiProblem.notFound();
        }
        return found.get(0);
    }

    private void requireAnotherOwner(UUID workspaceId) {
        long owners = jdbc.sql("""
                SELECT count(*) FROM membership WHERE workspace_id = :w AND role = 'owner' AND state = 'active'""")
                .param("w", workspaceId).query(Long.class).single();
        if (owners <= 1) {
            throw new ApiProblem(409, "LAST_OWNER",
                    "L'espace doit garder au moins un propriétaire actif ; transférez d'abord la propriété.");
        }
    }

    private static Map<String, Object> view(Map<String, Object> row) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", row.get("id"));
        view.put("workspace_id", row.get("workspace_id"));
        view.put("account_id", row.get("id"));
        view.put("display_name", row.get("display_name"));
        view.put(ROLE, row.get(ROLE));
        view.put("state", row.get("state"));
        view.put("joined_at", Rows.instant(row.get("created_at")));
        return view;
    }
}
