package com.daymark.server;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.json.JsonMapper;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Persistence tests against real PostgreSQL that never use the HTTP write endpoints. Every test gets its own
 * disposable database inside a disposable container, migrated by the production Flyway scripts, and seeds rows
 * through SQL fixtures or repository operations that respect the counter, event and deferred-reference rules.
 */
@Testcontainers
class PostgresPersistenceIT {
    // Same pinned PostgreSQL 18.7 image as PostgresContractIT.
    @Container
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(DockerImageName.parse(
            "postgres@sha256:e742a2668255221388004f3a42b6150a2103f5054ab3a4a93ae9e4f01e551c35"));

    private static final Instant BASE_TIME = Instant.parse("2026-11-01T09:00:00Z");
    private static final String UNIQUE_VIOLATION = "23505";
    private static final String FOREIGN_KEY_VIOLATION = "23503";
    private static final String CHECK_VIOLATION = "23514";
    private static final String TRANSACTION_ABORTED = "25P02";

    private String database;
    private String url;

    /** One fixture row. Versions are assigned 1..n in order, so parents must precede their successors. */
    private record Row(UUID id, String title, boolean deleted, UUID parent) {
        static Row live(UUID id, String title) { return new Row(id, title, false, null); }
        static Row tombstone(UUID id, String title) { return new Row(id, title, true, null); }
        static Row successor(UUID id, String title, UUID parent) { return new Row(id, title, false, parent); }
    }

    @BeforeEach
    void createDisposableDatabase() throws SQLException {
        database = "daymark_" + UUID.randomUUID().toString().replace("-", "");
        try (Connection admin = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             Statement s = admin.createStatement()) {
            s.execute("CREATE DATABASE " + database);
        }
        url = "jdbc:postgresql://" + POSTGRES.getHost() + ":" + POSTGRES.getMappedPort(PostgreSQLContainer.POSTGRESQL_PORT)
                + "/" + database;
    }

    @AfterEach
    void dropDisposableDatabase() throws SQLException {
        try (Connection admin = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             Statement s = admin.createStatement()) {
            s.execute("DROP DATABASE IF EXISTS " + database + " WITH (FORCE)");
        }
    }

    // ---------------------------------------------------------------- schema and Flyway

    @Test
    void freshDatabaseIsInitializedByTheProductionFlywayMigration() throws SQLException {
        var result = flyway().migrate();
        assertEquals(3, result.migrationsExecuted);
        assertEquals("3", result.targetSchemaVersion);
        assertTrue(flyway().validateWithResult().validationSuccessful);

        assertEquals(Set.of("accounts", "account_change_counters", "change_events", "tasks", "operation_receipts",
                        "device_grants", "flyway_schema_history"),
                Set.copyOf(strings("SELECT table_name FROM information_schema.tables WHERE table_schema = 'public'")));
        assertEquals(List.of("tasks_live_account_id_idx"),
                strings("SELECT indexname FROM pg_indexes WHERE tablename = 'tasks' AND indexdef LIKE '%WHERE (deleted_at IS NULL)%'"));
        // Only the two version references are deferred to commit; ownership references are checked per statement.
        assertEquals(List.of("operation_receipts:account_id,event_version", "tasks:account_id,version"), strings("""
                SELECT c.conrelid::regclass || ':' || string_agg(a.attname, ',' ORDER BY k.ordinality)
                FROM pg_constraint c CROSS JOIN LATERAL unnest(c.conkey) WITH ORDINALITY AS k(attnum, ordinality)
                JOIN pg_attribute a ON a.attrelid = c.conrelid AND a.attnum = k.attnum
                WHERE c.contype = 'f' AND c.condeferrable AND c.condeferred
                GROUP BY c.oid, c.conrelid ORDER BY 1
                """));
        assertEquals(0L, count("SELECT count(*) FROM tasks"));
    }

