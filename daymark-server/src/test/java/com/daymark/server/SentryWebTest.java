package com.daymark.server;

import jakarta.servlet.ServletException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.AuthenticationServiceException;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isA;
import static org.mockito.Mockito.ignoreStubs;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration",
        "spring.flyway.enabled=false",
        "daymark.cursors.active-key-id=test",
        "daymark.cursors.keys.test=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
})
@AutoConfigureMockMvc
class SentryWebTest {
    private static final String TASKS = "/api/v1/tasks";
    private static final String ACCOUNT = "00000000-0000-0000-0000-000000000001";

    @Autowired
    private MockMvc mvc;

    @MockitoBean
    private PostgresTaskRepository repository;

    @MockitoBean
    private AccountRepository accounts;

    @MockitoBean
    private DeviceGrantRepository deviceGrants;

    @MockitoBean
    private TaskQueryService service;

    @MockitoBean
    private SentryErrorReporter reporter;

    @MockitoBean
    private JwtDecoder decoder;

    @Test
    void capturesHandledStorageFailuresExactlyOnceWithoutChangingApiResponses() throws Exception {
        when(reporter.enabled()).thenReturn(true);
        var integrity = new DataIntegrityViolationException("synthetic query details");
        var unavailable = new DataAccessResourceFailureException("synthetic connection details");
        when(service.list(any(), any(), any())).thenThrow(integrity, unavailable);

        mvc.perform(get(TASKS).with(jwt().jwt(token -> token.subject(ACCOUNT))))
                .andExpect(status().isInternalServerError()).andExpect(jsonPath("$.code").value("storage_error"));
        mvc.perform(get(TASKS).with(jwt().jwt(token -> token.subject(ACCOUNT))))
                .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("storage_unavailable"));

        verify(reporter).report(integrity, SentryErrorReporter.Source.HTTP);
        verify(reporter).report(unavailable, SentryErrorReporter.Source.HTTP);
    }

    @Test
    void capturesUnhandledMvcFailureWithoutRepeatingItAtTheServletBoundary() {
        when(reporter.enabled()).thenReturn(true);
        var failure = new IllegalStateException("synthetic unexpected exception");
        when(service.list(any(), any(), any())).thenThrow(failure);

        assertThatThrownBy(() -> mvc.perform(get(TASKS).with(jwt().jwt(token -> token.subject(ACCOUNT)))))
                .isInstanceOf(ServletException.class).hasCause(failure);

        verify(reporter).report(failure, SentryErrorReporter.Source.HTTP);
        verifyNoMoreInteractions(ignoreStubs(reporter));
    }

    @Test
    void skipsAuthenticationAndValidationFailuresAndHasNoVerificationEndpoint() throws Exception {
        when(reporter.enabled()).thenReturn(true);
        when(service.list(any(), any(), any())).thenThrow(new TaskQueryService.InvalidLimitException());

        mvc.perform(get(TASKS)).andExpect(status().isUnauthorized());
        mvc.perform(get(TASKS).with(jwt().jwt(token -> token.subject(ACCOUNT))).param("limit", "201"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("invalid_limit"));
        mvc.perform(post(TASKS).with(jwt().jwt(token -> token.subject(ACCOUNT)))
                        .header("Idempotency-Key", "00000000-0000-0000-0000-000000000002")
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isUnprocessableContent()).andExpect(jsonPath("$.code").value("validation_failed"));
        mvc.perform(post(TASKS).with(jwt().jwt(token -> token.subject(ACCOUNT)))
                        .header("Idempotency-Key", "00000000-0000-0000-0000-000000000002")
                        .contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("malformed_json"));
        mvc.perform(get("/api/v1/verify-sentry").with(jwt().jwt(token -> token.subject(ACCOUNT))))
                .andExpect(status().isForbidden());
        verifyNoMoreInteractions(ignoreStubs(reporter));
    }

    @Test
    void reportsTokenVerifierInfrastructureFailureButSkipsInvalidTokens() throws Exception {
        when(reporter.enabled()).thenReturn(true);
        when(decoder.decode("invalid")).thenThrow(new BadJwtException("synthetic invalid token"));
        when(decoder.decode("verifier-failed")).thenThrow(new JwtException("synthetic verifier infrastructure problem"));

        mvc.perform(get(TASKS).header(HttpHeaders.AUTHORIZATION, "Bearer invalid"))
                .andExpect(status().isUnauthorized()).andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE, "Bearer"))
                .andExpect(jsonPath("$.code").value("unauthorized"));
        assertThatThrownBy(() -> mvc.perform(get(TASKS).header(HttpHeaders.AUTHORIZATION, "Bearer verifier-failed")))
                .isInstanceOf(AuthenticationServiceException.class);
        verify(reporter).report(isA(AuthenticationServiceException.class), eq(SentryErrorReporter.Source.HTTP));
        verifyNoMoreInteractions(ignoreStubs(reporter));
    }
}
