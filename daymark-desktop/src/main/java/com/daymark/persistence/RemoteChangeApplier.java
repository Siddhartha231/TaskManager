package com.daymark.persistence;

import com.daymark.domain.Task;
import com.daymark.domain.TaskValidation;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Objects;
import java.util.UUID;

import static com.daymark.persistence.SQLiteTaskRepository.requireOneRow;
import static com.daymark.persistence.SQLiteTaskRepository.storageFailure;

/**
 * Applies confirmed server task states and deletions for one account without queuing outbox entries.
 * The confirmed-task projector uses the same row writes for its projected state.
 */
public final class RemoteChangeApplier {

    private final DatabaseManager db;
    private final Connection conn;
    private final long accountId;

    public RemoteChangeApplier(DatabaseManager db, long accountId) {
        this.db = Objects.requireNonNull(db, "db");
        this.conn = db.getConnection();
        this.accountId = accountId;
    }

    public Task applyConfirmedTask(Task task) {
        if (task == null) {
            throw new IllegalArgumentException("Task cannot be null");
        }
        String cleanTitle = TaskValidation.checkTitle(task.title());
        String cleanDescription = TaskValidation.cleanDescription(task.description());
        if (task.priority() == null) {
            throw new IllegalArgumentException("Priority cannot be null");
        }
        if (task.recurrence() == null) {
            throw new IllegalArgumentException("Recurrence cannot be null");
        }
        if (task.createdAt() == null) {
            throw new IllegalArgumentException("Created timestamp cannot be null");
        }
        Task validated = task.withTitle(cleanTitle).withDescription(cleanDescription);

        return db.write(() -> {
            if (ConfirmedTaskProjector.hasTombstone(conn, accountId, task.syncId())) {
                return null;
            }
            return writeProjection(validated, findRowId(validated.syncId()), false, null);
        });
    }

    public void applyServerDeletion(UUID taskUuid) {
        if (taskUuid == null) {
            throw new IllegalArgumentException("Task UUID cannot be null");
        }
        db.write(() -> {
            hideProjection(taskUuid);
            return null;
        });
    }

    boolean hideProjection(UUID taskUuid) {
        String sql = "UPDATE task_rows SET hidden = 1, provisional_of = NULL "
                + "WHERE sync_account_id = ? AND sync_id = ? AND (hidden = 0 OR provisional_of IS NOT NULL)";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, accountId);
            ps.setString(2, taskUuid.toString());
            return ps.executeUpdate() != 0;
        } catch (SQLException e) {
            throw storageFailure(e);
        }
    }

    Task writeProjection(Task task, Integer existingId, boolean hidden, String provisionalOf) {
        if (existingId == null) {
            return insertRow(task, hidden, provisionalOf);
        }
        updateRow(existingId, task, hidden, provisionalOf);
        return task.withId(existingId);
    }

    private Integer findRowId(UUID syncId) {
        String sql = "SELECT id FROM task_rows WHERE sync_account_id = ? AND sync_id = ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, accountId);
            ps.setString(2, syncId.toString());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : null;
            }
        } catch (SQLException e) {
            throw storageFailure(e);
        }
    }

    private Task insertRow(Task task, boolean hidden, String provisionalOf) {
        String sql = """
                INSERT INTO task_rows (title, description, due_date, priority, done, recurrence,
                                       created_at, sync_id, sync_account_id, hidden, provisional_of)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                RETURNING id
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            bindConfirmedFields(ps, task);
            ps.setString(8, task.syncId().toString());
            ps.setLong(9, accountId);
            ps.setBoolean(10, hidden);
            ps.setString(11, provisionalOf);
            try (ResultSet keys = ps.executeQuery()) {
                if (!keys.next()) {
                    throw new SQLException("Confirmed task insert returned no local ID");
                }
                return task.withId(keys.getInt(1));
            }
        } catch (SQLException e) {
            throw storageFailure(e);
        }
    }

    private void updateRow(int id, Task task, boolean hidden, String provisionalOf) {
        String sql = """
                UPDATE task_rows
                SET title = ?, description = ?, due_date = ?, priority = ?, done = ?, recurrence = ?,
                    created_at = ?, hidden = ?, provisional_of = ?
                WHERE id = ? AND sync_account_id = ? AND sync_id = ?
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            bindConfirmedFields(ps, task);
            ps.setBoolean(8, hidden);
            ps.setString(9, provisionalOf);
            ps.setInt(10, id);
            ps.setLong(11, accountId);
            ps.setString(12, task.syncId().toString());
            requireOneRow(ps.executeUpdate());
        } catch (SQLException e) {
            throw storageFailure(e);
        }
    }

    private static void bindConfirmedFields(PreparedStatement ps, Task task) throws SQLException {
        ps.setString(1, task.title());
        ps.setString(2, task.description());
        ps.setString(3, task.dueDate() == null ? null : task.dueDate().toString());
        ps.setString(4, task.priority().name());
        ps.setInt(5, task.done() ? 1 : 0);
        ps.setString(6, task.recurrence().name());
        ps.setString(7, task.createdAt().toString());
    }
}
