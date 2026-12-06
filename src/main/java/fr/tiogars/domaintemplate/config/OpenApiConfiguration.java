package fr.tiogars.domaintemplate.config;

import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.Operation;
import io.swagger.v3.oas.models.PathItem;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.responses.ApiResponse;
import io.swagger.v3.oas.models.responses.ApiResponses;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.security.SecurityScheme;
import java.util.List;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Configures the authenticated OpenAPI description for the service.
 */
@Configuration
class OpenApiConfiguration {

    /**
     * Creates the service OpenAPI metadata.
     *
     * @return OpenAPI description for Assistant
     */
    @Bean
    OpenAPI domainTemplateOpenApi() {
        return new OpenAPI()
                .components(new Components()
                        .addSecuritySchemes("sessionCookie", new SecurityScheme()
                                .type(SecurityScheme.Type.APIKEY)
                                .in(SecurityScheme.In.COOKIE)
                                .name("SESSION")
                                .description("Opaque HttpOnly session cookie issued by the server. "
                                        + "GET /api/v1/auth/csrf creates the anonymous session needed for login."))
                        .addSecuritySchemes("csrfToken", new SecurityScheme()
                                .type(SecurityScheme.Type.APIKEY)
                                .in(SecurityScheme.In.HEADER)
                                .name("X-CSRF-TOKEN")
                                .description("Synchronizer token from /api/v1/auth/csrf, login, or /api/v1/me. "
                                        + "Required for every unsafe request, including login and logout. "
                                        + "Use the new token returned after login.")))
                .addSecurityItem(new SecurityRequirement().addList("sessionCookie"))
                .info(new Info()
                        .title("Assistant API")
                        .version("v1")
                        .description("Assistant workspace and legacy domain API for one configured account. "
                                + "Authentication uses PostgreSQL-backed HttpOnly SESSION cookies, "
                                + "not bearer tokens. Sessions expire after seven days or twelve idle hours; "
                                + "credential rotation revokes existing sessions. Unsafe requests require CSRF protection."));
    }

    @Bean
    OpenApiCustomizer sessionSecurityContract() {
        return api -> {
            api.getPaths().addPathItem("/api/v1/auth/logout", new PathItem().post(new Operation()
                    .summary("Logout")
                    .description("Revokes the current server session. Requires the current CSRF token.")
                    .tags(List.of("Authentication"))
                    .responses(new ApiResponses()
                            .addApiResponse("204", new ApiResponse().description("Session revoked."))
                            .addApiResponse("403", new ApiResponse().description("CSRF token missing or invalid.")))));
            api.getPaths().forEach((path, item) -> item.readOperationsMap().forEach((method, operation) -> {
                if (method == PathItem.HttpMethod.GET
                        && (path.equals("/api/v1/auth/csrf") || path.equals("/actuator/health"))) {
                    operation.setSecurity(List.of());
                } else {
                    SecurityRequirement requirement = new SecurityRequirement().addList("sessionCookie");
                    if (method != PathItem.HttpMethod.GET && method != PathItem.HttpMethod.HEAD
                            && method != PathItem.HttpMethod.OPTIONS && method != PathItem.HttpMethod.TRACE) {
                        requirement.addList("csrfToken");
                    }
                    // One requirement object means cookie AND CSRF, not alternative authentication methods.
                    operation.setSecurity(List.of(requirement));
                }
            }));
        };
    }
}