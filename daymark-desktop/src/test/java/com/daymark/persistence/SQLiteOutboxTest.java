package com.daymark.persistence;

import com.daymark.domain.Priority;
import com.daymark.domain.Recurrence;
import com.daymark.domain.Task;
import com.daymark.sync.OutboxOperation;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalDate;
import java.time.LocalDateTime;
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

            assertThrows(java.sql.SQLException.class, () -> SQLiteOutbox.enqueue(database, 12, "POST", task));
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

    private OutboxOperation enqueue(DatabaseManager database, Task task, String method) {
        try {
            return SQLiteOutbox.enqueue(database, 12, method, task);
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException(e);
        }
    }
}
