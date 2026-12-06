package fr.tiogars.domaintemplate.api.support;

import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Append-only audit trail for sensitive actions; metadata never contains note or message content. */
@Component
public class Audit {
    private final JdbcClient jdbc;
    private final Rows rows;

    public Audit(JdbcClient jdbc, Rows rows) {
        this.jdbc = jdbc;
        this.rows = rows;
    }

    public void record(UUID workspaceId, UUID actorId, String action, String resourceType, UUID resourceId,
            Map<String, Object> metadata) {
        jdbc.sql("""
                INSERT INTO audit_event (id, workspace_id, actor_id, action, resource_type, resource_id, request_id,
                    outcome, metadata)
                VALUES (:id, :w, :a, :action, :type, :resource, :request, 'success', CAST(:metadata AS jsonb))""")
                .param("id", UUID.randomUUID()).param("w", workspaceId).param("a", actorId)
                .param("action", action).param("type", resourceType).param("resource", resourceId)
                .param("request", Problems.requestId()).param("metadata", rows.text(metadata)).update();
    }
}