    @Test
    void upgradePreservesLegacyRowsAndDoesNotLinkThemToGithub() throws Exception {
        Flyway.configure().dataSource(url, POSTGRES.getUsername(), POSTGRES.getPassword())
                .target("1").load().migrate();
        UUID legacy = UUID.randomUUID(), task = UUID.randomUUID(), operation = UUID.randomUUID();
        byte[] fingerprint = new byte[33], body = new byte[] {0, 1, -1, 42};
        fingerprint[0] = 7;
        try (Connection c = transaction()) {
            update(c, "INSERT INTO account_change_counters(account_id, last_version) VALUES (?, 1)", legacy);
            insertEvent(c, legacy, 1);
            insertTask(c, legacy, task, 1, false, null);
            update(c, "INSERT INTO operation_receipts(account_id, operation_id, method, target_id, fingerprint, status, body, event_version) VALUES (?, ?, 'POST', ?, ?, 201, ?, 1)",
                    legacy, operation, task, fingerprint, body);
            c.commit();
        }
        flyway().migrate();
        assertEquals(1L, count("SELECT last_version FROM account_change_counters WHERE account_id = '" + legacy + "'"));
        assertEquals(1L, count("SELECT count(*) FROM change_events WHERE account_id = '" + legacy + "'"));
        assertEquals(task, repository().find(legacy, task).orElseThrow().id());
        try (Connection c = transaction(); PreparedStatement q = c.prepareStatement(
                "SELECT fingerprint, body FROM operation_receipts WHERE account_id = ? AND operation_id = ?")) {
            q.setObject(1, legacy);
            q.setObject(2, operation);
            try (ResultSet rows = q.executeQuery()) {
                assertTrue(rows.next());
                assertArrayEquals(fingerprint, rows.getBytes(1));
                assertArrayEquals(body, rows.getBytes(2));
            }
        }
        var source = dataSource();
        var accounts = new AccountRepository(JdbcClient.create(source), new DataSourceTransactionManager(source));
        UUID signedIn = accounts.findOrCreate(1234567);
        assertNotEquals(legacy, signedIn);
        assertEquals(1L, count("SELECT count(*) FROM accounts WHERE account_id = '" + legacy + "' AND github_user_id IS NULL"));
        assertTrue(repository().find(signedIn, task).isEmpty());
    }

