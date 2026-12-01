package com.daymark.persistence;

import com.daymark.domain.Priority;
import com.daymark.domain.Recurrence;
import com.daymark.domain.Task;
import com.daymark.sync.OutboxDeliveryClient.AckLiveTask;
import com.daymark.sync.OutboxDeliveryClient.AckTombstone;
import com.daymark.sync.OutboxDeliveryClient.Request;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.file.Path;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.UUID;

import static com.daymark.persistence.SyncStorageFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

class SQLiteOutboxStoreTest {
    @TempDir Path temp;

    @Test
    void acknowledgementsPreserveNewerEditsAndLeaveTheCursorAlone() throws Exception {
        try (DatabaseManager db = new DatabaseManager(temp.resolve("ack.db").toString())) {
            initialize(db);
            var repo = new SyncingTaskRepository(db, 1);
            Task original = repo.insert(task(UUID.randomUUID(), "Local create"));
            repo.update(original.withTitle("Local edit"));
            SQLiteOutboxStore store = new SQLiteOutboxStore(db);
            Request first = store.peek(1);
            assertFalse(store.acknowledge(first, new AckLiveTask(live(original.withTitle("Old"), 2))));
            assertEquals("Local edit", scalar(db, "SELECT title FROM task_rows"));
            assertEquals("2", scalar(db, "SELECT version FROM sync_confirmed_tasks"));
            assertEquals(1, store.counts(1).pending());
            assertEquals("cursor-existing", scalar(db, "SELECT pull_cursor FROM sync_accounts WHERE id = 1"));
            assertTrue(store.acknowledge(store.peek(1), new AckLiveTask(live(original.withTitle("Server edit"), 5))));
            assertEquals("Server edit", repo.findById(original.id()).title());
            assertEquals("cursor-existing", scalar(db, "SELECT pull_cursor FROM sync_accounts WHERE id = 1"));
            repo.delete(original.id());
            assertFalse(store.acknowledge(store.peek(1), new AckTombstone(tombstone(original.syncId(), 11))));
            assertEquals("1", scalar(db, "SELECT hidden FROM task_rows"));
            assertEquals("cursor-existing", scalar(db, "SELECT pull_cursor FROM sync_accounts WHERE id = 1"));
            assertNull(store.peek(1));
        }
    }

    @ParameterizedTest
    @CsvSource({"true, true", "true, false", "false, true", "false, false"})
    void oldAckAndNewPullConvergeInBothArrivalOrders(boolean pullFirst, boolean retainEdit) throws Exception {
        try (DatabaseManager db = new DatabaseManager(temp.resolve("arrival-order.db").toString())) {
            initialize(db);
            var repo = new SyncingTaskRepository(db, 1);
            var outbox = new SQLiteOutboxStore(db);
            var pages = new SQLiteChangePageStore(db, () -> {});
            Task created = repo.insert(task(UUID.randomUUID(), "Offline create"));
            Task edited = created.withTitle("Offline edit").withDescription("retained details")
                    .withDueDate(LocalDate.of(2026, 12, 30)).withPriority(Priority.HIGH)
                    .withDone(true).withRecurrence(Recurrence.DAILY);
            if (retainEdit) {
                repo.update(edited);
            }
            Request sent = outbox.peek(1);
            Task receipt = new Task(0, "Version five", null, null, Priority.MEDIUM, false,
                    created.createdAt().minusDays(1), Recurrence.NONE, created.syncId());
            Task pulled = receipt.withTitle("Version ten");
            var ack = new AckLiveTask(live(receipt, 5));
            var page = page("cursor-ten", event(live(pulled, 10)));

            if (pullFirst) {
                assertEquals(SQLiteChangePageStore.ApplyResult.APPLIED,
                        pages.applyPage(1, () -> true, "cursor-existing", page));
                assertEquals(retainEdit ? edited.title() : created.title(), repo.findById(created.id()).title());
                outbox.acknowledge(sent, ack);
                assertEquals("cursor-ten", pages.readCursor(1));
            } else {
                outbox.acknowledge(sent, ack);
                assertEquals("cursor-existing", pages.readCursor(1));
                assertEquals(SQLiteChangePageStore.ApplyResult.APPLIED,
                        pages.applyPage(1, () -> true, "cursor-existing", page));
            }
            assertFalse(outbox.acknowledge(sent, ack));
            assertEquals("10", scalar(db, "SELECT version FROM sync_confirmed_tasks"));
            assertEquals(retainEdit ? 1 : 0, outbox.counts(1).pending());
            Task visible = repo.findById(created.id());
            assertEquals(receipt.createdAt(), visible.createdAt());
            assertEquals(retainEdit ? edited.title() : pulled.title(), visible.title());
            if (retainEdit) {
                assertEquals("PUT", outbox.peek(1).method());
                assertEquals(edited.description(), visible.description());
                assertEquals(edited.dueDate(), visible.dueDate());
                assertEquals(edited.priority(), visible.priority());
                assertEquals(edited.done(), visible.done());
                assertEquals(edited.recurrence(), visible.recurrence());
            }
        }
    }

