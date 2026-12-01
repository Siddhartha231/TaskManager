package com.daymark.server;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.springframework.jdbc.core.simple.JdbcClient;

final class AuthSchemaGuard {
    private static final MigrationVersion REQUIRED_SCHEMA = MigrationVersion.fromVersion("3");

    private AuthSchemaGuard() {
    }

    static void verify(Flyway flyway, JdbcClient jdbc) {
        var migrations = flyway.info();
        var current = migrations.current();
        if (current == null || current.getVersion() == null || current.getVersion().compareTo(REQUIRED_SCHEMA) < 0) {
            throw new IllegalStateException("Daymark authentication requires Flyway schema version "
                    + REQUIRED_SCHEMA + " or later.");
        }
        if (migrations.pending().length > 0) {
            throw new IllegalStateException("Daymark authentication requires all pending Flyway migrations to be applied.");
        }
        boolean accountsExist = jdbc.sql("SELECT to_regclass('public.accounts') IS NOT NULL")
                .query(Boolean.class).single();
        if (!accountsExist) {
            throw new IllegalStateException("Daymark authentication requires the public.accounts table.");
        }
        boolean deviceGrantsExist = jdbc.sql("SELECT to_regclass('public.device_grants') IS NOT NULL")
                .query(Boolean.class).single();
        if (!deviceGrantsExist) {
            throw new IllegalStateException("Daymark authentication requires the public.device_grants table.");
        }
    }
}
