package com.daymark.server;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.web.server.context.WebServerInitializedEvent;
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.ApplicationListener;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.KeyPair;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@Testcontainers
class AuthStartupGuardIT {
    @Container
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(DockerImageName.parse(
            "postgres@sha256:e742a2668255221388004f3a42b6150a2103f5054ab3a4a93ae9e4f01e551c35"));
    private static final KeyPair KEYS = DaymarkTokensTest.rsaKeys();
    private static final String SESSIONS = DeviceLoginController.SESSIONS;

    private final AtomicBoolean webServerStarted = new AtomicBoolean();
    private String database;
    private String jdbcUrl;

    @BeforeEach
    void createDisposableDatabase() throws SQLException {
        database = "auth_" + UUID.randomUUID().toString().replace("-", "");
        execute(POSTGRES.getJdbcUrl(), "CREATE DATABASE " + database);
        jdbcUrl = "jdbc:postgresql://" + POSTGRES.getHost() + ":" + POSTGRES.getFirstMappedPort() + "/" + database;
    }

    @AfterEach
    void dropDisposableDatabase() throws SQLException {
        execute(POSTGRES.getJdbcUrl(), "DROP DATABASE IF EXISTS " + database + " WITH (FORCE)");
    }

    @Test
    void authRejectsVersionOneBeforeListening() {
        assertStartupFailure("Daymark authentication requires Flyway schema version 3 or later",
                "--spring.flyway.target=1");
    }

    @Test
    void authRejectsVersionTwoBeforeListening() {
        assertStartupFailure("Daymark authentication requires Flyway schema version 3 or later",
                "--spring.flyway.target=2");
    }

    @Test
    void authRejectsDisabledFlywayBeforeListening() {
        assertStartupFailure("Daymark authentication requires validated Flyway migrations",
                "--spring.flyway.enabled=false");
    }

    @Test
    void authStartsAfterMigratingVersionOneToLatest() {
        Flyway.configure().dataSource(jdbcUrl, POSTGRES.getUsername(), POSTGRES.getPassword())
                .target("1").load().migrate();

        try (var app = start(true)) {
            assertListening(app);
            assertEquals(0, app.getBean(Flyway.class).info().pending().length);
            assertTrue(app.getBean(JdbcClient.class).sql("SELECT to_regclass('public.accounts') IS NOT NULL")
                    .query(Boolean.class).single());
            assertTrue(app.getBean(JdbcClient.class).sql("SELECT to_regclass('public.device_grants') IS NOT NULL")
                    .query(Boolean.class).single());
        }
    }

    @Test
    void authRejectsMissingAccountsTableEvenWithCurrentMigrationHistory() throws SQLException {
        Flyway.configure().dataSource(jdbcUrl, POSTGRES.getUsername(), POSTGRES.getPassword()).load().migrate();
        execute(jdbcUrl, "ALTER TABLE public.accounts RENAME TO moved_accounts");

        assertStartupFailure("Daymark authentication requires the public.accounts table");
    }

    @Test
    void authRejectsMissingDeviceGrantsTableEvenWithCurrentMigrationHistory() throws SQLException {
        Flyway.configure().dataSource(jdbcUrl, POSTGRES.getUsername(), POSTGRES.getPassword()).load().migrate();
        execute(jdbcUrl, "ALTER TABLE public.device_grants RENAME TO moved_device_grants");

        assertStartupFailure("Daymark authentication requires the public.device_grants table");
    }

    @Test
    void disabledAuthStartsOnVersionOne() {
        try (var app = start(false, "--spring.flyway.target=1")) {
            assertListening(app);
            assertEquals("1", app.getBean(Flyway.class).info().current().getVersion().getVersion());
        }
    }

    @Test
    void trustedHopRequiresDeployedMode() {
        assertStartupFailure("daymark.ingress.trusted-hops=1 requires daymark.auth.environment=deployed",
                "--daymark.ingress.trusted-hops=1");
    }

    @Test
    void rejectsUnsupportedTrustedHopCount() {
        assertStartupFailure("daymark.ingress.trusted-hops must be 0 or 1", "--daymark.ingress.trusted-hops=2");
    }

    @Test
    void deployedNonLoopbackRequiresTrustedHop() {
        assertStartupFailure("Daymark requires a loopback listener unless daymark.ingress.trusted-hops=1",
                "--daymark.auth.environment=deployed", "--server.address=0.0.0.0");
    }

    @Test
    void trustedHopStillRequiresForwardedHeaderRewritingToBeDisabled() {
        assertStartupFailure("Daymark requires server.forward-headers-strategy=none",
                "--daymark.auth.environment=deployed", "--daymark.ingress.trusted-hops=1",
                "--server.address=0.0.0.0", "--server.forward-headers-strategy=native");
    }

