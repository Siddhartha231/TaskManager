package com.daymark.persistence;

import com.daymark.domain.Priority;
import com.daymark.domain.Recurrence;
import com.daymark.domain.SuccessorIds;
import com.daymark.domain.Task;
import com.daymark.domain.TaskValidation;
import com.daymark.service.TaskService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class RemoteChangeApplierTest {

    @TempDir
    Path directory;

    @Test
    void appliesConfirmedInsertWithoutOutboxRowsAndSurvivesReopen() throws Exception {
        Path file = directory.resolve("remote-insert.db");
        String existing = file.toUri() + "?mode=rw";
        UUID remoteUuid = UUID.randomUUID();
        Task remoteTask = new Task(0, "  Remote task  ", "  notes  ", LocalDate.of(2026, 12, 10),
                Priority.HIGH, false, LocalDateTime.of(2026, 11, 29, 14, 30), Recurrence.WEEKLY, remoteUuid);
        long accountId;
        Task applied;

        try (DatabaseManager db = new DatabaseManager(file.toString())) {
            accountId = new AccountWorkspaceService(db).openAccount(
                    "https://daymark.example", UUID.randomUUID(), "alice");
            var applier = new RemoteChangeApplier(db, accountId);

            applied = applier.applyConfirmedTask(remoteTask);
            assertTrue(applied.id() > 0);
            assertEquals("Remote task", applied.title());
            assertEquals("notes", applied.description());
            assertEquals(0, outboxCount(db.getConnection()));

            var repo = new SyncingTaskRepository(db, accountId);
            assertEquals(List.of(applied), repo.findAll());
            assertFalse(repo.isProvisional(applied.id()));
        }

        try (DatabaseManager reopened = new DatabaseManager(existing)) {
            var repo = new SyncingTaskRepository(reopened, accountId);
            assertEquals(List.of(applied), repo.findAll());
            assertFalse(repo.isProvisional(applied.id()));
            assertEquals(0, outboxCount(reopened.getConnection()));
        }
    }

    @Test
    void appliesConfirmedUpdateReplacingProvisionalRowAndClearingProvisionalMarker() throws Exception {
        Path file = directory.resolve("remote-provisional.db");
        Clock utcClock = Clock.fixed(Instant.parse("2026-12-01T02:00:00Z"), ZoneOffset.UTC);

        try (DatabaseManager db = new DatabaseManager(file.toString())) {
            long accountId = new AccountWorkspaceService(db).openAccount(
                    "https://daymark.example", UUID.randomUUID(), "alice");
            var repo = new SyncingTaskRepository(db, accountId);
            var service = new TaskService(repo, utcClock);

            Task parent = service.createTask("Water plants", "fern", LocalDate.of(2026, 11, 29),
                    Priority.HIGH, Recurrence.DAILY);
            service.markDone(parent.id());
            clearOutbox(db.getConnection());

            Task provisional = service.getAllTasks().get(1);
            UUID successorUuid = SuccessorIds.forParent(parent.syncId());
            assertEquals(successorUuid, provisional.syncId());
            assertTrue(repo.isProvisional(provisional.id()));

            Task confirmedFromServer = new Task(0, "Water plants confirmed", null,
                    LocalDate.of(2026, 12, 2), Priority.MEDIUM, false,
                    LocalDateTime.of(2026, 12, 1, 2, 0, 5), Recurrence.DAILY, successorUuid);

            Task updated = new RemoteChangeApplier(db, accountId).applyConfirmedTask(confirmedFromServer);

            assertEquals(provisional.id(), updated.id());
            assertEquals(0, outboxCount(db.getConnection()));
            assertFalse(repo.isProvisional(updated.id()));
            assertTrue(repo.provisionalTaskIds().isEmpty());

            Task loaded = repo.findById(provisional.id());
            assertEquals("Water plants confirmed", loaded.title());
            assertNull(loaded.description());
            assertEquals(LocalDate.of(2026, 12, 2), loaded.dueDate());
            assertEquals(Priority.MEDIUM, loaded.priority());
            assertEquals(LocalDateTime.of(2026, 12, 1, 2, 0, 5), loaded.createdAt());
        }
    }

    @Test
    void appliesServerDeletionHidingRowWithoutOutboxRowsAndIsIdempotent() throws Exception {
        Path file = directory.resolve("remote-delete.db");
        try (DatabaseManager db = new DatabaseManager(file.toString())) {
            long accountId = new AccountWorkspaceService(db).openAccount(
                    "https://daymark.example", UUID.randomUUID(), "alice");
            var applier = new RemoteChangeApplier(db, accountId);
            var repo = new SyncingTaskRepository(db, accountId);

            Task inserted = applier.applyConfirmedTask(new Task(0, "Server task", null, null,
                    Priority.LOW, false, LocalDateTime.of(2026, 11, 29, 9, 0), Recurrence.NONE, UUID.randomUUID()));
            assertEquals(1, repo.findAll().size());

            applier.applyServerDeletion(inserted.syncId());
            assertTrue(repo.findAll().isEmpty());
            assertNull(repo.findById(inserted.id()));
            assertEquals(0, outboxCount(db.getConnection()));

            // Deleting an already-hidden or missing UUID is a safe no-op.
            applier.applyServerDeletion(inserted.syncId());
            applier.applyServerDeletion(UUID.randomUUID());
            assertEquals(0, outboxCount(db.getConnection()));
        }
    }

    @Test
    void validatesTitleAndDueDateRangeAndRefusesInvalidData() throws Exception {
        try (DatabaseManager db = new DatabaseManager(":memory:")) {
            long accountId = new AccountWorkspaceService(db).openAccount(
                    "https://daymark.example", UUID.randomUUID(), "alice");
            var applier = new RemoteChangeApplier(db, accountId);
            var repo = new SyncingTaskRepository(db, accountId);
            LocalDateTime created = LocalDateTime.of(2026, 11, 30, 10, 0);

            assertThrows(IllegalArgumentException.class, () -> applier.applyConfirmedTask(null));
            assertThrows(IllegalArgumentException.class, () -> applier.applyServerDeletion(null));
            assertThrows(IllegalArgumentException.class, () -> applier.applyConfirmedTask(
                    new Task(0, "   ", null, null, Priority.MEDIUM, false, created, Recurrence.NONE)));
            assertThrows(IllegalArgumentException.class, () -> applier.applyConfirmedTask(
                    new Task(0, "x".repeat(101), null, null, Priority.MEDIUM, false, created, Recurrence.NONE)));

            IllegalArgumentException lowDate = assertThrows(IllegalArgumentException.class, () -> applier.applyConfirmedTask(
                    new Task(0, "Too early", null, LocalDate.of(0, 12, 31), Priority.MEDIUM, false, created, Recurrence.NONE)));
            assertEquals(TaskValidation.DUE_DATE_OUT_OF_RANGE_MESSAGE, lowDate.getMessage());

            IllegalArgumentException highDate = assertThrows(IllegalArgumentException.class, () -> applier.applyConfirmedTask(
                    new Task(0, "Too late", null, LocalDate.of(10000, 1, 1), Priority.MEDIUM, false, created, Recurrence.NONE)));
            assertEquals(TaskValidation.DUE_DATE_OUT_OF_RANGE_MESSAGE, highDate.getMessage());

            assertThrows(IllegalArgumentException.class, () -> applier.applyConfirmedTask(
                    new Task(0, "Missing priority", null, null, null, false, created, Recurrence.NONE)));
            assertThrows(IllegalArgumentException.class, () -> applier.applyConfirmedTask(
                    new Task(0, "Missing recurrence", null, null, Priority.LOW, false, created, null)));
            assertThrows(IllegalArgumentException.class, () -> applier.applyConfirmedTask(
                    new Task(0, "Missing createdAt", null, null, Priority.LOW, false, null, Recurrence.NONE)));

            assertTrue(repo.findAll().isEmpty());
            assertEquals(0, outboxCount(db.getConnection()));
        }
    }

    @Test
    void staysScopedToItsAccount() throws Exception {
        try (DatabaseManager db = new DatabaseManager(":memory:")) {
            var accounts = new AccountWorkspaceService(db);
            long accountOne = accounts.openAccount("https://daymark.example", UUID.randomUUID(), "alice");
            long accountTwo = accounts.openAccount("https://daymark.example", UUID.randomUUID(), "bob");

            var applierOne = new RemoteChangeApplier(db, accountOne);
            var applierTwo = new RemoteChangeApplier(db, accountTwo);
            var repoOne = new SyncingTaskRepository(db, accountOne);
            var repoTwo = new SyncingTaskRepository(db, accountTwo);

            Task aliceTask = applierOne.applyConfirmedTask(new Task(0, "Alice task", null,
                    LocalDate.of(2026, 12, 1), Priority.HIGH, false,
                    LocalDateTime.of(2026, 11, 30, 10, 0), Recurrence.NONE, UUID.randomUUID()));

            // Account two deleting Alice's UUID hides nothing in Alice's workspace.
            applierTwo.applyServerDeletion(aliceTask.syncId());
            assertEquals(List.of(aliceTask), repoOne.findAll());

            // Account two can hold the same UUID independently without touching Alice's task.
            Task bobWithSharedUuid = applierTwo.applyConfirmedTask(aliceTask.withTitle("Bob copy"));
            assertNotEquals(aliceTask.id(), bobWithSharedUuid.id());
            assertEquals(aliceTask.syncId(), bobWithSharedUuid.syncId());
            assertEquals(List.of(aliceTask), repoOne.findAll());
            assertEquals(List.of(bobWithSharedUuid), repoTwo.findAll());
            applierTwo.applyServerDeletion(bobWithSharedUuid.syncId());
            assertEquals(List.of(aliceTask), repoOne.findAll());
            assertTrue(repoTwo.findAll().isEmpty());

            // Account two applying its own remote task and deletion affects only account two.
            Task bobTask = applierTwo.applyConfirmedTask(new Task(0, "Bob task", null,
                    null, Priority.LOW, false, LocalDateTime.of(2026, 11, 30, 11, 0), Recurrence.NONE, UUID.randomUUID()));
            assertEquals(List.of(bobTask), repoTwo.findAll());
            assertEquals(List.of(aliceTask), repoOne.findAll());

            applierTwo.applyServerDeletion(bobTask.syncId());
            assertTrue(repoTwo.findAll().isEmpty());
            assertEquals(List.of(aliceTask), repoOne.findAll());
            assertEquals(0, outboxCount(db.getConnection()));
        }
    }

    private static void clearOutbox(Connection connection) throws Exception {
        try (Statement stmt = connection.createStatement()) {
            stmt.execute("DELETE FROM sync_outbox");
        }
    }

    private static int outboxCount(Connection connection) throws Exception {
        try (Statement stmt = connection.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT count(*) FROM sync_outbox")) {
            assertTrue(rs.next());
            return rs.getInt(1);
        }
    }
}