    @Test
    void concurrentFirstSigninConvergesAndRejectsInvalidGithubIds() throws Exception {
        flyway().migrate();
        var source = dataSource();
        var accounts = new AccountRepository(JdbcClient.create(source), new DataSourceTransactionManager(source));
        assertThrows(IllegalArgumentException.class, () -> accounts.findOrCreate(0));
        assertThrows(IllegalArgumentException.class, () -> accounts.findOrCreate(-1));
        var pool = java.util.concurrent.Executors.newFixedThreadPool(8);
        var start = new java.util.concurrent.CountDownLatch(1);
        try {
            var futures = new ArrayList<java.util.concurrent.Future<UUID>>();
            for (int i = 0; i < 8; i++) {
                futures.add(pool.submit(() -> { start.await(); return accounts.findOrCreate(42); }));
            }
            start.countDown();
            UUID first = futures.get(0).get(30, java.util.concurrent.TimeUnit.SECONDS);
            for (var future : futures) assertEquals(first, future.get(30, java.util.concurrent.TimeUnit.SECONDS));
            assertEquals(first, accounts.findOrCreate(42));
            assertEquals(1L, count("SELECT count(*) FROM accounts WHERE github_user_id = 42"));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void flywayRevalidatesExistingDataAndRefusesToRunOverAnAlteredHistory() throws SQLException {
        flyway().migrate();
        UUID account = UUID.randomUUID(), task = UUID.randomUUID();
        seed(account, Row.live(task, "kept"));

        var again = flyway().migrate();
        assertEquals(0, again.migrationsExecuted);
        assertTrue(flyway().validateWithResult().validationSuccessful);
        assertEquals("kept", repository().find(account, task).orElseThrow().title());

        execute("UPDATE flyway_schema_history SET checksum = checksum + 1 WHERE version = '1'");
        assertFalse(flyway().validateWithResult().validationSuccessful);
        assertThrows(FlywayException.class, () -> flyway().migrate());
        assertThrows(FlywayException.class, () -> flyway().clean());
        assertThrows(Exception.class, () -> new SpringApplicationBuilder(DaymarkServer.class).run(applicationSettings()).close(),
                "The application's validate-on-migrate must refuse to start on an altered migration history");

        assertEquals(1L, count("SELECT count(*) FROM tasks"));
        assertEquals(1L, count("SELECT count(*) FROM change_events"));
        assertEquals("kept", repository().find(account, task).orElseThrow().title());
    }

    @Test
    void committedRowsSurviveReconnectionAndApplicationRestarts() throws SQLException {
        flyway().migrate();
        UUID account = UUID.randomUUID(), live = UUID.randomUUID(), gone = UUID.randomUUID();
        seed(account, Row.live(live, "durable"), Row.tombstone(gone, "removed"));

        // A fresh DataSource opens new physical connections, so nothing comes from a session or pool cache.
        PostgresTaskRepository reconnected = repository();
        assertEquals(List.of(live), ids(reconnected.findLiveAfter(account, null, 10)));
        assertNotNull(reconnected.find(account, gone).orElseThrow().deletedAt());

        for (int start = 0; start < 2; start++) {
            try (var app = new SpringApplicationBuilder(DaymarkServer.class).run(applicationSettings())) {
                app.getBean(Flyway.class).validate();
                var store = app.getBean(PostgresTaskRepository.class);
                var listed = store.findLiveAfter(account, null, 10);
                assertEquals(List.of(live), ids(listed), "start " + start);
                assertEquals("durable", listed.get(0).title());
                assertEquals(1L, listed.get(0).version());
                assertTrue(store.findEventsAfter(account, 2, 10).isEmpty());
            }
        }
        assertEquals(3L, count("SELECT count(*) FROM flyway_schema_history WHERE success"));
    }

    // ---------------------------------------------------------------- repository reads

    @Test
    void repositoryReadsAreScopedToTheAccount() throws SQLException {
        flyway().migrate();
        UUID first = UUID.randomUUID(), second = UUID.randomUUID(), shared = UUID.randomUUID(), own = UUID.randomUUID();
        seed(first, Row.live(shared, "first copy"), Row.live(own, "first only"));
        seed(second, Row.live(shared, "second copy"));

        PostgresTaskRepository store = repository();
        assertEquals(sortedUnsigned(List.of(shared, own)), ids(store.findLiveAfter(first, null, 10)));
        assertEquals(List.of(shared), ids(store.findLiveAfter(second, null, 10)));
        assertEquals("first copy", store.find(first, shared).orElseThrow().title());
        assertEquals("second copy", store.find(second, shared).orElseThrow().title());
        assertTrue(store.find(second, own).isEmpty());
        assertTrue(store.findLiveAfter(UUID.randomUUID(), null, 10).isEmpty());
        assertEquals(List.of(2L), store.findEventsAfter(first, 1, 10).stream().map(ChangeRepository.Event::version).toList());
        assertTrue(store.findEventsAfter(second, 1, 10).isEmpty());
    }

    @Test
    void livePagesFollowPostgresUnsignedUuidOrderWithoutGapsOrRepeats() throws SQLException {
        flyway().migrate();
        // java.util.UUID#compareTo is signed, so it orders the 8000... half before the 7fff... half. PostgreSQL orders
        // the 16 bytes unsigned, which is the same as comparing the lowercase hyphenated text.
        List<UUID> ids = List.of(
                UUID.fromString("ffffffff-ffff-ffff-ffff-ffffffffffff"),
                UUID.fromString("80000000-0000-0000-0000-000000000000"),
                UUID.fromString("7fffffff-ffff-ffff-ffff-ffffffffffff"),
                UUID.fromString("00000000-0000-0000-8000-000000000000"),
                UUID.fromString("00000000-0000-0000-7fff-ffffffffffff"),
                UUID.fromString("00000000-0000-0000-0000-000000000000"),
                UUID.fromString("0000000a-0000-0000-0000-000000000000"));
        UUID account = UUID.randomUUID();
        seed(account, ids.stream().map(id -> Row.live(id, "t")).toArray(Row[]::new));
        List<UUID> expected = sortedUnsigned(ids);
        assertNotEquals(ids.stream().sorted().toList(), expected, "fixture must distinguish signed from unsigned order");
        assertEquals(expected, uuids("SELECT task_id FROM tasks ORDER BY task_id"));

        PostgresTaskRepository store = repository();
        for (int size : List.of(1, 2, 3, 7, 50)) {
            List<UUID> walked = new ArrayList<>();
            UUID after = null;
            List<TaskEntry> page;
            do {
                page = store.findLiveAfter(account, after, size);
                assertTrue(page.size() <= size);
                page.forEach(task -> walked.add(task.id()));
                after = page.isEmpty() ? after : page.get(page.size() - 1).id();
            } while (page.size() == size);
            assertEquals(expected, walked, "page size " + size);
        }
        assertEquals(expected.subList(4, 7), ids(store.findLiveAfter(account, expected.get(3), 10)));
        assertTrue(store.findLiveAfter(account, expected.get(6), 10).isEmpty());
        assertThrows(IllegalArgumentException.class, () -> store.findLiveAfter(account, null, 0));
    }

    @Test
    void tombstonesAreExcludedFromLivePagesButStillOccupyTheirIdentity() throws SQLException {
        flyway().migrate();
        UUID account = UUID.randomUUID();
        UUID a = UUID.fromString("10000000-0000-0000-0000-000000000000");
        UUID b = UUID.fromString("20000000-0000-0000-0000-000000000000");
        UUID c = UUID.fromString("30000000-0000-0000-0000-000000000000");
        UUID d = UUID.fromString("40000000-0000-0000-0000-000000000000");
        seed(account, Row.live(a, "a"), Row.tombstone(b, "b"), Row.tombstone(c, "c"), Row.live(d, "d"));

        PostgresTaskRepository store = repository();
        assertEquals(List.of(a, d), ids(store.findLiveAfter(account, null, 10)));
        assertEquals(List.of(a), ids(store.findLiveAfter(account, null, 1)));
        assertEquals(List.of(d), ids(store.findLiveAfter(account, a, 1)), "a page skips consecutive tombstones");
        assertEquals(List.of(d), ids(store.findLiveAfter(account, b, 10)), "a tombstone id is a valid page boundary");
        TaskEntry tombstone = store.find(account, b).orElseThrow();
        assertEquals(tombstone.updatedAt(), tombstone.deletedAt());

        try (Connection c1 = transaction()) {
            assertSqlState(UNIQUE_VIOLATION, () -> insertTask(c1, account, b, 1, false, null));
        }
    }

    @Test
    void repositoryOperationsCommitCounterEventAndTaskTogetherOrNotAtAll() {
        flyway().migrate();
        UUID account = UUID.randomUUID(), task = UUID.randomUUID();
        var source = dataSource();
        JdbcClient.create(source).sql("INSERT INTO accounts(account_id) VALUES (?)").param(account).update();
        PostgresTaskRepository store = repository(source);
        var transactions = new TransactionTemplate(new DataSourceTransactionManager(source));

        assertThrows(IllegalStateException.class, () -> transactions.executeWithoutResult(status -> {
            write(store, account, task, "rolled back");
            throw new IllegalStateException("abort before commit");
        }));
        assertTrue(store.find(account, task).isEmpty());
        assertEquals(0L, JdbcClient.create(source).sql("SELECT count(*) FROM account_change_counters").query(Long.class).single());

        transactions.executeWithoutResult(status -> write(store, account, task, "committed"));
        TaskEntry saved = repository().find(account, task).orElseThrow();
        assertEquals("committed", saved.title());
        assertEquals(1L, saved.version());
        assertEquals(1L, JdbcClient.create(source).sql("SELECT last_version FROM account_change_counters WHERE account_id = ?")
                .param(account).query(Long.class).single());
    }

    // ---------------------------------------------------------------- constraint regressions (statement boundary)

    @Test
    void duplicateAccountAndTaskIdentityIsRejectedAtTheStatement() throws SQLException {
        flyway().migrate();
        UUID account = UUID.randomUUID(), other = UUID.randomUUID(), task = UUID.randomUUID();
        seed(account, Row.live(task, "original"));
        seed(other, Row.live(task, "same id, other account"));

        try (Connection c = transaction()) {
            insertEvent(c, account, 2);
            assertSqlState(UNIQUE_VIOLATION, () -> insertTask(c, account, task, 2, false, null));
            assertTransactionAborted(c);
            c.rollback();
        }
        PostgresTaskRepository store = repository();
        assertEquals("original", store.find(account, task).orElseThrow().title());
        assertEquals(1L, count("SELECT count(*) FROM tasks WHERE task_id = '" + task + "' AND account_id = '" + account + "'"));
        assertEquals(1L, count("SELECT count(*) FROM change_events WHERE account_id = '" + account + "'"));

        var duplicate = new TaskEntry(account, task, "copy", null, null, com.daymark.domain.Priority.LOW,
                com.daymark.domain.Recurrence.NONE, false, java.time.LocalDateTime.parse("2026-11-01T09:00"),
                BASE_TIME, null, 1);
        RuntimeException ex = assertThrows(RuntimeException.class, () -> store.insert(duplicate, null));
        assertEquals(UNIQUE_VIOLATION, sqlState(ex));
    }

    @Test
    void parentsMustBelongToTheSameAccountAndHaveOneSuccessor() throws SQLException {
        flyway().migrate();
        UUID owner = UUID.randomUUID(), stranger = UUID.randomUUID();
        UUID parent = UUID.randomUUID(), child = UUID.randomUUID();
        seed(owner, Row.live(parent, "parent"), Row.successor(child, "successor", parent));
        seed(stranger, Row.live(UUID.randomUUID(), "unrelated"));

        try (Connection c = transaction()) {
            insertEvent(c, stranger, 2);
            assertSqlState(FOREIGN_KEY_VIOLATION, () -> insertTask(c, stranger, UUID.randomUUID(), 2, false, parent));
            assertTransactionAborted(c);
            c.rollback();
        }
        try (Connection c = transaction()) {
            insertEvent(c, owner, 3);
            assertSqlState(UNIQUE_VIOLATION, () -> insertTask(c, owner, UUID.randomUUID(), 3, false, parent));
            c.rollback();
        }
        try (Connection c = transaction()) {
            insertEvent(c, owner, 3);
            UUID self = UUID.randomUUID();
            assertSqlState(CHECK_VIOLATION, () -> insertTask(c, owner, self, 3, false, self));
            c.rollback();
        }
        assertEquals(1L, count("SELECT count(*) FROM tasks WHERE parent_id IS NOT NULL"));
        assertEquals(0L, count("SELECT count(*) FROM tasks WHERE account_id = '" + stranger + "' AND parent_id IS NOT NULL"));
    }

    @Test
    void accountCountersCannotBeNegative() throws SQLException {
        flyway().migrate();
        UUID account = UUID.randomUUID();
        try (Connection c = transaction()) {
            assertSqlState(CHECK_VIOLATION, () -> update(c, "INSERT INTO account_change_counters(account_id, last_version) VALUES (?, -1)", account));
            c.rollback();
        }
        seed(account, Row.live(UUID.randomUUID(), "t"));
        try (Connection c = transaction()) {
            assertSqlState(CHECK_VIOLATION, () -> update(c, "UPDATE account_change_counters SET last_version = -1 WHERE account_id = ?", account));
            c.rollback();
        }
        assertEquals(1L, count("SELECT last_version FROM account_change_counters WHERE account_id = '" + account + "'"));
        assertEquals(0L, count("SELECT count(*) FROM account_change_counters WHERE last_version < 0"));
    }

    @Test
    void taskAndEventVersionsMustBePositive() throws SQLException {
        flyway().migrate();
        UUID account = UUID.randomUUID();
        seed(account, Row.live(UUID.randomUUID(), "t"));
        try (Connection c = transaction()) {
            // The check fails at the statement even though the version reference itself is deferred.
            assertSqlState(CHECK_VIOLATION, () -> insertTask(c, account, UUID.randomUUID(), 0, false, null));
            c.rollback();
        }
        try (Connection c = transaction()) {
            assertSqlState(CHECK_VIOLATION, () -> insertTask(c, account, UUID.randomUUID(), -4, false, null));
            c.rollback();
        }
        try (Connection c = transaction()) {
            assertSqlState(CHECK_VIOLATION, () -> insertEvent(c, account, 0));
            c.rollback();
        }
        assertEquals(1L, count("SELECT count(*) FROM tasks"));
        assertEquals(0L, count("SELECT count(*) FROM tasks WHERE version <= 0"));
    }

    @Test
    void ownershipAndShapeChecksFailAtTheStatement() throws SQLException {
        flyway().migrate();
        UUID account = UUID.randomUUID();
        seed(account, Row.live(UUID.randomUUID(), "t"));
        try (Connection c = transaction()) {
            UUID noCounter = UUID.randomUUID();
            assertSqlState(FOREIGN_KEY_VIOLATION, () -> insertTask(c, noCounter, UUID.randomUUID(), 1, false, null));
            c.rollback();
        }
        try (Connection c = transaction()) {
            assertSqlState(FOREIGN_KEY_VIOLATION, () -> insertEvent(c, UUID.randomUUID(), 1));
            c.rollback();
        }
        try (Connection c = transaction()) {
            assertSqlState(CHECK_VIOLATION, () -> update(c,
                    "INSERT INTO change_events(account_id, version, changes) VALUES (?, 2, '[]'::json)", account));
            c.rollback();
        }
        try (Connection c = transaction()) {
            insertEvent(c, account, 2);
            assertSqlState(CHECK_VIOLATION, () -> update(c, """
                    INSERT INTO tasks(account_id, task_id, title_json, priority, recurrence, done, created_at, updated_at, deleted_at, version)
                    VALUES (?, ?, '"t"', 'MEDIUM', 'NONE', false, '2026-11-01T09:00', now(), now() - interval '1 second', 2)
                    """, account, UUID.randomUUID()));
            c.rollback();
        }
        assertEquals(1L, count("SELECT count(*) FROM tasks"));
    }

    // ---------------------------------------------------------------- constraint regressions (commit boundary)

    @Test
    void taskVersionReferencesAreDeferredUntilCommit() throws SQLException {
        flyway().migrate();
        UUID account = UUID.randomUUID();
        seed(account, Row.live(UUID.randomUUID(), "t"));

        UUID orphan = UUID.randomUUID();
        try (Connection c = transaction()) {
            insertTask(c, account, orphan, 7, false, null);
            assertSqlState(FOREIGN_KEY_VIOLATION, c::commit);
        }
        assertEquals(0L, count("SELECT count(*) FROM tasks WHERE task_id = '" + orphan + "'"));

        try (Connection c = transaction()) {
            update(c, "SET CONSTRAINTS ALL IMMEDIATE");
            assertSqlState(FOREIGN_KEY_VIOLATION, () -> insertTask(c, account, orphan, 7, false, null));
            c.rollback();
        }

        // Within one transaction the event may be written after the task, as the mutation service does.
        try (Connection c = transaction()) {
            insertTask(c, account, orphan, 2, false, null);
            insertEvent(c, account, 2);
            update(c, "UPDATE account_change_counters SET last_version = 2 WHERE account_id = ?", account);
            c.commit();
        }
        assertEquals(2L, repository().find(account, orphan).orElseThrow().version());
    }

    @Test
    void receiptEventReferencesAreDeferredUntilCommit() throws SQLException {
        flyway().migrate();
        UUID account = UUID.randomUUID();
        seed(account, Row.live(UUID.randomUUID(), "t"));

        try (Connection c = transaction()) {
            insertReceipt(c, account, UUID.randomUUID(), 9L);
            assertSqlState(FOREIGN_KEY_VIOLATION, c::commit);
        }
        try (Connection c = transaction()) {
            insertReceipt(c, account, UUID.randomUUID(), 1L);
            insertReceipt(c, account, UUID.randomUUID(), null);
            c.commit();
        }
        assertEquals(2L, count("SELECT count(*) FROM operation_receipts"));

        var store = repository();
        var receipt = new PostgresTaskRepository.Receipt("PUT", UUID.randomUUID(), new byte[33], 200, new byte[] {1});
        RuntimeException ex = assertThrows(RuntimeException.class,
                () -> store.storeReceipt(account, UUID.randomUUID(), receipt, 42L));
        assertEquals(FOREIGN_KEY_VIOLATION, sqlState(ex), "an autocommit statement commits, so the deferred check fires");
        assertEquals(2L, count("SELECT count(*) FROM operation_receipts"));
    }

    // ---------------------------------------------------------------- fixtures and helpers

    private Flyway flyway() {
        return Flyway.configure().dataSource(url, POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("classpath:db/migration").cleanDisabled(true).validateOnMigrate(true).load();
    }

    private DriverManagerDataSource dataSource() {
        return new DriverManagerDataSource(url, POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    private PostgresTaskRepository repository() {
        return repository(dataSource());
    }

    private static PostgresTaskRepository repository(javax.sql.DataSource source) {
        return new PostgresTaskRepository(JdbcClient.create(source), JsonMapper.builder().build());
    }

    private String[] applicationSettings() {
        return new String[] {
                "--spring.datasource.url=" + url,
                "--spring.datasource.username=" + POSTGRES.getUsername(),
                "--spring.datasource.password=" + POSTGRES.getPassword(),
                "--spring.flyway.url=" + url,
                "--spring.flyway.user=" + POSTGRES.getUsername(),
                "--spring.flyway.password=" + POSTGRES.getPassword(),
                "--daymark.cursors.active-key-id=test",
                "--daymark.cursors.keys.test=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",
                "--server.port=0"
        };
    }

    private Connection transaction() throws SQLException {
        Connection c = DriverManager.getConnection(url, POSTGRES.getUsername(), POSTGRES.getPassword());
        c.setAutoCommit(false);
        return c;
    }

    /** Seeds one account in a single transaction: counter, one event per row, then rows at versions 1..n. */
    private void seed(UUID account, Row... rows) throws SQLException {
        try (Connection c = transaction()) {
            update(c, "INSERT INTO accounts(account_id) VALUES (?)", account);
            update(c, "INSERT INTO account_change_counters(account_id, last_version) VALUES (?, " + rows.length + ")", account);
            for (int i = 0; i < rows.length; i++) {
                insertEvent(c, account, i + 1);
                Row row = rows[i];
                insertTask(c, account, row.id(), i + 1, row.deleted(), row.parent(), row.title());
            }
            c.commit();
        }
    }

    /** Mirrors TaskMutationService: lock and advance the counter, append the event, insert the task. */
    private static void write(PostgresTaskRepository store, UUID account, UUID task, String title) {
        store.lockAccount(account);
        long version = store.advanceVersion(account);
        store.appendEvent(account, version, "[{\"kind\":\"upsert\"}]");
        store.insert(new TaskEntry(account, task, title, null, LocalDate.of(2026, 12, 1), com.daymark.domain.Priority.HIGH,
                com.daymark.domain.Recurrence.NONE, false, java.time.LocalDateTime.parse("2026-11-01T09:00"),
                BASE_TIME, null, version), null);
    }

    private static void insertEvent(Connection c, UUID account, long version) throws SQLException {
        try (PreparedStatement s = c.prepareStatement(
                "INSERT INTO change_events(account_id, version, changes) VALUES (?, ?, '[{\"kind\":\"upsert\"}]'::json)")) {
            s.setObject(1, account);
            s.setLong(2, version);
            s.executeUpdate();
        }
    }

    private static void insertTask(Connection c, UUID account, UUID id, long version, boolean deleted, UUID parent) throws SQLException {
        insertTask(c, account, id, version, deleted, parent, "t");
    }

    private static void insertTask(Connection c, UUID account, UUID id, long version, boolean deleted, UUID parent, String title)
            throws SQLException {
        OffsetDateTime updated = BASE_TIME.plusSeconds(Math.max(version, 0)).atOffset(ZoneOffset.UTC);
        try (PreparedStatement s = c.prepareStatement("""
                INSERT INTO tasks(account_id, task_id, title_json, description_json, due_date, priority, recurrence, done,
                                  created_at, updated_at, deleted_at, version, parent_id)
                VALUES (?, ?, ?, NULL, NULL, 'MEDIUM', 'NONE', false, '2026-11-01T09:00', ?, ?, ?, ?)
                """)) {
            s.setObject(1, account);
            s.setObject(2, id);
            s.setString(3, "\"" + title + "\"");
            s.setObject(4, updated);
            s.setObject(5, deleted ? updated : null, java.sql.Types.TIMESTAMP_WITH_TIMEZONE);
            s.setLong(6, version);
            s.setObject(7, parent, java.sql.Types.OTHER);
            s.executeUpdate();
        }
    }

    private static void insertReceipt(Connection c, UUID account, UUID operation, Long eventVersion) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("""
                INSERT INTO operation_receipts(account_id, operation_id, method, target_id, fingerprint, status, body, event_version)
                VALUES (?, ?, 'POST', ?, ?, 201, ?, ?)
                """)) {
            s.setObject(1, account);
            s.setObject(2, operation);
            s.setObject(3, UUID.randomUUID());
            s.setBytes(4, new byte[33]);
            s.setBytes(5, new byte[] {1});
            s.setObject(6, eventVersion, java.sql.Types.BIGINT);
            s.executeUpdate();
        }
    }

    private static void update(Connection c, String sql, Object... values) throws SQLException {
        try (PreparedStatement s = c.prepareStatement(sql)) {
            for (int i = 0; i < values.length; i++) s.setObject(i + 1, values[i]);
            s.executeUpdate();
        }
    }

    private void execute(String sql) throws SQLException {
        try (Connection c = DriverManager.getConnection(url, POSTGRES.getUsername(), POSTGRES.getPassword());
             Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    private long count(String sql) throws SQLException {
        try (Connection c = DriverManager.getConnection(url, POSTGRES.getUsername(), POSTGRES.getPassword());
             Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private List<String> strings(String sql) throws SQLException {
        try (Connection c = DriverManager.getConnection(url, POSTGRES.getUsername(), POSTGRES.getPassword());
             Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            List<String> values = new ArrayList<>();
            while (rs.next()) values.add(rs.getString(1));
            return values;
        }
    }

    private List<UUID> uuids(String sql) throws SQLException {
        return strings(sql).stream().map(UUID::fromString).toList();
    }

    private static List<UUID> ids(List<TaskEntry> tasks) {
        return tasks.stream().map(TaskEntry::id).toList();
    }

    private static List<UUID> sortedUnsigned(List<UUID> ids) {
        return ids.stream().sorted(Comparator.comparing(UUID::toString)).toList();
    }

    private interface SqlAction {
        void run() throws SQLException;
    }

    private static void assertSqlState(String expected, SqlAction action) {
        SQLException ex = assertThrows(SQLException.class, action::run);
        assertEquals(expected, ex.getSQLState(), ex.getMessage());
    }

    private static void assertTransactionAborted(Connection c) {
        assertSqlState(TRANSACTION_ABORTED, () -> update(c, "SELECT 1"));
    }

    private static String sqlState(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof SQLException sql) return sql.getSQLState();
        }
        return null;
    }
}
