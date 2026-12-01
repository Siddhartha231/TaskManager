package com.daymark.server;

import com.daymark.auth.DeviceAuthClient.Account;
import com.daymark.domain.Priority;
import com.daymark.domain.Recurrence;
import com.daymark.domain.SuccessorIds;
import com.daymark.domain.Task;
import com.daymark.persistence.AccountWorkspaceService;
import com.daymark.persistence.DatabaseManager;
import com.daymark.persistence.SQLiteChangePageStore;
import com.daymark.persistence.SQLiteOutboxStore;
import com.daymark.persistence.SQLiteOutboxStore.Counts;
import com.daymark.persistence.SQLiteOutboxStore.Issue;
import com.daymark.persistence.SyncingTaskRepository;
import com.daymark.service.TaskService;
import com.daymark.sync.ChangeFeedClient;
import com.daymark.sync.OutboundSyncEngine;
import com.daymark.sync.OutboundSyncEngine.Binding;
import com.daymark.sync.OutboxDeliveryClient;
import com.daymark.sync.OutboxDeliveryClient.Request;
import com.daymark.sync.SyncStatus;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.json.JsonMapper;

import javax.sql.DataSource;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.LongStream;

import static com.daymark.server.PostgresHttpTestSupport.NOW;
import static com.daymark.sync.SyncStatus.State.ATTENTION_NEEDED;
import static com.daymark.sync.SyncStatus.State.OFFLINE;
import static com.daymark.sync.SyncStatus.State.SYNCED;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(PostgresHttpTestSupport.FixedClock.class)
class DesktopSyncConvergenceIT {
    private static final String LOGIN = "replica-sync-test";
    private static final Clock WORKER_CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final Clock TASK_CLOCK = Clock.offset(WORKER_CLOCK, Duration.ofDays(-1));
    private static final LocalDate DUE = LocalDate.of(2026, 12, 1);
    private static final SyncStatus CLEAN = new SyncStatus(SYNCED, 0, 0, 0);
    private static final SyncStatus LOST_RECEIPT = new SyncStatus(OFFLINE, 1, 0, 0);
    private static final SyncStatus FAILED_EDIT = new SyncStatus(ATTENTION_NEEDED, 0, 1, 0);

    @DynamicPropertySource
    static void settings(DynamicPropertyRegistry properties) {
        PostgresHttpTestSupport.database(properties);
        DeviceAuthenticationIT.authSettings("101,202").forEach((key, value) -> properties.add(key, () -> value));
    }

    @LocalServerPort int port;
    @Autowired DaymarkTokens tokens;
    @Autowired PageTokens pageTokens;
    @Autowired DataSource dataSource;
    @Autowired JsonMapper json;
    @TempDir Path directoryA;
    @TempDir Path directoryB;

    private UUID accountId;
    private JdbcClient postgres;
    private SyncProxy proxy;
    private Replica a;
    private Replica b;

    @BeforeEach
    void openReplicas() throws Exception {
        accountId = UUID.randomUUID();
        postgres = JdbcClient.create(dataSource);
        postgres.sql("INSERT INTO accounts(account_id) VALUES (?)").param(accountId).update();
        var access = new Account(tokens.issue(accountId), NOW.plus(DaymarkTokens.LIFETIME), accountId, LOGIN);
        proxy = new SyncProxy(port);
        a = new Replica("A", directoryA, proxy.origin(), access);
        b = new Replica("B", directoryB, proxy.origin(), access);
        a.start(access);
        b.start(access);
        assertConverged(0, 0, Map.of());
    }

    @AfterEach
    void closeReplicas() {
        try (var server = proxy; var first = a; var second = b) {
            // Shut down both workers before closing their shared HTTP relay.
        }
    }

    @Test
    void offlineCreateReplicatesTheOriginalIdentityAndCreationTime() throws Exception {
        createAndReplicate(Recurrence.NONE);
    }

