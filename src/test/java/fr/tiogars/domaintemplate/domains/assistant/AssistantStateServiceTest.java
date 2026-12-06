package fr.tiogars.domaintemplate.domains.assistant;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

class AssistantStateServiceTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final AssistantStateRepository repository = mock(AssistantStateRepository.class);
    private final AssistantStateService service = new AssistantStateService(repository, new AssistantStateValidator(), mapper);
    private AssistantStateEntity entity;

    @BeforeEach
    void initialize() {
        entity = new AssistantStateEntity();
        entity.replacePayload(mapper.writeValueAsString(AssistantState.initial()));
        when(repository.findById(AssistantStateEntity.ACCOUNT_ID)).thenReturn(Optional.of(entity));
    }

    @Test
    void missingWeakWildcardMalformedAndStaleVersionsAreRejected() {
        assertEquals(428, assertThrows(AssistantProblem.class, () -> AssistantStateService.precondition(null)).status());
        for (String version : new String[] {"*", "W/\"0\"", "0", "\"00\"", "\"-1\"", "\"0\",\"1\"", "\"999999999999999999999\""}) {
            assertEquals(400, assertThrows(AssistantProblem.class, () -> AssistantStateService.precondition(version)).status());
        }
        assertEquals(0, AssistantStateService.precondition("\"0\""));
        assertEquals(412, assertThrows(AssistantProblem.class,
                () -> service.replace(1, mapper.valueToTree(AssistantState.initial()))).status());
        assertEquals(AssistantState.initial(), service.read().state());
    }

    @Test
    void completeTypedStateAllowsOptionalCheckedButRejectsUnknownMissingAndNullProperties() {
        JsonNode rich = mapper.valueToTree(AssistantFixtures.rich());
        assertDoesNotThrow(() -> service.replace(0, rich));
        assertEquals(AssistantFixtures.rich(), service.read().state());
        for (String body : new String[] {
                "{\"profile\":{\"name\":\"\",\"timezone\":\"Europe/Paris\"}}",
                mapper.writeValueAsString(AssistantState.initial()).replace("\"tasks\":[]", "\"tasks\":[],\"owner\":\"attacker\""),
                mapper.writeValueAsString(AssistantState.initial()).replace("\"archived\":false,", ""),
                mapper.writeValueAsString(AssistantState.initial()).replace("\"archived\":false", "\"archived\":null"),
                mapper.writeValueAsString(AssistantState.initial()).replace("\"archived\":false", "\"archived\":\"false\"")}) {
            assertEquals(400, assertThrows(AssistantProblem.class, () -> service.replace(0, mapper.readTree(body))).status());
        }
    }

    @Test
    void oversizedDocumentFailsBeforeReplacingPersistentState() {
        var body = mapper.createObjectNode();
        body.put("oversized", "x".repeat(AssistantStateService.MAX_BYTES));
        assertEquals(413, assertThrows(AssistantProblem.class, () -> service.replace(0, body)).status());
        assertEquals(AssistantState.initial(), service.read().state());
    }
}
