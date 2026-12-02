package com.daymark.persistence;

import com.daymark.domain.Priority;
import com.daymark.domain.Recurrence;
import com.daymark.domain.SuccessorIds;
import com.daymark.domain.SyncLimits;
import com.daymark.domain.Task;
import com.daymark.io.CsvTasks;
import com.daymark.service.TaskService;
import com.daymark.sync.OutboxOperation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class SyncingTaskRepositoryTest {
    @TempDir Path directory;

    @Test
    void taskAndEnvelopeRollBackTogetherAndCommittedRowsSurviveReopen() throws Exception {
        Path file = directory.resolve(DatabaseManager.DATABASE_NAME);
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
    void recurrenceCreatesOneUuidV5LocalNextOccurrenceWithoutPostAndHandlesTogglesEditsDeletesUndo()
            throws Exception {
        // 2026-12-01T02:00Z is 2026-11-30T21:00 in America/New_York: the local date decides the next
        // occurrence and travels with the PUT, while the creation time stays in UTC.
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
            String putBody = new String(parentPut.body(), StandardCharsets.UTF_8);
            assertTrue(putBody.contains("\"done\":true"), putBody);
            assertTrue(putBody.contains("\"completion_local_date\":\"2026-11-30\""), putBody);

            List<Task> all = service.getAllTasks();
            assertEquals(2, all.size());
            Task next = all.get(1);
            UUID expectedSuccessorUuid = SuccessorIds.forParent(parent.syncId());
            assertEquals(expectedSuccessorUuid, next.syncId());
            assertEquals("Water plants", next.title());
            assertEquals("fern", next.description());
            assertEquals(LocalDate.of(2026, 11, 30), next.dueDate());
            assertEquals(LocalDateTime.of(2026, 12, 1, 2, 0), next.createdAt());
            assertEquals(Priority.HIGH, next.priority());
            assertEquals(Recurrence.DAILY, next.recurrence());
            assertFalse(next.done());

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
    void recurrenceOutOfRangeNextDateRefusesCompletionAndQueuesNothing() throws Exception {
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
    void undoQueuesOnePostWithOriginalCreatedAt() throws Exception {
        try (DatabaseManager db = new DatabaseManager(":memory:")) {
            long account = new AccountWorkspaceService(db).openAccount("https://daymark.example",
                    UUID.randomUUID(), "owner");
            var repository = new SyncingTaskRepository(db, account);
            var service = new TaskService(repository);
            LocalDateTime originalCreatedAt = LocalDateTime.of(2024, 5, 6, 7, 8, 9);
            Task saved = repository.insert(new Task(0, "Normal task", "notes", LocalDate.of(2026, 12, 1),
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

    @Test
    void atomicRollbackPerMutationPathLeavesTablesUnchangedAndRetrySucceeds() throws Exception {
        Path file = directory.resolve("atomic-rollback-paths.db");
        String existing = file.toUri() + "?mode=rw";
        Clock utcClock = Clock.fixed(Instant.parse("2026-11-30T12:00:00Z"), ZoneOffset.UTC);
        long account;
        DbSnapshot finalExpected;

        try (DatabaseManager db = new DatabaseManager(file.toString())) {
            account = new AccountWorkspaceService(db).openAccount("https://daymark.example",
                    UUID.randomUUID(), "alice");
            var repo = new SyncingTaskRepository(db, account);
            var service = new TaskService(repo, utcClock);

            assertProbeTriggerRollsBackAndRetrySucceeds(db, existing, () ->
                    service.createTask("Created task", "notes", LocalDate.of(2026, 12, 1),
                            Priority.HIGH, Recurrence.DAILY));
            Task created = service.getAllTasks().getFirst();

            assertProbeTriggerRollsBackAndRetrySucceeds(db, existing, () ->
                    service.quickAdd("Quick task due tomorrow !low"));
            assertEquals(2, service.getAllTasks().size());

            assertProbeTriggerRollsBackAndRetrySucceeds(db, existing, () ->
                    service.updateTask(created.withTitle("Updated task")));
            assertEquals("Updated task", repo.findById(created.id()).title());

            assertProbeTriggerRollsBackAndRetrySucceeds(db, existing, () ->
                    service.markDone(created.id()));
            assertTrue(repo.findById(created.id()).done());
            assertEquals(3, service.getAllTasks().size());

            assertProbeTriggerRollsBackAndRetrySucceeds(db, existing, () ->
                    service.markUndone(created.id()));
            assertFalse(repo.findById(created.id()).done());

            Task quickTask = service.getAllTasks().get(1);
            assertProbeTriggerRollsBackAndRetrySucceeds(db, existing, () ->
                    service.deleteTask(quickTask.id()));
            assertNull(repo.findById(quickTask.id()));
            assertTrue(service.canUndoDelete());

            DbSnapshot beforeUndo = snapshot(db.getConnection());
            try (Statement stmt = db.getConnection().createStatement()) {
                stmt.execute("CREATE TRIGGER probe BEFORE INSERT ON sync_outbox BEGIN SELECT RAISE(ABORT,'probe'); END");
            }
            try {
                assertThrows(IllegalStateException.class, service::undoDelete);
                assertEquals(beforeUndo, snapshot(db.getConnection()));
                try (Connection observer = DriverManager.getConnection("jdbc:sqlite:" + existing)) {
                    assertEquals(beforeUndo, snapshot(observer));
                }
                assertTrue(service.canUndoDelete());
            } finally {
                try (Statement stmt = db.getConnection().createStatement()) {
                    stmt.execute("DROP TRIGGER IF EXISTS probe");
                }
            }
            Task restored = service.undoDelete();
            assertNotNull(restored);
            assertFalse(service.canUndoDelete());
            assertNotEquals(beforeUndo, snapshot(db.getConnection()));
            finalExpected = snapshot(db.getConnection());
        }

        try (DatabaseManager reopened = new DatabaseManager(existing)) {
            assertEquals(finalExpected, snapshot(reopened.getConnection()));
        }
    }

    @Test
    void nextOccurrenceInsertFailureRollsBackParentCompletionAndPut() throws Exception {
        Path file = directory.resolve("next-occurrence-failure.db");
        String existing = file.toUri() + "?mode=rw";
        Clock utcClock = Clock.fixed(Instant.parse("2026-11-30T12:00:00Z"), ZoneOffset.UTC);

        try (DatabaseManager db = new DatabaseManager(file.toString())) {
            long account = new AccountWorkspaceService(db).openAccount("https://daymark.example",
                    UUID.randomUUID(), "alice");
            var repo = new SyncingTaskRepository(db, account);
            var service = new TaskService(repo, utcClock);
            Task parent = service.createTask("Repeat daily", null, LocalDate.of(2026, 11, 30),
                    Priority.MEDIUM, Recurrence.DAILY);

            DbSnapshot before = snapshot(db.getConnection());
            try (Statement stmt = db.getConnection().createStatement()) {
                stmt.execute("CREATE TRIGGER abort_next_occurrence BEFORE INSERT ON task_rows "
                        + "BEGIN SELECT RAISE(ABORT, 'next occurrence failed'); END");
            }
            try {
                assertThrows(IllegalStateException.class, () -> service.markDone(parent.id()));
                assertEquals(before, snapshot(db.getConnection()));
                try (Connection observer = DriverManager.getConnection("jdbc:sqlite:" + existing)) {
                    assertEquals(before, snapshot(observer));
                }
                assertFalse(repo.findById(parent.id()).done());
            } finally {
                try (Statement stmt = db.getConnection().createStatement()) {
                    stmt.execute("DROP TRIGGER IF EXISTS abort_next_occurrence");
                }
            }

            service.markDone(parent.id());
            assertTrue(repo.findById(parent.id()).done());
            assertEquals(2, service.getAllTasks().size());
            assertEquals(List.of("POST", "PUT"), methods(db));
        }
    }

    @Test
    void quickAddQueuesOnePostWithParsedFields() throws Exception {
        Path file = directory.resolve("quick-add.db");
        String existing = file.toUri() + "?mode=rw";
        Clock utcClock = Clock.fixed(Instant.parse("2026-11-30T09:15:00Z"), ZoneOffset.UTC);
        long account;
        Task created;

        try (DatabaseManager db = new DatabaseManager(file.toString())) {
            account = new AccountWorkspaceService(db).openAccount("https://daymark.example",
                    UUID.randomUUID(), "alice");
            var service = new TaskService(new SyncingTaskRepository(db, account), utcClock);

            created = service.quickAdd("essay due tomorrow !high");
            assertEquals("essay", created.title());
            assertEquals(LocalDate.of(2026, 12, 1), created.dueDate());
            assertEquals(Priority.HIGH, created.priority());
            assertEquals(Recurrence.NONE, created.recurrence());
            assertFalse(created.done());

            assertEquals(List.of("POST"), methods(db));
            Envelope post = envelope(db.getConnection());
            assertEquals(account, post.account());
            assertEquals(created.syncId(), post.task());
            String body = new String(post.body(), StandardCharsets.UTF_8);
            assertTrue(body.contains("\"title\":\"essay\""), body);
            assertTrue(body.contains("\"due_date\":\"2026-12-01\""), body);
            assertTrue(body.contains("\"priority\":\"HIGH\""), body);
            assertTrue(body.contains("\"recurrence\":\"NONE\""), body);
            assertTrue(body.contains("\"done\":false"), body);
        }

        try (DatabaseManager reopened = new DatabaseManager(existing)) {
            assertEquals(List.of(created), new SyncingTaskRepository(reopened, account).findAll());
            assertEquals(1, count(reopened.getConnection(), "sync_outbox"));
        }
    }

    @Test
    void accountCsvImportStopsOnSecondOutboxErrorAndImportsDoneRowWithoutSuccessor() throws Exception {
        Path file = directory.resolve("account-csv-import.db");
        String existing = file.toUri() + "?mode=rw";
        long account;

        try (DatabaseManager db = new DatabaseManager(file.toString())) {
            account = new AccountWorkspaceService(db).openAccount("https://daymark.example",
                    UUID.randomUUID(), "alice");
            var repo = new SyncingTaskRepository(db, account);
            var service = new TaskService(repo);

            List<Task> csvRows = CsvTasks.fromCsv("""
                    title,description,due_date,priority,done,recurrence
                    Row one,first,2026-12-01,HIGH,false,NONE
                    Row two,second,2026-12-02,MEDIUM,false,NONE
                    Row three,third,2026-12-03,LOW,false,NONE
                    """);

            try (Statement stmt = db.getConnection().createStatement()) {
                stmt.execute("""
                        CREATE TRIGGER abort_second_outbox BEFORE INSERT ON sync_outbox
                        WHEN (SELECT count(*) FROM sync_outbox) >= 1
                        BEGIN
                            SELECT RAISE(ABORT, 'second outbox failed');
                        END
                        """);
            }
            TaskService.ImportResult partial;
            try {
                partial = service.importTasks(csvRows);
            } finally {
                try (Statement stmt = db.getConnection().createStatement()) {
                    stmt.execute("DROP TRIGGER IF EXISTS abort_second_outbox");
                }
            }

            assertEquals(1, partial.imported());
            assertEquals(2, partial.skipped());
            assertEquals(2, partial.rejected().get(0).row());
            assertEquals("Row two", partial.rejected().get(0).title());
            assertTrue(partial.rejected().get(0).reason().contains("database"), partial.rejected().get(0).reason());
            assertEquals(3, partial.rejected().get(1).row());
            assertEquals("Row three", partial.rejected().get(1).title());
            assertEquals("Import stopped after a database error.", partial.rejected().get(1).reason());

            assertEquals(1, service.getAllTasks().size());
            Task firstImported = service.getAllTasks().getFirst();
            assertEquals("Row one", firstImported.title());
            assertEquals(List.of("POST"), methods(db));
            assertNotEquals(csvRows.getFirst().syncId(), firstImported.syncId());
            assertEquals(firstImported.syncId(), envelope(db.getConnection()).task());
            assertEquals(1, count(db.getConnection(), "task_rows"));
            assertEquals(1, count(db.getConnection(), "sync_outbox_delivery"));

            List<Task> doneRow = CsvTasks.fromCsv("""
                    title,description,due_date,priority,done,recurrence
                    Already done,,2026-12-05,LOW,true,DAILY
                    """);
            TaskService.ImportResult doneResult = service.importTasks(doneRow);
            assertEquals(1, doneResult.imported());
            assertEquals(0, doneResult.skipped());
            assertEquals(2, service.getAllTasks().size());
            Task importedDone = service.getAllTasks().get(1);
            assertTrue(importedDone.done());
            assertEquals(Recurrence.DAILY, importedDone.recurrence());
            assertNotEquals(doneRow.getFirst().syncId(), importedDone.syncId());
            assertEquals(List.of("POST", "POST"), methods(db));
            List<Envelope> queued = envelopes(db.getConnection(), account);
            assertEquals(List.of(firstImported.syncId(), importedDone.syncId()),
                    queued.stream().map(Envelope::task).toList());
            String body = new String(queued.getLast().body(), StandardCharsets.UTF_8);
            assertTrue(body.contains("\"done\":true"), body);
            assertFalse(body.contains("completion_local_date"), body);
        }

        try (DatabaseManager reopened = new DatabaseManager(existing)) {
            List<Task> saved = new SyncingTaskRepository(reopened, account).findAll();
            assertEquals(List.of("Row one", "Already done"), saved.stream().map(Task::title).toList());
            assertEquals(saved.stream().map(Task::syncId).toList(),
                    envelopes(reopened.getConnection(), account).stream().map(Envelope::task).toList());
        }
    }

    @Test
    void outboxRowsAreImmutableAndSubsequentEditsPreserveOriginalPostBytes() throws Exception {
        Path file = directory.resolve("outbox-immutable.db");
        try (DatabaseManager db = new DatabaseManager(file.toString())) {
            long account = new AccountWorkspaceService(db).openAccount("https://daymark.example",
                    UUID.randomUUID(), "alice");
            var service = new TaskService(new SyncingTaskRepository(db, account));

            Task created = service.createTask("Original", "v1", LocalDate.of(2026, 12, 1), Priority.MEDIUM);
            Envelope originalPost = envelope(db.getConnection());

            SQLException updateError = assertThrows(SQLException.class, () -> {
                try (PreparedStatement ps = db.getConnection().prepareStatement(
                        "UPDATE sync_outbox SET body = ? WHERE sequence = ?")) {
                    ps.setBytes(1, "{\"tampered\":true}".getBytes(StandardCharsets.UTF_8));
                    ps.setLong(2, originalPost.sequence());
                    ps.executeUpdate();
                }
            });
            assertTrue(updateError.getMessage().contains("immutable"), updateError.getMessage());

            service.updateTask(created.withTitle("Edited"));
            List<Envelope> afterEdit = envelopes(db.getConnection(), account);
            assertEquals(2, afterEdit.size());
            assertEquals(originalPost.sequence(), afterEdit.get(0).sequence());
            assertEquals(originalPost.operation(), afterEdit.get(0).operation());
            assertArrayEquals(originalPost.body(), afterEdit.get(0).body());
            assertEquals(List.of("POST", "PUT"), methods(db));
        }
    }

    @Test
    void provisionalMarkerPersistsAcrossEditsClearsOnUndoAndNeverDuplicatesOnReopen() throws Exception {
        Path file = directory.resolve("provisional-marker.db");
        String existing = file.toUri() + "?mode=rw";
        Clock utcClock = Clock.fixed(Instant.parse("2026-12-01T02:00:00Z"), ZoneOffset.UTC);
        long account;
        int restoredId;

        try (DatabaseManager db = new DatabaseManager(file.toString())) {
            account = new AccountWorkspaceService(db).openAccount("https://daymark.example",
                    UUID.randomUUID(), "alice");
            var repo = new SyncingTaskRepository(db, account);
            var service = new TaskService(repo, utcClock);

            Task parent = service.createTask("Water plants", null, LocalDate.of(2026, 11, 29),
                    Priority.HIGH, Recurrence.DAILY);
            service.markDone(parent.id());

            Task next = service.getAllTasks().get(1);
            assertFalse(repo.isProvisional(parent.id()));
            assertTrue(repo.isProvisional(next.id()));
            assertTrue(repo.provisionalTaskIds().contains(next.id()));
            assertEquals(parent.syncId().toString(), provisionalOfColumn(db.getConnection(), next.id()));

            Task editedNext = service.updateTask(next.withTitle("Water indoor plants"));
            assertTrue(repo.isProvisional(editedNext.id()));
            assertEquals(parent.syncId().toString(), provisionalOfColumn(db.getConnection(), editedNext.id()));

            service.markUndone(parent.id());
            service.markDone(parent.id());
            assertEquals(2, service.getAllTasks().size());

            service.deleteTask(editedNext.id());
            service.markUndone(parent.id());
            service.markDone(parent.id());
            assertEquals(1, service.getAllTasks().size());

            Task restored = service.undoDelete();
            restoredId = restored.id();
            assertNotEquals(next.syncId(), restored.syncId());
            assertFalse(repo.isProvisional(restoredId));
            assertFalse(repo.provisionalTaskIds().contains(restoredId));
            assertNull(provisionalOfColumn(db.getConnection(), restoredId));
        }

        try (DatabaseManager reopened = new DatabaseManager(existing)) {
            var repo = new SyncingTaskRepository(reopened, account);
            assertFalse(repo.isProvisional(restoredId));
            assertTrue(repo.provisionalTaskIds().isEmpty());
        }
    }

    @Test
    void nestedCsvImportRollsBackFailedRowWithoutLeavingTaskOrOutboxLeak() throws Exception {
        try (DatabaseManager db = new DatabaseManager(":memory:")) {
            long account = new AccountWorkspaceService(db).openAccount("https://daymark.example",
                    UUID.randomUUID(), "alice");
            var repo = new SyncingTaskRepository(db, account);
            var service = new TaskService(repo);
            List<Task> csvRows = CsvTasks.fromCsv("""
                    title,description,due_date,priority,done,recurrence
                    Row one,first,2026-12-01,HIGH,false,NONE
                    Row two,second,2026-12-02,MEDIUM,false,NONE
                    """);

            try (Statement stmt = db.getConnection().createStatement()) {
                stmt.execute("""
                        CREATE TRIGGER abort_second_outbox BEFORE INSERT ON sync_outbox
                        WHEN (SELECT count(*) FROM sync_outbox) >= 1
                        BEGIN
                            SELECT RAISE(ABORT, 'second outbox failed');
                        END
                        """);
            }
            TaskService.ImportResult result;
            try {
                result = db.write(() -> service.importTasks(csvRows));
            } finally {
                try (Statement stmt = db.getConnection().createStatement()) {
                    stmt.execute("DROP TRIGGER IF EXISTS abort_second_outbox");
                }
            }

            assertEquals(1, result.imported());
            assertEquals(1, result.skipped());
            assertEquals(2, result.rejected().getFirst().row());
            assertEquals(List.of("Row one"), repo.findAll().stream().map(Task::title).toList());
            assertEquals(1, count(db.getConnection(), "task_rows"));
            assertEquals(1, count(db.getConnection(), "sync_outbox"));
            assertEquals(1, count(db.getConnection(), "sync_outbox_delivery"));
            assertEquals(repo.findAll().getFirst().syncId(), envelope(db.getConnection()).task());
        }
    }

    @Test
    void taskUuidUniquenessIsScopedPerAccountAndRejectsDuplicatesWithinOneAccount() throws Exception {
        try (DatabaseManager db = new DatabaseManager(":memory:")) {
            var accounts = new AccountWorkspaceService(db);
            long accountOne = accounts.openAccount("https://daymark.example", UUID.randomUUID(), "alice");
            long accountTwo = accounts.openAccount("https://daymark.example", UUID.randomUUID(), "bob");
            var applierOne = new RemoteChangeApplier(db, accountOne);
            var applierTwo = new RemoteChangeApplier(db, accountTwo);
            var repoOne = new SyncingTaskRepository(db, accountOne);
            var repoTwo = new SyncingTaskRepository(db, accountTwo);

            UUID sharedUuid = UUID.randomUUID();
            Task one = new Task(0, "Shared UUID in account 1", null, null, Priority.MEDIUM, false,
                    LocalDateTime.of(2026, 12, 1, 10, 0), Recurrence.NONE, sharedUuid);
            Task two = new Task(0, "Shared UUID in account 2", null, null, Priority.HIGH, false,
                    LocalDateTime.of(2026, 12, 1, 11, 0), Recurrence.NONE, sharedUuid);

            Task savedOne = applierOne.applyConfirmedTask(one);
            Task savedTwo = applierTwo.applyConfirmedTask(two);
            assertNotEquals(savedOne.id(), savedTwo.id());
            assertEquals(sharedUuid, savedOne.syncId());
            assertEquals(sharedUuid, savedTwo.syncId());
            assertEquals(List.of(savedOne), repoOne.findAll());
            assertEquals(List.of(savedTwo), repoTwo.findAll());

            assertThrows(IllegalStateException.class, () -> repoOne.insert(one.withTitle("Duplicate in account 1")));
            assertEquals(List.of(savedOne), repoOne.findAll());
            assertEquals(0, count(db.getConnection(), "sync_outbox"));
        }
    }

    @Test
    void insertProvisionalSuccessorValidatesParentOwnershipCompletionAndUuid() throws Exception {
        try (DatabaseManager db = new DatabaseManager(":memory:")) {
            var accounts = new AccountWorkspaceService(db);
            long accountOne = accounts.openAccount("https://daymark.example", UUID.randomUUID(), "alice");
            long accountTwo = accounts.openAccount("https://daymark.example", UUID.randomUUID(), "bob");
            var repoOne = new SyncingTaskRepository(db, accountOne);
            var repoTwo = new SyncingTaskRepository(db, accountTwo);
            var serviceOne = new TaskService(repoOne);

            Task undoneParent = serviceOne.createTask("Not done yet", null, LocalDate.of(2026, 12, 1),
                    Priority.MEDIUM, Recurrence.DAILY);
            Task validSuccessorShape = new Task(0, "Next", null, LocalDate.of(2026, 12, 2),
                    Priority.MEDIUM, false, LocalDateTime.of(2026, 12, 1, 12, 0), Recurrence.DAILY,
                    SuccessorIds.forParent(undoneParent.syncId()));
            assertThrows(IllegalArgumentException.class,
                    () -> repoOne.insertProvisionalSuccessor(undoneParent, validSuccessorShape));

            Task missingParent = new Task(999, "Missing", null, null, Priority.LOW, true,
                    LocalDateTime.of(2026, 12, 1, 12, 0), Recurrence.DAILY, UUID.randomUUID());
            assertThrows(IllegalArgumentException.class, () -> repoOne.insertProvisionalSuccessor(
                    missingParent, validSuccessorShape.withTitle("Next")
                            .withDone(false)));

            Task wrongUuidSuccessor = new Task(0, "Wrong UUID", null, LocalDate.of(2026, 12, 2),
                    Priority.MEDIUM, false, LocalDateTime.of(2026, 12, 1, 12, 0), Recurrence.DAILY,
                    UUID.randomUUID());
            serviceOne.markDone(undoneParent.id());
            Task doneParent = repoOne.findById(undoneParent.id());
            assertThrows(IllegalArgumentException.class,
                    () -> repoOne.insertProvisionalSuccessor(doneParent, wrongUuidSuccessor));

            Task crossAccountSuccessor = new Task(0, "Cross account", null, LocalDate.of(2026, 12, 2),
                    Priority.MEDIUM, false, LocalDateTime.of(2026, 12, 1, 12, 0), Recurrence.DAILY,
                    SuccessorIds.forParent(doneParent.syncId()));
            assertThrows(IllegalArgumentException.class,
                    () -> repoTwo.insertProvisionalSuccessor(doneParent, crossAccountSuccessor));

            Task toDelete = serviceOne.createTask("Deleted parent", null, LocalDate.of(2026, 12, 1),
                    Priority.LOW, Recurrence.DAILY);
            repoOne.update(toDelete.withDone(true));
            repoOne.delete(toDelete.id());
            Task hiddenSuccessor = new Task(0, "From deleted", null, LocalDate.of(2026, 12, 2),
                    Priority.LOW, false, LocalDateTime.of(2026, 12, 1, 12, 0), Recurrence.DAILY,
                    SuccessorIds.forParent(toDelete.syncId()));
            assertThrows(IllegalArgumentException.class,
                    () -> repoOne.insertProvisionalSuccessor(toDelete.withDone(true), hiddenSuccessor));

            assertEquals(2, repoOne.findAll().size());
            assertTrue(repoTwo.findAll().isEmpty());
        }
    }

    @Test
    void oversizedCreateAndUpdateThrowIllegalArgumentExceptionAndLeaveTasksAndOutboxUnchanged() throws Exception {
        Path file = directory.resolve("oversized-mutations.db");
        String existing = file.toUri() + "?mode=rw";
        long account;
        DbSnapshot expectedAfterSeed;

        try (DatabaseManager db = new DatabaseManager(file.toString())) {
            account = new AccountWorkspaceService(db).openAccount("https://daymark.example",
                    UUID.randomUUID(), "alice");
            var repo = new SyncingTaskRepository(db, account);
            var service = new TaskService(repo);

            DbSnapshot emptySnapshot = snapshot(db.getConnection());
            String oversizedDescription = "a".repeat(SyncLimits.MAX_REQUEST_BYTES);
            assertThrows(IllegalArgumentException.class, () ->
                    service.createTask("Too large", oversizedDescription, null, Priority.MEDIUM));
            assertEquals(emptySnapshot, snapshot(db.getConnection()));
            assertTrue(service.getAllTasks().isEmpty());

            Task created = service.createTask("Valid task", "small", LocalDate.of(2026, 12, 1), Priority.MEDIUM);
            expectedAfterSeed = snapshot(db.getConnection());

            int putBase = OutboxOperation.fromTask("PUT", created.withDescription("x"))
                    .body().getBytes(StandardCharsets.UTF_8).length;
            String overLimitUpdateDescription = "x" + "a".repeat(SyncLimits.MAX_REQUEST_BYTES - putBase + 1);
            assertThrows(IllegalArgumentException.class, () ->
                    service.updateTask(created.withTitle("Should not save").withDescription(overLimitUpdateDescription)));

            assertEquals(expectedAfterSeed, snapshot(db.getConnection()));
            assertEquals(List.of(created), service.getAllTasks());
            try (Connection observer = DriverManager.getConnection("jdbc:sqlite:" + existing)) {
                assertEquals(expectedAfterSeed, snapshot(observer));
            }
        }

        try (DatabaseManager reopened = new DatabaseManager(existing)) {
            assertEquals(expectedAfterSeed, snapshot(reopened.getConnection()));
        }
    }

    @Test
    void csvImportRejectsOversizedRowAndContinuesImportingValidRows() throws Exception {
        try (DatabaseManager db = new DatabaseManager(":memory:")) {
            long account = new AccountWorkspaceService(db).openAccount("https://daymark.example",
                    UUID.randomUUID(), "alice");
            var service = new TaskService(new SyncingTaskRepository(db, account));
            String oversizedDescription = "a".repeat(SyncLimits.MAX_REQUEST_BYTES);
            List<Task> csvRows = CsvTasks.fromCsv("title,description,due_date,priority,done,recurrence\n"
                    + "Row one,first,2026-12-01,HIGH,false,NONE\n"
                    + "Oversized row," + oversizedDescription + ",2026-12-02,MEDIUM,false,NONE\n"
                    + "Row three,third,2026-12-03,LOW,false,NONE\n");

            TaskService.ImportResult result = service.importTasks(csvRows);

            assertEquals(2, result.imported());
            assertEquals(1, result.skipped());
            assertEquals(1, result.rejected().size());
            assertEquals(2, result.rejected().getFirst().row());
            assertEquals("Oversized row", result.rejected().getFirst().title());
            assertTrue(result.rejected().getFirst().reason().contains("2 MiB"),
                    result.rejected().getFirst().reason());

            assertEquals(List.of("Row one", "Row three"),
                    service.getAllTasks().stream().map(Task::title).toList());
            assertEquals(2, count(db.getConnection(), "task_rows"));
            assertEquals(2, count(db.getConnection(), "sync_outbox"));
            assertEquals(2, count(db.getConnection(), "sync_outbox_delivery"));
            assertEquals(List.of("POST", "POST"), methods(db));
        }
    }

    private void assertProbeTriggerRollsBackAndRetrySucceeds(
            DatabaseManager db, String existingUri, Runnable mutation) throws Exception {
        DbSnapshot before = snapshot(db.getConnection());
        try (Statement stmt = db.getConnection().createStatement()) {
            stmt.execute("CREATE TRIGGER probe BEFORE INSERT ON sync_outbox BEGIN SELECT RAISE(ABORT,'probe'); END");
        }
        try {
            assertThrows(IllegalStateException.class, mutation::run);
            assertEquals(before, snapshot(db.getConnection()));
            try (Connection observer = DriverManager.getConnection("jdbc:sqlite:" + existingUri)) {
                assertEquals(before, snapshot(observer));
            }
        } finally {
            try (Statement stmt = db.getConnection().createStatement()) {
                stmt.execute("DROP TRIGGER IF EXISTS probe");
            }
        }
        mutation.run();
        assertNotEquals(before, snapshot(db.getConnection()));
    }

    private static String provisionalOfColumn(Connection connection, int id) throws Exception {
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT provisional_of FROM task_rows WHERE id = ?")) {
            ps.setInt(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                return rs.getString(1);
            }
        }
    }

    private record TaskRowSnapshot(
            int id, String title, String description, String dueDate, String priority, int done,
            String createdAt, String recurrence, String syncId, long syncAccountId, int hidden,
            String provisionalOf) {}

    private record OutboxRowSnapshot(
            long sequence, long syncAccountId, String operationUuid, String taskUuid,
            String method, String requestPath, String bodyHex, int formatVersion) {}

    private record DeliveryRowSnapshot(long sequence, String state, String errorCode) {}

    private record DbSnapshot(
            List<TaskRowSnapshot> tasks,
            List<OutboxRowSnapshot> outbox,
            List<DeliveryRowSnapshot> delivery) {}

    private static DbSnapshot snapshot(Connection connection) throws Exception {
        List<TaskRowSnapshot> tasks = new ArrayList<>();
        try (Statement stmt = connection.createStatement();
             ResultSet rs = stmt.executeQuery(
                     "SELECT id, title, description, due_date, priority, done, created_at, recurrence, "
                             + "sync_id, sync_account_id, hidden, provisional_of "
                             + "FROM task_rows ORDER BY id")) {
            while (rs.next()) {
                tasks.add(new TaskRowSnapshot(
                        rs.getInt("id"),
                        rs.getString("title"),
                        rs.getString("description"),
                        rs.getString("due_date"),
                        rs.getString("priority"),
                        rs.getInt("done"),
                        rs.getString("created_at"),
                        rs.getString("recurrence"),
                        rs.getString("sync_id"),
                        rs.getLong("sync_account_id"),
                        rs.getInt("hidden"),
                        rs.getString("provisional_of")));
            }
        }
        List<OutboxRowSnapshot> outbox = new ArrayList<>();
        try (Statement stmt = connection.createStatement();
             ResultSet rs = stmt.executeQuery(
                     "SELECT sequence, sync_account_id, operation_uuid, task_uuid, method, "
                             + "request_path, body, format_version FROM sync_outbox ORDER BY sequence")) {
            while (rs.next()) {
                byte[] body = rs.getBytes("body");
                outbox.add(new OutboxRowSnapshot(
                        rs.getLong("sequence"),
                        rs.getLong("sync_account_id"),
                        rs.getString("operation_uuid"),
                        rs.getString("task_uuid"),
                        rs.getString("method"),
                        rs.getString("request_path"),
                        body == null ? null : HexFormat.of().formatHex(body),
                        rs.getInt("format_version")));
            }
        }
        List<DeliveryRowSnapshot> delivery = new ArrayList<>();
        try (Statement stmt = connection.createStatement();
             ResultSet rs = stmt.executeQuery(
                     "SELECT sequence, state, error_code FROM sync_outbox_delivery ORDER BY sequence")) {
            while (rs.next()) {
                delivery.add(new DeliveryRowSnapshot(
                        rs.getLong("sequence"),
                        rs.getString("state"),
                        rs.getString("error_code")));
            }
        }
        return new DbSnapshot(List.copyOf(tasks), List.copyOf(outbox), List.copyOf(delivery));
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
