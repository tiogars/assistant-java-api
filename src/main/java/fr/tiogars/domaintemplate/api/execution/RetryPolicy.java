package fr.tiogars.domaintemplate.api.execution;

import java.util.Map;
import java.util.UUID;

import fr.tiogars.domaintemplate.api.support.Access;

/**
 * Feature-specific retry of a failed or cancelled execution (for example re-checking task state or the
 * proposal base version). Kinds without a policy are re-queued with the same input.
 */
public interface RetryPolicy {

    boolean supports(String kind);

    /** Enqueues the retry of {@code previous} (an execution row) and returns the new execution id. */
    UUID retry(Map<String, Object> previous, Access.Actor actor);
}
