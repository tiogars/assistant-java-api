package fr.tiogars.domaintemplate.api.identity;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import fr.tiogars.domaintemplate.api.ai.AiGate;
import fr.tiogars.domaintemplate.api.support.Access;
import fr.tiogars.domaintemplate.api.support.ApiProblem;
import fr.tiogars.domaintemplate.api.support.Audit;
import fr.tiogars.domaintemplate.api.support.Body;
import fr.tiogars.domaintemplate.api.support.Rows;
import tools.jackson.databind.JsonNode;

/** Personal, versioned and append-only AI consents of the current account in a workspace. */
@Service
public class Consents {
    private static final List<String> PURPOSES = List.of(AiGate.AI_PROCESSING, AiGate.VOICE_PROCESSING);
    private static final String POLICY_VERSION = "policy_version";

    private final JdbcClient jdbc;
    private final Access access;
    private final Audit audit;
    private final AiGate gate;

    public Consents(JdbcClient jdbc, Access access, Audit audit, AiGate gate) {
        this.jdbc = jdbc;
        this.access = access;
        this.audit = audit;
        this.gate = gate;
    }

    public Map<String, Object> current(UUID workspaceId) {
        Access.Actor actor = access.require(workspaceId, Access.READER);
        List<Map<String, Object>> items = new ArrayList<>();
        for (String purpose : PURPOSES) {
            items.add(view(workspaceId, actor.accountId(), purpose));
        }
        Map<String, Object> page = new LinkedHashMap<>();
        page.put("items", items);
        page.put("next_cursor", null);
        return page;
    }

    @Transactional
    public Map<String, Object> record(UUID workspaceId, JsonNode json) {
        Access.Actor actor = access.require(workspaceId, Access.READER);
        Body body = Body.of(json, "purpose", POLICY_VERSION, "granted");
        String purpose = body.choice("purpose", Set.copyOf(PURPOSES), true);
        String version = body.string(POLICY_VERSION, 1, 32, true);
        boolean granted = body.bool("granted", true);
        if (granted && !gate.policyVersion().equals(version)) {
            throw ApiProblem.validation(POLICY_VERSION, "OUTDATED", "La version de politique acceptée doit être "
                    + gate.policyVersion() + ".").with("current_policy_version", gate.policyVersion());
        }
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO consent (id, workspace_id, account_id, purpose, policy_version, granted)
                VALUES (:id, :w, :a, :p, :v, :g)""")
                .param("id", id).param("w", workspaceId).param("a", actor.accountId()).param("p", purpose)
                .param("v", version).param("g", granted).update();
        audit.record(workspaceId, actor.accountId(), granted ? "consent.granted" : "consent.withdrawn", "consent",
                id, Map.of("purpose", purpose, POLICY_VERSION, version));
        return view(workspaceId, actor.accountId(), purpose);
    }

    private Map<String, Object> view(UUID workspaceId, UUID accountId, String purpose) {
        Map<String, Object> last = jdbc.sql("""
                SELECT id, policy_version, granted, created_at FROM consent
                WHERE workspace_id = :w AND account_id = :a AND purpose = :p ORDER BY created_at DESC, id DESC LIMIT 1""")
                .param("w", workspaceId).param("a", accountId).param("p", purpose).query().listOfRows().stream()
                .findFirst().orElse(Map.of());
        boolean granted = Boolean.TRUE.equals(last.get("granted"));
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("workspace_id", workspaceId);
        view.put("purpose", purpose);
        view.put("granted", granted);
        view.put(POLICY_VERSION, last.get(POLICY_VERSION));
        view.put("recorded_at", Rows.instant(last.get("created_at")));
        view.put("current_policy_version", gate.policyVersion());
        view.put("valid", granted && gate.policyVersion().equals(last.get(POLICY_VERSION)));
        return view;
    }
}
