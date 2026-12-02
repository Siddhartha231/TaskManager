package com.daymark.persistence;

import com.daymark.domain.Priority;
import com.daymark.domain.Recurrence;
import com.daymark.domain.SuccessorIds;
import com.daymark.domain.Task;
import com.daymark.sync.ChangePage;
import com.daymark.sync.OutboxDeliveryClient.AckLiveTask;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static com.daymark.persistence.SQLiteChangePageStore.ApplyResult.APPLIED;
import static com.daymark.persistence.SQLiteChangePageStore.ApplyResult.SUPERSEDED;
import static com.daymark.persistence.SyncStorageFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

class SQLiteChangePageStoreTest {
    @TempDir Path temp;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void failedPageRollsBackAndLastCommittedPageSurvivesReopen(boolean failAtCursor) throws Exception {
        Path file = temp.resolve("page-rollback.db");
        Task first = task(UUID.randomUUID(), "First");
        Task second = task(UUID.randomUUID(), "Second");
        ChangePage next = page("through-three", event(live(first.withTitle("Updated first"), 2)),
                event(live(second, 3)));
        long account;
        int localId;
        var notifications = new AtomicInteger();
        try (DatabaseManager db = new DatabaseManager(file.toString())) {
            account = openAccount(db);
            var repo = new SyncingTaskRepository(db, account);
            var store = new SQLiteChangePageStore(db, () -> {
                assertFalse(db.inWriteTransaction());
                notifications.incrementAndGet();
            });
            assertEquals(APPLIED, store.applyPage(account, () -> true, null,
                    page("through-one", event(live(first, 1)))));
            localId = repo.findAll().getFirst().id();
            try (var statement = db.getConnection().createStatement()) {
                if (failAtCursor) {
                    statement.execute("""
                            CREATE TEMP TRIGGER fail_cursor BEFORE UPDATE OF pull_cursor ON sync_accounts
                            WHEN NEW.pull_cursor = 'through-three'
                              AND (SELECT title FROM task_rows WHERE sync_id = '%s') = 'Second'
                            BEGIN SELECT RAISE(ABORT, 'injected cursor write failure'); END
                            """.formatted(second.syncId()));
                } else {
                    statement.execute("""
                            CREATE TEMP TRIGGER fail_second BEFORE INSERT ON task_rows
                            WHEN NEW.sync_id = '%s'
                              AND (SELECT title FROM task_rows WHERE sync_id = '%s') = 'Updated first'
                            BEGIN SELECT RAISE(ABORT, 'injected second task failure'); END
                            """.formatted(second.syncId(), first.syncId()));
                }
            }
            var failure = assertThrows(IllegalStateException.class,
                    () -> store.applyPage(account, () -> true, "through-one", next));
            assertTrue(failure.getCause().getMessage().contains(failAtCursor
                    ? "injected cursor write failure" : "injected second task failure"));
            assertEquals(1, notifications.get());
        }
        try (DatabaseManager db = new DatabaseManager(file.toUri() + "?mode=rw")) {
            var store = new SQLiteChangePageStore(db, notifications::incrementAndGet);
            var repo = new SyncingTaskRepository(db, account);
            assertEquals("through-one", store.readCursor(account));
            assertEquals(List.of(first.withId(localId)), repo.findAll());
            assertEquals(1L, confirmedVersion(db, account, first.syncId()));
            assertNull(confirmedVersion(db, account, second.syncId()));

            assertEquals(APPLIED, store.applyPage(account, () -> true, "through-one", next));
            assertEquals("through-three", store.readCursor(account));
            assertEquals("Updated first", repo.findById(localId).title());
            assertEquals(3L, confirmedVersion(db, account, second.syncId()));
            assertEquals(2, notifications.get());
            assertEquals(new SQLiteOutboxStore.Counts(0, 0, 0), new SQLiteOutboxStore(db).counts(account));
        }
    }