    @ParameterizedTest(name = "Replica A commits first: {0}")
    @ValueSource(booleans = {true, false})
    void theLastCommittedEditReplacesTheWholeTask(boolean aFirst) throws Exception {
        Task original = createAndReplicate(Recurrence.NONE);
        UUID id = original.syncId();
        Task editA = a.tasks.updateTask(a.task(id).withTitle("Title from A").withPriority(Priority.HIGH));
        Task editB = b.tasks.updateTask(b.task(id).withDescription("Description from B").withDueDate(DUE.plusDays(3)));

        Replica first = aFirst ? a : b;
        Replica last = aFirst ? b : a;
        first.sync(CLEAN);
        assertServerTimeline(2, 2);
        assertEquals(Map.of(id, 2L), serverTaskVersions());
        assertEquals(visible(aFirst ? editA : editB), first.visibleTasks());
        last.sync(CLEAN);
        first.sync(CLEAN);

        assertConverged(3, 3, Map.of(id, 3L), aFirst ? editB : editA);
    }

    @ParameterizedTest(name = "Edit commits before the delete: {0}")
    @ValueSource(booleans = {true, false})
    void tombstoneHidesTheTaskInBothOrdersAndOnlyAnEditAfterTheDeleteRemainsInspectable(boolean editFirst) throws Exception {
        UUID id = createAndReplicate(Recurrence.NONE).syncId();
        a.tasks.updateTask(a.task(id).withTitle("Offline edit on A"));
        Request edit = a.pending();
        b.tasks.deleteTask(b.task(id).id());

        if (editFirst) {
            // The server commits the edit before the delete while A still holds its unacknowledged envelope.
            try (var lost = proxy.dropNextEditReceipt()) {
                var firstAttempt = a.beginSync();
                assertEditReceipt(lost, edit, 2);
                b.sync(CLEAN);
                lost.release();
                a.finishSync(firstAttempt, LOST_RECEIPT);
            }
            assertDeleted(3, 3, id);
            assertEquals(edit.operationUuid(), a.pending().operationUuid());
        } else {
            b.sync(CLEAN);
        }

        // Retry an already-committed edit in the first order, or deliver the stale edit in the second.
        SyncStatus deliveryStatus = a.sync();
        long deleteVersion = editFirst ? 3 : 2;
        assertDeleted(deleteVersion, deleteVersion, id);
        SyncStatus repeatedStatus = a.sync();
        b.sync(CLEAN);
        assertDeleted(deleteVersion, deleteVersion, id);
        if (editFirst) {
            // The edit committed before the delete, so its replayed receipt is a valid acknowledgment.
            // The later tombstone, not a sync issue, keeps the task hidden.
            assertAll("the committed edit is acknowledged and the tombstone wins",
                    () -> assertEquals(CLEAN, deliveryStatus, "replayed edit receipt acknowledges the envelope"),
                    () -> assertEquals(CLEAN, repeatedStatus, "later pulls stay clean"),
                    () -> a.assertNoOutboxWork());
        } else {
            assertAll("the superseded edit remains available after further syncs",
                    () -> assertEquals(FAILED_EDIT, deliveryStatus, "delivery reports the losing edit"),
                    () -> assertEquals(FAILED_EDIT, repeatedStatus, "later pulls preserve the sync issue"),
                    () -> a.assertFailedEnvelope(edit));
        }
    }

    @Test
    void recurringCompletionTravelsInOneEventAndTheProvisionalSuccessorIsConfirmedInPlace() throws Exception {
        Task parent = createAndReplicate(Recurrence.WEEKLY);
        UUID parentId = parent.syncId();
        UUID childId = SuccessorIds.forParent(parentId);
        a.tasks.markDone(parent.id());
        Task provisional = a.task(childId);
        assertEquals(5, childId.version());
        assertEquals(parentId.toString(), a.provisionalParent(childId));
        assertEquals(LocalDateTime.now(TASK_CLOCK), provisional.createdAt());
        assertEquals(visible(parent.withDone(true), provisional), a.visibleTasks());
        assertEquals(new Counts(1, 0, 0), a.outbox.counts(a.localAccount));
        assertEquals(parentId, a.pending().taskUuid());

        a.pullViews.clear();
        try (var hold = proxy.pauseNextPull()) {
            var completion = a.beginSync();
            hold.awaitArrival();
            assertEquals(parentId.toString(), a.provisionalParent(childId));
            assertEquals(pageTokens.issueChange(accountId, 1), a.cursor());
            b.pullViews.clear();
            b.sync(CLEAN);

            Task serverChild = new Task(0, parent.title(), parent.description(), DUE.plusWeeks(1), parent.priority(),
                    false, LocalDateTime.ofInstant(NOW, ZoneOffset.UTC), Recurrence.WEEKLY, childId);
            assertEquals(List.of(visible(parent.withDone(true), serverChild)), b.pullViews,
                    "B must observe one committed pull with both completion rows at limit=1");
            assertEquals(visible(parent.withDone(true), serverChild), b.visibleTasks());
            assertEquals(Map.of(parentId, 2L, childId, 2L), serverTaskVersions());
            assertEquals(Map.of(parentId, 2L, childId, 2L), b.confirmedVersions());
            assertEquals(pageTokens.issueChange(accountId, 2), b.cursor());
            assertServerTimeline(2, 2);

            Task edited = b.tasks.updateTask(b.task(childId).withTitle("Successor edited on B")
                    .withDueDate(DUE.plusWeeks(2)));
            b.sync(CLEAN);
            hold.release();
            a.finishSync(completion, CLEAN);
            assertEquals(List.of(visible(parent.withDone(true), serverChild), visible(parent.withDone(true), edited)),
                    a.pullViews, "A must confirm its provisional row and then apply B's edit on the next page");
            assertConverged(3, 3, Map.of(parentId, 2L, childId, 3L), parent.withDone(true), edited);
        }
        assertEquals(provisional.id(), a.task(childId).id(), "confirmation must preserve the provisional local row ID");
        assertEquals(LocalDateTime.ofInstant(NOW, ZoneOffset.UTC), a.task(childId).createdAt());
        assertNull(a.provisionalParent(childId));
        assertNull(b.provisionalParent(childId));
    }