    @Test
    void deployedListenerUsesTheRouterAddressForSignInLimits() throws Exception {
        try (var app = start(true, "--daymark.auth.environment=deployed", "--daymark.ingress.trusted-hops=1",
                "--server.address=0.0.0.0"); var http = HttpClient.newHttpClient()) {
            assertListening(app);
            int port = app.getWebServer().getPort();
            JsonMapper json = app.getBean(JsonMapper.class);

            var first = send(http, port, "POST", SESSIONS, "203.0.113.9, 192.0.2.1");
            assertEquals(201, first.statusCode());
            String session = SESSIONS + "/" + json.readTree(first.body()).path("session_id").stringValue();
            for (int start = 0; start < 2; start++) {
                assertEquals(201, send(http, port, "POST", SESSIONS, "192.0.2.1").statusCode());
            }
            assertEquals(429, send(http, port, "POST", SESSIONS, "203.0.113.10, 192.0.2.1").statusCode());
            for (int start = 0; start < 3; start++) {
                assertEquals(201, send(http, port, "POST", SESSIONS, "203.0.113.9, 192.0.2.2").statusCode());
            }
            assertEquals(429, send(http, port, "POST", SESSIONS, "192.0.2.2").statusCode());

            assertInvalidClientAddress(json, send(http, port, "POST", SESSIONS, null));
            assertInvalidClientAddress(json, send(http, port, "POST", SESSIONS, "203.0.113.9, not-an-ip"));
            assertInvalidClientAddress(json, send(http, port, "POST", session + "/poll", null));
            assertInvalidClientAddress(json, send(http, port, "DELETE", session, null));
        }
    }

    private static HttpResponse<String> send(HttpClient http, int port, String method, String path, String address)
            throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(10)).method(method, HttpRequest.BodyPublishers.noBody());
        if (address != null) {
            request.header("X-Forwarded-For", address);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static void assertInvalidClientAddress(JsonMapper json, HttpResponse<String> response) {
        assertEquals(400, response.statusCode());
        assertEquals("no-store", response.headers().firstValue("Cache-Control").orElseThrow());
        assertEquals("invalid_client_address", json.readTree(response.body()).path("code").stringValue());
    }

    private void assertStartupFailure(String expectedMessage, String... overrides) {
        var failure = assertThrows(RuntimeException.class, () -> start(true, overrides).close());
        Throwable cause = failure;
        while (cause.getCause() != null) {
            cause = cause.getCause();
        }
        assertInstanceOf(IllegalStateException.class, cause);
        String message = cause.getMessage();
        assertTrue(message.contains(expectedMessage), message);
        assertFalse(webServerStarted.get(), "The web server must not start when startup validation fails");
    }

    private void assertListening(ServletWebServerApplicationContext app) {
        assertTrue(webServerStarted.get());
        assertTrue(app.getWebServer().getPort() > 0);
    }

    private ServletWebServerApplicationContext start(boolean authEnabled, String... overrides) {
        var settings = new ArrayList<>(List.of(
                "--server.port=0",
                "--spring.datasource.url=" + jdbcUrl,
                "--spring.datasource.username=" + POSTGRES.getUsername(),
                "--spring.datasource.password=" + POSTGRES.getPassword(),
                "--spring.flyway.url=" + jdbcUrl,
                "--spring.flyway.user=" + POSTGRES.getUsername(),
                "--spring.flyway.password=" + POSTGRES.getPassword(),
                "--daymark.cursors.active-key-id=test",
                "--daymark.cursors.keys.test=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",
                "--daymark.auth.enabled=" + authEnabled,
                "--daymark.auth.github-client-id=syntheticClientId",
                "--daymark.auth.issuer=https://auth.daymark.example",
                "--daymark.auth.allowed-github-ids=101,202",
                "--daymark.auth.active-key-id=local",
                "--daymark.auth.private-key=" + DaymarkTokensTest.encoded(KEYS.getPrivate()),
                "--daymark.auth.public-keys.local=" + DaymarkTokensTest.encoded(KEYS.getPublic())));
        settings.addAll(List.of(overrides));
        ApplicationListener<WebServerInitializedEvent> listener = event -> webServerStarted.set(true);
        return (ServletWebServerApplicationContext) new SpringApplicationBuilder(DaymarkServer.class, RoutedAuthFixtures.class)
                .listeners(listener).run(settings.toArray(String[]::new));
    }

    private static void execute(String url, String sql) throws SQLException {
        try (var connection = DriverManager.getConnection(url, POSTGRES.getUsername(), POSTGRES.getPassword());
             var statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    @ConditionalOnProperty(name = "daymark.ingress.trusted-hops", havingValue = "1")
    static class RoutedAuthFixtures {
        @Bean
        @Primary
        GitHubDeviceClient stubGitHub() {
            var github = mock(GitHubDeviceClient.class);
            when(github.start()).thenReturn(new GitHubDeviceClient.DeviceCode(
                    "1234567890123456789012345678901234567890", "ABCD-1234", 900, 5));
            return github;
        }

        @Bean
        @Primary
        Clock fixedClock() {
            return Clock.fixed(Instant.parse("2026-11-30T15:00:00Z"), ZoneOffset.UTC);
        }
    }
}