    @Test
    void equalAndStaleSnapshotsLeaveTheProjectionAloneWhilePagesAdvanceTheCursor() throws Exception {
        try (DatabaseManager db = openDatabase()) {
            long account = openAccount(db);
            var repo = new SyncingTaskRepository(db, account);
            var outbox = new SQLiteOutboxStore(db);
            var notifications = new AtomicInteger();
            var store = new SQLiteChangePageStore(db, notifications::incrementAndGet);
            Task confirmed = repo.insert(task(UUID.randomUUID(), "Confirmed by push"));
            outbox.acknowledge(outbox.peek(account), new AckLiveTask(live(confirmed, 10)));
            var equal = page("ten", event(live(confirmed.withTitle("Equal version replay"), 10)));
            assertEquals(APPLIED, store.applyPage(account, () -> true, null, equal));
            assertEquals("ten", store.readCursor(account));
            assertEquals(SUPERSEDED, store.applyPage(account, () -> true, null, equal));
            assertEquals(APPLIED, store.applyPage(account, () -> true, "ten",
                    page("new-token", event(live(confirmed.withTitle("Stale"), 9)))));
            assertEquals("new-token", store.readCursor(account));
            assertEquals(confirmed, repo.findById(confirmed.id()));
            assertEquals(10L, confirmedVersion(db, account, confirmed.syncId()));
            assertEquals(0, notifications.get());
            assertNull(outbox.peek(account));
        }
    }

    @Test
    void emptyPollAndSupersededCursorAccountOrFenceNeverWriteTasks() throws Exception {
        try (DatabaseManager db = openDatabase()) {
            long account = openAccount(db);
            var notifications = new AtomicInteger();
            var store = new SQLiteChangePageStore(db, notifications::incrementAndGet);
            assertNull(store.readCursor(account));
            assertEquals(APPLIED, store.applyPage(account, () -> true, null, page("zero")));
            assertEquals(APPLIED, store.applyPage(account, () -> true, "zero", page("zero")));
            Task task = task(UUID.randomUUID(), "Ignored");
            var page = page("one", event(live(task, 1)));
            assertEquals(SUPERSEDED, store.applyPage(account, () -> true, null, page));
            assertEquals(SUPERSEDED, store.applyPage(account, () -> {
                assertTrue(db.inWriteTransaction());
                return false;
            }, "zero", page));
            assertEquals(SUPERSEDED, store.applyPage(account + 1, () -> true, null, page));
            assertEquals("zero", store.readCursor(account));
            assertNull(confirmedVersion(db, account, task.syncId()));
            assertTrue(new SyncingTaskRepository(db, account).findAll().isEmpty());
            assertEquals(0, notifications.get());
        }
    }

