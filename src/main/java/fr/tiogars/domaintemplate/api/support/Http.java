package fr.tiogars.domaintemplate.api.support;

import java.net.URI;
import java.util.Map;

import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;

/** Optimistic concurrency (If-Match / ETag) and the common success envelopes. */
public final class Http {
    private static final String VERSION = "version";

    private Http() {
    }

    /** Parses a mandatory strong {@code If-Match: "7"} header. */
    public static long ifMatch(String header) {
        if (header == null || header.isBlank()) {
            throw new ApiProblem(428, "PRECONDITION_REQUIRED", "L'en-tête If-Match est requis.");
        }
        String value = header.strip();
        if (!value.matches("\"[1-9][0-9]{0,17}\"")) {
            throw ApiProblem.validation("If-Match", "INVALID", "If-Match doit contenir une version entre guillemets.");
        }
        return Long.parseLong(value.substring(1, value.length() - 1));
    }

    /** Optional If-Match: returns null when absent. */
    public static Long optionalIfMatch(String header) {
        return header == null || header.isBlank() ? null : ifMatch(header);
    }

    public static ApiProblem conflict(long current) {
        return new ApiProblem(412, "VERSION_CONFLICT", "La ressource a été modifiée. Rechargez-la.")
                .with("current_version", current);
    }

    public static ResponseEntity<Map<String, Object>> ok(Map<String, Object> body) {
        ResponseEntity.BodyBuilder builder = ResponseEntity.ok().cacheControl(CacheControl.noStore());
        if (body.get(VERSION) instanceof Number version) {
            builder.eTag("\"" + version + "\"");
        }
        return builder.body(body);
    }

    public static ResponseEntity<Map<String, Object>> created(String location, Map<String, Object> body) {
        ResponseEntity.BodyBuilder builder = ResponseEntity.created(URI.create(location));
        if (body.get(VERSION) instanceof Number version) {
            builder.eTag("\"" + version + "\"");
        }
        return builder.body(body);
    }

    public static ResponseEntity<Map<String, Object>> accepted(String location, Map<String, Object> body) {
        return ResponseEntity.accepted().location(URI.create(location)).body(body);
    }

    public static ResponseEntity<Void> noContent() {
        return ResponseEntity.noContent().build();
    }
}
