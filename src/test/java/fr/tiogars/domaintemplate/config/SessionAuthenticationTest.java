package fr.tiogars.domaintemplate.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.web.FilterChainProxy;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import fr.tiogars.domaintemplate.domains.auth.controllers.AuthLoginController;
import fr.tiogars.domaintemplate.domains.auth.controllers.AuthMeController;
import fr.tiogars.domaintemplate.domains.auth.services.ConfiguredAccountService;
import fr.tiogars.domaintemplate.domains.auth.services.LoginAttemptLimiter;
import fr.tiogars.domaintemplate.domains.auth.services.SessionValidityFilter;
import fr.tiogars.domaintemplate.domains.auth.services.TemplateUserDetailsService;
import tools.jackson.databind.ObjectMapper;

@WebMvcTest({AuthLoginController.class, AuthMeController.class})
@Import({SecurityConfiguration.class, ApiCorsConfiguration.class, ConfiguredAccountService.class, TemplateUserDetailsService.class,
        LoginAttemptLimiter.class, SessionAuthenticationTest.AccountConfiguration.class})
class SessionAuthenticationTest {

    @TestConfiguration
    @EnableWebSecurity
    static class AccountConfiguration {
        @Bean
        AdminAccountProperties adminAccountProperties() {
            return new AdminAccountProperties("configured-owner", "only-this-password");
        }
    }

    private static final AtomicInteger ADDRESSES = new AtomicInteger();
    private final ObjectMapper json = new ObjectMapper();

    @Autowired
    private WebApplicationContext context;
    @Autowired
    private FilterChainProxy filters;
    private MockMvc mvc;
    private MockHttpSession session;
    private String csrf;
    private String address;

    @BeforeEach
    void setUp() throws Exception {
        mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(filters).build();
        address = "192.0.2." + ADDRESSES.incrementAndGet();
        MvcResult bootstrap = mvc.perform(get("/api/v1/auth/csrf")).andExpect(status().isOk()).andReturn();
        session = (MockHttpSession) bootstrap.getRequest().getSession(false);
        csrf = json.readTree(bootstrap.getResponse().getContentAsString()).get("csrf_token").asText();
    }

    @Test
    void configuredLoginPersistsIdentityAndRotatesSessionAndCsrf() throws Exception {
        String originalSessionId = session.getId();
        String originalCsrf = csrf;
        login("configured-owner", "only-this-password", 200);
        assertThat(session.getId()).isNotEqualTo(originalSessionId);
        assertThat(csrf).isNotEqualTo(originalCsrf);
        assertThat(session.getMaxInactiveInterval()).isEqualTo(43200);
        mvc.perform(get("/api/v1/me").session(session)).andExpect(status().isOk())
                .andExpect(jsonPath("$.username").value("configured-owner"))
                .andExpect(jsonPath("$.csrf_token").value(csrf));
        mvc.perform(post("/api/v1/auth/logout").session(session).header("X-CSRF-TOKEN", originalCsrf))
                .andExpect(status().isForbidden());
    }

    @Test
    void invalidPasswordAndEveryOtherAccountAreDenied() throws Exception {
        login("configured-owner", "wrong-password", 401);
        login("second-persisted-account", "only-this-password", 401);
        login("admin", "admin", 401);
        mvc.perform(get("/api/v1/me").session(session)).andExpect(status().isUnauthorized());
    }