    @Test
    void pullsPreservePendingEditAndDeleteAndNeverCreateOutboxRows() throws Exception {
        try (DatabaseManager db = openDatabase()) {
            long account = openAccount(db);
            var repo = new SyncingTaskRepository(db, account);
            var outbox = new SQLiteOutboxStore(db);
            var store = new SQLiteChangePageStore(db, () -> {});
            Task toEdit = task(UUID.randomUUID(), "Edit me");
            Task toDelete = task(UUID.randomUUID(), "Delete me");
            assertEquals(APPLIED, store.applyPage(account, () -> true, null,
                    page("two", event(live(toEdit, 1)), event(live(toDelete, 2)))));
            assertNull(outbox.peek(account));

            Task edited = repo.findAll().getFirst().withTitle("Local replacement").withDescription("notes")
                    .withDueDate(LocalDate.of(2026, 12, 4)).withPriority(Priority.LOW)
                    .withRecurrence(Recurrence.WEEKLY).withDone(true);
            int deletedId = repo.findAll().getLast().id();
            repo.update(edited);
            repo.delete(deletedId);
            assertEquals(APPLIED, store.applyPage(account, () -> true, "two", page("four",
                    event(live(toEdit.withTitle("Remote replacement"), 3)),
                    event(live(toDelete.withTitle("Remote replacement"), 4)))));

            assertEquals(List.of(edited), repo.findAll());
            assertNull(repo.findById(deletedId));
            assertEquals(3L, confirmedVersion(db, account, toEdit.syncId()));
            assertEquals(4L, confirmedVersion(db, account, toDelete.syncId()));
            assertEquals(new SQLiteOutboxStore.Counts(2, 0, 0), outbox.counts(account));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void tombstoneWinsOverRetainedEditsAndCannotBeReplacedByALiveSnapshot(boolean rejectFirstEdit) throws Exception {
        try (DatabaseManager db = openDatabase()) {
            long account = openAccount(db);
            var repo = new SyncingTaskRepository(db, account);
            var outbox = new SQLiteOutboxStore(db);
            var store = new SQLiteChangePageStore(db, () -> {});
            Task server = task(UUID.randomUUID(), "Server title");
            assertEquals(APPLIED, store.applyPage(account, () -> true, null, page("one", event(live(server, 1)))));
            Task original = repo.findAll().getFirst();
            repo.update(original.withTitle("First edit"));
            repo.update(original.withTitle("Second edit"));
            if (rejectFirstEdit) {
                outbox.fail(outbox.peek(account), "validation_failed");
            }
            assertEquals(APPLIED, store.applyPage(account, () -> true, "one",
                    page("two", event(live(server.withTitle("New server title"), 2)))));
            assertEquals("Second edit", repo.findById(original.id()).title());

            assertEquals(APPLIED, store.applyPage(account, () -> true, "two",
                    page("three", event(tombstone(server.syncId(), 3)))));
            assertEquals(APPLIED, store.applyPage(account, () -> true, "three",
                    page("four", event(live(server, 4)))));
            assertNull(repo.findById(original.id()));
            assertEquals(3L, confirmedVersion(db, account, server.syncId()));
            if (rejectFirstEdit) {
                assertEquals(new SQLiteOutboxStore.Counts(0, 1, 1), outbox.counts(account));
                assertEquals(List.of("failed", "blocked"), outbox.issues(account).stream()
                        .map(SQLiteOutboxStore.Issue::state).toList());
            } else {
                assertEquals(new SQLiteOutboxStore.Counts(2, 0, 0), outbox.counts(account));
            }
        }
    }

    @Test
    void tombstoneWithoutALocalRowBlocksRecurrenceAndLocalCreateInThatAccountOnly() throws Exception {
        try (DatabaseManager db = openDatabase()) {
            long account = openAccount(db);
            long otherAccount = openAccount(db);
            var repo = new SyncingTaskRepository(db, account);
            var otherRepo = new SyncingTaskRepository(db, otherAccount);
            var store = new SQLiteChangePageStore(db, () -> {});
            Task parent = task(UUID.randomUUID(), "Recurring").withDone(true).withRecurrence(Recurrence.DAILY);
            Task successor = task(SuccessorIds.forParent(parent.syncId()), "Next").withRecurrence(Recurrence.DAILY);
            assertEquals(APPLIED, store.applyPage(account, () -> true, null,
                    page("deleted", event(live(parent, 1)), event(tombstone(successor.syncId(), 2)))));
            assertEquals(APPLIED, store.applyPage(otherAccount, () -> true, null,
                    page("other-cursor", event(live(successor, 1)))));
            assertEquals(2L, confirmedVersion(db, account, successor.syncId()));
            assertEquals(1L, confirmedVersion(db, otherAccount, successor.syncId()));
            assertEquals(1, repo.findAll().size());
            assertEquals(1, otherRepo.findAll().size());
            assertNull(repo.insertProvisionalSuccessor(repo.findAll().getFirst(), successor));
            assertThrows(IllegalStateException.class, () -> repo.insert(successor));
            assertNull(new RemoteChangeApplier(db, account).applyConfirmedTask(successor));
            assertEquals("deleted", store.readCursor(account));
            assertEquals("other-cursor", store.readCursor(otherAccount));
            assertEquals(successor.syncId(), otherRepo.findAll().getFirst().syncId());
            assertNull(new SQLiteOutboxStore(db).peek(account));
            try (var query = db.getConnection().prepareStatement(
                    "SELECT COUNT(*) FROM task_rows WHERE sync_account_id = ? AND sync_id = ?")) {
                query.setLong(1, account);
                query.setString(2, successor.syncId().toString());
                try (var result = query.executeQuery()) {
                    assertTrue(result.next());
                    assertEquals(0, result.getInt(1));
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void recurringSuccessorIsConfirmedInPlaceWithItsQueuedChanges(boolean deleteSuccessor) throws Exception {
        try (DatabaseManager db = openDatabase()) {
            long account = openAccount(db);
            var repo = new SyncingTaskRepository(db, account);
            var store = new SQLiteChangePageStore(db, () -> {});
            Task parent = task(UUID.randomUUID(), "Recurring").withRecurrence(Recurrence.DAILY);
            assertEquals(APPLIED, store.applyPage(account, () -> true, null, page("created", event(live(parent, 1)))));
            Task completed = repo.findAll().getFirst().withDone(true);
            Task next = task(SuccessorIds.forParent(completed.syncId()), "Estimated").withRecurrence(Recurrence.DAILY);
            Task provisional = repo.inTransaction(local -> {
                local.update(completed);
                return local.insertProvisionalSuccessor(completed, next);
            });
            repo.update(provisional.withTitle("My next occurrence"));
            if (deleteSuccessor) {
                repo.delete(provisional.id());
            } else {
                assertTrue(repo.isProvisional(provisional.id()));
            }
            Task canonical = new Task(0, "Recurring", null, LocalDate.of(2026, 12, 2), Priority.MEDIUM,
                    false, LocalDateTime.of(2026, 12, 1, 0, 1), Recurrence.DAILY, next.syncId());
            assertEquals(APPLIED, store.applyPage(account, () -> true, "created",
                    page("completed", event(live(completed, 2), live(canonical, 2)))));
            try (var query = db.getConnection().prepareStatement("SELECT * FROM task_rows WHERE id = ?")) {
                query.setInt(1, provisional.id());
                try (var result = query.executeQuery()) {
                    assertTrue(result.next());
                    assertNull(result.getString("provisional_of"));
                    assertEquals(deleteSuccessor, result.getBoolean("hidden"));
                    Task projected = SQLiteTaskRepository.rowToTask(result);
                    assertEquals("My next occurrence", projected.title());
                    assertEquals(canonical.createdAt(), projected.createdAt());
                    assertEquals(provisional.dueDate(), projected.dueDate());
                }
            }
            assertEquals(deleteSuccessor ? 3 : 2, new SQLiteOutboxStore(db).counts(account).pending());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void uncreatedProvisionalSuccessorIsDroppedOnlyOnceTheFeedHasTheCompletion(boolean acknowledgeFirst)
            throws Exception {
        try (DatabaseManager db = openDatabase()) {
            long account = openAccount(db);
            var repo = new SyncingTaskRepository(db, account);
            var outbox = new SQLiteOutboxStore(db);
            var notifications = new AtomicInteger();
            var store = new SQLiteChangePageStore(db, notifications::incrementAndGet);
            Task parent = task(UUID.randomUUID(), "Weekly").withRecurrence(Recurrence.WEEKLY);
            assertEquals(APPLIED, store.applyPage(account, () -> true, null, page("created", event(live(parent, 1)))));
            Task completed = repo.findAll().getFirst().withDone(true);
            Task next = task(SuccessorIds.forParent(completed.syncId()), "Weekly").withRecurrence(Recurrence.WEEKLY);
            Task provisional = repo.inTransaction(local -> {
                local.update(completed);
                return local.insertProvisionalSuccessor(completed, next);
            });
            // Another device already finished the task without repeating it, so the server
            // accepts this completion as a parent-only change and creates no successor.
            var parentOnly = page("completed", event(live(completed, 2)));
            if (acknowledgeFirst) {
                assertFalse(outbox.acknowledge(outbox.peek(account), new AckLiveTask(live(completed, 2))));
                assertEquals(1, rowCount(db, next.syncId()), "the feed has not delivered the completion yet");
                assertEquals(APPLIED, store.applyPage(account, () -> true, "created",
                        page("stale", event(live(parent, 1)))));
                assertEquals(1, rowCount(db, next.syncId()), "a stale parent version proves nothing");
                assertEquals(APPLIED, store.applyPage(account, () -> true, "stale", parentOnly));
                assertEquals(2, notifications.get(), "the first pull and the dropped successor");
            } else {
                assertEquals(APPLIED, store.applyPage(account, () -> true, "created", parentOnly));
                assertEquals(1, rowCount(db, next.syncId()), "the completion is still queued");
                assertTrue(outbox.acknowledge(outbox.peek(account), new AckLiveTask(live(completed, 2))));
            }
            assertEquals(0, rowCount(db, next.syncId()));
            assertFalse(repo.provisionalTaskIds().contains(provisional.id()));
            assertEquals(List.of(completed), repo.findAll());
            assertEquals(new SQLiteOutboxStore.Counts(0, 0, 0), outbox.counts(account));
            assertNull(confirmedVersion(db, account, next.syncId()));
        }
    }

    @Test
    void uncreatedProvisionalSuccessorWithItsOwnEditStaysForInspection() throws Exception {
        try (DatabaseManager db = openDatabase()) {
            long account = openAccount(db);
            var repo = new SyncingTaskRepository(db, account);
            var outbox = new SQLiteOutboxStore(db);
            var store = new SQLiteChangePageStore(db, () -> { });
            Task parent = task(UUID.randomUUID(), "Weekly").withRecurrence(Recurrence.WEEKLY);
            assertEquals(APPLIED, store.applyPage(account, () -> true, null, page("created", event(live(parent, 1)))));
            Task completed = repo.findAll().getFirst().withDone(true);
            Task next = task(SuccessorIds.forParent(completed.syncId()), "Weekly").withRecurrence(Recurrence.WEEKLY);
            Task provisional = repo.inTransaction(local -> {
                local.update(completed);
                return local.insertProvisionalSuccessor(completed, next);
            });
            repo.update(provisional.withTitle("Edited next occurrence"));
            assertFalse(outbox.acknowledge(outbox.peek(account), new AckLiveTask(live(completed, 2))));
            assertEquals(APPLIED, store.applyPage(account, () -> true, "created",
                    page("completed", event(live(completed, 2)))));
            assertEquals(1, rowCount(db, next.syncId()));
            assertTrue(repo.isProvisional(provisional.id()));
            assertEquals("Edited next occurrence", repo.findById(provisional.id()).title());
            assertEquals(new SQLiteOutboxStore.Counts(1, 0, 0), outbox.counts(account));
        }
    }

    @Test
    void projectorUsesTheLocalCreateHistoryBeforeServerConfirmation() throws Exception {
        try (DatabaseManager db = openDatabase()) {
            long account = openAccount(db);
            var repo = new SyncingTaskRepository(db, account);
            Task created = repo.insert(task(UUID.randomUUID(), "Local create"));
            repo.update(created.withTitle("Local edit"));
            db.write(() -> {
                try (var query = db.getConnection().prepareStatement("UPDATE task_rows SET created_at = ? WHERE id = ?")) {
                    query.setString(1, "2025-01-01T00:00");
                    query.setInt(2, created.id());
                    assertEquals(1, query.executeUpdate());
                } catch (SQLException failure) {
                    throw new AssertionError(failure);
                }
                return new ConfirmedTaskProjector(db).project(account, created.syncId());
            });
            assertEquals(created.withTitle("Local edit"), repo.findById(created.id()));
        }
    }

    private DatabaseManager openDatabase() {
        return new DatabaseManager(temp.resolve("pages.db").toString());
    }

    private static long openAccount(DatabaseManager db) {
        return new AccountWorkspaceService(db).openAccount("https://daymark.example", UUID.randomUUID(), "fixture");
    }

    private static int rowCount(DatabaseManager db, UUID taskUuid) throws SQLException {
        try (var query = db.getConnection().prepareStatement("SELECT COUNT(*) FROM task_rows WHERE sync_id = ?")) {
            query.setString(1, taskUuid.toString());
            try (var result = query.executeQuery()) {
                result.next();
                return result.getInt(1);
            }
        }
    }

    private static Long confirmedVersion(DatabaseManager db, long account, UUID taskUuid) throws SQLException {
        try (var query = db.getConnection().prepareStatement(
                "SELECT version FROM sync_confirmed_tasks WHERE sync_account_id = ? AND task_uuid = ?")) {
            query.setLong(1, account);
            query.setString(2, taskUuid.toString());
            try (var result = query.executeQuery()) {
                return result.next() ? result.getLong(1) : null;
            }
        }
    }
}