    @Test
    void completingAnAlreadyFinishedOccurrenceDropsTheUncreatedProvisionalSuccessor() throws Exception {
        Task parent = createAndReplicate(Recurrence.WEEKLY);
        UUID parentId = parent.syncId();
        UUID childId = SuccessorIds.forParent(parentId);
        a.tasks.updateTask(a.task(parentId).withRecurrence(Recurrence.NONE).withDone(true));
        a.sync(CLEAN);

        b.tasks.markDone(b.task(parentId).id());
        assertEquals(parentId.toString(), b.provisionalParent(childId));
        b.sync(CLEAN);
        a.sync(CLEAN);

        // B's whole-task update wins, but the parent was already done, so the server creates no successor.
        assertConverged(3, 3, Map.of(parentId, 3L), parent.withDone(true));
        for (Replica replica : List.of(a, b)) {
            assertEquals(0, replica.sqlite.sql("SELECT count(*) FROM task_rows WHERE sync_account_id = ? AND sync_id = ?")
                    .params(replica.localAccount, childId.toString()).query(Integer.class).single(),
                    "uncreated successor row on " + replica.name);
            replica.assertNoOutboxWork();
        }
    }

    @Test
    void replayedAcknowledgmentCannotReplaceTheNewerPulledEdit() throws Exception {
        UUID id = createAndReplicate(Recurrence.NONE).syncId();
        Task editA = a.tasks.updateTask(a.task(id).withTitle("Edit from A"));
        Request queued = a.pending();
        Task editB = b.tasks.updateTask(b.task(id).withTitle("Newer edit from B").withPriority(Priority.HIGH));

        try (var lost = proxy.dropNextEditReceipt()) {
            var firstAttempt = a.beginSync();
            assertEditReceipt(lost, queued, 2);
            b.sync(CLEAN);
            lost.release();
            a.finishSync(firstAttempt, LOST_RECEIPT);
        }

        String latest = pageTokens.issueChange(accountId, 3);
        assertEquals(latest, a.cursor());
        assertEquals(Map.of(id, 3L), a.confirmedVersions(), "A has pulled B's edit while its own edit is pending");
        assertEquals(queued.operationUuid(), a.pending().operationUuid());
        assertEquals(visible(editA), a.visibleTasks(), "the pending local edit still overlays the confirmed snapshot");

        try (var hold = proxy.pauseNextPull()) {
            var retry = a.beginSync();
            hold.awaitArrival();
            assertEquals(new Counts(0, 0, 0), a.outbox.counts(a.localAccount));
            assertEquals(latest, a.cursor(), "acknowledgment leaves the pull cursor unchanged");
            assertEquals(Map.of(id, 3L), a.confirmedVersions());
            assertEquals(visible(editB), a.visibleTasks(), "the newer confirmed task is visible before another feed page");
            hold.release();
            a.finishSync(retry, CLEAN);
        }
        assertConverged(3, 3, Map.of(id, 3L), editB);
    }

