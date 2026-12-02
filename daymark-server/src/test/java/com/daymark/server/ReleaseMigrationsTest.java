package com.daymark.server;

import org.flywaydb.core.api.CoreErrorCode;
import org.flywaydb.core.api.FlywayException;
import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ReleaseMigrationsTest {
    @Test
    void refusesToRunWithoutADatabaseUrl() {
        var failure = assertThrows(IllegalStateException.class, () -> ReleaseMigrations.run(Map.of()));
        assertEquals("SPRING_DATASOURCE_URL is not set.", failure.getMessage());
        assertEquals("IllegalStateException: SPRING_DATASOURCE_URL is not set.", ReleaseMigrations.describe(failure));
    }

    @Test
    void describesFailuresByTypeAndFlywayCodeWithoutMessages() {
        var failure = new FlywayException("jdbc:postgresql://host/db?password=secret",
                new SQLException("password=secret"), CoreErrorCode.VALIDATE_ERROR);

        assertEquals("FlywayException [VALIDATE_ERROR] <- SQLException", ReleaseMigrations.describe(failure));
    }
}
