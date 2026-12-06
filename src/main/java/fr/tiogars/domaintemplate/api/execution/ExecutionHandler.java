package fr.tiogars.domaintemplate.api.execution;

import java.util.UUID;

import tools.jackson.databind.JsonNode;

/**
 * Runs one kind of queued execution inside the worker. Implementations live in their feature package
 * and are discovered as Spring beans.
 */
public interface ExecutionHandler {

    /** Snapshot of the claimed execution passed to the handler. */
    record Job(UUID id, UUID workspaceId, UUID projectId, UUID taskId, UUID sourceMessageId, UUID requestedBy,
            String kind, String trigger, JsonNode input, int attempt) {
    }

    boolean supports(String kind);

    /**
     * Executes the job and returns the discriminated {@code result} (must contain {@code kind}). Throw
     * {@link ExecutionFailure} for a business failure; any other exception becomes a retryable INTERNAL_ERROR.
     * Long handlers should call {@link Executions#checkCancelled(UUID)} between steps.
     */
    JsonNode run(Job job);
}
