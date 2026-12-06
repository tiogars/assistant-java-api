package fr.tiogars.domaintemplate.api.support;

import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

/** Maps every failure of the per-resource API to application/problem+json. */
@RestControllerAdvice(basePackages = "fr.tiogars.domaintemplate.api")
public class ApiErrors {
    private static final Logger LOG = LoggerFactory.getLogger(ApiErrors.class);

    @ExceptionHandler(ApiProblem.class)
    public ResponseEntity<Map<String, Object>> problem(ApiProblem problem) {
        Map<String, Object> body = Problems.body(problem.status(), problem.code(), problem.getMessage(),
                problem.errors(), Problems.requestId());
        body.putAll(problem.properties());
        ResponseEntity.BodyBuilder builder = ResponseEntity.status(problem.status())
                .contentType(MediaType.parseMediaType(Problems.MEDIA_TYPE));
        if (problem.retryAfterSeconds() != null) {
            builder.header(HttpHeaders.RETRY_AFTER, Long.toString(problem.retryAfterSeconds()));
        }
        return builder.body(body);
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<Map<String, Object>> unreadable(HttpMessageNotReadableException exception) {
        return problem(new ApiProblem(400, "INVALID_JSON", "Le corps doit être un JSON valide."));
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<Map<String, Object>> mismatch(MethodArgumentTypeMismatchException exception) {
        if (exception.getParameter().hasParameterAnnotation(
                org.springframework.web.bind.annotation.PathVariable.class)) {
            return problem(ApiProblem.notFound());
        }
        return problem(ApiProblem.validation(exception.getName(), "INVALID", "Paramètre invalide."));
    }

    @ExceptionHandler(MissingServletRequestParameterException.class)
    public ResponseEntity<Map<String, Object>> missingParameter(MissingServletRequestParameterException exception) {
        return problem(ApiProblem.validation(exception.getParameterName(), "REQUIRED", "Paramètre requis."));
    }

    @ExceptionHandler(MissingRequestHeaderException.class)
    public ResponseEntity<Map<String, Object>> missingHeader(MissingRequestHeaderException exception) {
        return problem(new ApiProblem(428, "PRECONDITION_REQUIRED",
                "En-tête requis : " + exception.getHeaderName() + "."));
    }

    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    public ResponseEntity<Map<String, Object>> mediaType(HttpMediaTypeNotSupportedException exception) {
        return problem(new ApiProblem(415, "UNSUPPORTED_MEDIA_TYPE", "Type de contenu non pris en charge."));
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<Map<String, Object>> method(HttpRequestMethodNotSupportedException exception) {
        return problem(new ApiProblem(405, "METHOD_NOT_ALLOWED", "Méthode non autorisée."));
    }

    @ExceptionHandler(DuplicateKeyException.class)
    public ResponseEntity<Map<String, Object>> duplicate(DuplicateKeyException exception) {
        return problem(new ApiProblem(409, "INVALID_STATE", "Cette opération entre en conflit avec l'état courant.",
                List.of()));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, Object>> unexpected(Exception exception) {
        LOG.error("Unexpected API failure {}", Problems.requestId(), exception);
        return problem(new ApiProblem(500, "INTERNAL_ERROR", "Erreur interne ; aucune modification n'est confirmée."));
    }
}
