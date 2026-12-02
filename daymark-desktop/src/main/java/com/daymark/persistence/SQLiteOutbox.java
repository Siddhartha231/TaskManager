package com.daymark.persistence;

import com.daymark.domain.Task;
import com.daymark.sync.OutboxOperation;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.LocalDate;

/** Persists an immutable sync request and its delivery state in the caller's SQLite database. */
public final class SQLiteOutbox {
    private SQLiteOutbox() { }

    static OutboxOperation enqueue(DatabaseManager db, long syncAccountId,
                                   String method, Task task) throws SQLException {
        return enqueue(db, syncAccountId, method, task, null);
    }

    static OutboxOperation enqueue(DatabaseManager db, long syncAccountId, String method, Task task,
                                   LocalDate completionLocalDate) throws SQLException {
        if (!db.inWriteTransaction()) {
            throw new SQLException("Outbox entries must be enqueued inside the local write transaction");
        }
        Connection connection = db.getConnection();
        OutboxOperation operation = OutboxOperation.fromTask(method, task, completionLocalDate);
        String insert = "INSERT INTO sync_outbox "
                + "(sync_account_id, operation_uuid, task_uuid, method, request_path, body, format_version) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?)";
        try (PreparedStatement statement = connection.prepareStatement(insert)) {
            statement.setLong(1, syncAccountId);
            statement.setString(2, operation.operationUuid().toString());
            statement.setString(3, operation.taskUuid().toString());
            statement.setString(4, operation.method());
            statement.setString(5, operation.requestPath());
            statement.setBytes(6, operation.method().equals("DELETE")
                    ? null : operation.body().getBytes(StandardCharsets.UTF_8));
            statement.setInt(7, operation.formatVersion());
            statement.executeUpdate();
        }
        SQLiteOutboxStore.blockDependents(connection, syncAccountId);
        return operation;
    }
}
