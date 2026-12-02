package com.daymark.server;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.springframework.boot.logging.LogLevel;
import org.springframework.boot.logging.LoggingSystem;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.util.Map;
import java.util.Properties;

/**
 * Heroku release-phase entry point. Applies Flyway migrations and checks the schema that the
 * server's startup guard requires, so a failed migration stops the release before any web
 * dyno restarts on the new code. Uses the same Flyway settings as the server's Spring Boot startup.
 */
public final class ReleaseMigrations {
    static final String URL = "SPRING_DATASOURCE_URL";
    static final String USERNAME = "SPRING_DATASOURCE_USERNAME";
    static final String PASSWORD = "SPRING_DATASOURCE_PASSWORD";

    private ReleaseMigrations() {
    }

    public static void main(String[] args) {
        LoggingSystem logging = LoggingSystem.get(ReleaseMigrations.class.getClassLoader());
        logging.beforeInitialize();
        logging.setLogLevel(LoggingSystem.ROOT_LOGGER_NAME, LogLevel.INFO);
        try {
            int applied = run(System.getenv());
            System.out.println("Daymark release migrations applied " + applied + " migration(s); schema verified.");
        } catch (RuntimeException failure) {
            // The JDBC URL can embed database credentials, so report only exception types and Flyway codes.
            System.err.println("Daymark release migrations failed: " + describe(failure));
            System.exit(1);
        }
        System.exit(0);
    }

    static int run(Map<String, String> environment) {
        String url = environment.get(URL);
        if (url == null || url.isBlank()) {
            throw new IllegalStateException(URL + " is not set.");
        }
        var dataSource = new DriverManagerDataSource(url, environment.get(USERNAME), environment.get(PASSWORD));
        var connection = new Properties();
        connection.setProperty("connectTimeout", "5");
        connection.setProperty("socketTimeout", "60");
        if (!url.contains("sslmode=") && environment.get("DYNO") != null) {
            connection.setProperty("sslmode", "require");
        }
        dataSource.setConnectionProperties(connection);
        Flyway flyway = Flyway.configure()
                .dataSource(dataSource)
                .locations("classpath:db/migration")
                .cleanDisabled(true)
                .validateOnMigrate(true)
                .failOnMissingLocations(true)
                .load();
        int applied = flyway.migrate().migrationsExecuted;
        AuthSchemaGuard.verify(flyway, JdbcClient.create(dataSource));
        return applied;
    }

    static String describe(Throwable failure) {
        var description = new StringBuilder();
        for (Throwable current = failure; current != null && description.length() < 400; current = current.getCause()) {
            if (!description.isEmpty()) {
                description.append(" <- ");
            }
            description.append(current.getClass().getSimpleName());
            if (current instanceof FlywayException flyway && flyway.getErrorCode() != null) {
                description.append(" [").append(flyway.getErrorCode()).append(']');
            }
            if (current instanceof IllegalStateException && current.getCause() == null) {
                // Daymark's own guard messages carry no configuration values.
                description.append(": ").append(current.getMessage());
            }
            if (current.getCause() == current) {
                break;
            }
        }
        return description.toString();
    }
}
