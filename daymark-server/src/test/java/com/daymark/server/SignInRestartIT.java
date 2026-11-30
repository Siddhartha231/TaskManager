package com.daymark.server;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.json.JsonMapper;

import java.util.Arrays;
import java.util.UUID;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class SignInRestartIT {
    private static final GitHubDeviceClient.Identity GITHUB_ACCOUNT = new GitHubDeviceClient.Identity(301, "alice");
    private static final GitHubDeviceClient.Identity OTHER_ACCOUNT = new GitHubDeviceClient.Identity(302, "bob");
    private static final String DEVICE_CODE = "1234567890123456789012345678901234567890";
    private static final GitHubDeviceClient.Approved APPROVED = new GitHubDeviceClient.Approved("synthetic_github_token");

    @Test
    @Timeout(60)
    void signingInAgainAfterRestartKeepsTheAccountAndItsTasks() throws Exception {
        String approvedIds = GITHUB_ACCOUNT.id() + "," + OTHER_ACCOUNT.id();
        String[] settings = Stream.concat(Arrays.stream(PostgresHttpTestSupport.applicationSettings()),
                DeviceAuthenticationIT.authSettings(approvedIds).entrySet().stream()
                        .map(entry -> "--" + entry.getKey() + "=" + entry.getValue()))
                .toArray(String[]::new);
        UUID task = UUID.randomUUID();
        UUID originalAccount;
        try (var appA = startApplication(settings)) {
            MockMvc mvc = mockMvc(appA);
            SignIn signedIn = signIn(appA, mvc, GITHUB_ACCOUNT);
            originalAccount = signedIn.accountId();
            mvc.perform(post(TaskController.TASKS_PATH)
                            .header(HttpHeaders.AUTHORIZATION, signedIn.authorization())
                            .header("Idempotency-Key", UUID.randomUUID())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(PostgresHttpTestSupport.createBody(task, "Survives restart")))
                    .andExpect(status().isCreated());
        }

        try (var appB = startApplication(settings)) {
            MockMvc mvc = mockMvc(appB);
            SignIn signedInAgain = signIn(appB, mvc, GITHUB_ACCOUNT);
            assertEquals(originalAccount, signedInAgain.accountId());
            mvc.perform(get(TaskController.TASKS_PATH).header(HttpHeaders.AUTHORIZATION, signedInAgain.authorization()))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.items[0].id").value(task.toString()));

            SignIn other = signIn(appB, mvc, OTHER_ACCOUNT);
            assertNotEquals(originalAccount, other.accountId());
            mvc.perform(get(TaskController.TASKS_PATH).header(HttpHeaders.AUTHORIZATION, other.authorization()))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.items").isEmpty());
        }
    }

    private static ConfigurableApplicationContext startApplication(String[] settings) {
        return new SpringApplicationBuilder(DaymarkServer.class, DeviceAuthenticationIT.TestClock.class, StubGitHub.class)
                .run(settings);
    }

    private static MockMvc mockMvc(ConfigurableApplicationContext app) {
        return MockMvcBuilders.webAppContextSetup((WebApplicationContext) app).apply(springSecurity()).build();
    }

    private static SignIn signIn(ConfigurableApplicationContext app, MockMvc mvc, GitHubDeviceClient.Identity identity)
            throws Exception {
        when(app.getBean(GitHubDeviceClient.class).identify(APPROVED)).thenReturn(identity);
        JsonMapper json = app.getBean(JsonMapper.class);
        var started = json.readTree(mvc.perform(post(DeviceLoginController.SESSIONS))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsByteArray());
        app.getBean(DeviceAuthenticationIT.MutableClock.class).advance(started.path("poll_after_seconds").intValue());
        var signedIn = json.readTree(mvc.perform(post(DeviceLoginController.POLL, started.path("session_id").stringValue())
                        .header(HttpHeaders.AUTHORIZATION, "DeviceSession " + started.path("session_secret").stringValue()))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray());
        return new SignIn(UUID.fromString(signedIn.path("account").path("id").stringValue()),
                "Bearer " + signedIn.path("access_token").stringValue());
    }

    private record SignIn(UUID accountId, String authorization) { }

    @TestConfiguration(proxyBeanMethods = false)
    static class StubGitHub {
        @Bean
        @Primary
        GitHubDeviceClient stubbedGitHubClient() {
            GitHubDeviceClient github = mock(GitHubDeviceClient.class);
            when(github.start()).thenReturn(new GitHubDeviceClient.DeviceCode(DEVICE_CODE, "ABCD-1234", 900, 5));
            when(github.poll(DEVICE_CODE)).thenReturn(APPROVED);
            return github;
        }
    }
}
