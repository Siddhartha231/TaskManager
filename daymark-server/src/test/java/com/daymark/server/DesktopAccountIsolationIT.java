package com.daymark.server;

import com.daymark.auth.DeviceAuthClient.Account;
import com.daymark.domain.Priority;
import com.daymark.domain.Task;
import com.daymark.persistence.AccountWorkspaceService;
import com.daymark.persistence.DatabaseManager;
import com.daymark.persistence.SQLiteChangePageStore;
import com.daymark.persistence.SQLiteOutboxStore;
import com.daymark.persistence.SQLiteOutboxStore.Counts;
import com.daymark.persistence.SyncingTaskRepository;
import com.daymark.service.TaskService;
import com.daymark.sync.ChangeFeedClient;
import com.daymark.sync.OutboundSyncEngine;
import com.daymark.sync.OutboundSyncEngine.Binding;
import com.daymark.sync.OutboxDeliveryClient;
import com.daymark.sync.SyncStatus;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import javax.sql.DataSource;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;

import static com.daymark.server.PostgresHttpTestSupport.NOW;
import static com.daymark.sync.SyncStatus.State.SYNCED;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * Two Daymark accounts on desktop replicas against the real server and PostgreSQL. Desktop 1 signs in to one account,
 * then switches to the other in the same SQLite file the way the app does: one worker, deactivated and reactivated with
 * a new binding. Desktop 2 stays signed in to the second account.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(PostgresHttpTestSupport.FixedClock.class)
class DesktopAccountIsolationIT {
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final LocalDate DUE = LocalDate.of(2026, 12, 4);
    private static final SyncStatus CLEAN = new SyncStatus(SYNCED, 0, 0, 0);

    @DynamicPropertySource
    static void settings(DynamicPropertyRegistry properties) {
        PostgresHttpTestSupport.database(properties);
        DeviceAuthenticationIT.authSettings("101,202").forEach((key, value) -> properties.add(key, () -> value));
    }

    @LocalServerPort int port;
    @Autowired DaymarkTokens tokens;
    @Autowired PageTokens pageTokens;
    @Autowired DataSource dataSource;
    @TempDir Path sharedDirectory;
    @TempDir Path secondDirectory;

    private final List<Desktop> desktops = new ArrayList<>();
    private JdbcClient postgres;

    @AfterEach
    void closeDesktops() {
        desktops.forEach(Desktop::close);
    }

    @Test
    void accountsSharingOneDesktopFileStayIsolatedFromEachOtherAndFromTheServer() throws Exception {
        postgres = JdbcClient.create(dataSource);
        Account ada = account("ada");
        Account bea = account("bea");
        String origin = "http://127.0.0.1:" + port;
        Desktop shared = open(sharedDirectory);
        Desktop second = open(secondDirectory);

        Workspace adaOnShared = shared.signIn(origin, ada, 1);
        Task adaTask = adaOnShared.tasks.createTask("Ada's plan", "Private to Ada", DUE, Priority.HIGH);
        shared.sync(CLEAN);
        // Ada edits offline, then signs out with the edit still queued.
        Task adaOfflineEdit = adaOnShared.tasks.updateTask(adaTask.withTitle("Ada's queued edit"));
        assertEquals(new Counts(1, 0, 0), shared.outbox.counts(adaOnShared.localAccount));

        Workspace beaOnShared = shared.signIn(origin, bea, 2);
        assertEquals(Map.of(), beaOnShared.visibleTitles(), "Bea's workspace starts empty on the shared desktop");
        Task beaTask = beaOnShared.tasks.createTask("Bea's errand", null, DUE.plusDays(1), Priority.LOW);
        shared.sync(CLEAN);

        assertEquals(Map.of(adaTask.syncId(), adaTask.title()), serverTitles(ada),
                "Ada's queued edit is not sent while Bea is signed in");
        assertEquals(Map.of(beaTask.syncId(), beaTask.title()), serverTitles(bea));
        assertEquals(new Counts(1, 0, 0), shared.outbox.counts(adaOnShared.localAccount), "Ada's edit stays queued");
        assertEquals(new Counts(0, 0, 0), shared.outbox.counts(beaOnShared.localAccount));

        Workspace beaOnSecond = second.signIn(origin, bea, 1);
        second.sync(CLEAN);
        assertEquals(Map.of(beaTask.syncId(), beaTask.title()), beaOnSecond.visibleTitles(),
                "the second desktop pulls only Bea's task");
        Task beaEdit = beaOnSecond.tasks.updateTask(beaOnSecond.task(beaTask.syncId()).withTitle("Bea's errand, edited"));
        second.sync(CLEAN);

        Workspace adaAgain = shared.signIn(origin, ada, 3);
        assertEquals(Map.of(adaTask.syncId(), adaOfflineEdit.title()), adaAgain.visibleTitles());
        shared.sync(CLEAN);

        assertEquals(Map.of(adaTask.syncId(), adaOfflineEdit.title()), serverTitles(ada));
        assertEquals(Map.of(beaTask.syncId(), beaEdit.title()), serverTitles(bea));
        assertEquals(Map.of(adaTask.syncId(), adaOfflineEdit.title()), adaAgain.visibleTitles());
        assertEquals(new Counts(0, 0, 0), shared.outbox.counts(adaAgain.localAccount));
        assertEquals(List.of(1L, 2L), eventVersions(ada));
        assertEquals(List.of(1L, 2L), eventVersions(bea));

        // Each account's cursor is its own server position. Bea's cursor on the shared file stays where Bea left it.
        assertEquals(pageTokens.issueChange(ada.id(), 2), shared.pages.readCursor(adaAgain.localAccount));
        assertEquals(pageTokens.issueChange(bea.id(), 1), shared.pages.readCursor(beaOnShared.localAccount));
        assertEquals(pageTokens.issueChange(bea.id(), 2), second.pages.readCursor(beaOnSecond.localAccount));
        assertNotEquals(adaAgain.localAccount, beaOnShared.localAccount);

        // Bea's rows stay stored in the shared file but hidden from Ada's workspace, and the reverse.
        assertEquals(Map.of(adaTask.syncId(), 1, beaTask.syncId(), 1), storedRowsByTask(shared));
        assertEquals(Map.of(beaTask.syncId(), 1), storedRowsByTask(second));
        assertEquals(Set.of(beaTask.syncId()), new TaskService(new SyncingTaskRepository(shared.db,
                beaOnShared.localAccount), CLOCK).getAllTasks().stream().map(Task::syncId).collect(Collectors.toSet()));

        Workspace beaBack = shared.signIn(origin, bea, 4);
        shared.sync(CLEAN);
        assertEquals(Map.of(beaTask.syncId(), beaEdit.title()), beaBack.visibleTitles(),
                "Bea's workspace on the shared desktop catches up with the second desktop");
        assertEquals(pageTokens.issueChange(bea.id(), 2), shared.pages.readCursor(beaBack.localAccount));
    }

