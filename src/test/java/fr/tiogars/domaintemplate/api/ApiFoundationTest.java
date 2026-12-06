package fr.tiogars.domaintemplate.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.UUID;

import org.junit.jupiter.api.Test;

class ApiFoundationTest extends ApiIntegrationTest {

    @Test
    void idempotentReplayPreservesTheVersionAndRejectsDifferentBodies() throws Exception {
        String path = w(freshWorkspace()) + "/projects";
        String key = UUID.randomUUID().toString();
        String body = "{\"name\":\"Idempotence\"}";
        Response created = call("POST", path, body, null, key);
        assertEquals(201, created.status(), created.raw().body());
        assertNotNull(created.header("ETag"));
        Response replayed = call("POST", path, body, null, key);
        assertEquals(created.status(), replayed.status());
        assertEquals(created.json(), replayed.json());
        assertEquals(created.header("Location"), replayed.header("Location"));
        assertEquals(created.header("ETag"), replayed.header("ETag"));
        assertEquals("true", replayed.header("Idempotent-Replayed"));
        Response conflicting = call("POST", path, "{\"name\":\"Different\"}", null, key);
        assertEquals(409, conflicting.status());
        assertEquals("IDEMPOTENCY_CONFLICT", conflicting.code());
    }

    @Test
    void flywaySchemaAccountProvisioningAndCommonErrors() throws Exception {
        assertEquals("assistant", jdbc.queryForObject(
                "SELECT table_schema FROM information_schema.tables WHERE table_name = 'note'", String.class));
        UUID account = accountId();
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM workspace WHERE owner_account_id = ? "
                + "AND kind = 'personal'", Integer.class, account));
        assertEquals(account, accountId());

        Response missingKey = call("POST", w(freshWorkspace()) + "/projects", "{\"name\":\"x\"}", null, null);
        assertEquals(428, missingKey.status());
        assertEquals("PRECONDITION_REQUIRED", missingKey.code());
        assertTrue(missingKey.header("Content-Type").startsWith("application/problem+json"));
        assertTrue(missingKey.json().path("request_id").asString().startsWith("req-"));

        call("POST", "/api/v1/auth/logout", null, null, null);
        Response anonymous = call("GET", w(UUID.randomUUID()) + "/projects", null);
        assertEquals(401, anonymous.status());
        assertEquals("AUTHENTICATION_REQUIRED", anonymous.code());
    }
}
