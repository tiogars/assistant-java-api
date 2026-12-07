package fr.tiogars.domaintemplate.config;

import java.util.List;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Configures browser access to the API from the web console.
 *
 * <p>The {@link CorsConfigurationSource} bean is used by Spring Security's CORS filter so every response,
 * including 401/403 errors emitted before reaching a controller, carries the CORS headers.
 */
@Configuration
public class ApiCorsConfiguration implements WebMvcConfigurer {

    private static final String API_PATTERN = "/api/**";

    private final CorsConfiguration cors = new CorsConfiguration();

    public ApiCorsConfiguration(@Value("${app.cors.allowed-origins}") String[] allowedOrigins) {
        cors.setAllowedOrigins(List.of(allowedOrigins));
        cors.setAllowedMethods(List.of("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"));
        cors.setAllowedHeaders(List.of("*"));
        cors.setAllowCredentials(true);
        cors.setExposedHeaders(List.of("ETag"));
        cors.setMaxAge(3600L);
    }

    @Bean
    CorsConfigurationSource corsConfigurationSource() {
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration(API_PATTERN, cors);
        return source;
    }

    @Override
    public void addCorsMappings(CorsRegistry registry) {
        registry.addMapping(API_PATTERN).combine(cors);
    }
}