    private Account account(String login) {
        UUID id = UUID.randomUUID();
        postgres.sql("INSERT INTO accounts(account_id) VALUES (?)").param(id).update();
        return new Account(tokens.issue(id), NOW.plus(DaymarkTokens.LIFETIME), id, login);
    }

    private Desktop open(Path directory) {
        Desktop desktop = new Desktop(directory);
        desktops.add(desktop);
        return desktop;
    }

    private Map<UUID, String> serverTitles(Account account) {
        return postgres.sql("SELECT task_id, title_json::jsonb #>> '{}' FROM tasks WHERE account_id = ? AND deleted_at IS NULL")
                .param(account.id()).query((rs, row) -> Map.entry(rs.getObject(1, UUID.class), rs.getString(2)))
                .list().stream().collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    private List<Long> eventVersions(Account account) {
        return postgres.sql("SELECT version FROM change_events WHERE account_id = ? ORDER BY version")
                .param(account.id()).query(Long.class).list();
    }

    private static Map<UUID, Integer> storedRowsByTask(Desktop desktop) {
        return desktop.sqlite.sql("SELECT sync_id, count(*) FROM task_rows GROUP BY sync_id")
                .query((rs, row) -> Map.entry(UUID.fromString(rs.getString(1)), rs.getInt(2)))
                .list().stream().collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    private record Workspace(long localAccount, TaskService tasks) {
        Map<UUID, String> visibleTitles() {
            return tasks.getAllTasks().stream().collect(Collectors.toMap(Task::syncId, Task::title));
        }

        Task task(UUID id) {
            return tasks.getAllTasks().stream().filter(task -> task.syncId().equals(id)).findFirst().orElseThrow();
        }
    }

    /** One desktop SQLite file with a single sync worker, as the app wires it. */
    private static final class Desktop implements OutboundSyncEngine.Listener, AutoCloseable {
        private final DatabaseManager db;
        private final JdbcClient sqlite;
        private final SQLiteOutboxStore outbox;
        private final SQLiteChangePageStore pages;
        private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor();
        private final OutboundSyncEngine engine;
        private volatile SyncStatus lastStatus;

        Desktop(Path directory) {
            db = new DatabaseManager(directory.resolve("daymark.db").toString());
            sqlite = JdbcClient.create(new SingleConnectionDataSource(db.getConnection(), true));
            outbox = new SQLiteOutboxStore(db);
            pages = new SQLiteChangePageStore(db);
            engine = new OutboundSyncEngine(outbox, pages, new OutboxDeliveryClient(), new ChangeFeedClient(),
                    this, CLOCK, Duration.ofHours(1), worker);
        }

        /** Signs out of any current account and opens the given account's workspace with a new session version. */
        Workspace signIn(String origin, Account access, long sessionVersion) throws Exception {
            engine.deactivate();
            long local = new AccountWorkspaceService(db).openAccount(origin, access.id(), access.login());
            engine.activate(new Binding(sessionVersion, local, origin, access.id()), access);
            assertEquals(CLEAN.state(), awaitTurn().state(), "first sync after signing in");
            return new Workspace(local, new TaskService(new SyncingTaskRepository(db, local), CLOCK));
        }

        void sync(SyncStatus expected) throws Exception {
            engine.triggerManualSync();
            assertEquals(expected, awaitTurn());
        }

        private SyncStatus awaitTurn() throws Exception {
            try {
                return worker.submit(() -> lastStatus).get(30, SECONDS);
            } catch (TimeoutException timeout) {
                throw new AssertionError("Timed out waiting for a sync turn", timeout);
            }
        }

        @Override public void status(Binding binding, SyncStatus status) { lastStatus = status; }
        @Override public void reload(Binding binding) { }
        @Override public void renew(Binding binding, String rejectedToken) { }

        @Override public void close() {
            try (db; engine) {
                // Stop the worker before SQLite closes.
            }
        }
    }
}
