package com.daymark.server;

import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@Repository
class AccountRepository {
    private final JdbcClient jdbc;
    private final TransactionTemplate transaction;

    AccountRepository(JdbcClient jdbc, PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(transactionManager);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        transaction.setTimeout(5);
    }

    UUID findOrCreate(long githubUserId) {
        return findOrCreate(githubUserId, null);
    }

    UUID findOrCreate(long githubUserId, String githubLogin) {
        if (githubUserId <= 0) {
            throw new IllegalArgumentException("GitHub user ID must be positive");
        }
        return transaction.execute(status -> {
            jdbc.sql("SET LOCAL lock_timeout = '2s'").update();
            jdbc.sql("SET LOCAL statement_timeout = '3s'").update();
            UUID candidate = UUID.randomUUID();
            if (githubLogin == null) {
                var inserted = jdbc.sql("INSERT INTO accounts (account_id, github_user_id) VALUES (?, ?) "
                                + "ON CONFLICT (github_user_id) DO NOTHING RETURNING account_id")
                        .param(candidate).param(githubUserId).query(UUID.class).optional();
                // READ COMMITTED gives this SELECT a fresh snapshot after a concurrent INSERT wins the conflict.
                return inserted.orElseGet(() -> jdbc.sql("SELECT account_id FROM accounts WHERE github_user_id = ?")
                        .param(githubUserId).query(UUID.class).single());
            }
            var upserted = jdbc.sql("INSERT INTO accounts (account_id, github_user_id, github_login) VALUES (?, ?, ?) "
                            + "ON CONFLICT (github_user_id) DO UPDATE SET github_login = EXCLUDED.github_login "
                            + "WHERE accounts.github_login IS DISTINCT FROM EXCLUDED.github_login RETURNING account_id")
                    .param(candidate).param(githubUserId).param(githubLogin).query(UUID.class).optional();
            return upserted.orElseGet(() -> jdbc.sql("SELECT account_id FROM accounts WHERE github_user_id = ?")
                    .param(githubUserId).query(UUID.class).single());
        });
    }
}
