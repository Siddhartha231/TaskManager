package com.daymark.server;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Testcontainers
class ReleaseMigrationsIT {
    @Container
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(DockerImageName.parse(
            "postgres@sha256:e742a2668255221388004f3a42b6150a2103f5054ab3a4a93ae9e4f01e551c35"));

    private String database;
    private String jdbcUrl;

    @BeforeEach
    void createDisposableDatabase() throws SQLException {
        database = "release_" + UUID.randomUUID().toString().replace("-", "");
        execute(POSTGRES.getJdbcUrl(), "CREATE DATABASE " + database);
        jdbcUrl = "jdbc:postgresql://" + POSTGRES.getHost() + ":" + POSTGRES.getFirstMappedPort() + "/" + database;
    }

    @AfterEach
    void dropDisposableDatabase() throws SQLException {
        execute(POSTGRES.getJdbcUrl(), "DROP DATABASE IF EXISTS " + database + " WITH (FORCE)");
    }

    @Test
    void migratesAnEmptyDatabaseAndIsIdempotent() {
        int applied = ReleaseMigrations.run(environment());

        assertEquals(flyway().info().all().length, applied);
        assertEquals(0, flyway().info().pending().length);
        assertEquals(0, ReleaseMigrations.run(environment()));
    }

    @Test
    void finishesAPartiallyMigratedDatabase() {
        flyway("1").migrate();

        assertTrue(ReleaseMigrations.run(environment()) > 0);
        assertEquals(0, flyway().info().pending().length);
    }

    @Test
    void failsTheReleaseWhenTheGuardedSchemaIsMissing() throws SQLException {
        ReleaseMigrations.run(environment());
        execute(jdbcUrl, "ALTER TABLE public.device_grants RENAME TO moved_device_grants");

        var failure = assertThrows(IllegalStateException.class, () -> ReleaseMigrations.run(environment()));
        assertEquals("Daymark authentication requires the public.device_grants table.", failure.getMessage());
    }

    @Test
    void failureDescriptionsLeaveOutTheDatabaseUrl() {
        var secretUrl = "jdbc:postgresql://127.0.0.1:1/" + database + "?user=release&password=do-not-print";

        var failure = assertThrows(RuntimeException.class,
                () -> ReleaseMigrations.run(Map.of(ReleaseMigrations.URL, secretUrl)));
        String description = ReleaseMigrations.describe(failure);
        assertTrue(!description.contains("do-not-print") && !description.contains("127.0.0.1"), description);
    }

    private Map<String, String> environment() {
        return Map.of(ReleaseMigrations.URL, jdbcUrl,
                ReleaseMigrations.USERNAME, POSTGRES.getUsername(),
                ReleaseMigrations.PASSWORD, POSTGRES.getPassword());
    }

    private Flyway flyway() {
        return flyway(null);
    }

    private Flyway flyway(String target) {
        var configuration = Flyway.configure().dataSource(jdbcUrl, POSTGRES.getUsername(), POSTGRES.getPassword());
        if (target != null) {
            configuration.target(target);
        }
        return configuration.load();
    }

    private static void execute(String url, String sql) throws SQLException {
        try (var connection = DriverManager.getConnection(url, POSTGRES.getUsername(), POSTGRES.getPassword());
             var statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }
}