    @Test
    void failureBlocksExistingAndFutureDescendantsButNotOtherTasksOrAccounts() throws Exception {
        try (DatabaseManager db = new DatabaseManager(":memory:")) {
            initialize(db);
            Task parent = task(UUID.randomUUID(), "Parent");
            Task child = task(UUID.randomUUID(), "Child");
            Task grandchild = task(UUID.randomUUID(), "Grandchild");
            Task independent = task(UUID.randomUUID(), "Independent");
            RemoteChangeApplier applier = new RemoteChangeApplier(db, 1);
            applier.applyConfirmedTask(parent); applier.applyConfirmedTask(child); applier.applyConfirmedTask(grandchild);
            execute(db, "UPDATE task_rows SET provisional_of = '" + parent.syncId() + "' WHERE sync_id = '" + child.syncId() + "'");
            execute(db, "UPDATE task_rows SET provisional_of = '" + child.syncId() + "' WHERE sync_id = '" + grandchild.syncId() + "'");
            enqueue(db, parent, "PUT"); enqueue(db, child, "PUT"); enqueue(db, independent, "POST");
            SQLiteOutboxStore store = new SQLiteOutboxStore(db);
            store.fail(store.peek(1), "task_deleted");
            enqueue(db, grandchild, "PUT"); enqueue(db, parent, "PUT");
            assertEquals(new SQLiteOutboxStore.Counts(1, 1, 3), store.counts(1));
            assertEquals(independent.syncId(), store.peek(1).taskUuid());
            assertEquals(4, store.issues(1).size());
            assertEquals("task_deleted", store.issues(1).getFirst().errorCode());
            assertEquals(new SQLiteOutboxStore.Counts(0, 0, 0), store.counts(2));
        }
    }

    @Test
    void acknowledgementFailureRollsBackAcrossReopen() throws Exception {
        Path path = temp.resolve("test.db");
        Task task = task(UUID.randomUUID(), "Task");
        try (DatabaseManager db = new DatabaseManager(path.toString())) {
            initialize(db); enqueue(db, task, "POST");
            execute(db, "CREATE TRIGGER fail_confirm BEFORE INSERT ON sync_confirmed_tasks BEGIN SELECT RAISE(ABORT, 'injected'); END");
            SQLiteOutboxStore store = new SQLiteOutboxStore(db);
            assertThrows(IllegalStateException.class,
                    () -> store.acknowledge(store.peek(1), new AckLiveTask(live(task, 1))));
        }
        try (DatabaseManager db = new DatabaseManager(path.toUri() + "?mode=rw")) {
            SQLiteOutboxStore store = new SQLiteOutboxStore(db);
            assertEquals(1, store.counts(1).pending());
            assertEquals("0", scalar(db, "SELECT COUNT(*) FROM sync_confirmed_tasks"));
            assertEquals("cursor-existing", scalar(db, "SELECT pull_cursor FROM sync_accounts WHERE id = 1"));
        }
    }

    private static void initialize(DatabaseManager db) throws Exception {
        execute(db, "INSERT INTO sync_accounts(id, api_origin, account_uuid, pull_cursor) VALUES "
                + "(1, 'https://example.test', '00000000-0000-0000-0000-000000000001', 'cursor-existing'), "
                + "(2, 'https://example.test', '00000000-0000-0000-0000-000000000002', NULL)");
    }
    private static void enqueue(DatabaseManager db, Task task, String method) {
        db.write(() -> { try { SQLiteOutbox.enqueue(db, 1, method, task); return null; }
            catch (Exception e) { throw new IllegalStateException(e); } });
    }
    private static void execute(DatabaseManager db, String sql) throws Exception {
        try (Statement s = db.getConnection().createStatement()) { s.execute(sql); }
    }
    private static String scalar(DatabaseManager db, String sql) throws Exception {
        try (Statement s = db.getConnection().createStatement(); ResultSet rs = s.executeQuery(sql)) {
            assertTrue(rs.next()); return rs.getString(1);
        }
    }
}
