package fr.tiogars.domaintemplate.domains.assistant;

import java.nio.charset.StandardCharsets;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.ObjectMapper;

@Service
public class AssistantStateService {
    @org.springframework.beans.factory.annotation.Autowired
    private HistoricalWriteGuard historicalWriteGuard;
    static final int MAX_BYTES = 8 * 1024 * 1024;
    private final AssistantStateRepository repository;
    private final AssistantStateValidator validator;
    private final ObjectMapper mapper;
    private final ObjectMapper inputMapper;

    public AssistantStateService(AssistantStateRepository repository, AssistantStateValidator validator,
            ObjectMapper mapper) {
        this.repository = repository;
        this.validator = validator;
        this.mapper = mapper;
        this.inputMapper = mapper.rebuild().disable(MapperFeature.ALLOW_COERCION_OF_SCALARS).build();
    }

    public record StateResponse(AssistantState state, long version) { }

    @Transactional
    public StateResponse read() {
        AssistantStateEntity entity = current();
        return response(entity);
    }

    @Transactional
    public StateResponse replace(long expectedVersion, JsonNode body) {
        if (historicalWriteGuard != null) historicalWriteGuard.requireWritable();
        String payload = mapper.writeValueAsString(body);
        if (payload.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) {
            throw new AssistantProblem(413, "PAYLOAD_TOO_LARGE", "The state exceeds the 8 MiB storage limit.");
        }
        AssistantState next;
        try {
            next = inputMapper.readerFor(AssistantState.class)
                    .with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                    .with(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
                    .without(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
                    .readValue(body);
        } catch (tools.jackson.core.JacksonException exception) {
            throw new AssistantProblem(400, "INVALID_JSON", "The request must contain a complete, typed Assistant state.");
        }
        AssistantStateEntity entity = current();
        if (entity.getVersion() != expectedVersion) {
            throw new AssistantProblem(412, "VERSION_CONFLICT", "The state was modified. Reload it before retrying.");
        }
        AssistantState previous = decode(entity.getPayload());
        validator.validate(previous, next);
        if (!previous.equals(next)) {
            entity.replacePayload(mapper.writeValueAsString(next));
            // Flush inside the transaction: a racing writer must fail before a success is returned.
            repository.flush();
        }
        return response(entity);
    }

    private AssistantStateEntity current() {
        var found = repository.findById(AssistantStateEntity.ACCOUNT_ID);
        if (found.isPresent()) {
            return found.get();
        }
        repository.initialize(mapper.writeValueAsString(AssistantState.initial()));
        return repository.findById(AssistantStateEntity.ACCOUNT_ID).orElseThrow();
    }

    private StateResponse response(AssistantStateEntity entity) {
        return new StateResponse(decode(entity.getPayload()), entity.getVersion());
    }

    private AssistantState decode(String payload) {
        return mapper.readValue(payload, AssistantState.class);
    }

    static long precondition(String value) {
        if (value == null || value.isBlank()) {
            throw new AssistantProblem(428, "PRECONDITION_REQUIRED", "If-Match is required.");
        }
        if (!value.matches("\"(?:0|[1-9][0-9]*)\"")) {
            throw new AssistantProblem(400, "INVALID_JSON", "If-Match must contain one strong, quoted decimal version.");
        }
        try {
            return Long.parseLong(value.substring(1, value.length() - 1));
        } catch (NumberFormatException exception) {
            throw new AssistantProblem(400, "INVALID_JSON", "If-Match contains an invalid version.");
        }
    }
}
