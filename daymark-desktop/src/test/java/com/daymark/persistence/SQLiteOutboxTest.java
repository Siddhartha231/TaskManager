package com.daymark.persistence;

import com.daymark.domain.Priority;
import com.daymark.domain.Recurrence;
import com.daymark.domain.SyncLimits;
import com.daymark.domain.Task;
import com.daymark.sync.OutboxOperation;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SQLiteOutboxTest {
    @Test
    void enqueuePersistsNormalizedCreateAndPendingDeliveryWithoutLocalId() throws Exception {
        UUID taskUuid = UUID.fromString("16e7a8dd-2166-4c2f-b2f4-dcb8060e6908");
        Task task = new Task(73, "  Draft outline  ", "  ", LocalDate.of(2026, 12, 1),
                Priority.HIGH, false, LocalDateTime.of(2026, 11, 28, 9, 0), Recurrence.NONE, taskUuid);

        try (DatabaseManager database = new DatabaseManager(":memory:")) {
            Connection connection = database.getConnection();
            try (Statement statement = connection.createStatement()) {
                statement.execute("INSERT INTO sync_accounts (id, api_origin, account_uuid) "
                        + "VALUES (12, 'https://api.example.test', '00000000-0000-0000-0000-000000000012')");
            }
            OutboxOperation operation = database.write(() -> enqueue(database, task, "post"));

            assertEquals("POST", operation.method());
            assertEquals("/api/v1/tasks", operation.requestPath());
            assertEquals("{\"id\":\"" + taskUuid + "\",\"created_at\":\"2026-11-28T09:00\","
                    + "\"title\":\"Draft outline\",\"description\":null,\"due_date\":\"2026-12-01\","
                    + "\"priority\":\"HIGH\",\"recurrence\":\"NONE\",\"done\":false}", operation.body());
            assertFalse(operation.body().contains("\"id\":73"));

            try (Statement statement = connection.createStatement();
                 ResultSet row = statement.executeQuery("SELECT o.sequence, o.sync_account_id, o.operation_uuid, "
                         + "o.task_uuid, o.method, o.request_path, o.body, o.format_version, d.state, d.error_code "
                         + "FROM sync_outbox o JOIN sync_outbox_delivery d USING(sequence)")) {
                assertTrue(row.next());
                assertEquals(12, row.getLong("sync_account_id"));
                assertEquals(operation.operationUuid().toString(), row.getString("operation_uuid"));
                assertEquals(taskUuid.toString(), row.getString("task_uuid"));
                assertEquals(operation.body(), new String(row.getBytes("body"), StandardCharsets.UTF_8));
                assertEquals("pending", row.getString("state"));
                assertNull(row.getString("error_code"));
            }

            OutboxOperation delete = database.write(() -> enqueue(database, task, "DELETE"));
            try (Statement statement = connection.createStatement();
                 ResultSet row = statement.executeQuery("SELECT body FROM sync_outbox WHERE operation_uuid='"
                         + delete.operationUuid() + "'")) {
                assertTrue(row.next());
                assertNull(row.getBytes("body"));
                assertFalse(row.next());
            }

            assertThrows(SQLException.class, () -> SQLiteOutbox.enqueue(database, 12, "POST", task));
        }
    }

    @Test
    void schemaRejectsPatchMethodAndTriggerCreatesDeliveryRowForEveryOutboxInsert() throws Exception {
        try (DatabaseManager database = new DatabaseManager(":memory:")) {
            Connection connection = database.getConnection();
            try (Statement statement = connection.createStatement()) {
                statement.execute("INSERT INTO sync_accounts (id, api_origin, account_uuid) "
                        + "VALUES (1, 'https://api.example.test', '00000000-0000-0000-0000-000000000001')");

                assertThrows(SQLException.class, () -> statement.execute(
                        "INSERT INTO sync_outbox (sync_account_id, operation_uuid, task_uuid, method, "
                                + "request_path, body, format_version) VALUES "
                                + "(1, '" + UUID.randomUUID() + "', '" + UUID.randomUUID()
                                + "', 'PATCH', '/api/v1/tasks/1', X'7B7D', 1)"));

                UUID opUuid = UUID.randomUUID();
                UUID taskUuid = UUID.randomUUID();
                statement.execute("INSERT INTO sync_outbox (sync_account_id, operation_uuid, task_uuid, method, "
                        + "request_path, body, format_version) VALUES "
                        + "(1, '" + opUuid + "', '" + taskUuid + "', 'POST', '/api/v1/tasks', X'7B7D', 1)");

                try (ResultSet rs = statement.executeQuery(
                        "SELECT o.sequence, d.sequence, d.state, d.error_code "
                                + "FROM sync_outbox o LEFT JOIN sync_outbox_delivery d ON d.sequence = o.sequence")) {
                    assertTrue(rs.next());
                    assertEquals(rs.getLong(1), rs.getLong(2));
                    assertEquals("pending", rs.getString(3));
                    assertNull(rs.getString(4));
                    assertFalse(rs.next());
                }
            }
        }
    }

    @Test
    void syncConfirmedTasksOrdersVersionNumerically() throws Exception {
        try (DatabaseManager database = new DatabaseManager(":memory:")) {
            Connection connection = database.getConnection();
            try (Statement statement = connection.createStatement()) {
                statement.execute("INSERT INTO sync_accounts (id, api_origin, account_uuid) "
                        + "VALUES (1, 'https://api.example.test', '00000000-0000-0000-0000-000000000001')");
                for (int version : List.of(10, 2, 1)) {
                    statement.execute("INSERT INTO sync_confirmed_tasks "
                            + "(sync_account_id, task_uuid, version, updated_at, deleted_at, task_json) VALUES "
                            + "(1, '" + UUID.randomUUID() + "', " + version
                            + ", '2026-11-30T12:00:00Z', NULL, '{}')");
                }
                List<Integer> ordered = new ArrayList<>();
                try (ResultSet rs = statement.executeQuery(
                        "SELECT version FROM sync_confirmed_tasks WHERE sync_account_id = 1 ORDER BY version ASC")) {
                    while (rs.next()) {
                        ordered.add(rs.getInt(1));
                    }
                }
                assertEquals(List.of(1, 2, 10), ordered);
            }
        }
    }

    @Test
    void updateAndDeleteUseUuidTargetAndDeleteHasNoBody() {
        UUID taskUuid = UUID.randomUUID();
        Task task = new Task(19, "Task", null, null, Priority.MEDIUM, true,
                LocalDateTime.of(2026, 1, 2, 3, 4), Recurrence.NONE, taskUuid);

        OutboxOperation update = OutboxOperation.fromTask("PUT", task);
        OutboxOperation delete = OutboxOperation.fromTask("DELETE", task);

        assertEquals("/api/v1/tasks/" + taskUuid, update.requestPath());
        assertFalse(update.body().contains("created_at"));
        assertFalse(update.body().contains("\"id\""));
        assertEquals("/api/v1/tasks/" + taskUuid, delete.requestPath());
        assertEquals("", delete.body());
        assertThrows(IllegalArgumentException.class, () -> OutboxOperation.fromTask("PATCH", task));
    }

    @Test
    void rejectsOversizedCreateAndUpdatePayloadsWithIllegalArgumentException() {
        UUID taskUuid = UUID.randomUUID();
        Task base = new Task(19, "Task", "x", null, Priority.MEDIUM, false,
                LocalDateTime.of(2026, 1, 2, 3, 4), Recurrence.NONE, taskUuid);

        int postBase = OutboxOperation.fromTask("POST", base).body().getBytes(StandardCharsets.UTF_8).length;
        String exactPostDesc = "x" + "a".repeat(SyncLimits.MAX_REQUEST_BYTES - postBase);
        OutboxOperation exactPost = OutboxOperation.fromTask("POST", base.withDescription(exactPostDesc));
        assertEquals(SyncLimits.MAX_REQUEST_BYTES, exactPost.body().getBytes(StandardCharsets.UTF_8).length);
        assertThrows(IllegalArgumentException.class,
                () -> OutboxOperation.fromTask("POST", base.withDescription(exactPostDesc + "a")));

        int putBase = OutboxOperation.fromTask("PUT", base).body().getBytes(StandardCharsets.UTF_8).length;
        String exactPutDesc = "x" + "a".repeat(SyncLimits.MAX_REQUEST_BYTES - putBase);
        OutboxOperation exactPut = OutboxOperation.fromTask("PUT", base.withDescription(exactPutDesc));
        assertEquals(SyncLimits.MAX_REQUEST_BYTES, exactPut.body().getBytes(StandardCharsets.UTF_8).length);
        assertThrows(IllegalArgumentException.class,
                () -> OutboxOperation.fromTask("PUT", base.withDescription(exactPutDesc + "a")));
    }

    private OutboxOperation enqueue(DatabaseManager database, Task task, String method) {
        try {
            return SQLiteOutbox.enqueue(database, 12, method, task);
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }
}
