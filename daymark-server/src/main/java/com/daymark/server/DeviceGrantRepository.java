package com.daymark.server;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.LongPredicate;

@Repository
class DeviceGrantRepository {
    static final Duration RETRY_WINDOW = Duration.ofSeconds(60);
    private static final int DIGEST_LENGTH = 32;

    private final JdbcClient jdbc;
    private final TransactionTemplate transaction;

    DeviceGrantRepository(JdbcClient jdbc, PlatformTransactionManager transactionManager) {
        this.jdbc = Objects.requireNonNull(jdbc);
        this.transaction = new TransactionTemplate(transactionManager);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        transaction.setTimeout(5);
    }

    UUID issue(UUID accountId, byte[] tokenDigest, Instant now) {
        Objects.requireNonNull(accountId);
        requireDigest(tokenDigest);
        Objects.requireNonNull(now);
        UUID grantId = UUID.randomUUID();
        UUID familyId = UUID.randomUUID();
        transaction.executeWithoutResult(status -> {
            configureTimeouts();
            lockAccount(accountId);
            insertGrant(grantId, accountId, familyId, tokenDigest, now);
        });
        return familyId;
    }

    RotationOutcome rotate(byte[] presentedDigest, byte[] successorDigest, Instant now,
                           LongPredicate accountAllowed, Function<UUID, String> accessTokenIssuer) {
        requireDigest(presentedDigest);
        requireDigest(successorDigest);
        Objects.requireNonNull(now);
        Objects.requireNonNull(accountAllowed);
        Objects.requireNonNull(accessTokenIssuer);

        return transaction.execute(status -> {
            configureTimeouts();
            var accountId = jdbc.sql("SELECT account_id FROM device_grants WHERE token_digest = ?")
                    .param(presentedDigest).query(UUID.class).optional();
            if (accountId.isEmpty()) {
                return new RotationOutcome.InvalidGrant();
            }
            // Serialize rotations and revocations per account before locking or updating grant rows.
            lockAccount(accountId.get());
            var found = jdbc.sql("""
                    SELECT g.id, g.account_id, g.family_id, g.replaced_by, g.replaced_at, g.revoked_at,
                           a.github_user_id, a.github_login
                    FROM device_grants g
                    JOIN accounts a ON a.account_id = g.account_id
                    WHERE g.token_digest = ?
                    FOR UPDATE OF g
                    """).param(presentedDigest).query(this::grantRow).optional();
            if (found.isEmpty()) {
                return new RotationOutcome.InvalidGrant();
            }
            GrantRow grant = found.get();
            if (grant.revokedAt() != null) {
                return new RotationOutcome.InvalidGrant();
            }
            if (grant.replacedAt() != null) {
                return handleReplacedGrant(grant, successorDigest, now, accountAllowed, accessTokenIssuer);
            }
            if (!allowed(grant.githubUserId(), accountAllowed)) {
                revokeAccountFamilies(grant.accountId(), now);
                return new RotationOutcome.AccountNotAllowed();
            }
            String accessToken = accessTokenIssuer.apply(grant.accountId());
            UUID successorId = UUID.randomUUID();
            insertGrant(successorId, grant.accountId(), grant.familyId(), successorDigest, now);
            OffsetDateTime timestamp = now.atOffset(ZoneOffset.UTC);
            int updated = jdbc.sql("""
                    UPDATE device_grants
                    SET replaced_by = ?, replaced_at = ?, last_used_at = ?
                    WHERE id = ?
                    """).param(successorId).param(timestamp).param(timestamp).param(grant.id()).update();
            requireOne(updated);
            return new RotationOutcome.Success(grant.accountId(), grant.githubLogin(), accessToken);
        });
    }

    void revokeFamilyByTokenDigest(byte[] tokenDigest, Instant now) {
        requireDigest(tokenDigest);
        Objects.requireNonNull(now);
        transaction.executeWithoutResult(status -> {
            configureTimeouts();
            var accountId = jdbc.sql("SELECT account_id FROM device_grants WHERE token_digest = ?")
                    .param(tokenDigest).query(UUID.class).optional();
            if (accountId.isEmpty()) {
                return;
            }
            lockAccount(accountId.get());
            var family = jdbc.sql("SELECT family_id FROM device_grants WHERE token_digest = ?")
                    .param(tokenDigest).query(UUID.class).optional();
            family.ifPresent(familyId -> revokeFamilyRows(familyId, now));
        });
    }

    void revokeFamily(UUID familyId, Instant now) {
        Objects.requireNonNull(familyId);
        Objects.requireNonNull(now);
        transaction.executeWithoutResult(status -> {
            configureTimeouts();
            var accountId = jdbc.sql("SELECT account_id FROM device_grants WHERE family_id = ? LIMIT 1")
                    .param(familyId).query(UUID.class).optional();
            if (accountId.isEmpty()) {
                return;
            }
            lockAccount(accountId.get());
            revokeFamilyRows(familyId, now);
        });
    }

