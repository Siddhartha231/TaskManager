package com.daymark.persistence;

import com.daymark.domain.Priority;
import com.daymark.domain.Recurrence;
import com.daymark.domain.Task;
import com.daymark.service.TaskService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class SyncingTaskRepositoryTest {
    @TempDir Path directory;

    @Test
    void taskAndEnvelopeRollBackTogetherAndCommittedRowsSurviveReopen() throws Exception {
        Path file = directory.resolve("daymark.db");
        String existing = file.toUri() + "?mode=rw";
        Task first = new Task("Keep this", null, null, Priority.MEDIUM);
        Task rejected = new Task("Roll this back", null, null, Priority.MEDIUM);
        long account;
        Envelope committed;
        try (DatabaseManager db = new DatabaseManager(file.toString())) {
            account = new AccountWorkspaceService(db).openAccount("https://daymark.example",
                    UUID.randomUUID(), "test");
            SyncingTaskRepository repository = new SyncingTaskRepository(db, account);
            repository.insert(first);
            IllegalStateException failure = assertThrows(IllegalStateException.class, () ->
                    repository.inTransaction(transaction -> {
                        transaction.insert(rejected);
                        try {
                            assertEquals(2, count(db.getConnection(), "sync_outbox"));
                            assertEquals(2, count(db.getConnection(), "task_rows"));
                        } catch (Exception e) {
                            throw new AssertionError(e);
                        }
                        throw new IllegalStateException("Injected after both writes");
                    }));
            assertEquals("Injected after both writes", failure.getMessage());
            try (var observer = DriverManager.getConnection("jdbc:sqlite:" + existing)) {
                assertEquals(1, count(observer, "task_rows"));
                assertEquals(1, count(observer, "sync_outbox"));
                assertEquals(1, count(observer, "sync_outbox_delivery"));
                committed = envelope(observer);
            }
        }
        try (DatabaseManager db = new DatabaseManager(existing)) {
            var repository = new SyncingTaskRepository(db, account);
            assertEquals(List.of(first.withId(1)), repository.findAll());
            Envelope reopened = envelope(db.getConnection());
            assertEquals(account, reopened.account());
            assertEquals(first.syncId(), reopened.task());
            assertNotEquals(first.syncId(), reopened.operation());
            assertEquals(committed.sequence(), reopened.sequence());
            assertEquals(committed.operation(), reopened.operation());
            assertArrayEquals(committed.body(), reopened.body());
        }
    }

    @Test
    void linkingValidatesPreviewAndKeepsBlockedRowsOutOfTheQueue() throws Exception {
        try (DatabaseManager db = new DatabaseManager(":memory:")) {
            var local = new SQLiteTaskRepository(db);
            var eligible = local.insert(new Task("Upload", null, null, Priority.HIGH));
            var blocked = local.insert(new Task("Legacy", null, LocalDate.of(0, 2, 29), Priority.LOW));
            var accounts = new AccountWorkspaceService(db);
            UUID accountUuid = UUID.randomUUID();
            long account = accounts.openAccount("https://daymark.example", accountUuid, "owner");
            assertEquals(account, accounts.openAccount("https://DAYMARK.example:443", accountUuid, "renamed"));
            long other = accounts.openAccount("https://second.example", accountUuid, "owner");
            var stale = accounts.preview(account);
            local.update(eligible.withTitle("Updated before linking"));
            assertThrows(IllegalStateException.class, () -> accounts.link(account, stale));
            assertEquals(0, count(db.getConnection(), "sync_outbox"));
            accounts.link(account, accounts.preview(account));
            assertTrue(local.findAll().isEmpty());
            assertTrue(new SyncingTaskRepository(db, other).findAll().isEmpty());
            var linked = new SyncingTaskRepository(db, account);
            assertNotNull(linked.uploadBlockReason(blocked.id()));
            assertEquals(1, count(db.getConnection(), "sync_outbox"));
            new TaskService(linked).updateTask(linked.findById(blocked.id()).withDueDate(null));
            assertNull(linked.uploadBlockReason(blocked.id()));
            assertEquals(blocked.syncId(), linked.findById(blocked.id()).syncId());
            assertEquals(List.of("POST", "POST"), methods(db));
        }
    }

    @Test
    void editsCompletionDeleteAndUndoQueueInOrderWithFreshRestoreIdentity() throws Exception {
        try (DatabaseManager db = new DatabaseManager(":memory:")) {
            long account = new AccountWorkspaceService(db).openAccount("https://daymark.example",
                    UUID.randomUUID(), "owner");
            var service = new TaskService(new SyncingTaskRepository(db, account));
            Task task = service.createTask("Repeat", null, null, Priority.HIGH, Recurrence.DAILY);
            service.updateTask(task.withTitle("Updated"));
            service.markDone(task.id());
            assertEquals(1, service.getAllTasks().size());
            service.deleteTask(task.id());
            Task restored = service.undoDelete();
            assertNotEquals(task.id(), restored.id());
            assertNotEquals(task.syncId(), restored.syncId());
            assertEquals(task.createdAt(), restored.createdAt());
            assertEquals(List.of("POST", "PUT", "PUT", "DELETE", "POST"), methods(db));
        }
    }

    @Test
    void deviceOnlyCompletionRollsBackParentIfSuccessorFailsAndAllowsRetry() throws Exception {
        try (DatabaseManager db = new DatabaseManager(":memory:")) {
            var service = new TaskService(new SQLiteTaskRepository(db),
                    java.time.Clock.fixed(java.time.Instant.parse("2026-11-30T12:00:00Z"),
                            java.time.ZoneOffset.UTC));
            Task parent = service.createTask("Repeat", null, LocalDate.of(2026, 11, 30),
                    Priority.HIGH, Recurrence.DAILY);
            try (var statement = db.getConnection().createStatement()) {
                statement.execute("""
                        CREATE TRIGGER fail_successor BEFORE INSERT ON sync_local_successors
                        BEGIN SELECT RAISE(ABORT, 'injected after saving the successor'); END
                        """);
                assertThrows(IllegalStateException.class, () -> service.markDone(parent.id()));
                assertEquals(List.of(parent), service.getAllTasks());
                assertEquals(0, count(db.getConnection(), "sync_outbox"));
                statement.execute("DROP TRIGGER fail_successor");
            }
            service.markDone(parent.id());
            assertEquals(2, service.getAllTasks().size());
            assertEquals(LocalDate.of(2026, 12, 1), service.getAllTasks().get(1).dueDate());
            service.markUndone(parent.id());
            service.markDone(parent.id());
            assertEquals(2, service.getAllTasks().size());
        }
    }

    @Test
    void undoRestoresStoredNullCreatedAtAndKeepsUploadBlockWithoutFakeTimestamp() throws Exception {
        try (DatabaseManager db = new DatabaseManager(":memory:")) {
            UUID deviceUuid = UUID.randomUUID();
            try (var ps = db.getConnection().prepareStatement(
                    "INSERT INTO task_rows (title, priority, done, created_at, sync_id) VALUES ('Legacy null', 'MEDIUM', 0, NULL, ?)")) {
                ps.setString(1, deviceUuid.toString());
                ps.executeUpdate();
            }
            var deviceService = new TaskService(new SQLiteTaskRepository(db));
            Task original = deviceService.getAllTasks().getFirst();
            deviceService.deleteTask(original.id());
            Task restoredDevice = deviceService.undoDelete();
            assertNotEquals(original.id(), restoredDevice.id());
            assertNotEquals(deviceUuid, restoredDevice.syncId());

            var accounts = new AccountWorkspaceService(db);
            long account = accounts.openAccount("https://daymark.example", UUID.randomUUID(), "owner");
            var candidates = accounts.preview(account);
            assertEquals(1, candidates.size());
            assertEquals(restoredDevice.syncId(), candidates.getFirst().taskUuid());
            assertEquals(AccountWorkspaceService.INVALID_CREATED_AT, candidates.getFirst().blockedReason());

            // Same in a linked workspace: delete + undo keeps the block and produces zero outbox rows.
            accounts.link(account, candidates);
            assertEquals(0, count(db.getConnection(), "sync_outbox"));
            var linkedService = new TaskService(new SyncingTaskRepository(db, account));
            linkedService.deleteTask(restoredDevice.id());
            Task restoredLinked = linkedService.undoDelete();
            assertNotEquals(restoredDevice.syncId(), restoredLinked.syncId());
            assertEquals(AccountWorkspaceService.INVALID_CREATED_AT, linkedService.uploadBlockReason(restoredLinked.id()));
            assertEquals(0, count(db.getConnection(), "sync_outbox"));
        }
    }

    @Test
    void normalRowUndoInLinkedWorkspaceQueuesOnePostWithOriginalCreatedAt() throws Exception {
        try (DatabaseManager db = new DatabaseManager(":memory:")) {
            long account = new AccountWorkspaceService(db).openAccount("https://daymark.example",
                    UUID.randomUUID(), "owner");
            var linkedRepo = new SyncingTaskRepository(db, account);
            var service = new TaskService(linkedRepo);
            LocalDateTime originalCreatedAt = LocalDateTime.of(2024, 5, 6, 7, 8, 9);
            Task saved = linkedRepo.insert(new Task(0, "Normal task", "notes", LocalDate.of(2026, 12, 1),
                    Priority.HIGH, false, originalCreatedAt, Recurrence.NONE));
            service.deleteTask(saved.id());
            try (var stmt = db.getConnection().createStatement()) {
                stmt.execute("DELETE FROM sync_outbox");
            }

            Task restored = service.undoDelete();
            assertNotEquals(saved.syncId(), restored.syncId());
            assertEquals(originalCreatedAt, restored.createdAt());
            assertEquals(List.of("POST"), methods(db));
            Envelope post = envelope(db.getConnection());
            assertEquals(restored.syncId(), post.task());
            String body = new String(post.body(), StandardCharsets.UTF_8);
            assertTrue(body.contains("\"created_at\":\"" + originalCreatedAt + "\""), body);
        }
    }

    private static int count(java.sql.Connection connection, String table) throws Exception {
        try (var statement = connection.createStatement();
             var result = statement.executeQuery("SELECT count(*) FROM " + table)) {
            assertTrue(result.next());
            return result.getInt(1);
        }
    }

    private static List<String> methods(DatabaseManager db) throws Exception {
        try (var statement = db.getConnection().createStatement();
             var result = statement.executeQuery("SELECT method FROM sync_outbox ORDER BY sequence")) {
            var methods = new java.util.ArrayList<String>();
            while (result.next()) {
                methods.add(result.getString(1));
            }
            return methods;
        }
    }

    private record Envelope(long sequence, long account, UUID task, UUID operation, byte[] body) {}

    private static Envelope envelope(java.sql.Connection connection) throws Exception {
        try (var statement = connection.createStatement();
             var result = statement.executeQuery(
                     "SELECT sequence, sync_account_id, task_uuid, operation_uuid, body FROM sync_outbox")) {
            assertTrue(result.next());
            var envelope = new Envelope(result.getLong(1), result.getLong(2), UUID.fromString(result.getString(3)),
                    UUID.fromString(result.getString(4)), result.getBytes(5));
            assertFalse(result.next());
            return envelope;
        }
    }
}
