package com.daymark.persistence;

import com.daymark.sync.OutboxDeliveryClient.Request;
import com.daymark.sync.OutboxDeliveryClient.DeliveryResult;
import com.daymark.sync.OutboxDeliveryClient.AckLiveTask;
import com.daymark.sync.OutboxDeliveryClient.AckTombstone;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** Transactional, account-scoped access to the durable outbound queue. */
public final class SQLiteOutboxStore {
    public record Counts(int pending, int failed, int blocked) { }
    public record Issue(long sequence, UUID taskUuid, String title, String method, String state, String errorCode) { }

    private final DatabaseManager db;
    private final Connection conn;

    public SQLiteOutboxStore(DatabaseManager db) {
        this.db = Objects.requireNonNull(db);
        this.conn = db.getConnection();
    }

    public Request peek(long accountId) {
        synchronized (db) {
            String sql = "SELECT o.* FROM sync_outbox o JOIN sync_outbox_delivery d USING(sequence) "
                    + "WHERE o.sync_account_id = ? AND d.state = 'pending' ORDER BY o.sequence LIMIT 1";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setLong(1, accountId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) return null;
                    return new Request(rs.getLong("sequence"), rs.getLong("sync_account_id"),
                            UUID.fromString(rs.getString("operation_uuid")), UUID.fromString(rs.getString("task_uuid")),
                            rs.getString("method"), rs.getString("request_path"), rs.getBytes("body"), rs.getInt("format_version"));
                }
            } catch (SQLException e) { throw SQLiteTaskRepository.storageFailure(e); }
        }
    }

    public Counts counts(long accountId) {
        synchronized (db) {
            String sql = "SELECT d.state, COUNT(*) FROM sync_outbox o JOIN sync_outbox_delivery d USING(sequence) "
                    + "WHERE o.sync_account_id = ? GROUP BY d.state";
            int pending = 0, failed = 0, blocked = 0;
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setLong(1, accountId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        switch (rs.getString(1)) {
                            case "pending" -> pending = rs.getInt(2);
                            case "failed" -> failed = rs.getInt(2);
                            case "blocked" -> blocked = rs.getInt(2);
                            default -> throw new IllegalStateException("Unknown outbox delivery state");
                        }
                    }
                }
                return new Counts(pending, failed, blocked);
            } catch (SQLException e) { throw SQLiteTaskRepository.storageFailure(e); }
        }
    }

    public List<Issue> issues(long accountId) {
        synchronized (db) {
            String sql = "SELECT o.sequence, o.task_uuid, CASE WHEN t.hidden = 0 THEN t.title END, "
                    + "o.method, d.state, d.error_code FROM sync_outbox o JOIN sync_outbox_delivery d USING(sequence) "
                    + "LEFT JOIN task_rows t ON t.sync_account_id = o.sync_account_id AND t.sync_id = o.task_uuid "
                    + "WHERE o.sync_account_id = ? AND d.state IN ('failed', 'blocked') ORDER BY o.sequence";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setLong(1, accountId);
                try (ResultSet rs = ps.executeQuery()) {
                    List<Issue> result = new ArrayList<>();
                    while (rs.next()) result.add(new Issue(rs.getLong(1), UUID.fromString(rs.getString(2)),
                            rs.getString(3), rs.getString(4), rs.getString(5), rs.getString(6)));
                    return List.copyOf(result);
                }
            } catch (SQLException e) { throw SQLiteTaskRepository.storageFailure(e); }
        }
    }

    public boolean acknowledge(Request request, DeliveryResult ack) {
        Objects.requireNonNull(request);
        Objects.requireNonNull(ack);
        UUID taskUuid;
        long version;
        String updatedAt, deletedAt, taskJson;
        if (ack instanceof AckLiveTask live) {
            taskUuid = live.task().syncId(); version = live.version(); updatedAt = live.updatedAt();
            deletedAt = null; taskJson = live.taskJson();
        } else if (ack instanceof AckTombstone tombstone) {
            taskUuid = tombstone.taskUuid(); version = tombstone.version(); updatedAt = tombstone.updatedAt();
            deletedAt = tombstone.deletedAt(); taskJson = tombstone.taskJson();
        } else throw new IllegalArgumentException("Expected an acknowledgement");
        if ((ack instanceof AckTombstone) != request.method().equals("DELETE"))
            throw new IllegalArgumentException("Acknowledgement method mismatch");
        if (!request.taskUuid().equals(taskUuid)) throw new IllegalArgumentException("Acknowledgement task mismatch");
        return db.write(() -> {
            try {
                String delete = "DELETE FROM sync_outbox WHERE sequence = ? AND sync_account_id = ? "
                        + "AND operation_uuid = ? AND task_uuid = ? AND EXISTS "
                        + "(SELECT 1 FROM sync_outbox_delivery WHERE sequence = sync_outbox.sequence AND state = 'pending')";
                try (PreparedStatement ps = conn.prepareStatement(delete)) {
                    ps.setLong(1, request.sequence()); ps.setLong(2, request.accountId());
                    ps.setString(3, request.operationUuid().toString()); ps.setString(4, taskUuid.toString());
                    if (ps.executeUpdate() == 0) return false;
                }
                String upsert = "INSERT INTO sync_confirmed_tasks(sync_account_id, task_uuid, version, updated_at, deleted_at, task_json) "
                        + "VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT(sync_account_id, task_uuid) DO UPDATE SET "
                        + "version = excluded.version, updated_at = excluded.updated_at, deleted_at = excluded.deleted_at, "
                        + "task_json = excluded.task_json WHERE CAST(excluded.version AS INTEGER) > CAST(sync_confirmed_tasks.version AS INTEGER)";
                try (PreparedStatement ps = conn.prepareStatement(upsert)) {
                    ps.setLong(1, request.accountId()); ps.setString(2, taskUuid.toString()); ps.setLong(3, version);
                    ps.setString(4, updatedAt); ps.setString(5, deletedAt); ps.setString(6, taskJson); ps.executeUpdate();
                }
                String check = "SELECT version, EXISTS(SELECT 1 FROM sync_outbox WHERE sync_account_id = ? AND task_uuid = ?) "
                        + "FROM sync_confirmed_tasks WHERE sync_account_id = ? AND task_uuid = ?";
                try (PreparedStatement ps = conn.prepareStatement(check)) {
                    ps.setLong(1, request.accountId()); ps.setString(2, taskUuid.toString());
                    ps.setLong(3, request.accountId()); ps.setString(4, taskUuid.toString());
                    try (ResultSet rs = ps.executeQuery()) {
                        if (!rs.next() || rs.getLong(1) > version || rs.getBoolean(2)) return false;
                    }
                }
                RemoteChangeApplier applier = new RemoteChangeApplier(db, request.accountId());
                if (ack instanceof AckLiveTask live) applier.applyConfirmedTask(live.task());
                else applier.applyServerDeletion(taskUuid);
                return true;
            } catch (SQLException e) { throw SQLiteTaskRepository.storageFailure(e); }
        });
    }

    public void fail(Request request, String errorCode) {
        Objects.requireNonNull(request);
        Objects.requireNonNull(errorCode);
        db.write(() -> {
            String sql = "UPDATE sync_outbox_delivery SET state = 'failed', error_code = ? WHERE state = 'pending' "
                    + "AND sequence IN (SELECT sequence FROM sync_outbox WHERE sequence = ? AND sync_account_id = ? "
                    + "AND operation_uuid = ? AND task_uuid = ?)";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, errorCode); ps.setLong(2, request.sequence()); ps.setLong(3, request.accountId());
                ps.setString(4, request.operationUuid().toString()); ps.setString(5, request.taskUuid().toString());
                if (ps.executeUpdate() != 0) blockDependents(conn, request.accountId());
                return null;
            } catch (SQLException e) { throw SQLiteTaskRepository.storageFailure(e); }
        });
    }

    // Include all provisional generations and later edits, even those queued after the failure.
    static void blockDependents(Connection conn, long accountId) {
        String sql = """
                WITH RECURSIVE affected(root_sequence, task_uuid) AS (
                    SELECT o.sequence, o.task_uuid FROM sync_outbox o JOIN sync_outbox_delivery d USING(sequence)
                    WHERE o.sync_account_id = ? AND d.state IN ('failed', 'blocked')
                    UNION
                    SELECT a.root_sequence, t.sync_id FROM affected a JOIN task_rows t
                    ON t.sync_account_id = ? AND t.provisional_of = a.task_uuid
                )
                UPDATE sync_outbox_delivery SET state = 'blocked', error_code = 'blocked_by_prior_failure'
                WHERE state = 'pending' AND sequence IN (
                    SELECT o.sequence FROM sync_outbox o JOIN affected a ON a.task_uuid = o.task_uuid
                    WHERE o.sync_account_id = ? AND o.sequence > a.root_sequence
                )
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, accountId); ps.setLong(2, accountId); ps.setLong(3, accountId); ps.executeUpdate();
        } catch (SQLException e) { throw SQLiteTaskRepository.storageFailure(e); }
    }
}
