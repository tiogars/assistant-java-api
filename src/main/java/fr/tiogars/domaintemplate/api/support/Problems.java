package fr.tiogars.domaintemplate.api.support;

import java.io.IOException;
import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import tools.jackson.databind.ObjectMapper;

/** Assigns a request identifier and renders RFC 9457 problems without stack traces. */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class Problems extends OncePerRequestFilter {
    public static final String MEDIA_TYPE = "application/problem+json";
    private static final String ATTRIBUTE = Problems.class.getName() + ".requestId";

    private final ObjectMapper mapper;

    public Problems(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String id = "req-" + UUID.randomUUID();
        request.setAttribute(ATTRIBUTE, id);
        response.setHeader("X-Request-Id", id);
        chain.doFilter(request, response);
    }

    public static String requestId() {
        RequestAttributes attributes = RequestContextHolder.getRequestAttributes();
        Object value = attributes == null ? null : attributes.getAttribute(ATTRIBUTE, RequestAttributes.SCOPE_REQUEST);
        return value instanceof String id ? id : "req-internal";
    }

    public static String requestId(HttpServletRequest request) {
        return request.getAttribute(ATTRIBUTE) instanceof String id ? id : requestId();
    }

    public static Map<String, Object> body(int status, String code, String message, List<Map<String, String>> errors,
            String requestId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("type", URI.create("urn:assistant:problem:" + code.toLowerCase(Locale.ROOT).replace('_', '-')));
        body.put("title", message);
        body.put("status", status);
        body.put("code", code);
        body.put("request_id", requestId);
        if (!errors.isEmpty()) {
            body.put("errors", errors);
        }
        return body;
    }

    public void write(HttpServletRequest request, HttpServletResponse response, int status, String code,
            String message) throws IOException {
        write(request, response, status, code, message, Map.of());
    }

    public void write(HttpServletRequest request, HttpServletResponse response, int status, String code,
            String message, Map<String, Object> extra) throws IOException {
        Map<String, Object> body = body(status, code, message, List.of(), requestId(request));
        body.putAll(extra);
        response.setStatus(status);
        response.setContentType(MEDIA_TYPE);
        response.setCharacterEncoding("UTF-8");
        response.getWriter().write(mapper.writeValueAsString(body));
    }
}
