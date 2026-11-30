package com.daymark.server;

import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class AccountRepository {
    private final JdbcClient jdbc;

    AccountRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    UUID findOrCreate(long githubUserId) {
        if (githubUserId <= 0) {
            throw new IllegalArgumentException("GitHub user ID must be positive");
        }
        UUID candidate = UUID.randomUUID();
        var inserted = jdbc.sql("INSERT INTO accounts (account_id, github_user_id) VALUES (?, ?) "
                        + "ON CONFLICT (github_user_id) DO NOTHING RETURNING account_id")
                .param(candidate).param(githubUserId).query(UUID.class).optional();
        return inserted.orElseGet(() -> jdbc.sql("SELECT account_id FROM accounts WHERE github_user_id = ?")
                .param(githubUserId).query(UUID.class).single());
    }
}
