package com.daymark.persistence;

import java.sql.SQLException;
import java.util.Optional;
import java.util.UUID;

import static com.daymark.persistence.SQLiteTaskRepository.storageFailure;

/** Stores the selected workspace without storing credentials. */
public final class DesktopSessionRepository {
    private final DatabaseManager db;

    public DesktopSessionRepository(DatabaseManager db) {
        this.db = db;
    }

    public record Workspace(long id, String origin, UUID accountId, String login) { }

    public Optional<Workspace> find() {
        synchronized (db) {
            String sql = """
                    SELECT a.id, a.api_origin, a.account_uuid, a.github_login
                    FROM desktop_session s JOIN sync_accounts a ON s.sync_account_id = a.id
                    WHERE s.id = 1
                    """;
            try (var query = db.getConnection().prepareStatement(sql); var result = query.executeQuery()) {
                if (!result.next()) {
                    return Optional.empty();
                }
                return Optional.of(new Workspace(result.getLong(1), result.getString(2),
                        UUID.fromString(result.getString(3)), result.getString(4)));
            } catch (SQLException e) {
                throw storageFailure(e);
            }
        }
    }

    public void remember(long id) {
        db.write(() -> {
            String sql = """
                    INSERT INTO desktop_session (id, sync_account_id) VALUES (1, ?)
                    ON CONFLICT(id) DO UPDATE SET sync_account_id = excluded.sync_account_id
                    """;
            try (var update = db.getConnection().prepareStatement(sql)) {
                update.setLong(1, id);
                update.executeUpdate();
                return null;
            } catch (SQLException e) {
                throw storageFailure(e);
            }
        });
    }

    public void clear() {
        db.write(() -> {
            try (var delete = db.getConnection().prepareStatement("DELETE FROM desktop_session WHERE id = 1")) {
                delete.executeUpdate();
                return null;
            } catch (SQLException e) {
                throw storageFailure(e);
            }
        });
    }

    public void clearIfAccount(long syncAccountId) {
        db.write(() -> {
            try (var delete = db.getConnection().prepareStatement(
                    "DELETE FROM desktop_session WHERE id = 1 AND sync_account_id = ?")) {
                delete.setLong(1, syncAccountId);
                delete.executeUpdate();
                return null;
            } catch (SQLException e) {
                throw storageFailure(e);
            }
        });
    }
}