    @Test
    void loginAndLogoutRequireCsrfAndLogoutRevokesSession() throws Exception {
        mvc.perform(post("/api/v1/auth/login").session(session).contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"configured-owner\",\"password\":\"only-this-password\"}"))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.error").value("forbidden"));
        login("configured-owner", "only-this-password", 200);
        mvc.perform(post("/api/v1/auth/logout").session(session)).andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/auth/logout").session(session).header("X-CSRF-TOKEN", csrf))
                .andExpect(status().isNoContent());
        assertThat(session.isInvalid()).isTrue();
        mvc.perform(get("/api/v1/me")).andExpect(status().isUnauthorized());
    }

    @Test
    void staleCredentialsAndAbsoluteExpirationRevokeAuthenticatedSessions() throws Exception {
        login("configured-owner", "only-this-password", 200);
        session.setAttribute(SessionValidityFilter.CREDENTIAL_SNAPSHOT,
                new BCryptPasswordEncoder().encode("old-deployment-password"));
        mvc.perform(get("/api/v1/me").session(session)).andExpect(status().isUnauthorized());
        assertThat(session.isInvalid()).isTrue();

        setUp();
        login("configured-owner", "only-this-password", 200);
        session.setAttribute(SessionValidityFilter.LOGIN_TIME, System.currentTimeMillis() - Duration.ofDays(7).toMillis());
        mvc.perform(get("/api/v1/me").session(session)).andExpect(status().isUnauthorized());
        assertThat(session.isInvalid()).isTrue();
    }

    @Test
    void restartWithUnchangedCredentialsKeepsValidSession() throws Exception {
        login("configured-owner", "only-this-password", 200);
        session.setAttribute(SessionValidityFilter.CREDENTIAL_SNAPSHOT,
                new BCryptPasswordEncoder().encode("only-this-password"));
        mvc.perform(get("/api/v1/me").session(session)).andExpect(status().isOk());
    }

    @Test
    void legacyBearerTokensAndAnonymousSettingsAndSwaggerAreNotPublic() throws Exception {
        for (String path : new String[]{"/api/v1/me", "/api/v1/assistant/state",
                "/api/v1/settings/user/anonymous", "/v3/api-docs", "/swagger-ui/index.html"}) {
            mvc.perform(get(path).header("Authorization", "Bearer legacy-token"))
                    .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.error").value("unauthorized"));
        }
    }

    @Test
    void repeatedLoginAttemptsAreRateLimited() throws Exception {
        for (int i = 0; i < 10; i++) {
            login("configured-owner", "invalid", 401);
        }
        login("configured-owner", "only-this-password", 429);
    }

    @Test
    void securityErrorsCarryCorsHeadersForTrustedOrigin() throws Exception {
        mvc.perform(get("/api/v1/me").header("Origin", "http://localhost:5173"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string("Access-Control-Allow-Origin", "http://localhost:5173"))
                .andExpect(header().string("Access-Control-Allow-Credentials", "true"));
        mvc.perform(post("/api/v1/auth/login").header("Origin", "http://localhost:5173")
                .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isForbidden())
                .andExpect(header().string("Access-Control-Allow-Origin", "http://localhost:5173"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"/api/v1/me", "/api/v1/workspaces/20000000-0000-4000-8000-000000000001"})
    void patchPreflightAllowsTrustedOriginAndVersionedWrites(String path) throws Exception {
        mvc.perform(options(path).header("Origin", "http://localhost:5173")
                .header("Access-Control-Request-Method", "PATCH")
                .header("Access-Control-Request-Headers", "content-type,if-match,x-csrf-token"))
                .andExpect(status().isOk())
                .andExpect(header().string("Access-Control-Allow-Origin", "http://localhost:5173"))
                .andExpect(header().string("Access-Control-Allow-Credentials", "true"))
                .andExpect(header().string("Access-Control-Allow-Methods", containsString("PATCH")))
                .andExpect(header().string("Access-Control-Allow-Headers", containsString("if-match")))
                .andExpect(header().string("Access-Control-Allow-Headers", containsString("x-csrf-token")));
        mvc.perform(options(path).header("Origin", "https://untrusted.example")
                .header("Access-Control-Request-Method", "PATCH")
                .header("Access-Control-Request-Headers", "content-type,if-match,x-csrf-token"))
                .andExpect(status().isForbidden())
                .andExpect(header().doesNotExist("Access-Control-Allow-Origin"));
    }

    @Test
    void untrustedOriginCannotLoginEvenWithValidCsrfAndCredentials() throws Exception {
        mvc.perform(post("/api/v1/auth/login").session(session).header("X-CSRF-TOKEN", csrf)
                .header("Origin", "https://untrusted.example")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"configured-owner\",\"password\":\"only-this-password\"}"))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/me").session(session)).andExpect(status().isUnauthorized());
    }

    private void login(String username, String password, int expectedStatus) throws Exception {
        MvcResult result = mvc.perform(post("/api/v1/auth/login").session(session)
                .header("X-CSRF-TOKEN", csrf).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(java.util.Map.of("username", username, "password", password)))
                .with(request -> {
                    request.setRemoteAddr(address);
                    return request;
                })).andExpect(status().is(expectedStatus)).andReturn();
        if (expectedStatus == 200) {
            csrf = json.readTree(result.getResponse().getContentAsString()).get("csrf_token").asText();
        } else {
            assertThat(json.readTree(result.getResponse().getContentAsString()).get("error").asText())
                    .isEqualTo(expectedStatus == 429 ? "rate_limited" : "unauthorized");
        }
    }
}
