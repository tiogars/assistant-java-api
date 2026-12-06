package fr.tiogars.domaintemplate.config;

import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;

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
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.csrf.HttpSessionCsrfTokenRepository;
import org.springframework.security.web.FilterChainProxy;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import fr.tiogars.domaintemplate.domains.auth.services.ConfiguredAccountService;
import fr.tiogars.domaintemplate.domains.auth.services.SessionValidityFilter;
import fr.tiogars.domaintemplate.domains.task.controllers.TaskPrintController;
import fr.tiogars.domaintemplate.domains.task.services.TaskPrintService;
import fr.tiogars.domaintemplate.domains.task.services.TasksPrintAllService;
import fr.tiogars.domaintemplate.domains.task.services.TasksPrintSelectedService;

@WebMvcTest({TaskPrintController.class,
        fr.tiogars.domaintemplate.domains.tag.controllers.TagController.class,
        fr.tiogars.domaintemplate.domains.nomenclature.controllers.NomenclatureController.class})
@Import({SecurityConfiguration.class, ConfiguredAccountService.class,
        TaskPrintSecurityTest.SecurityTestConfiguration.class})
class TaskPrintSecurityTest {

    @TestConfiguration
    @EnableWebSecurity
    static class SecurityTestConfiguration {
        @Bean
        AdminAccountProperties adminAccountProperties() {
            return new AdminAccountProperties("printer", "test-print-password");
        }
    }

    @Autowired
    private WebApplicationContext context;

    @Autowired
    private FilterChainProxy springSecurityFilterChain;

    private MockMvc mvc;

    @Autowired
    private ConfiguredAccountService account;
    @Autowired
    private HttpSessionCsrfTokenRepository tokens;
    private MockHttpSession session;
    private String csrf;

    @MockitoBean
    private TaskPrintService printService;

    @MockitoBean
    private TasksPrintAllService printAllService;

    @MockitoBean
    private TasksPrintSelectedService printSelectedService;

    @MockitoBean
    private fr.tiogars.domaintemplate.domains.taxonomy.TaxonomyService taxonomyService;

    @ParameterizedTest
    @ValueSource(strings = {"/api/v1/tag", "/api/v1/nomenclature"})
    void taxonomyReadsAllowUsersButWritesRequireAdmin(String path) throws Exception {
        authenticate("USER");
        mvc.perform(get(path).session(session)).andExpect(status().isOk());
        mvc.perform(post(path).session(session).header("X-CSRF-TOKEN", csrf)
                .contentType(MediaType.APPLICATION_JSON).content("{\"code\":\"CODE\",\"label\":\"Label\"}"))
                .andExpect(status().isForbidden());
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete(path + "/1")
                .session(session).header("X-CSRF-TOKEN", csrf)).andExpect(status().isForbidden());
    }

    @ParameterizedTest
    @ValueSource(strings = {"/api/v1/tag", "/api/v1/nomenclature"})
    void taxonomyWritesAllowAdminAndAnonymousReadsAreDenied(String path) throws Exception {
        mvc.perform(get(path)).andExpect(status().isUnauthorized());
        authenticate("ADMIN");
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete(path + "/1")
                .session(session).header("X-CSRF-TOKEN", csrf)).andExpect(status().isNoContent());
    }

    @ParameterizedTest
    @ValueSource(strings = {"/api/v1/tag", "/api/v1/nomenclature"})
    void taxonomyRejectsAuthenticatedUnrelatedRolesForEveryCrudOperation(String path) throws Exception {
        authenticate("ANONYMOUS");
        for (String readPath : List.of(path, path + "/1")) {
            mvc.perform(get(readPath).session(session))
                    .andExpect(status().isForbidden());
        }
        mvc.perform(post(path).session(session).header("X-CSRF-TOKEN", csrf)
                .contentType(MediaType.APPLICATION_JSON).content("{\"code\":\"CODE\",\"label\":\"Label\"}"))
                .andExpect(status().isForbidden());
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put(path + "/1")
                .session(session).header("X-CSRF-TOKEN", csrf)
                .contentType(MediaType.APPLICATION_JSON).content("{\"label\":\"Label\"}"))
                .andExpect(status().isForbidden());
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete(path + "/1")
                .session(session).header("X-CSRF-TOKEN", csrf)).andExpect(status().isForbidden());
        verifyNoInteractions(taxonomyService);
    }

    @BeforeEach
    void configureSecurityFilters() {
        mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(springSecurityFilterChain).build();
    }

    @ParameterizedTest
    @ValueSource(strings = {"USER", "ADMIN"})
    void printEndpoints_should_allowTheSameRolesAsReading(String role) throws Exception {
        authenticate(role);
        byte[] pdf = "%PDF-1.7".getBytes(StandardCharsets.UTF_8);
        when(printService.print(42L)).thenReturn(Optional.of(pdf));
        when(printAllService.printAll()).thenReturn(pdf);
        when(printSelectedService.printSelected(List.of(42L))).thenReturn(Optional.of(pdf));

        mvc.perform(get("/api/v1/task/42/print.pdf")
                .session(session)).andExpect(status().isOk());
        mvc.perform(get("/api/v1/task/print.pdf")
                .session(session)).andExpect(status().isOk());
        mvc.perform(post("/api/v1/task/print-selected.pdf")
                .session(session).header("X-CSRF-TOKEN", csrf)
                .contentType(MediaType.APPLICATION_JSON).content("{\"ids\":[42]}")).andExpect(status().isOk());
    }

    @Test
    void printEndpoints_should_denyUnauthenticatedRequests() throws Exception {
        mvc.perform(get("/api/v1/task/42/print.pdf")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/v1/task/print.pdf")).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/v1/task/print-selected.pdf")
                .contentType(MediaType.APPLICATION_JSON).content("{\"ids\":[42]}")).andExpect(status().isForbidden());

        verifyNoInteractions(printService, printAllService, printSelectedService);
    }

    @Test
    void printEndpoints_should_denyAuthenticatedUsersWithoutReadingRoles() throws Exception {
        authenticate("ANONYMOUS");
        mvc.perform(get("/api/v1/task/42/print.pdf")
                .session(session)).andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/task/print.pdf")
                .session(session)).andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/task/print-selected.pdf")
                .session(session).header("X-CSRF-TOKEN", csrf)
                .contentType(MediaType.APPLICATION_JSON).content("{\"ids\":[42]}")).andExpect(status().isForbidden());

        verifyNoInteractions(printService, printAllService, printSelectedService);
    }

    private void authenticate(String role) {
        UserDetails user = User.withUsername("printer").password("unused").roles(role).build();
        session = new MockHttpSession();
        var security = SecurityContextHolder.createEmptyContext();
        security.setAuthentication(org.springframework.security.authentication.UsernamePasswordAuthenticationToken
                .authenticated(user, null, user.getAuthorities()));
        session.setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY, security);
        session.setAttribute(SessionValidityFilter.LOGIN_TIME, System.currentTimeMillis());
        session.setAttribute(SessionValidityFilter.CREDENTIAL_SNAPSHOT, account.passwordHash());
        var request = new MockHttpServletRequest();
        request.setSession(session);
        var token = tokens.generateToken(request);
        tokens.saveToken(token, request, new MockHttpServletResponse());
        csrf = token.getToken();
    }
}
