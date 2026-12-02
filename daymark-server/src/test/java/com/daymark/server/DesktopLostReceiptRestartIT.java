package com.daymark.server;

import com.daymark.auth.DeviceAuthClient.Account;
import com.daymark.domain.Priority;
import com.daymark.persistence.AccountWorkspaceService;
import com.daymark.persistence.DatabaseManager;
import com.daymark.persistence.SQLiteChangePageStore;
import com.daymark.persistence.SQLiteOutboxStore;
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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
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
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static com.daymark.sync.SyncStatus.State.OFFLINE;
import static com.daymark.sync.SyncStatus.State.SYNCED;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class DesktopLostReceiptRestartIT {
    private static final String TASKS = "/api/v1/tasks";
    private static final String LOGIN = "sync-test";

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
    @TempDir Path directory;

    @Test
    void replaysCommittedCreateAfterLostReceiptAndDesktopRestart() throws Exception {
        JdbcClient postgres = JdbcClient.create(dataSource);
        UUID accountUuid = UUID.randomUUID();
        postgres.sql("INSERT INTO accounts(account_id) VALUES (?)").param(accountUuid).update();
        var access = new Account(tokens.issue(accountUuid), Instant.now().plus(DaymarkTokens.LIFETIME), accountUuid, LOGIN);
        String cursor = pageTokens.issueChange(accountUuid, 0);
        Path database = directory.resolve("daymark.db");

        try (HttpClient upstream = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
             var proxy = new ReceiptProxy(upstream, URI.create("http://127.0.0.1:" + port))) {
            Request queued;
            long localAccount;
            Attempt lost;
            try (var db = new DatabaseManager(database.toString())) {
                localAccount = new AccountWorkspaceService(db).openAccount(proxy.origin(), accountUuid, LOGIN);
                sqlite(db).sql("UPDATE sync_accounts SET pull_cursor = ? WHERE id = ?").params(cursor, localAccount).update();
                var tasks = new TaskService(new SyncingTaskRepository(db, localAccount),
                        Clock.fixed(PostgresHttpTestSupport.NOW, ZoneOffset.UTC));
                var task = tasks.createTask("Caf\u00e9 outline", "Created offline", null, Priority.MEDIUM);
                var outbox = new SQLiteOutboxStore(db);
                queued = outbox.peek(localAccount);
                assertNotNull(queued);
                assertEquals(task.syncId(), queued.taskUuid());
                assertTrue(queued.sequence() > 0);
                assertEquals("POST", queued.method());
                assertEquals(TASKS, queued.requestPath());
                assertPending(outbox, queued);

                var observer = new SyncObserver(OFFLINE);
                try (var engine = engine(db, outbox, observer)) {
                    engine.activate(new Binding(1, localAccount, proxy.origin(), accountUuid), access);
                    lost = proxy.dropped.get(30, SECONDS);
                    assertEquals(new SyncStatus(OFFLINE, 1, 0, 0), observer.reached.get(30, SECONDS));
                    assertPending(outbox, queued);
                }
                assertEquals(0, confirmedCount(sqlite(db), localAccount));
            }

            assertSameRequest(new WireRequest(queued.method(), queued.requestPath(), queued.operationUuid().toString(),
                    queued.body()), lost.request());
            StoredReceipt stored = postgres.sql("""
                    SELECT operation_id, target_id, status, body, event_version
                    FROM operation_receipts WHERE account_id = ?
                    """).param(accountUuid).query((rs, rowNum) -> new StoredReceipt(
                            rs.getObject("operation_id", UUID.class), rs.getObject("target_id", UUID.class),
                            rs.getInt("status"), rs.getBytes("body"), rs.getLong("event_version"))).single();
            assertEquals(queued.operationUuid(), stored.operationUuid());
            assertEquals(queued.taskUuid(), stored.taskUuid());
            assertEquals(201, stored.status());
            assertResponse(stored, lost.response());
            assertEquals(Long.toString(stored.version()), json.readTree(stored.body()).path("version").stringValue());

            try (var reopened = new DatabaseManager(database.toUri() + "?mode=rw")) {
                var outbox = new SQLiteOutboxStore(reopened);
                JdbcClient sqlite = sqlite(reopened);
                assertPending(outbox, queued);
                assertEquals(cursor, readCursor(sqlite, localAccount));
                var observer = new SyncObserver(SYNCED);
                try (var engine = engine(reopened, outbox, observer)) {
                    proxy.relayResponses = true;
                    engine.activate(new Binding(2, localAccount, proxy.origin(), accountUuid), access);
                    try {
                        Attempt replay = proxy.replayed.get(30, SECONDS);
                        assertSameRequest(lost.request(), replay.request());
                        assertResponse(stored, replay.response());
                        assertEquals("limit=" + ChangeFeedClient.DEFAULT_LIMIT + "&after=" + cursor,
                                proxy.replayPull.get(30, SECONDS).getRawQuery());
                        assertEquals(cursor, readCursor(sqlite, localAccount),
                                "acknowledgment must leave the saved pull cursor unchanged");
                        assertAcknowledged(sqlite, queued, stored.version());
                    } finally {
                        proxy.allowReplayPull.countDown();
                    }
                    assertEquals(new SyncStatus(SYNCED, 0, 0, 0), observer.reached.get(30, SECONDS));
                }
                assertEquals(1, proxy.replayRequests.get());
                assertAcknowledged(sqlite, queued, stored.version());
                assertEquals(pageTokens.issueChange(accountUuid, stored.version()), readCursor(sqlite, localAccount));
            }

            assertEquals(queued.taskUuid(), postgres.sql("SELECT task_id FROM tasks WHERE account_id = ?")
                    .param(accountUuid).query(UUID.class).single());
            assertEquals(queued.operationUuid(), postgres.sql("SELECT operation_id FROM operation_receipts WHERE account_id = ?")
                    .param(accountUuid).query(UUID.class).single());
            assertEquals(stored.version(), postgres.sql("SELECT version FROM change_events WHERE account_id = ?")
                    .param(accountUuid).query(Long.class).single());
        }
    }

    private static OutboundSyncEngine engine(DatabaseManager db, SQLiteOutboxStore outbox, SyncObserver observer) {
        return new OutboundSyncEngine(outbox, new SQLiteChangePageStore(db), new OutboxDeliveryClient(),
                new ChangeFeedClient(), observer, Clock.systemUTC(), Duration.ofHours(1),
                Executors.newSingleThreadScheduledExecutor());
    }

    private static void assertPending(SQLiteOutboxStore outbox, Request expected) {
        assertEquals(new SQLiteOutboxStore.Counts(1, 0, 0), outbox.counts(expected.accountId()));
        Request pending = outbox.peek(expected.accountId());
        assertNotNull(pending);
        assertEquals(expected.sequence(), pending.sequence());
        assertEquals(expected.operationUuid(), pending.operationUuid());
        assertEquals(expected.taskUuid(), pending.taskUuid());
        assertEquals(expected.method(), pending.method());
        assertEquals(expected.requestPath(), pending.requestPath());
        assertArrayEquals(expected.body(), pending.body());
    }

    private static void assertAcknowledged(JdbcClient sqlite, Request queued, long version) {
        long account = queued.accountId();
        assertEquals(0, sqlite.sql("SELECT count(*) FROM sync_outbox WHERE sync_account_id = ?")
                .param(account).query(Integer.class).single());
        assertEquals(0, sqlite.sql("SELECT count(*) FROM sync_outbox_delivery WHERE sequence = ?")
                .param(queued.sequence()).query(Integer.class).single());
        assertEquals(version, sqlite.sql("""
                SELECT version FROM sync_confirmed_tasks WHERE sync_account_id = ? AND task_uuid = ?
                """).params(account, queued.taskUuid().toString()).query(Long.class).single());
        assertEquals(1, confirmedCount(sqlite, account));
    }

    private static JdbcClient sqlite(DatabaseManager db) {
        return JdbcClient.create(new SingleConnectionDataSource(db.getConnection(), true));
    }

    private static String readCursor(JdbcClient sqlite, long account) {
        return sqlite.sql("SELECT pull_cursor FROM sync_accounts WHERE id = ?").param(account).query(String.class).single();
    }

    private static int confirmedCount(JdbcClient sqlite, long account) {
        return sqlite.sql("SELECT count(*) FROM sync_confirmed_tasks WHERE sync_account_id = ?")
                .param(account).query(Integer.class).single();
    }

    private static void assertSameRequest(WireRequest expected, WireRequest actual) {
        assertEquals(expected.method(), actual.method());
        assertEquals(expected.path(), actual.path());
        assertEquals(expected.key(), actual.key());
        assertArrayEquals(expected.body(), actual.body());
    }

    private static void assertResponse(StoredReceipt stored, HttpResponse<byte[]> response) {
        assertEquals(stored.status(), response.statusCode());
        assertArrayEquals(stored.body(), response.body());
    }

    private record StoredReceipt(UUID operationUuid, UUID taskUuid, int status, byte[] body, long version) {}
    private record WireRequest(String method, String path, String key, byte[] body) {}
    private record Attempt(WireRequest request, HttpResponse<byte[]> response) {}

    private static final class SyncObserver implements OutboundSyncEngine.Listener {
        private final SyncStatus.State expected;
        private final CompletableFuture<SyncStatus> reached = new CompletableFuture<>();

        private SyncObserver(SyncStatus.State expected) {
            this.expected = expected;
        }

        @Override public void status(Binding binding, SyncStatus status) {
            if (status.state() == expected) reached.complete(status);
        }
        @Override public void reload(Binding binding) {}
        @Override public void renew(Binding binding, String rejectedToken) {}
    }

    private static final class ReceiptProxy implements AutoCloseable {
        private final HttpServer server;
        private final HttpClient upstream;
        private final URI upstreamOrigin;
        private final CompletableFuture<Attempt> dropped = new CompletableFuture<>();
        private final CompletableFuture<Attempt> replayed = new CompletableFuture<>();
        private final CompletableFuture<URI> replayPull = new CompletableFuture<>();
        private final CountDownLatch allowReplayPull = new CountDownLatch(1);
        private final AtomicInteger replayRequests = new AtomicInteger();
        private volatile boolean relayResponses;

        private ReceiptProxy(HttpClient upstream, URI upstreamOrigin) throws IOException {
            this.upstream = upstream;
            this.upstreamOrigin = upstreamOrigin;
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", this::forward);
            server.start();
        }

        private String origin() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        private void forward(HttpExchange exchange) {
            boolean relay = relayResponses;
            CompletableFuture<Attempt> observation = relay ? replayed : dropped;
            boolean pull = exchange.getRequestMethod().equals("GET")
                    && exchange.getRequestURI().getPath().equals(ChangeController.CHANGES_PATH);
            Attempt attempt;
            try (exchange) {
                // The first engine can retry during backoff. Keep dropping connections until it has shut down.
                if (!pull && !relay && dropped.isDone()) return;
                if (!pull && relay) replayRequests.incrementAndGet();
                if (pull && relay) {
                    replayPull.complete(exchange.getRequestURI());
                    if (!allowReplayPull.await(15, SECONDS)) throw new IOException("Replay pull was not released");
                }
                var headers = exchange.getRequestHeaders();
                var wire = new WireRequest(exchange.getRequestMethod(), exchange.getRequestURI().toString(),
                        headers.getFirst("Idempotency-Key"), exchange.getRequestBody().readAllBytes());
                var request = HttpRequest.newBuilder(upstreamOrigin.resolve(wire.path())).timeout(Duration.ofSeconds(10))
                        .header("Authorization", headers.getFirst("Authorization"));
                if (pull) {
                    request.header("Accept", "application/json").GET();
                } else {
                    request.header("Content-Type", headers.getFirst("Content-Type"))
                            .header("Idempotency-Key", wire.key())
                            .method(wire.method(), HttpRequest.BodyPublishers.ofByteArray(wire.body()));
                }
                var response = upstream.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
                attempt = new Attempt(wire, response);
                // Closing without writing any HTTP headers drops the response after the server committed.
                if (relay) {
                    response.headers().firstValue("Content-Type")
                            .ifPresent(value -> exchange.getResponseHeaders().set("Content-Type", value));
                    exchange.sendResponseHeaders(response.statusCode(), response.body().length);
                    exchange.getResponseBody().write(response.body());
                } else if (pull) {
                    // Keep the first desktop offline until restart, even though its create reached the server.
                    exchange.getResponseHeaders().set("Retry-After", "3600");
                    exchange.sendResponseHeaders(503, -1);
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                if (pull) replayPull.completeExceptionally(interrupted);
                else observation.completeExceptionally(interrupted);
                return;
            } catch (IOException | RuntimeException failure) {
                if (pull) replayPull.completeExceptionally(failure);
                else observation.completeExceptionally(failure);
                return;
            }
            if (!pull) observation.complete(attempt);
        }

        @Override public void close() {
            server.stop(0);
        }
    }
}
