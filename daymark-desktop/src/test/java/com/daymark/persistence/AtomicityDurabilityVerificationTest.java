package com.daymark.persistence;

import com.daymark.domain.Priority;
import com.daymark.domain.Recurrence;
import com.daymark.domain.SuccessorIds;
import com.daymark.domain.Task;
import com.daymark.service.TaskService;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.sqlite.SQLiteConfig;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Independent verification of local mutation atomicity and durability. Failures are injected only
 * into disposable SQLite files (temporary triggers, an outer transaction that throws, or a deferred
 * foreign-key violation that makes COMMIT fail). All committed state is read through a separate
 * read-only JDBC connection and again after reopening the database.
 */
class AtomicityDurabilityVerificationTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-01T15:00:00Z"), ZoneOffset.UTC);
    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir
    Path dir;

    private final List<Fixture> opened = new ArrayList<>();

    @org.junit.jupiter.api.AfterEach
    void closeDatabases() {
        opened.forEach(fixture -> fixture.db.close());
    }

    private Fixture fixture(String name) {
        Fixture fixture = new Fixture(dir.resolve(name));
        opened.add(fixture);
        return fixture;
    }

    // ---------------------------------------------------------------- independent observation

    /** Every row of every task/sync table plus the AUTOINCREMENT counters, read on a new connection. */
    static Map<String, List<List<String>>> observe(Path file) throws Exception {
        SQLiteConfig config = new SQLiteConfig();
        config.setReadOnly(true);
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + file, config.toProperties())) {
            Map<String, List<List<String>>> state = new java.util.LinkedHashMap<>();
            for (String q : List.of(
                    "SELECT * FROM sync_accounts ORDER BY id",
                    "SELECT * FROM task_rows ORDER BY id",
                    "SELECT sequence, sync_account_id, operation_uuid, task_uuid, method, request_path, hex(body), format_version FROM sync_outbox ORDER BY sequence",
                    "SELECT * FROM sync_outbox_delivery ORDER BY sequence",
                    "SELECT * FROM sqlite_sequence ORDER BY name")) {
                state.put(q, rows(c, q));
            }
            return state;
        }
    }

    static List<List<String>> rows(Connection c, String sql) throws Exception {
        List<List<String>> out = new ArrayList<>();
        try (Statement s = c.createStatement(); ResultSet r = s.executeQuery(sql)) {
            ResultSetMetaData m = r.getMetaData();
            while (r.next()) {
                List<String> row = new ArrayList<>();
                for (int i = 1; i <= m.getColumnCount(); i++) row.add(m.getColumnLabel(i) + "=" + r.getString(i));
                out.add(row);
            }
        }
        return out;
    }

    record Op(long sequence, long account, String operationUuid, String taskUuid, String method, String path, String body) { }

    record Row(int id, String title, boolean done, String recurrence, boolean hidden, String syncId, long account,
               String provisionalOf, String createdAt, String dueDate) { }

    static List<Op> ops(Path file) throws Exception {
        try (Connection c = readOnly(file); Statement s = c.createStatement(); ResultSet r = s.executeQuery(
                "SELECT sequence, sync_account_id, operation_uuid, task_uuid, method, request_path, body FROM sync_outbox ORDER BY sequence")) {
            List<Op> out = new ArrayList<>();
            while (r.next()) {
                byte[] body = r.getBytes(7);
                out.add(new Op(r.getLong(1), r.getLong(2), r.getString(3), r.getString(4), r.getString(5), r.getString(6),
                        body == null ? null : new String(body, StandardCharsets.UTF_8)));
            }
            return out;
        }
    }

    static List<Row> taskRows(Path file) throws Exception {
        try (Connection c = readOnly(file); Statement s = c.createStatement(); ResultSet r = s.executeQuery(
                "SELECT id, title, done, recurrence, hidden, sync_id, sync_account_id, provisional_of, created_at, due_date FROM task_rows ORDER BY id")) {
            List<Row> out = new ArrayList<>();
            while (r.next()) {
                out.add(new Row(r.getInt(1), r.getString(2), r.getInt(3) == 1, r.getString(4), r.getInt(5) == 1,
                        r.getString(6), r.getLong(7), r.getString(8), r.getString(9), r.getString(10)));
            }
            return out;
        }
    }

    static Connection readOnly(Path file) throws Exception {
        SQLiteConfig config = new SQLiteConfig();
        config.setReadOnly(true);
        return DriverManager.getConnection("jdbc:sqlite:" + file, config.toProperties());
    }

    /** Proves no transaction or lock was left behind: an independent writer can take the lock at once. */
    static void assertWriterLockFree(Path file) throws Exception {
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + file); Statement s = c.createStatement()) {
            s.execute("PRAGMA busy_timeout = 0");
            s.execute("BEGIN IMMEDIATE");
            s.execute("ROLLBACK");
        }
    }

    /** Invariants that must hold for any committed state. */
    static void assertInvariants(Path file) throws Exception {
        List<Op> ops = ops(file);
        List<Row> rows = taskRows(file);
        Set<String> opIds = new HashSet<>();
        long previous = 0;
        for (Op op : ops) {
            assertTrue(opIds.add(op.operationUuid()), "operation UUIDs must be distinct: " + op);
            assertTrue(op.sequence() > previous, "sequence must increase: " + op);
            previous = op.sequence();
            Row owner = rows.stream().filter(r -> r.syncId().equals(op.taskUuid())).findFirst().orElse(null);
            assertNotNull(owner, "orphan operation with no local task row: " + op);
            assertEquals(owner.account(), op.account(), "operation must belong to the task's account: " + op);
            assertNotEquals(op.operationUuid(), op.taskUuid(), "operation and task identities must differ");
            switch (op.method()) {
                case "POST" -> {
                    assertEquals("/api/v1/tasks", op.path());
                    assertEquals(op.taskUuid(), JSON.readTree(op.body()).get("id").asText());
                }
                case "PUT" -> assertEquals("/api/v1/tasks/" + op.taskUuid(), op.path());
                case "DELETE" -> {
                    assertEquals("/api/v1/tasks/" + op.taskUuid(), op.path());
                    assertNull(op.body());
                }
                default -> fail("unexpected method " + op);
            }
        }
        try (Connection c = readOnly(file); Statement s = c.createStatement()) {
            try (ResultSet r = s.executeQuery("SELECT count(*) FROM sync_outbox o LEFT JOIN sync_outbox_delivery d USING(sequence) WHERE d.sequence IS NULL")) {
                r.next();
                assertEquals(0, r.getInt(1), "every operation needs delivery state");
            }
            try (ResultSet r = s.executeQuery("SELECT count(*) FROM sync_outbox_delivery d LEFT JOIN sync_outbox o USING(sequence) WHERE o.sequence IS NULL")) {
                r.next();
                assertEquals(0, r.getInt(1), "no delivery state without an operation");
            }
            try (ResultSet r = s.executeQuery("PRAGMA foreign_key_check")) {
                assertFalse(r.next(), "foreign keys must hold");
            }
        }
        // a provisional successor exists only for a completed parent whose completion PUT is queued
        for (Row successor : rows) {
            if (successor.provisionalOf() == null) continue;
            Row parent = rows.stream().filter(r -> r.syncId().equals(successor.provisionalOf())).findFirst().orElse(null);
            assertNotNull(parent, "provisional successor without parent: " + successor);
            assertEquals(SuccessorIds.forParent(UUID.fromString(parent.syncId())).toString(), successor.syncId());
            assertTrue(ops.stream().anyMatch(op -> op.method().equals("PUT") && op.taskUuid().equals(parent.syncId())
                    && body(op).get("done").asBoolean()), "successor without a queued parent completion: " + successor);
            assertTrue(ops.stream().noneMatch(op -> op.method().equals("POST") && op.taskUuid().equals(successor.syncId())),
                    "the server creates the successor; no local POST may be queued for it");
        }
    }

    static JsonNode body(Op op) {
        try {
            return JSON.readTree(op.body());
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    // ---------------------------------------------------------------- fixture

    static final class Fixture {
        final Path file;
        DatabaseManager db;
        long account;
        TaskService service;
        Task plain;
        Task weekly;
        Task finished;
        Task undoable;

        Fixture(Path file) {
            this.file = file;
            db = new DatabaseManager(file.toString());
            account = new AccountWorkspaceService(db).openAccount("https://daymark.example", UUID.fromString("11111111-1111-4111-8111-111111111111"), "owner");
            service = new TaskService(new SyncingTaskRepository(db, account), CLOCK);
            plain = service.createTask("Plain", "notes", LocalDate.of(2026, 12, 10), Priority.MEDIUM);
            weekly = service.createTask("Weekly", null, LocalDate.of(2026, 12, 1), Priority.HIGH, Recurrence.WEEKLY);
            finished = service.createTask("Finished", null, null, Priority.LOW);
            service.markDone(finished.id());
            undoable = service.createTask("Undoable", null, null, Priority.LOW);
            service.deleteTask(undoable.id());
        }

        void reopen() {
            db.close();
            db = new DatabaseManager(file.toString());
            service = new TaskService(new SyncingTaskRepository(db, account), CLOCK);
        }
    }

    enum Point { BEFORE_TASK_MUTATION, AFTER_TASK_BEFORE_OUTBOX, AFTER_BOTH_BEFORE_COMMIT, COMMIT_STATEMENT_FAILS }

    record Mutation(String name, Function<Fixture, Object> action, int newOps, String method) {
        @Override public String toString() { return name; }
    }

    static List<Mutation> mutations() {
        return List.of(
                new Mutation("create", f -> f.service.createTask("New", null, LocalDate.of(2026, 12, 20), Priority.HIGH), 1, "POST"),
                new Mutation("quick add", f -> f.service.quickAdd("Pay rent tomorrow !high"), 1, "POST"),
                new Mutation("CSV import", f -> f.service.importTasks(List.of(new Task("Imported", "csv", LocalDate.of(2026, 12, 24), Priority.LOW))), 1, "POST"),
                new Mutation("edit", f -> f.service.updateTask(f.plain.withTitle("Plain edited")), 1, "PUT"),
                new Mutation("complete recurring", f -> { f.service.markDone(f.weekly.id()); return null; }, 1, "PUT"),
                new Mutation("complete recurring via edit", f -> f.service.updateTask(f.weekly.withDone(true)), 1, "PUT"),
                new Mutation("undo completion", f -> { f.service.markUndone(f.finished.id()); return null; }, 1, "PUT"),
                new Mutation("delete", f -> { f.service.deleteTask(f.plain.id()); return null; }, 1, "DELETE"),
                new Mutation("undo delete", f -> f.service.undoDelete(), 1, "POST"));
    }

    static Stream<Arguments> matrix() {
        return mutations().stream().flatMap(m -> Stream.of(Point.values()).map(p -> Arguments.of(m, p)));
    }

    static void sql(Connection c, String statement) throws Exception {
        try (Statement s = c.createStatement()) {
            s.execute(statement);
        }
    }

    /** Runs the mutation with one injected failure. Returns true if the mutation reported failure. */
    static boolean runWithFailure(Fixture f, Mutation m, Point point) throws Exception {
        Connection c = f.db.getConnection();
        Object result;
        try {
            switch (point) {
                case BEFORE_TASK_MUTATION -> {
                    sql(c, "CREATE TEMP TRIGGER inject_task_insert BEFORE INSERT ON main.task_rows BEGIN SELECT RAISE(ABORT,'injected before task mutation'); END");
                    sql(c, "CREATE TEMP TRIGGER inject_task_update BEFORE UPDATE ON main.task_rows BEGIN SELECT RAISE(ABORT,'injected before task mutation'); END");
                    result = m.action().apply(f);
                }
                case AFTER_TASK_BEFORE_OUTBOX -> {
                    sql(c, "CREATE TEMP TRIGGER inject_outbox BEFORE INSERT ON main.sync_outbox BEGIN SELECT RAISE(ABORT,'injected before outbox insert'); END");
                    result = m.action().apply(f);
                }
                case AFTER_BOTH_BEFORE_COMMIT -> result = f.db.write(() -> {
                    m.action().apply(f);
                    throw new IllegalStateException("injected after both writes, before commit");
                });
                case COMMIT_STATEMENT_FAILS -> {
                    // Not nested: the service's own COMMIT fails. The flag lasts until that transaction
                    // ends; the trigger adds a row whose foreign key is only checked at COMMIT.
                    sql(c, "PRAGMA defer_foreign_keys = ON");
                    sql(c, "CREATE TEMP TRIGGER inject_commit AFTER INSERT ON main.sync_outbox BEGIN "
                            + "INSERT INTO sync_outbox_delivery(sequence, state, error_code) VALUES (987654321, 'pending', NULL); END");
                    result = m.action().apply(f);
                }
                default -> throw new AssertionError(point);
            }
        } catch (IllegalStateException | IllegalArgumentException expected) {
            return true;
        } finally {
            sql(c, "DROP TRIGGER IF EXISTS temp.inject_task_insert");
            sql(c, "DROP TRIGGER IF EXISTS temp.inject_task_update");
            sql(c, "DROP TRIGGER IF EXISTS temp.inject_outbox");
            sql(c, "DROP TRIGGER IF EXISTS temp.inject_commit");
            sql(c, "PRAGMA defer_foreign_keys = OFF");
        }
        // importTasks reports storage failures per row instead of throwing
        return result instanceof TaskService.ImportResult r && r.imported() == 0 && !r.rejected().isEmpty();
    }

    // ---------------------------------------------------------------- tests

    @ParameterizedTest(name = "{0} / {1}")
    @MethodSource("matrix")
    void injectedFailureLeavesNoPartialStateAndRetryCommitsDurably(Mutation m, Point point) throws Exception {
        Fixture f = fixture("db.sqlite");
        assertInvariants(f.file);
        var before = observe(f.file);
        List<Op> opsBefore = ops(f.file);
        List<Row> rowsBefore = taskRows(f.file);

        assertTrue(runWithFailure(f, m, point), "the injected failure must surface to the caller");
        assertFalse(f.db.inWriteTransaction(), "no write transaction may remain open");
        assertWriterLockFree(f.file);
        assertEquals(before, observe(f.file), "committed state must be unchanged after " + point);
        if (m.name().equals("undo delete")) {
            assertTrue(f.service.canUndoDelete(), "a failed undo must stay retryable (" + point + ")");
        }

        // retry on the same open application, then restart and confirm durability
        Object retried = m.action().apply(f);
        if (retried instanceof TaskService.ImportResult r) assertEquals(1, r.imported());
        List<Op> opsAfter = ops(f.file);
        assertEquals(opsBefore.size() + m.newOps(), opsAfter.size());
        assertEquals(opsBefore, opsAfter.subList(0, opsBefore.size()), "earlier operations must be untouched");
        assertEquals(m.method(), opsAfter.getLast().method());
        assertInvariants(f.file);
        var committed = observe(f.file);

        f.reopen();
        assertEquals(committed, observe(f.file), "a restart must preserve the committed task and operation");
        assertInvariants(f.file);
        List<Row> rowsAfter = taskRows(f.file);
        assertTrue(rowsAfter.size() >= rowsBefore.size());
    }

    @Test
    void recurringCompletionFailingAtTheSuccessorInsertLeavesNoParentChange() throws Exception {
        Fixture f = fixture("successor.sqlite");
        var before = observe(f.file);
        Connection c = f.db.getConnection();
        sql(c, "CREATE TEMP TRIGGER inject_successor BEFORE INSERT ON main.task_rows BEGIN SELECT RAISE(ABORT,'injected at successor'); END");
        try {
            assertThrows(IllegalStateException.class, () -> f.service.markDone(f.weekly.id()));
        } finally {
            sql(c, "DROP TRIGGER temp.inject_successor");
        }
        assertEquals(before, observe(f.file), "parent update and its PUT must roll back with the successor");
        assertWriterLockFree(f.file);
    }

    @Test
    void offlineCreateThenEditsKeepTheOriginalCreateBytesFollowedByUpdates() throws Exception {
        Path file = dir.resolve("create-edit.sqlite");
        Fixture f = fixture(file.getFileName().toString());
        int baseline = ops(file).size();
        Task created = f.service.createTask("Draft", "first", LocalDate.of(2026, 12, 3), Priority.LOW);
        Op create = ops(file).getLast();
        f.service.updateTask(created.withTitle("Draft v2"));
        f.service.updateTask(created.withTitle("Draft v3").withPriority(Priority.HIGH));
        f.reopen();
        List<Op> mine = ops(file).subList(baseline, baseline + 3);
        assertEquals(List.of("POST", "PUT", "PUT"), mine.stream().map(Op::method).toList());
        assertEquals(create, mine.get(0), "the queued CREATE must be byte-for-byte unchanged");
        assertEquals("Draft", body(mine.get(0)).get("title").asText());
        assertEquals("Draft v2", body(mine.get(1)).get("title").asText());
        assertEquals("Draft v3", body(mine.get(2)).get("title").asText());
        assertEquals("HIGH", body(mine.get(2)).get("priority").asText());
        assertTrue(mine.stream().allMatch(op -> op.taskUuid().equals(created.syncId().toString())));
        assertThrows(Exception.class, () -> {
            try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + file); Statement s = c.createStatement()) {
                s.execute("UPDATE sync_outbox SET body = X'00' WHERE sequence = " + create.sequence());
            }
        }, "queued operations must be immutable");
        assertEquals(create, ops(file).get(baseline));
    }

    @Test
    void identitiesOrderingAndOwnershipSurviveRestarts() throws Exception {
        Path file = dir.resolve("identity.sqlite");
        Fixture f = fixture(file.getFileName().toString());
        Task t = f.service.createTask("Stable", null, null, Priority.MEDIUM);
        String uuid = t.syncId().toString();
        f.service.updateTask(t.withTitle("Stable 2"));
        f.service.markDone(t.id());
        f.reopen();
        f.service.markUndone(t.id());
        Task reloaded = f.service.getAllTasks().stream().filter(x -> x.id() == t.id()).findFirst().orElseThrow();
        assertEquals(uuid, reloaded.syncId().toString(), "task UUID must be stable across edits, completion and restart");
        f.reopen();
        List<Op> mine = ops(file).stream().filter(op -> op.taskUuid().equals(uuid)).toList();
        assertEquals(List.of("POST", "PUT", "PUT", "PUT"), mine.stream().map(Op::method).toList());
        long last = 0;
        for (Op op : mine) {
            assertTrue(op.sequence() > last);
            last = op.sequence();
            assertEquals(f.account, op.account());
        }
        assertInvariants(file);
    }

    @Test
    void deletionUndoAndRecurrenceKeepHistoryAndOneSuccessor() throws Exception {
        Path file = dir.resolve("history.sqlite");
        Fixture f = fixture(file.getFileName().toString());
        f.service.markDone(f.weekly.id());
        String successorUuid = SuccessorIds.forParent(f.weekly.syncId()).toString();
        Row successor = taskRows(file).stream().filter(r -> r.syncId().equals(successorUuid)).findFirst().orElseThrow();
        assertEquals(f.weekly.syncId().toString(), successor.provisionalOf());
        assertEquals("2026-12-08", successor.dueDate());

        f.service.updateTask(f.service.getAllTasks().stream().filter(x -> x.id() == successor.id()).findFirst().orElseThrow()
                .withTitle("Weekly (edited offline)"));
        f.service.deleteTask(successor.id());
        f.service.markUndone(f.weekly.id());
        f.service.markDone(f.weekly.id());
        f.reopen();
        f.service.markUndone(f.weekly.id());
        f.service.markDone(f.weekly.id());
        assertEquals(1, taskRows(file).stream().filter(r -> r.syncId().equals(successorUuid)).count(),
                "one successor per occurrence, even after delete, toggles and restart");
        Row hidden = taskRows(file).stream().filter(r -> r.syncId().equals(successorUuid)).findFirst().orElseThrow();
        assertTrue(hidden.hidden(), "a deleted task keeps its hidden identity row");
        List<String> successorOps = ops(file).stream().filter(op -> op.taskUuid().equals(successorUuid)).map(Op::method).toList();
        assertEquals(List.of("PUT", "DELETE"), successorOps, "dependent offline edit then delete, no CREATE");

        // undo after a delete creates a fresh identity and keeps the hidden original
        Task gone = f.service.createTask("To delete", null, null, Priority.LOW);
        f.service.deleteTask(gone.id());
        Task restored = f.service.undoDelete();
        assertNotEquals(gone.syncId(), restored.syncId());
        assertTrue(taskRows(file).stream().anyMatch(r -> r.syncId().equals(gone.syncId().toString()) && r.hidden()));
        assertEquals("POST", ops(file).getLast().method());
        assertEquals(restored.syncId().toString(), ops(file).getLast().taskUuid());
        assertInvariants(file);
    }

    @Test
    void repeatedAccountOpeningAndAccountChangesKeepWorkWithItsAccount() throws Exception {
        Path file = dir.resolve("accounts.sqlite");
        UUID aliceId = UUID.fromString("22222222-2222-4222-8222-222222222222");
        UUID bobId = UUID.fromString("33333333-3333-4333-8333-333333333333");
        long alice;
        long bob;
        long aliceOtherOrigin;
        Task aliceTask;
        try (DatabaseManager db = new DatabaseManager(file.toString())) {
            AccountWorkspaceService accounts = new AccountWorkspaceService(db);
            alice = accounts.openAccount("https://daymark.example", aliceId, "alice");
            assertEquals(alice, accounts.openAccount("HTTPS://Daymark.Example:443", aliceId, "alice-renamed"));
            assertEquals(alice, accounts.openAccount("https://daymark.example", aliceId, "alice"));
            bob = accounts.openAccount("https://daymark.example", bobId, "bob");
            aliceOtherOrigin = accounts.openAccount("https://other.example", aliceId, "alice");
            assertEquals(3, Set.of(alice, bob, aliceOtherOrigin).size());

            TaskService aliceService = new TaskService(new SyncingTaskRepository(db, alice), CLOCK);
            aliceTask = aliceService.createTask("Alice task", null, null, Priority.LOW);
            TaskService bobService = new TaskService(new SyncingTaskRepository(db, bob), CLOCK);
            bobService.createTask("Bob task", null, null, Priority.LOW);
            var before = observe(file);
            assertThrows(IllegalStateException.class, () -> bobService.updateTask(aliceTask.withTitle("hijacked")),
                    "another account must not be able to change Alice's task");
            bobService.deleteTask(aliceTask.id());
            bobService.markDone(aliceTask.id());
            assertEquals(before, observe(file), "cross-account calls must not write anything");
            assertTrue(new TaskService(new SyncingTaskRepository(db, aliceOtherOrigin), CLOCK).getAllTasks().isEmpty());
        }
        try (DatabaseManager db = new DatabaseManager(file.toString())) {
            AccountWorkspaceService accounts = new AccountWorkspaceService(db);
            assertEquals(alice, accounts.openAccount("https://daymark.example", aliceId, "alice"));
            assertEquals(List.of("Alice task"), new TaskService(new SyncingTaskRepository(db, alice), CLOCK)
                    .getAllTasks().stream().map(Task::title).toList());
            assertEquals(List.of("Bob task"), new TaskService(new SyncingTaskRepository(db, bob), CLOCK)
                    .getAllTasks().stream().map(Task::title).toList());
        }
        try (Connection c = readOnly(file); Statement s = c.createStatement();
             ResultSet r = s.executeQuery("SELECT count(*) FROM sync_accounts")) {
            r.next();
            assertEquals(3, r.getInt(1), "repeated opening must not duplicate accounts");
        }
        assertInvariants(file);
    }
}
