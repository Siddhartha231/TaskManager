package com.daymark.sync;

import com.daymark.auth.DeviceAuthClient.Account;
import com.daymark.domain.Priority;
import com.daymark.domain.Recurrence;
import com.daymark.domain.Task;
import com.daymark.persistence.AccountWorkspaceService;
import com.daymark.persistence.DatabaseManager;
import com.daymark.persistence.SQLiteOutboxStore;
import com.daymark.persistence.SyncingTaskRepository;
import com.daymark.service.TaskService;
import com.daymark.sync.OutboundSyncEngine.Binding;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

class OutboundSyncEngineTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    @TempDir Path directory;

    @Test
    void retriesAnUnacknowledgedCreateUsingTheSameOperationAndBytes() throws Exception {
        var requests = new LinkedBlockingQueue<Wire>();
        var attempts = new AtomicInteger();
        HttpServer server = server(exchange -> {
            Wire wire = capture(exchange);
            requests.add(wire);
            if (attempts.incrementAndGet() == 1) {
                // The fixture consumed the operation but dropped its receipt.
                exchange.close();
            } else {
                replyCreate(exchange, wire);
            }
        });
        String origin = origin(server);
        try (var db = new DatabaseManager(directory.resolve("retry.db").toString())) {
            var store = new SQLiteOutboxStore(db);
            Binding binding = bind(db, 1, origin);
            Observer observer = new Observer();
            try (var engine = engine(store, observer)) {
                var tasks = new SyncingTaskRepository(db, binding.syncAccountId(), engine::trigger);
                engine.activate(binding, token(binding, "test-access"));
                await(() -> observer.state(SyncStatus.State.SYNCED));
                Task saved = tasks.insert(new Task("Keep the ütf-8", null, null, Priority.MEDIUM));
                await(() -> observer.state(SyncStatus.State.OFFLINE));
                assertEquals(1, store.counts(binding.syncAccountId()).pending());
                engine.triggerManualSync();
                await(() -> observer.state(SyncStatus.State.SYNCED));
                assertEquals(0, store.counts(binding.syncAccountId()).pending());
                Wire first = requests.poll(1, TimeUnit.SECONDS);
                assertNotNull(first);
                assertEquals(first, requests.poll(1, TimeUnit.SECONDS));
                assertEquals(saved.id(), tasks.findAll().getFirst().id());
                assertEquals("POST", first.method());
                assertEquals("/api/v1/tasks", first.path());
                assertEquals("Bearer test-access", first.authorization());
                UUID.fromString(first.key());
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void waitsForFreshAccessAfterUnauthorizedAndPreservesOriginalRequest() throws Exception {
        var requests = new LinkedBlockingQueue<Wire>();
        HttpServer server = server(exchange -> {
            Wire wire = capture(exchange);
            requests.add(wire);
            if (wire.authorization().equals("Bearer rejected")) {
                exchange.sendResponseHeaders(401, -1);
            } else {
                replyCreate(exchange, wire);
            }
            exchange.close();
        });
        try (var db = new DatabaseManager(":memory:")) {
            var store = new SQLiteOutboxStore(db);
            Binding binding = bind(db, 1, origin(server));
            Observer observer = new Observer();
            try (var engine = engine(store, observer)) {
                new SyncingTaskRepository(db, binding.syncAccountId())
                        .insert(new Task("Keep this", null, null, Priority.HIGH));
                engine.activate(binding, token(binding, "rejected"));
                await(() -> observer.renewals.get() == 1);
                assertEquals("rejected", observer.rejected.get());
                assertEquals(1, store.counts(binding.syncAccountId()).pending());
                engine.triggerManualSync();
                assertEquals(1, observer.renewals.get());
                engine.activate(binding, token(binding, "renewed"));
                await(() -> observer.state(SyncStatus.State.SYNCED));
                Wire before = requests.poll(1, TimeUnit.SECONDS);
                Wire after = requests.poll(1, TimeUnit.SECONDS);
                assertNotNull(before);
                assertNotNull(after);
                assertEquals(before.key(), after.key());
                assertEquals(before.body(), after.body());
                assertEquals("Bearer renewed", after.authorization());
                assertTrue(requests.isEmpty());
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void honorsRetryAfterThenBlocksOnlyTheFailedTaskAndContinues() throws Exception {
        var requests = new LinkedBlockingQueue<Wire>();
        var attempts = new AtomicInteger();
        var attemptsAt = new LinkedBlockingQueue<Long>();
        HttpServer server = server(exchange -> {
            Wire wire = capture(exchange);
            requests.add(wire);
            attemptsAt.add(System.nanoTime());
            int attempt = attempts.incrementAndGet();
            if (attempt == 1) {
                exchange.getResponseHeaders().set("Retry-After", "1");
                exchange.sendResponseHeaders(429, -1);
                exchange.close();
            } else if (attempt == 2) {
                byte[] conflict = "{\"code\":\"task_exists\"}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(409, conflict.length);
                try (var output = exchange.getResponseBody()) {
                    output.write(conflict);
                }
            } else {
                replyCreate(exchange, wire);
            }
        });
        try (var db = new DatabaseManager(":memory:")) {
            var store = new SQLiteOutboxStore(db);
            Binding binding = bind(db, 1, origin(server));
            Observer observer = new Observer();
            var tasks = new SyncingTaskRepository(db, binding.syncAccountId());
            Task first = tasks.insert(new Task("Conflict", null, null, Priority.MEDIUM));
            tasks.update(first.withTitle("Local change"));
            Task independent = tasks.insert(new Task("Independent", null, null, Priority.LOW));
            try (var engine = engine(store, observer)) {
                engine.activate(binding, token(binding, "test-access"));
                await(() -> observer.state(SyncStatus.State.OFFLINE));
                engine.triggerManualSync();
                await(() -> new SQLiteOutboxStore.Counts(0, 1, 1).equals(store.counts(binding.syncAccountId()))
                        && observer.state(SyncStatus.State.ATTENTION_NEEDED));
                assertEquals(3, requests.size());
                assertEquals(requests.remove(), requests.remove());
                Wire third = requests.remove();
                assertTrue(third.body().contains(independent.syncId().toString()));
                long firstAttempt = attemptsAt.remove();
                assertTrue(attemptsAt.remove() - firstAttempt >= TimeUnit.MILLISECONDS.toNanos(900));
                assertEquals("Local change", tasks.findById(first.id()).title());
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void marks413PayloadTooLargeFailedAndBlocksDependentOperations() throws Exception {
        var requests = new LinkedBlockingQueue<Wire>();
        HttpServer server = server(exchange -> {
            Wire wire = capture(exchange);
            requests.add(wire);
            if (wire.method().equals("POST") && wire.body().contains("\"Oversized\"")) {
                byte[] error = "{\"code\":\"payload_too_large\",\"message\":\"Request body exceeds the 2 MiB limit.\"}"
                        .getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(413, error.length);
                try (var output = exchange.getResponseBody()) {
                    output.write(error);
                }
            } else {
                replyCreate(exchange, wire);
            }
        });
        try (var db = new DatabaseManager(":memory:")) {
            var store = new SQLiteOutboxStore(db);
            Binding binding = bind(db, 1, origin(server));
            Observer observer = new Observer();
            var tasks = new SyncingTaskRepository(db, binding.syncAccountId());
            Task failed = tasks.insert(new Task("Oversized", null, null, Priority.MEDIUM));
            tasks.update(failed.withTitle("Dependent update"));
            Task independent = tasks.insert(new Task("Independent", null, null, Priority.LOW));
            try (var engine = engine(store, observer)) {
                engine.activate(binding, token(binding, "test-access"));
                await(() -> new SQLiteOutboxStore.Counts(0, 1, 1).equals(store.counts(binding.syncAccountId()))
                        && observer.state(SyncStatus.State.ATTENTION_NEEDED));
                assertEquals(2, requests.size());
                assertTrue(requests.remove().body().contains(failed.syncId().toString()));
                assertTrue(requests.remove().body().contains(independent.syncId().toString()));
                List<SQLiteOutboxStore.Issue> issues = store.issues(binding.syncAccountId());
                assertEquals(2, issues.size());
                assertEquals("failed", issues.get(0).state());
                assertEquals("payload_too_large", issues.get(0).errorCode());
                assertEquals("blocked", issues.get(1).state());
                assertEquals("blocked_by_prior_failure", issues.get(1).errorCode());
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void sendsRecurringParentBeforeSuccessorUpdatesAndDeletion() throws Exception {
        var requests = new LinkedBlockingQueue<Wire>();
        var version = new AtomicInteger();
        HttpServer server = server(exchange -> {
            Wire wire = capture(exchange);
            requests.add(wire);
            int current = version.incrementAndGet();
            if (wire.method().equals("POST")) {
                replyCreate(exchange, wire);
                return;
            }
            String id = wire.path().substring("/api/v1/tasks/".length());
            ObjectNode receipt;
            if (wire.method().equals("PUT")) {
                receipt = (ObjectNode) JSON.readTree(wire.body());
                receipt.put("created_at", "2026-11-30T12:00:00");
                receipt.putNull("deleted_at");
            } else {
                receipt = JSON.createObjectNode().put("deleted_at", "2026-11-30T12:00:00Z");
            }
            receipt.put("id", id).put("version", Integer.toString(current))
                    .put("updated_at", "2026-11-30T12:00:00Z");
            reply(exchange, 200, receipt);
        });
        try (var db = new DatabaseManager(":memory:")) {
            var store = new SQLiteOutboxStore(db);
            Binding binding = bind(db, 1, origin(server));
            var tasks = new SyncingTaskRepository(db, binding.syncAccountId());
            var service = new TaskService(tasks);
            var parent = service.createTask("Repeat", null, null, Priority.MEDIUM, Recurrence.DAILY);
            service.markDone(parent.id());
            Task child = tasks.findAll().stream().filter(task -> task.id() != parent.id()).findFirst().orElseThrow();
            service.updateTask(child.withTitle("Edit successor"));
            service.deleteTask(child.id());

            Observer observer = new Observer();
            try (var engine = engine(store, observer)) {
                engine.activate(binding, token(binding, "test-access"));
                await(() -> observer.state(SyncStatus.State.SYNCED));
                var sent = java.util.List.copyOf(requests);
                assertEquals(java.util.List.of("POST", "PUT", "PUT", "DELETE"),
                        sent.stream().map(Wire::method).toList());
                assertEquals("/api/v1/tasks/" + parent.syncId(), sent.get(1).path());
                assertEquals("/api/v1/tasks/" + child.syncId(), sent.get(2).path());
                assertEquals(sent.get(2).path(), sent.get(3).path());
                assertTrue(sent.get(3).body().isEmpty());
                assertEquals(4, sent.stream().map(Wire::key).distinct().count());
                assertNull(store.peek(binding.syncAccountId()));
                assertNull(tasks.findById(child.id()));
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void accountSwitchPreservesInFlightOperationForReopen() throws Exception {
        CountDownLatch requestStarted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        HttpServer server = server(exchange -> {
            Wire wire = capture(exchange);
            requestStarted.countDown();
            try {
                if (!release.await(8, TimeUnit.SECONDS)) throw new IOException("fixture timed out");
                replyCreate(exchange, wire);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        });
        String file = directory.resolve("session-fence.db").toString();
        try {
            Binding first;
            UUID operation;
            try (var db = new DatabaseManager(file)) {
                var store = new SQLiteOutboxStore(db);
                first = bind(db, 1, origin(server));
                Binding second = bind(db, 2, origin(server));
                new SyncingTaskRepository(db, first.syncAccountId())
                        .insert(new Task("Account one", null, null, Priority.LOW));
                operation = store.peek(first.syncAccountId()).operationUuid();
                Observer observer = new Observer();
                try (var engine = engine(store, observer)) {
                    engine.activate(first, token(first, "first"));
                    assertTrue(requestStarted.await(5, TimeUnit.SECONDS));
                    engine.deactivate();
                    engine.activate(second, token(second, "second"));
                    await(() -> second.equals(observer.binding.get()) && observer.state(SyncStatus.State.SYNCED));
                    assertEquals(operation, store.peek(first.syncAccountId()).operationUuid());
                    assertEquals(0, observer.reloads.get());
                }
            }
            release.countDown();
            try (var reopened = new DatabaseManager(Path.of(file).toUri() + "?mode=rw")) {
                var store = new SQLiteOutboxStore(reopened);
                assertEquals(operation, store.peek(first.syncAccountId()).operationUuid());
                Observer observer = new Observer();
                try (var engine = engine(store, observer)) {
                    engine.activate(first, token(first, "first"));
                    await(() -> observer.state(SyncStatus.State.SYNCED));
                    assertNull(store.peek(first.syncAccountId()));
                }
            }
        } finally {
            release.countDown();
            server.stop(0);
        }
    }

    @Test
    void closingDuringActiveHttpLeavesRequestPending() throws Exception {
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        HttpServer server = server(exchange -> {
            Wire wire = capture(exchange);
            started.countDown();
            try {
                if (release.await(8, TimeUnit.SECONDS)) replyCreate(exchange, wire);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        });
        Path file = directory.resolve("shutdown.db");
        try {
            Binding binding;
            UUID operation;
            try (var db = new DatabaseManager(file.toString())) {
                var store = new SQLiteOutboxStore(db);
                binding = bind(db, 1, origin(server));
                new SyncingTaskRepository(db, binding.syncAccountId())
                        .insert(new Task("Awaiting receipt", null, null, Priority.LOW));
                operation = store.peek(binding.syncAccountId()).operationUuid();
                try (var engine = engine(store, new Observer())) {
                    engine.activate(binding, token(binding, "test-access"));
                    assertTrue(started.await(5, TimeUnit.SECONDS));
                }
                assertEquals(operation, store.peek(binding.syncAccountId()).operationUuid());
            }
            release.countDown();
            try (var reopened = new DatabaseManager(file.toUri() + "?mode=rw")) {
                var store = new SQLiteOutboxStore(reopened);
                assertEquals(operation, store.peek(binding.syncAccountId()).operationUuid());
                Observer observer = new Observer();
                try (var engine = engine(store, observer)) {
                    engine.activate(binding, token(binding, "test-access"));
                    await(() -> observer.state(SyncStatus.State.SYNCED));
                }
            }
        } finally {
            release.countDown();
            server.stop(0);
        }
    }

    @Test
    void emptyQueueWithoutOrExpiredAccessDoesNotReportSynced() throws Exception {
        try (var db = new DatabaseManager(":memory:")) {
            var store = new SQLiteOutboxStore(db);
            Binding binding = bind(db, 1, "http://127.0.0.1:1");

            Observer nullAccessObserver = new Observer();
            try (var engine = engine(store, nullAccessObserver)) {
                engine.activate(binding, null);
                await(() -> nullAccessObserver.state(SyncStatus.State.OFFLINE)
                        && nullAccessObserver.renewals.get() == 1);
                assertEquals("Offline", nullAccessObserver.status.get().label());
                assertFalse(nullAccessObserver.sawSynced.get());
            }

            Observer blankTokenObserver = new Observer();
            try (var engine = engine(store, blankTokenObserver)) {
                engine.activate(binding, new Account("   ", Instant.now().plusSeconds(120),
                        binding.accountUuid(), "test"));
                await(() -> blankTokenObserver.state(SyncStatus.State.OFFLINE)
                        && blankTokenObserver.renewals.get() == 1);
                assertFalse(blankTokenObserver.sawSynced.get());
            }

            Observer expiredAccessObserver = new Observer();
            try (var engine = engine(store, expiredAccessObserver)) {
                engine.activate(binding, new Account("expired-token", Instant.now().minusSeconds(1),
                        binding.accountUuid(), "test"));
                await(() -> expiredAccessObserver.state(SyncStatus.State.OFFLINE)
                        && expiredAccessObserver.renewals.get() == 1);
                assertEquals("expired-token", expiredAccessObserver.rejected.get());
                assertFalse(expiredAccessObserver.sawSynced.get());
            }
        }
    }

    @Test
    void emptyQueueWithValidAccessReportsSynced() throws Exception {
        try (var db = new DatabaseManager(":memory:")) {
            var store = new SQLiteOutboxStore(db);
            Binding binding = bind(db, 1, "http://127.0.0.1:1");
            Observer observer = new Observer();
            try (var engine = engine(store, observer)) {
                engine.activate(binding, token(binding, "valid-access"));
                await(() -> observer.state(SyncStatus.State.SYNCED));
                assertEquals("Synced", observer.status.get().label());
                assertEquals(0, observer.renewals.get());
            }
        }
    }

    @Test
    void emptyQueueTransitionsFromOfflineToSyncedWhenAccessIsRenewed() throws Exception {
        try (var db = new DatabaseManager(":memory:")) {
            var store = new SQLiteOutboxStore(db);
            Binding binding = bind(db, 1, "http://127.0.0.1:1");
            Observer observer = new Observer();
            try (var engine = engine(store, observer)) {
                engine.activate(binding, null);
                await(() -> observer.state(SyncStatus.State.OFFLINE) && observer.renewals.get() == 1);
                assertFalse(observer.sawSynced.get());

                engine.activate(binding, null);
                engine.triggerManualSync();
                await(() -> observer.state(SyncStatus.State.OFFLINE));
                assertFalse(observer.sawSynced.get());

                engine.activate(binding, token(binding, "renewed-access"));
                await(() -> observer.state(SyncStatus.State.SYNCED));
                assertEquals("Synced", observer.status.get().label());
            }
        }
    }

    private static OutboundSyncEngine engine(SQLiteOutboxStore store, Observer observer) {
        return new OutboundSyncEngine(store, new OutboxDeliveryClient(Duration.ofSeconds(5)), observer);
    }

    private static Binding bind(DatabaseManager db, long version, String origin) {
        UUID id = UUID.randomUUID();
        long local = new AccountWorkspaceService(db).openAccount(origin, id, "test");
        return new Binding(version, local, origin, id);
    }

    private static Account token(Binding binding, String value) {
        return new Account(value, Instant.now().plusSeconds(120), binding.accountUuid(), "test");
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
        while (!condition.getAsBoolean() && System.nanoTime() < end) Thread.sleep(10);
        assertTrue(condition.getAsBoolean());
    }

    private static HttpServer server(com.sun.net.httpserver.HttpHandler handler) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/tasks", handler);
        server.start();
        return server;
    }

    private static String origin(HttpServer server) {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private static Wire capture(HttpExchange exchange) throws IOException {
        return new Wire(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
                exchange.getRequestHeaders().getFirst("Authorization"), exchange.getRequestHeaders().getFirst("Idempotency-Key"),
                new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
    }

    private static void replyCreate(HttpExchange exchange, Wire wire) throws IOException {
        ObjectNode receipt = (ObjectNode) JSON.readTree(wire.body());
        receipt.put("version", "1");
        receipt.put("updated_at", "2026-11-30T12:00:00Z");
        receipt.putNull("deleted_at");
        reply(exchange, 201, receipt);
    }

    private static void reply(HttpExchange exchange, int status, ObjectNode receipt) throws IOException {
        byte[] body = JSON.writeValueAsBytes(receipt);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, body.length);
        try (var output = exchange.getResponseBody()) {
            output.write(body);
        }
    }

    private record Wire(String method, String path, String authorization, String key, String body) {}

    private static final class Observer implements OutboundSyncEngine.Listener {
        final AtomicReference<Binding> binding = new AtomicReference<>();
        final AtomicReference<SyncStatus> status = new AtomicReference<>();
        final AtomicReference<String> rejected = new AtomicReference<>();
        final AtomicInteger renewals = new AtomicInteger();
        final AtomicInteger reloads = new AtomicInteger();
        final AtomicBoolean sawSynced = new AtomicBoolean();

        @Override public void status(Binding binding, SyncStatus status) {
            if (status.state() == SyncStatus.State.SYNCED) sawSynced.set(true);
            this.binding.set(binding);
            this.status.set(status);
        }

        @Override public void reload(Binding binding) { reloads.incrementAndGet(); }
        @Override public void renew(Binding binding, String rejectedToken) {
            rejected.set(rejectedToken);
            renewals.incrementAndGet();
        }

        boolean state(SyncStatus.State expected) {
            SyncStatus latest = status.get();
            return latest != null && latest.state() == expected;
        }
    }
}