    private Task createAndReplicate(Recurrence recurrence) throws Exception {
        Task created = a.tasks.createTask("Plan the draft", "Original notes", DUE, Priority.MEDIUM, recurrence);
        assertEquals(visible(created), a.visibleTasks());
        assertEquals(Map.of(), b.visibleTasks());
        a.sync(CLEAN);
        b.sync(CLEAN);
        assertConverged(1, 1, Map.of(created.syncId(), 1L), created);
        assertEquals(created.createdAt(), b.task(created.syncId()).createdAt());
        return created;
    }

    private void assertDeleted(long version, long receipts, UUID id) {
        assertConverged(version, receipts, Map.of(id, version));
        assertEquals(1, postgres.sql("SELECT count(*) FROM tasks WHERE account_id = ? AND deleted_at IS NOT NULL")
                .param(accountId).query(Integer.class).single());
        assertTrue(a.confirmedDeleted(id));
        assertTrue(b.confirmedDeleted(id));
    }

    private void assertConverged(long version, long receipts, Map<UUID, Long> versions, Task... visibleTasks) {
        assertServerTimeline(version, receipts);
        assertEquals(versions, serverTaskVersions(), "server task versions");
        String latest = pageTokens.issueChange(accountId, version);
        Map<UUID, Task> expected = visible(visibleTasks);
        for (Replica replica : List.of(a, b)) {
            assertEquals(expected, replica.visibleTasks(), "visible task rows on " + replica.name);
            assertEquals(versions, replica.confirmedVersions(), "confirmed versions on " + replica.name);
            assertEquals(latest, replica.cursor(), "latest server cursor on " + replica.name);
        }
    }

    private void assertServerTimeline(long version, long receipts) {
        assertEquals(LongStream.rangeClosed(1, version).boxed().toList(), postgres.sql("""
                SELECT version FROM change_events WHERE account_id = ? ORDER BY version
                """).param(accountId).query(Long.class).list(), "committed event versions and count");
        assertEquals(receipts, postgres.sql("SELECT count(*) FROM operation_receipts WHERE account_id = ?")
                .param(accountId).query(Long.class).single(), "committed receipt count");
    }

