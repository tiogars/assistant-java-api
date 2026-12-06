package fr.tiogars.domaintemplate.domains.assistant;

import java.net.URI;
import java.util.Locale;

import jakarta.persistence.OptimisticLockException;

import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice(assignableTypes = AssistantStateController.class)
public class AssistantStateErrors {
    @ExceptionHandler(AssistantProblem.class)
    public ResponseEntity<ProblemDetail> domain(AssistantProblem problem) {
        return error(problem.status(), problem.code(), problem.getMessage());
    }

    @ExceptionHandler({OptimisticLockingFailureException.class, OptimisticLockException.class})
    public ResponseEntity<ProblemDetail> concurrentUpdate(Exception exception) {
        return error(412, "VERSION_CONFLICT", "The state was modified. Reload it before retrying.");
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ProblemDetail> invalidJson(HttpMessageNotReadableException exception) {
        return error(400, "INVALID_JSON", "The request must contain valid JSON.");
    }

    private ResponseEntity<ProblemDetail> error(int status, String code, String message) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatusCode.valueOf(status), message);
        problem.setTitle(code);
        problem.setType(URI.create("urn:assistant:problem:" + code.toLowerCase(Locale.ROOT).replace('_', '-')));
        problem.setProperty("code", code);
        return ResponseEntity.status(status).body(problem);
    }
}
