package fr.tiogars.domaintemplate.config;

import java.util.Map;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.web.access.intercept.AuthorizationFilter;
import org.springframework.security.web.csrf.CsrfException;

import fr.tiogars.domaintemplate.api.support.Access;
import fr.tiogars.domaintemplate.api.support.IdempotencyFilter;
import fr.tiogars.domaintemplate.api.support.Problems;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.authentication.configuration.AuthenticationConfiguration;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.context.SecurityContextHolderFilter;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.csrf.CsrfTokenRequestAttributeHandler;
import org.springframework.security.web.csrf.HttpSessionCsrfTokenRepository;
import org.springframework.security.web.savedrequest.NullRequestCache;

import fr.tiogars.domaintemplate.domains.auth.services.ConfiguredAccountService;
import fr.tiogars.domaintemplate.domains.auth.services.SessionValidityFilter;

/** Configures the single-account, CSRF-protected session API. */
@Configuration
@EnableMethodSecurity
class SecurityConfiguration {

    @Bean
    @SuppressWarnings("PMD.ExcessiveParameterList")
    SecurityFilterChain securityFilterChain(HttpSecurity http, ConfiguredAccountService account,
            HttpSessionSecurityContextRepository contexts, HttpSessionCsrfTokenRepository tokens, Problems problems,
            ObjectProvider<JdbcClient> jdbc, ObjectProvider<Access> access) throws Exception {
        return http
                .csrf(csrf -> csrf.csrfTokenRepository(tokens)
                        .csrfTokenRequestHandler(new CsrfTokenRequestAttributeHandler()))
                .cors(Customizer.withDefaults())
                .securityContext(context -> context.securityContextRepository(contexts))
                .requestCache(cache -> cache.requestCache(new NullRequestCache()))
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.IF_REQUIRED))
                .exceptionHandling(errors -> errors
                        .authenticationEntryPoint((request, response, exception) -> problems.write(request,
                                response, 401, "AUTHENTICATION_REQUIRED", "Authentification requise.",
                                Map.of("error", "unauthorized")))
                        .accessDeniedHandler((request, response, exception) -> {
                            boolean csrf = exception instanceof CsrfException;
                            problems.write(request, response, 403, csrf ? "CSRF_FAILED" : "INSUFFICIENT_ROLE",
                                    csrf ? "Jeton CSRF absent ou invalide." : "Accès refusé.",
                                    Map.of("error", "forbidden"));
                        }))
                .logout(logout -> logout.logoutUrl("/api/v1/auth/logout")
                        .logoutSuccessHandler((request, response, authentication) -> response.setStatus(204)))
                .authorizeHttpRequests(authorize -> authorize
                        .requestMatchers(HttpMethod.POST, "/api/v1/auth/login").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/v1/auth/csrf", "/actuator/health").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/v1/task/export.*").hasRole("ADMIN")
                        .requestMatchers(HttpMethod.GET, "/api/v1/task/*/print.pdf").hasAnyRole("ADMIN", "USER")
                        .requestMatchers(HttpMethod.POST, "/api/v1/task/print-selected.pdf").hasAnyRole("ADMIN", "USER")
                        .requestMatchers(HttpMethod.GET, "/api/v1/task", "/api/v1/task/*").hasAnyRole("ADMIN", "USER")
                        .requestMatchers("/api/v1/task", "/api/v1/task/**").hasRole("ADMIN")
                        .requestMatchers(HttpMethod.GET, "/api/v1/tag", "/api/v1/tag/*",
                                "/api/v1/nomenclature", "/api/v1/nomenclature/*").hasAnyRole("ADMIN", "USER")
                        .requestMatchers("/api/v1/tag", "/api/v1/tag/**",
                                "/api/v1/nomenclature", "/api/v1/nomenclature/**").hasRole("ADMIN")
                        .requestMatchers("/api/v1/auth/users", "/api/v1/auth/users/**").hasRole("ADMIN")
                        .requestMatchers("/api/v1/auth/roles", "/api/v1/auth/roles/**").hasRole("ADMIN")
                        .requestMatchers("/api/v1/auth/me").authenticated()
                        .requestMatchers("/api/v1/settings/user/anonymous", "/api/v1/settings/user/users/**").hasRole("ADMIN")
                        .requestMatchers("/api/v1/settings/user/me").hasAnyRole("ADMIN", "USER")
                        .anyRequest().authenticated())
                .addFilterAfter(new SessionValidityFilter(account), SecurityContextHolderFilter.class)
                .addFilterAfter(new IdempotencyFilter(jdbc, access, problems), AuthorizationFilter.class)
                .build();
    }

    @Bean
    HttpSessionSecurityContextRepository securityContexts() {
        return new HttpSessionSecurityContextRepository();
    }

    @Bean
    HttpSessionCsrfTokenRepository csrfTokens() {
        return new HttpSessionCsrfTokenRepository();
    }

    @Bean
    AuthenticationManager authenticationManager(AuthenticationConfiguration authenticationConfiguration) throws Exception {
        return authenticationConfiguration.getAuthenticationManager();
    }

    @Bean
    PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }
}