    private Map<UUID, Long> serverTaskVersions() {
        return postgres.sql("SELECT task_id, version FROM tasks WHERE account_id = ?").param(accountId)
                .query((rs, row) -> Map.entry(rs.getObject("task_id", UUID.class), rs.getLong("version")))
                .list().stream().collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    private void assertEditReceipt(HttpGate gate, Request edit, long version) throws Exception {
        HttpResponse<byte[]> response = gate.awaitArrival();
        assertEquals(200, response.statusCode());
        assertEquals(edit.operationUuid().toString(), response.request().headers().firstValue("Idempotency-Key").orElseThrow());
        assertEquals(Long.toString(version), json.readTree(response.body()).path("version").stringValue());
        assertEquals(version, postgres.sql("SELECT event_version FROM operation_receipts WHERE account_id = ? AND operation_id = ?")
                .params(accountId, edit.operationUuid()).query(Long.class).single());
    }

    private static Map<UUID, Task> visible(Task... tasks) {
        return Arrays.stream(tasks).map(task -> task.withId(0))
                .collect(Collectors.toMap(Task::syncId, Function.identity()));
    }

    private static <T> T await(Future<T> result, String description) throws Exception {
        try {
            return result.get(30, SECONDS);
        } catch (TimeoutException timeout) {
            throw new AssertionError("Timed out waiting for " + description, timeout);
        }
    }

    private static final class Replica implements OutboundSyncEngine.Listener, AutoCloseable {
        private final String name;
        private final DatabaseManager db;
        private final JdbcClient sqlite;
        private final long localAccount;
        private final TaskService tasks;
        private final SQLiteOutboxStore outbox;
        private final SQLiteChangePageStore pages;
        private final List<Map<UUID, Task>> pullViews = new ArrayList<>();
        private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor();
        private final Binding binding;
        private final OutboundSyncEngine engine;
        private SyncStatus lastStatus;

        Replica(String name, Path directory, String origin, Account access) {
            this.name = name;
            db = new DatabaseManager(directory.resolve("daymark.db").toString());
            sqlite = JdbcClient.create(new SingleConnectionDataSource(db.getConnection(), true));
            localAccount = new AccountWorkspaceService(db).openAccount(origin, access.id(), LOGIN);
            // Queue local writes without waking the worker. Tests choose the server commit order with Sync Now.
            tasks = new TaskService(new SyncingTaskRepository(db, localAccount), TASK_CLOCK);
            outbox = new SQLiteOutboxStore(db);
            pages = new SQLiteChangePageStore(db, () -> pullViews.add(visibleTasks()));
            binding = new Binding(1, localAccount, origin, access.id());
            engine = new OutboundSyncEngine(outbox, pages, new OutboxDeliveryClient(), new ChangeFeedClient(),
                    this, WORKER_CLOCK, Duration.ofHours(1), worker);
        }

        void start(Account access) throws Exception {
            engine.activate(binding, access);
            finishSync(statusAfterTurn(), CLEAN);
        }

        Future<SyncStatus> beginSync() {
            engine.triggerManualSync();
            return statusAfterTurn();
        }

        private Future<SyncStatus> statusAfterTurn() {
            // A terminal issue can publish the same status before and after a pull. The worker barrier also
            // waits for the page commit when the listener gets no new status because it was deduplicated.
            return worker.submit(() -> lastStatus);
        }

        void finishSync(Future<SyncStatus> sync, SyncStatus expected) throws Exception {
            assertEquals(expected, await(sync, "sync turn on replica " + name), "sync status on " + name);
        }

        SyncStatus sync() throws Exception {
            return await(beginSync(), "manual sync on replica " + name);
        }

        void sync(SyncStatus expected) throws Exception {
            finishSync(beginSync(), expected);
        }

        @Override public void status(Binding binding, SyncStatus status) { lastStatus = status; }
        @Override public void reload(Binding binding) { }
        @Override public void renew(Binding binding, String rejectedToken) { }

        Map<UUID, Task> visibleTasks() {
            return visible(tasks.getAllTasks().toArray(Task[]::new));
        }

        Task task(UUID id) {
            return tasks.getAllTasks().stream().filter(task -> task.syncId().equals(id)).findFirst()
                    .orElseThrow(() -> new AssertionError("Missing visible task " + id + " on replica " + name));
        }

        Request pending() {
            Request request = outbox.peek(localAccount);
            assertNotNull(request, "expected a pending operation on " + name);
            return request;
        }

        String cursor() {
            return pages.readCursor(localAccount);
        }

        Map<UUID, Long> confirmedVersions() {
            return sqlite.sql("SELECT task_uuid, version FROM sync_confirmed_tasks WHERE sync_account_id = ?")
                    .param(localAccount).query((rs, row) -> Map.entry(UUID.fromString(rs.getString(1)), rs.getLong(2)))
                    .list().stream().collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
        }

        boolean confirmedDeleted(UUID id) {
            return sqlite.sql("""
                    SELECT count(*) FROM sync_confirmed_tasks
                    WHERE sync_account_id = ? AND task_uuid = ? AND deleted_at IS NOT NULL
                    """).params(localAccount, id.toString()).query(Integer.class).single() == 1;
        }

        String provisionalParent(UUID id) {
            return sqlite.sql("SELECT provisional_of FROM task_rows WHERE sync_account_id = ? AND sync_id = ?")
                    .params(localAccount, id.toString()).query((rs, row) -> Optional.ofNullable(rs.getString(1)))
                    .single().orElse(null);
        }

        void assertNoOutboxWork() {
            assertEquals(new Counts(0, 0, 0), outbox.counts(localAccount), "outbox delivery state on " + name);
            assertEquals(List.of(), outbox.issues(localAccount), "sync issues on " + name);
        }

        void assertFailedEnvelope(Request expected) {
            assertEquals(new Counts(0, 1, 0), outbox.counts(localAccount), "outbox delivery state on " + name);
            assertEquals(List.of(new Issue(expected.sequence(), expected.taskUuid(), null, "PUT", "failed", "task_deleted")),
                    outbox.issues(localAccount));
            Request actual = sqlite.sql("""
                    SELECT sequence, sync_account_id, operation_uuid, task_uuid, method, request_path, body, format_version
                    FROM sync_outbox WHERE sync_account_id = ? AND operation_uuid = ?
                    """).params(localAccount, expected.operationUuid().toString()).query((rs, row) -> new Request(
                            rs.getLong("sequence"), rs.getLong("sync_account_id"), UUID.fromString(rs.getString("operation_uuid")),
                            UUID.fromString(rs.getString("task_uuid")), rs.getString("method"), rs.getString("request_path"),
                            rs.getBytes("body"), rs.getInt("format_version"))).single();
            assertEquals(expected.sequence(), actual.sequence());
            assertEquals(expected.taskUuid(), actual.taskUuid());
            assertEquals(expected.requestPath(), actual.requestPath());
            assertEquals(expected.formatVersion(), actual.formatVersion());
            assertArrayEquals(expected.body(), actual.body());
        }

        @Override public void close() {
            try (db; engine) {
                // The worker owns the HTTP clients and must stop before SQLite closes.
            }
        }
    }

    /** Pauses a single request at a specific server or desktop commit boundary. */
    private static final class HttpGate implements AutoCloseable {
        private final String method;
        private final CompletableFuture<HttpResponse<byte[]>> arrived = new CompletableFuture<>();
        private final CompletableFuture<Void> resume = new CompletableFuture<>();

        HttpGate(String method) { this.method = method; }

        HttpResponse<byte[]> awaitArrival() throws Exception {
            return await(arrived, method + " at the relay checkpoint");
        }

        void hold(HttpResponse<byte[]> response) throws Exception {
            arrived.complete(response);
            await(resume, "test to release the " + method + " relay checkpoint");
        }

        void release() { resume.complete(null); }

        @Override public void close() { release(); }
    }

    private static final class SyncProxy implements AutoCloseable {
        private final URI upstreamOrigin;
        private final HttpClient upstream = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        private final ExecutorService relayWorkers = Executors.newVirtualThreadPerTaskExecutor();
        private final HttpServer server;
        private final AtomicReference<HttpGate> nextGate = new AtomicReference<>();

        SyncProxy(int port) throws IOException {
            upstreamOrigin = URI.create("http://127.0.0.1:" + port);
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            // A can wait at a gate while B continues using the same origin.
            server.setExecutor(relayWorkers);
            server.createContext("/api/v1/", this::forward);
            server.start();
        }

        String origin() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        HttpGate dropNextEditReceipt() { return gateNext("PUT"); }
        HttpGate pauseNextPull() { return gateNext("GET"); }

        private HttpGate gateNext(String method) {
            var gate = new HttpGate(method);
            assertTrue(nextGate.compareAndSet(null, gate), "the previous relay checkpoint was never reached");
            return gate;
        }

        private void forward(HttpExchange exchange) {
            String method = exchange.getRequestMethod();
            var gate = nextGate.get();
            if (gate != null && (!gate.method.equals(method) || !nextGate.compareAndSet(gate, null))) gate = null;
            try (exchange) {
                boolean pull = method.equals("GET") && exchange.getRequestURI().getPath().equals(ChangeController.CHANGES_PATH);
                if (pull && gate != null) gate.hold(null);
                String path = exchange.getRequestURI().toString();
                if (pull) path = path.replaceFirst("([?&])limit=[0-9]+", "$1limit=1");
                var request = HttpRequest.newBuilder(upstreamOrigin.resolve(path)).timeout(Duration.ofSeconds(10));
                for (String header : List.of("Authorization", "Accept", "Content-Type", "Idempotency-Key")) {
                    String value = exchange.getRequestHeaders().getFirst(header);
                    if (value != null) request.header(header, value);
                }
                byte[] body = exchange.getRequestBody().readAllBytes();
                var publisher = body.length == 0 ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(body);
                var response = upstream.send(request.method(method, publisher).build(), HttpResponse.BodyHandlers.ofByteArray());
                if (gate != null && !pull) {
                    gate.hold(response);
                    return; // The successful receipt stays on the server. A sees a transport failure.
                }
                response.headers().firstValue("Content-Type")
                        .ifPresent(value -> exchange.getResponseHeaders().set("Content-Type", value));
                response.headers().firstValue("Retry-After")
                        .ifPresent(value -> exchange.getResponseHeaders().set("Retry-After", value));
                exchange.sendResponseHeaders(response.statusCode(), response.body().length);
                exchange.getResponseBody().write(response.body());
            } catch (Exception failure) {
                if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
                if (gate != null) gate.arrived.completeExceptionally(failure);
            }
        }

        @Override public void close() {
            server.stop(0);
            relayWorkers.shutdownNow();
            upstream.shutdownNow();
        }
    }
}
