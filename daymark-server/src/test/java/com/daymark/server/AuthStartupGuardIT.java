package com.daymark.server;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerInitializedEvent;
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.ApplicationListener;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.security.KeyPair;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Testcontainers
class AuthStartupGuardIT {
    @Container
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(DockerImageName.parse(
            "postgres@sha256:e742a2668255221388004f3a42b6150a2103f5054ab3a4a93ae9e4f01e551c35"));
    private static final KeyPair KEYS = DaymarkTokensTest.rsaKeys();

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
        assertStartupFailure("Daymark authentication requires Flyway schema version 2 or later",
                "--spring.flyway.target=1");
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
        }
    }

    @Test
    void authRejectsMissingAccountsTableEvenWithCurrentMigrationHistory() throws SQLException {
        Flyway.configure().dataSource(jdbcUrl, POSTGRES.getUsername(), POSTGRES.getPassword()).load().migrate();
        execute(jdbcUrl, "ALTER TABLE public.accounts RENAME TO moved_accounts");

        assertStartupFailure("Daymark authentication requires the public.accounts table");
    }

    @Test
    void disabledAuthStartsOnVersionOne() {
        try (var app = start(false, "--spring.flyway.target=1")) {
            assertListening(app);
            assertEquals("1", app.getBean(Flyway.class).info().current().getVersion().getVersion());
        }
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
                "--daymark.auth.active-key-id=local",
                "--daymark.auth.private-key=" + DaymarkTokensTest.encoded(KEYS.getPrivate()),
                "--daymark.auth.public-keys.local=" + DaymarkTokensTest.encoded(KEYS.getPublic())));
        settings.addAll(List.of(overrides));
        if (settings.stream().noneMatch(setting -> setting.startsWith("--daymark.auth.issuer="))) {
            settings.add("--daymark.auth.issuer=http://127.0.0.1:8080");
        }
        ApplicationListener<WebServerInitializedEvent> listener = event -> webServerStarted.set(true);
        return (ServletWebServerApplicationContext) new SpringApplicationBuilder(DaymarkServer.class)
                .listeners(listener).run(settings.toArray(String[]::new));
    }

    private static void execute(String url, String sql) throws SQLException {
        try (var connection = DriverManager.getConnection(url, POSTGRES.getUsername(), POSTGRES.getPassword());
             var statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }
}
