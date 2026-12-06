package fr.tiogars.domaintemplate.api.execution;

import java.util.Map;

/** Business failure of an asynchronous execution, persisted as {@code error} on the execution. */
public class ExecutionFailure extends RuntimeException {
    private static final long serialVersionUID = 1L;

    private final String code;
    private final boolean retryable;

    public ExecutionFailure(String code, boolean retryable, String message) {
        super(message);
        this.code = code;
        this.retryable = retryable;
    }

    public String code() {
        return code;
    }

    public boolean retryable() {
        return retryable;
    }

    public Map<String, Object> view(String requestId) {
        return Map.of("code", code, "retryable", retryable, "message", getMessage(), "request_id", requestId);
    }
}
