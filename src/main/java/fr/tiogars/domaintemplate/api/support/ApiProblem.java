package fr.tiogars.domaintemplate.api.support;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** A safe, typed API rejection rendered as application/problem+json. */
public final class ApiProblem extends RuntimeException {
    private static final long serialVersionUID = 1L;

    private final int status;
    private final String code;
    private final transient List<Map<String, String>> errors;
    private final transient Map<String, Object> properties = new LinkedHashMap<>();
    private Long retryAfterSeconds;

    public ApiProblem(int status, String code, String message) {
        this(status, code, message, List.of());
    }

    public ApiProblem(int status, String code, String message, List<Map<String, String>> errors) {
        super(message);
        this.status = status;
        this.code = code;
        this.errors = errors;
    }

    public static ApiProblem notFound() {
        return new ApiProblem(404, "NOT_FOUND", "Ressource introuvable.");
    }

    public static ApiProblem validation(String path, String code, String message) {
        return new ApiProblem(422, "VALIDATION_FAILED", message,
                List.of(Map.of("path", path, "code", code, "message", message)));
    }

    public static ApiProblem invalidState(String message) {
        return new ApiProblem(409, "INVALID_STATE", message);
    }

    public ApiProblem with(String name, Object value) {
        properties.put(name, value);
        return this;
    }

    public ApiProblem retryAfter(long seconds) {
        this.retryAfterSeconds = seconds;
        return this;
    }

    public int status() {
        return status;
    }

    public String code() {
        return code;
    }

    public List<Map<String, String>> errors() {
        return errors;
    }

    public Map<String, Object> properties() {
        return properties;
    }

    public Long retryAfterSeconds() {
        return retryAfterSeconds;
    }
}
