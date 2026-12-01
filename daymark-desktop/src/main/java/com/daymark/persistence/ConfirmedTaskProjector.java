package com.daymark.persistence;

import com.daymark.domain.Task;
import com.daymark.sync.OutboxOperation;
import com.daymark.sync.ServerTaskSnapshot;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Objects;
import java.util.UUID;

import static com.daymark.persistence.SQLiteTaskRepository.storageFailure;

/** Rebuilds local task rows from confirmed snapshots and retained outbound writes. */
public final class ConfirmedTaskProjector {
    private final DatabaseManager db;
    private final Connection connection;

    public ConfirmedTaskProjector(DatabaseManager db) {
        this.db = Objects.requireNonNull(db);
        connection = db.getConnection();
    }

    boolean recordSnapshot(long accountId, ServerTaskSnapshot snapshot) {
        String sql = """
                INSERT INTO sync_confirmed_tasks(sync_account_id, task_uuid, version, updated_at, deleted_at, task_json)
                VALUES (?, ?, ?, ?, ?, ?)
                ON CONFLICT(sync_account_id, task_uuid) DO UPDATE SET
                    version = excluded.version, updated_at = excluded.updated_at,
                    deleted_at = excluded.deleted_at, task_json = excluded.task_json
                WHERE excluded.version > sync_confirmed_tasks.version
                    AND (sync_confirmed_tasks.deleted_at IS NULL OR excluded.deleted_at IS NOT NULL)
                """;
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setLong(1, accountId);
            ps.setString(2, snapshot.taskUuid().toString());
            ps.setLong(3, snapshot.version());
            ps.setString(4, snapshot.updatedAt());
            ps.setString(5, snapshot.deletedAt());
            ps.setString(6, snapshot.taskJson());
            return ps.executeUpdate() != 0;
        } catch (SQLException e) {
            throw storageFailure(e);
        }
    }

    /** Runs inside the caller's write transaction and returns whether the visible workspace changed. */
    public boolean project(long accountId, UUID taskUuid) {
        synchronized (db) {
            if (!db.inWriteTransaction()) {
                throw new IllegalStateException("Task projection requires a database write transaction");
            }
            return projectInTransaction(accountId, taskUuid);
        }
    }

    private boolean projectInTransaction(long accountId, UUID taskUuid) {
        RemoteChangeApplier applier = new RemoteChangeApplier(db, accountId);
        try {
            ConfirmedRow confirmed = readConfirmed(accountId, taskUuid);
            LocalRow local = readLocal(accountId, taskUuid);
            if (confirmed != null && confirmed.tombstone()) {
                return local != null && applier.hideProjection(taskUuid) && !local.hidden();
            }
            String provisionalOf = confirmed == null && local != null ? local.provisionalOf() : null;
            Task task = confirmed != null ? confirmed.task() : provisionalOf != null ? local.task() : null;
            boolean hidden = false;
            String sql = """
                    SELECT method, format_version, body FROM sync_outbox
                    WHERE sync_account_id = ? AND task_uuid = ? ORDER BY sequence
                    """;
            try (PreparedStatement ps = connection.prepareStatement(sql)) {
                ps.setLong(1, accountId);
                ps.setString(2, taskUuid.toString());
                try (ResultSet rows = ps.executeQuery()) {
                    while (rows.next()) {
                        String method = rows.getString("method");
                        if ("DELETE".equals(method)) {
                            hidden = true;
                        } else {
                            task = OutboxOperation.projectWrite(method, taskUuid,
                                    rows.getInt("format_version"), rows.getBytes("body"), task);
                        }
                    }
                }
            }
            if (task == null) {
                return false;
            }
            Integer localId = local == null ? null : local.task().id();
            if (local != null && task.withId(localId).equals(local.task()) && hidden == local.hidden()
                    && Objects.equals(provisionalOf, local.provisionalOf())) {
                return false;
            }
            applier.writeProjection(task, localId, hidden, provisionalOf);
            return !hidden || (local != null && !local.hidden());
        } catch (SQLException e) {
            throw storageFailure(e);
        }
    }

    static boolean hasTombstone(Connection connection, long accountId, UUID taskUuid) {
        String sql = "SELECT 1 FROM sync_confirmed_tasks "
                + "WHERE sync_account_id = ? AND task_uuid = ? AND deleted_at IS NOT NULL";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setLong(1, accountId);
            ps.setString(2, taskUuid.toString());
            try (ResultSet row = ps.executeQuery()) {
                return row.next();
            }
        } catch (SQLException e) {
            throw storageFailure(e);
        }
    }

    private ConfirmedRow readConfirmed(long accountId, UUID taskUuid) throws SQLException {
        String sql = "SELECT deleted_at, task_json FROM sync_confirmed_tasks WHERE sync_account_id = ? AND task_uuid = ?";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setLong(1, accountId);
            ps.setString(2, taskUuid.toString());
            try (ResultSet row = ps.executeQuery()) {
                if (!row.next()) {
                    return null;
                }
                if (row.getString("deleted_at") != null) {
                    return new ConfirmedRow(true, null);
                }
                return new ConfirmedRow(false, ServerTaskSnapshot.decode(row.getString("task_json"), taskUuid).task());
            }
        }
    }

    private LocalRow readLocal(long accountId, UUID taskUuid) throws SQLException {
        String sql = "SELECT * FROM task_rows WHERE sync_account_id = ? AND sync_id = ?";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setLong(1, accountId);
            ps.setString(2, taskUuid.toString());
            try (ResultSet row = ps.executeQuery()) {
                return row.next() ? new LocalRow(SQLiteTaskRepository.rowToTask(row),
                        row.getBoolean("hidden"), row.getString("provisional_of")) : null;
            }
        }
    }

    private record ConfirmedRow(boolean tombstone, Task task) { }
    private record LocalRow(Task task, boolean hidden, String provisionalOf) { }
}