    private RotationOutcome handleReplacedGrant(GrantRow grant, byte[] successorDigest, Instant now,
                                                LongPredicate accountAllowed,
                                                Function<UUID, String> accessTokenIssuer) {
        if (grant.replacedBy() == null || !withinRetryWindow(grant.replacedAt(), now)) {
            revokeFamilyRows(grant.familyId(), now);
            return new RotationOutcome.InvalidGrant();
        }
        var successor = jdbc.sql("""
                SELECT id, replaced_at, revoked_at
                FROM device_grants
                WHERE id = ?
                FOR UPDATE
                """).param(grant.replacedBy()).query(this::successorRow).optional();
        if (successor.isEmpty() || successor.get().replacedAt() != null || successor.get().revokedAt() != null) {
            revokeFamilyRows(grant.familyId(), now);
            return new RotationOutcome.InvalidGrant();
        }
        if (!allowed(grant.githubUserId(), accountAllowed)) {
            revokeAccountFamilies(grant.accountId(), now);
            return new RotationOutcome.AccountNotAllowed();
        }
        String accessToken = accessTokenIssuer.apply(grant.accountId());
        OffsetDateTime timestamp = now.atOffset(ZoneOffset.UTC);
        // Revoke the unused first successor and keep replaced_by pointing to it so a second retry is rejected.
        int revoked = jdbc.sql("""
                UPDATE device_grants
                SET revoked_at = ?
                WHERE id = ? AND revoked_at IS NULL
                """).param(timestamp).param(successor.get().id()).update();
        requireOne(revoked);
        insertGrant(UUID.randomUUID(), grant.accountId(), grant.familyId(), successorDigest, now);
        int touched = jdbc.sql("UPDATE device_grants SET last_used_at = ? WHERE id = ?")
                .param(timestamp).param(grant.id()).update();
        requireOne(touched);
        return new RotationOutcome.Success(grant.accountId(), grant.githubLogin(), accessToken);
    }

    private void insertGrant(UUID id, UUID accountId, UUID familyId, byte[] tokenDigest, Instant now) {
        OffsetDateTime timestamp = now.atOffset(ZoneOffset.UTC);
        int inserted = jdbc.sql("""
                INSERT INTO device_grants (id, account_id, family_id, token_digest, created_at, last_used_at)
                VALUES (?, ?, ?, ?, ?, ?)
                """).param(id).param(accountId).param(familyId).param(tokenDigest).param(timestamp).param(timestamp)
                .update();
        requireOne(inserted);
    }

    private void revokeFamilyRows(UUID familyId, Instant now) {
        jdbc.sql("""
                UPDATE device_grants
                SET revoked_at = COALESCE(revoked_at, ?)
                WHERE family_id = ? AND revoked_at IS NULL
                """).param(now.atOffset(ZoneOffset.UTC)).param(familyId).update();
    }

    private void revokeAccountFamilies(UUID accountId, Instant now) {
        jdbc.sql("""
                UPDATE device_grants
                SET revoked_at = COALESCE(revoked_at, ?)
                WHERE account_id = ? AND revoked_at IS NULL
                """).param(now.atOffset(ZoneOffset.UTC)).param(accountId).update();
    }

    private void lockAccount(UUID accountId) {
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))")
                .param("device_grants:" + accountId)
                .query((rs, rowNum) -> Boolean.TRUE)
                .single();
    }

    private void configureTimeouts() {
        jdbc.sql("SET LOCAL lock_timeout = '2s'").update();
        jdbc.sql("SET LOCAL statement_timeout = '3s'").update();
    }

    private GrantRow grantRow(ResultSet rs, int rowNum) throws SQLException {
        return new GrantRow(
                rs.getObject("id", UUID.class),
                rs.getObject("account_id", UUID.class),
                rs.getObject("family_id", UUID.class),
                rs.getObject("replaced_by", UUID.class),
                instant(rs, "replaced_at"),
                instant(rs, "revoked_at"),
                rs.getObject("github_user_id", Long.class),
                rs.getString("github_login"));
    }

    private SuccessorRow successorRow(ResultSet rs, int rowNum) throws SQLException {
        return new SuccessorRow(
                rs.getObject("id", UUID.class),
                instant(rs, "replaced_at"),
                instant(rs, "revoked_at"));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    private static boolean withinRetryWindow(Instant replacedAt, Instant now) {
        return !now.isBefore(replacedAt) && now.isBefore(replacedAt.plus(RETRY_WINDOW));
    }

    private static boolean allowed(Long githubUserId, LongPredicate accountAllowed) {
        return githubUserId != null && accountAllowed.test(githubUserId);
    }

    private static void requireDigest(byte[] digest) {
        if (digest == null || digest.length != DIGEST_LENGTH) {
            throw new IllegalArgumentException("Grant token digest must be 32 bytes.");
        }
    }

    private static void requireOne(int count) {
        if (count != 1) {
            throw new IllegalStateException("Expected exactly one affected row, got " + count);
        }
    }

    sealed interface RotationOutcome permits RotationOutcome.Success, RotationOutcome.InvalidGrant,
            RotationOutcome.AccountNotAllowed {
        record Success(UUID accountId, String githubLogin, String accessToken) implements RotationOutcome { }
        record InvalidGrant() implements RotationOutcome { }
        record AccountNotAllowed() implements RotationOutcome { }
    }

    private record GrantRow(UUID id, UUID accountId, UUID familyId, UUID replacedBy, Instant replacedAt,
                            Instant revokedAt, Long githubUserId, String githubLogin) { }

    private record SuccessorRow(UUID id, Instant replacedAt, Instant revokedAt) { }
}
