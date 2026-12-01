package com.daymark.persistence;

import com.daymark.domain.Priority;
import com.daymark.domain.Recurrence;
import com.daymark.domain.SuccessorIds;
import com.daymark.domain.Task;
import com.daymark.service.TaskService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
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
    void restartPersistenceReopensSameAccountIdAndOutboxBytes() throws Exception {
        Path file = directory.resolve("restart.db");
        String existing = file.toUri() + "?mode=rw";
        UUID accountUuid = UUID.randomUUID();
        long initialAccountId;
        List<Envelope> beforeClose;
        List<Task> expectedTasks;

        try (DatabaseManager db = new DatabaseManager(file.toString())) {
            var accounts = new AccountWorkspaceService(db);
            initialAccountId = accounts.openAccount("https://daymark.example", accountUuid, "alice");
            var service = new TaskService(new SyncingTaskRepository(db, initialAccountId));
            Task created = service.createTask("Draft", "details", LocalDate.of(2026, 12, 2), Priority.HIGH);
            service.updateTask(created.withTitle("Draft v2"));
            expectedTasks = service.getAllTasks();
            beforeClose = envelopes(db.getConnection(), initialAccountId);
            assertEquals(2, beforeClose.size());
        }

        try (DatabaseManager reopened = new DatabaseManager(existing)) {
            var accounts = new AccountWorkspaceService(reopened);
            long reopenedAccountId = accounts.openAccount("https://DAYMARK.example:443", accountUuid, "alice-new");
            assertEquals(initialAccountId, reopenedAccountId);
            var repo = new SyncingTaskRepository(reopened, reopenedAccountId);
            assertEquals(expectedTasks, repo.findAll());

            List<Envelope> afterReopen = envelopes(reopened.getConnection(), reopenedAccountId);
            assertEquals(beforeClose.size(), afterReopen.size());
            for (int i = 0; i < beforeClose.size(); i++) {
                assertEquals(beforeClose.get(i).sequence(), afterReopen.get(i).sequence());
                assertEquals(beforeClose.get(i).operation(), afterReopen.get(i).operation());
                assertEquals(beforeClose.get(i).task(), afterReopen.get(i).task());
                assertArrayEquals(beforeClose.get(i).body(), afterReopen.get(i).body());
            }
        }
    }

    @Test
    void accountIsolationOriginIsolationAndQueuedWorkPerAccount() throws Exception {
        try (DatabaseManager db = new DatabaseManager(":memory:")) {
            var accounts = new AccountWorkspaceService(db);
            UUID uuidOne = UUID.randomUUID();
            UUID uuidTwo = UUID.randomUUID();

            long originOneAccountOne = accounts.openAccount("https://daymark.example", uuidOne, "alice");
            assertEquals(originOneAccountOne,
                    accounts.openAccount("HTTPS://DAYMARK.EXAMPLE:443", uuidOne, "alice-updated"));
            long originOneAccountTwo = accounts.openAccount("https://daymark.example", uuidTwo, "bob");
            long originTwoAccountOne = accounts.openAccount("https://second.example", uuidOne, "alice");

            assertNotEquals(originOneAccountOne, originOneAccountTwo);
            assertNotEquals(originOneAccountOne, originTwoAccountOne);
            assertNotEquals(originOneAccountTwo, originTwoAccountOne);

            long loopbackPort80 = accounts.openAccount("http://127.0.0.1:80", uuidOne, "alice");
            assertEquals(loopbackPort80, accounts.openAccount("http://127.0.0.1", uuidOne, "alice"));

            var serviceOne = new TaskService(new SyncingTaskRepository(db, originOneAccountOne));
            Task taskA = serviceOne.createTask("Alice on origin 1", null, null, Priority.HIGH);
            serviceOne.updateTask(taskA.withDone(true));

            // Switching to another account at the same origin or the same UUID at another origin hides Alice's tasks.
            var serviceTwo = new TaskService(new SyncingTaskRepository(db, originOneAccountTwo));
            assertTrue(serviceTwo.getAllTasks().isEmpty());
            var serviceOriginTwo = new TaskService(new SyncingTaskRepository(db, originTwoAccountOne));
            assertTrue(serviceOriginTwo.getAllTasks().isEmpty());

            Task taskB = serviceTwo.createTask("Bob on origin 1", null, null, Priority.LOW);
            Task taskC = serviceOriginTwo.createTask("Alice on origin 2", null, null, Priority.MEDIUM);

            // Switching back to Alice on origin 1 still shows only her tasks and preserves her outbox entries.
            assertEquals(List.of(taskA.withDone(true)), serviceOne.getAllTasks());
            assertEquals(List.of(taskB), serviceTwo.getAllTasks());
            assertEquals(List.of(taskC), serviceOriginTwo.getAllTasks());

            assertEquals(2, envelopes(db.getConnection(), originOneAccountOne).size());
            assertEquals(1, envelopes(db.getConnection(), originOneAccountTwo).size());
            assertEquals(1, envelopes(db.getConnection(), originTwoAccountOne).size());
        }
    }

    @Test
    void linkedRecurrenceCreatesOneUuidV5LocalNextOccurrenceWithoutPostAndHandlesTogglesEditsDeletesUndo()
            throws Exception {
        // 2026-12-01T02:00Z is 2026-11-30T21:00 in America/New_York: verifies UTC date/time is used.
        Clock nyClock = Clock.fixed(Instant.parse("2026-12-01T02:00:00Z"), ZoneId.of("America/New_York"));
        try (DatabaseManager db = new DatabaseManager(":memory:")) {
            long account = new AccountWorkspaceService(db).openAccount("https://daymark.example",
                    UUID.randomUUID(), "alice");
            var repo = new SyncingTaskRepository(db, account);
            var service = new TaskService(repo, nyClock);

            Task parent = service.createTask("Water plants", "fern", LocalDate.of(2026, 11, 29),
                    Priority.HIGH, Recurrence.DAILY);
            clearOutbox(db.getConnection());

            service.markDone(parent.id());

            // Only the parent PUT is queued; no POST for the local next occurrence.
            assertEquals(List.of("PUT"), methods(db));
            Envelope parentPut = envelope(db.getConnection());
            assertEquals(parent.syncId(), parentPut.task());

            List<Task> all = service.getAllTasks();
            assertEquals(2, all.size());
            Task next = all.get(1);
            UUID expectedSuccessorUuid = SuccessorIds.forParent(parent.syncId());
            assertEquals(expectedSuccessorUuid, next.syncId());
            assertEquals("Water plants", next.title());
            assertEquals("fern", next.description());
            assertEquals(LocalDate.of(2026, 12, 1), next.dueDate());
            assertEquals(LocalDateTime.of(2026, 12, 1, 2, 0), next.createdAt());
            assertEquals(Priority.HIGH, next.priority());
            assertEquals(Recurrence.DAILY, next.recurrence());
            assertFalse(next.done());
            assertNull(repo.uploadBlockReason(next.id()));

            // Undone/done toggle queues parent PUTs only and produces at most one successor.
            clearOutbox(db.getConnection());
            service.markUndone(parent.id());
            service.markDone(parent.id());
            assertEquals(List.of("PUT", "PUT"), methods(db));
            assertEquals(2, service.getAllTasks().size());

            // Later edits and deletes on the local successor queue normal PUT and DELETE (never POST).
            clearOutbox(db.getConnection());
            Task editedNext = service.updateTask(next.withTitle("Water all plants"));
            service.deleteTask(editedNext.id());
            assertEquals(List.of("PUT", "DELETE"), methods(db));
            List<Envelope> nextOps = envelopes(db.getConnection(), account);
            assertEquals(expectedSuccessorUuid, nextOps.get(0).task());
            assertEquals(expectedSuccessorUuid, nextOps.get(1).task());

            // Toggling parent undone/done after the successor was deleted still inserts nothing (hidden row counts).
            clearOutbox(db.getConnection());
            service.markUndone(parent.id());
            service.markDone(parent.id());
            assertEquals(List.of("PUT", "PUT"), methods(db));
            assertEquals(1, service.getAllTasks().size());

            // Undo of the deleted next occurrence restores with a fresh UUID and queues POST.
            clearOutbox(db.getConnection());
            Task restoredNext = service.undoDelete();
            assertNotNull(restoredNext);
            assertNotEquals(expectedSuccessorUuid, restoredNext.syncId());
            assertEquals(List.of("POST"), methods(db));
            assertEquals(restoredNext.syncId(), envelope(db.getConnection()).task());

            // Direct insertProvisionalSuccessor with an existing UUID in the account is a no-op.
            assertNull(repo.insertProvisionalSuccessor(parent, next));
        }
    }

    @Test
    void linkedRecurrenceOutOfRangeNextDateRefusesCompletionAndQueuesNothing() throws Exception {
        Clock utcClock = Clock.fixed(Instant.parse("9999-12-31T12:00:00Z"), ZoneOffset.UTC);
        try (DatabaseManager db = new DatabaseManager(":memory:")) {
            long account = new AccountWorkspaceService(db).openAccount("https://daymark.example",
                    UUID.randomUUID(), "alice");
            var service = new TaskService(new SyncingTaskRepository(db, account), utcClock);
            Task last = service.createTask("Last day", null, LocalDate.of(9999, 12, 31),
                    Priority.MEDIUM, Recurrence.DAILY);
            clearOutbox(db.getConnection());

            assertThrows(IllegalArgumentException.class, () -> service.markDone(last.id()));
            assertEquals(List.of(last), service.getAllTasks());
            assertEquals(0, count(db.getConnection(), "sync_outbox"));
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
            assertEquals(2, service.getAllTasks().size());
            service.deleteTask(task.id());
            Task restored = service.undoDelete();
            assertNotEquals(task.id(), restored.id());
            assertNotEquals(task.syncId(), restored.syncId());
            assertEquals(task.createdAt(), restored.createdAt());
            assertEquals(List.of("POST", "PUT", "PUT", "DELETE", "POST"), methods(db));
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
            clearOutbox(db.getConnection());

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

    private static void clearOutbox(Connection connection) throws Exception {
        try (Statement stmt = connection.createStatement()) {
            stmt.execute("DELETE FROM sync_outbox");
        }
    }

    private static int count(Connection connection, String table) throws Exception {
        try (var statement = connection.createStatement();
             var result = statement.executeQuery("SELECT count(*) FROM " + table)) {
            assertTrue(result.next());
            return result.getInt(1);
        }
    }

    private static List<String> methods(DatabaseManager db) throws Exception {
        try (var statement = db.getConnection().createStatement();
             var result = statement.executeQuery("SELECT method FROM sync_outbox ORDER BY sequence")) {
            var methods = new ArrayList<String>();
            while (result.next()) {
                methods.add(result.getString(1));
            }
            return methods;
        }
    }

    private record Envelope(long sequence, long account, UUID task, UUID operation, byte[] body) {}

    private static Envelope envelope(Connection connection) throws Exception {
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

    private static List<Envelope> envelopes(Connection connection, long accountId) throws Exception {
        List<Envelope> list = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT sequence, sync_account_id, task_uuid, operation_uuid, body "
                        + "FROM sync_outbox WHERE sync_account_id = ? ORDER BY sequence")) {
            statement.setLong(1, accountId);
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) {
                    list.add(new Envelope(result.getLong(1), result.getLong(2),
                            UUID.fromString(result.getString(3)),
                            UUID.fromString(result.getString(4)), result.getBytes(5)));
                }
            }
        }
        return list;
    }
}
