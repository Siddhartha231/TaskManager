package com.daymark.persistence;

import com.daymark.domain.Priority;
import com.daymark.domain.Recurrence;
import com.daymark.domain.Task;
import com.daymark.sync.OutboxDeliveryClient.AckLiveTask;
import com.daymark.sync.OutboxDeliveryClient.AckTombstone;
import com.daymark.sync.OutboxDeliveryClient.Request;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class SQLiteOutboxStoreTest {
    @TempDir Path temp;
    private static final String TIME = "2026-12-01T00:00:00Z";

    @Test
    void acknowledgementsPreserveNewerEditsAndCursorAndCompareVersionsNumerically() throws Exception {
        try (DatabaseManager db = new DatabaseManager(":memory:")) {
            initialize(db);
            Task original = task(UUID.randomUUID(), "Local edit");
            new RemoteChangeApplier(db, 1).applyConfirmedTask(original);
            enqueue(db, original, "POST");
            enqueue(db, original, "PUT");
            SQLiteOutboxStore store = new SQLiteOutboxStore(db);
            Request first = store.peek(1);
            assertFalse(store.acknowledge(first, new AckLiveTask(task(original.syncId(), "Old"), 2, TIME, "{}")));
            assertEquals("Local edit", scalar(db, "SELECT title FROM task_rows"));
            assertEquals("2", scalar(db, "SELECT version FROM sync_confirmed_tasks"));
            assertEquals(1, store.counts(1).pending());
            execute(db, "UPDATE sync_confirmed_tasks SET version = 10");
            assertFalse(store.acknowledge(store.peek(1), new AckLiveTask(task(original.syncId(), "Stale"), 5, TIME, "{}")));
            assertEquals("10", scalar(db, "SELECT version FROM sync_confirmed_tasks"));
            assertEquals("Local edit", scalar(db, "SELECT title FROM task_rows"));
            enqueue(db, original, "DELETE");
            assertTrue(store.acknowledge(store.peek(1), new AckTombstone(original.syncId(), 11, TIME, TIME, "{}")));
            assertEquals("1", scalar(db, "SELECT hidden FROM task_rows"));
            assertEquals("cursor-existing", scalar(db, "SELECT pull_cursor FROM sync_accounts"));
            assertNull(store.peek(1));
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
            assertThrows(IllegalStateException.class, () -> store.acknowledge(store.peek(1), new AckLiveTask(task, 1, TIME, "{}")));
        }
        try (DatabaseManager db = new DatabaseManager(path.toString())) {
            SQLiteOutboxStore store = new SQLiteOutboxStore(db);
            assertEquals(1, store.counts(1).pending());
            assertEquals("0", scalar(db, "SELECT COUNT(*) FROM sync_confirmed_tasks"));
            assertEquals("cursor-existing", scalar(db, "SELECT pull_cursor FROM sync_accounts"));
        }
    }

    private static Task task(UUID id, String title) {
        return new Task(0, title, null, null, Priority.MEDIUM, false,
                LocalDateTime.of(2026, 1, 1, 0, 0), Recurrence.NONE, id);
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
