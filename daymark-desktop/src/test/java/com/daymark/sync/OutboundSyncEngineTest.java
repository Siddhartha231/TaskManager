package com.daymark.sync;

import com.daymark.auth.DeviceAuthClient.Account;
import com.daymark.domain.Priority;
import com.daymark.domain.Recurrence;
import com.daymark.domain.Task;
import com.daymark.persistence.AccountWorkspaceService;
import com.daymark.persistence.DatabaseManager;
import com.daymark.persistence.SQLiteChangePageStore;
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
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static com.daymark.sync.ChangeFeedClientTest.queryParameter;
import static com.daymark.sync.ChangePageTest.change;
import static com.daymark.sync.ChangePageTest.event;
import static com.daymark.sync.ChangePageTest.page;
import static com.daymark.sync.ServerTaskSnapshotTest.liveTask;
import static org.junit.jupiter.api.Assertions.*;

class OutboundSyncEngineTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Duration TEST_IDLE_POLL = Duration.ofSeconds(17);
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
            try (var engine = engine(db, observer)) {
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
            try (var engine = engine(db, observer)) {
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
            try (var engine = engine(db, observer)) {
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
            try (var engine = engine(db, observer)) {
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
            try (var engine = engine(db, observer)) {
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
                try (var engine = engine(db, observer)) {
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
                try (var engine = engine(reopened, observer)) {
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
                try (var engine = engine(db, new Observer())) {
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
                try (var engine = engine(reopened, observer)) {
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
            Binding binding = bind(db, 1, "http://127.0.0.1:1");

            Observer nullAccessObserver = new Observer();
            try (var engine = engine(db, nullAccessObserver)) {
                engine.activate(binding, null);
                await(() -> nullAccessObserver.state(SyncStatus.State.OFFLINE)
                        && nullAccessObserver.renewals.get() == 1);
                assertEquals("Offline", nullAccessObserver.status.get().label());
                assertFalse(nullAccessObserver.sawSynced.get());
            }

            Observer blankTokenObserver = new Observer();
            try (var engine = engine(db, blankTokenObserver)) {
                engine.activate(binding, new Account("   ", Instant.now().plusSeconds(120),
                        binding.accountUuid(), "test"));
                await(() -> blankTokenObserver.state(SyncStatus.State.OFFLINE)
                        && blankTokenObserver.renewals.get() == 1);
                assertFalse(blankTokenObserver.sawSynced.get());
            }

            Observer expiredAccessObserver = new Observer();
            try (var engine = engine(db, expiredAccessObserver)) {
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
    void emptyQueueWithValidAccessReportsSyncedAfterPull() throws Exception {
        HttpServer server = server(exchange -> exchange.sendResponseHeaders(501, -1));
        try (var db = new DatabaseManager(":memory:")) {
            Binding binding = bind(db, 1, origin(server));
            Observer observer = new Observer();
            try (var engine = engine(db, observer)) {
                engine.activate(binding, token(binding, "valid-access"));
                await(() -> observer.state(SyncStatus.State.SYNCED));
                assertEquals("Synced", observer.status.get().label());
                assertEquals(0, observer.renewals.get());
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void emptyQueueTransitionsFromOfflineToSyncedWhenAccessIsRenewed() throws Exception {
        HttpServer server = server(exchange -> exchange.sendResponseHeaders(501, -1));
        try (var db = new DatabaseManager(":memory:")) {
            Binding binding = bind(db, 1, origin(server));
            Observer observer = new Observer();
            try (var engine = engine(db, observer)) {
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
        } finally {
            server.stop(0);
        }
    }

    @Test
    void alternatesBoundedBatchesWhileWritesAndFeedPagesKeepArriving() throws Exception {
        var wire = new LinkedBlockingQueue<String>();
        var writingRepository = new AtomicReference<SyncingTaskRepository>();
        var pushes = new AtomicInteger();
        var pulls = new AtomicInteger();
        var firstPull = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        UUID remote = UUID.randomUUID();
        int writeCount = 2 * OutboundSyncEngine.PUSH_BATCH + 1;
        int pageCount = 2 * OutboundSyncEngine.PULL_BATCH + 1;
        HttpServer server = server(exchange -> {
            wire.add("push");
            if (pushes.incrementAndGet() < writeCount) {
                writingRepository.get().insert(new Task("Next", null, null, Priority.LOW));
            }
            replyCreate(exchange, capture(exchange));
        }, exchange -> {
            wire.add("pull");
            int index = pulls.incrementAndGet();
            if (index == 1) {
                firstPull.countDown();
                if (!ChangeFeedClientTest.waitFor(release)) return;
            }
            reply(exchange, 200, page("remote-" + index, index < pageCount,
                    remoteEvent(remote, index, "Remote " + index)));
        });
        try (var db = new DatabaseManager(":memory:")) {
            Binding binding = bind(db, 1, origin(server));
            Observer observer = new Observer();
            try (var engine = engine(db, observer)) {
                var tasks = new SyncingTaskRepository(db, binding.syncAccountId(), engine::trigger);
                writingRepository.set(tasks);
                tasks.insert(new Task("First", null, null, Priority.LOW));
                engine.activate(binding, token(binding, "access"));
                assertTrue(ChangeFeedClientTest.waitFor(firstPull));
                assertEquals(OutboundSyncEngine.PUSH_BATCH, pushes.get());
                assertEquals(1, new SQLiteOutboxStore(db).counts(binding.syncAccountId()).pending());
                assertTrue(observer.state(SyncStatus.State.SYNCING));
                assertFalse(observer.sawSynced.get());
                release.countDown();
                await(() -> observer.state(SyncStatus.State.SYNCED));

                var order = List.copyOf(wire);
                int firstSwitch = OutboundSyncEngine.PUSH_BATCH;
                int secondSwitch = firstSwitch + OutboundSyncEngine.PULL_BATCH;
                assertEquals(java.util.Collections.nCopies(firstSwitch, "push"), order.subList(0, firstSwitch));
                assertEquals(java.util.Collections.nCopies(OutboundSyncEngine.PULL_BATCH, "pull"),
                        order.subList(firstSwitch, secondSwitch));
                assertEquals("push", order.get(secondSwitch));
                assertEquals(writeCount, pushes.get());
                assertEquals(pageCount, pulls.get());
                assertEquals("remote-" + pageCount, new SQLiteChangePageStore(db).readCursor(binding.syncAccountId()));
                assertTrue(tasks.findAll().stream().anyMatch(task -> task.syncId().equals(remote)
                        && task.title().equals("Remote " + pageCount)));
                assertEquals(0, observer.status.get().pending());
            }
        } finally {
            release.countDown();
            server.stop(0);
        }
    }

    @Test
    void pullOnActivationRenewalManualSyncAndIdlePollSharesRejectedAccessWithPush() throws Exception {
        var calls = new LinkedBlockingQueue<String>();
        var clock = new MutableClock();
        var scheduler = new ControlledScheduler();
        HttpServer server = server(exchange -> {
            Wire sent = capture(exchange);
            calls.add("push " + sent.authorization());
            replyCreate(exchange, sent);
        }, exchange -> {
            String bearer = exchange.getRequestHeaders().getFirst("Authorization");
            String after = after(exchange);
            calls.add("pull " + bearer + " " + after);
            if (bearer.equals("Bearer rejected")) {
                ChangeFeedClientTest.reply(exchange, 401, "");
            } else {
                reply(exchange, 200, page(after == null ? "start" : after, false));
            }
        });
        try (var db = new DatabaseManager(":memory:")) {
            Binding binding = bind(db, 1, origin(server));
            Observer observer = new Observer();
            try (var engine = engine(db, observer, clock, scheduler)) {
                engine.activate(binding, token(binding, "rejected", clock));
                await(() -> observer.renewals.get() == 1 && observer.state(SyncStatus.State.OFFLINE));
                assertEquals("rejected", observer.rejected.get());
                var tasks = new SyncingTaskRepository(db, binding.syncAccountId(), engine::trigger);
                tasks.insert(new Task("Waiting for fresh access", null, null, Priority.LOW));
                engine.triggerManualSync();
                scheduler.awaitWorker();
                assertEquals(List.of("pull Bearer rejected null"), List.copyOf(calls));
                assertEquals(1, observer.renewals.get());

                engine.activate(binding, token(binding, "renewed", clock));
                await(() -> observer.state(SyncStatus.State.SYNCED));
                assertEquals(List.of("pull Bearer rejected null", "push Bearer renewed", "pull Bearer renewed null"),
                        List.copyOf(calls));
                engine.triggerManualSync();
                await(() -> calls.size() == 4 && observer.state(SyncStatus.State.SYNCED));
                scheduler.fire(TEST_IDLE_POLL, clock);
                await(() -> calls.size() == 5 && observer.state(SyncStatus.State.SYNCED));
                assertEquals(List.of("pull Bearer renewed start", "pull Bearer renewed start"),
                        List.copyOf(calls).subList(3, 5));
                assertEquals(1, observer.renewals.get());
            }
        } finally {
            scheduler.shutdownNow();
            server.stop(0);
        }
    }

    @Test
    void pullHonorsRetryAfterAndLocalBackoffThenReusesTheStoredCursor() throws Exception {
        var pulls = new LinkedBlockingQueue<String>();
        var clock = new MutableClock();
        var scheduler = new ControlledScheduler();
        HttpServer server = server(exchange -> ChangeFeedClientTest.reply(exchange, 501, ""), exchange -> {
            pulls.add(after(exchange));
            switch (pulls.size()) {
                case 1 -> {
                    exchange.getResponseHeaders().set("Retry-After", "9");
                    ChangeFeedClientTest.reply(exchange, 503, "");
                }
                case 2 -> ChangeFeedClientTest.reply(exchange, 502, "");
                default -> reply(exchange, 200, page("saved", false));
            }
        });
        try (var db = new DatabaseManager(":memory:")) {
            Binding binding = bind(db, 1, origin(server));
            var pages = new SQLiteChangePageStore(db);
            pages.applyPage(binding.syncAccountId(), () -> true, null, ChangePage.decode(page("saved", false), null));
            Observer observer = new Observer();
            try (var engine = engine(db, observer, clock, scheduler)) {
                engine.activate(binding, token(binding, "access", clock));
                await(() -> pulls.size() == 1 && observer.state(SyncStatus.State.OFFLINE));
                clock.advance(Duration.ofSeconds(8));
                engine.triggerManualSync();
                scheduler.awaitWorker();
                assertEquals(1, pulls.size());
                scheduler.fire(Duration.ofSeconds(1), clock);
                await(() -> pulls.size() == 2 && observer.state(SyncStatus.State.OFFLINE));
                assertFalse(observer.sawSynced.get());
                scheduler.fire(Duration.ofSeconds(2), clock);
                await(() -> observer.state(SyncStatus.State.SYNCED));
                assertEquals(List.of("saved", "saved", "saved"), List.copyOf(pulls));
            }
        } finally {
            scheduler.shutdownNow();
            server.stop(0);
        }
    }

    @Test
    void invalidCursorPausesPullAndPreservesTheReplicaCursorAndOutbox() throws Exception {
        var clock = new MutableClock();
        var scheduler = new ControlledScheduler();
        var pulls = new LinkedBlockingQueue<String>();
        var pushes = new AtomicInteger();
        UUID remote = UUID.randomUUID();
        HttpServer server = server(exchange -> {
            Wire sent = capture(exchange);
            if (pushes.incrementAndGet() == 1) {
                exchange.getResponseHeaders().set("Retry-After", "10");
                ChangeFeedClientTest.reply(exchange, 429, "");
            } else {
                replyCreate(exchange, sent);
            }
        }, exchange -> {
            pulls.add(after(exchange));
            ChangeFeedClientTest.reply(exchange, 400, "{\"code\":\"invalid_cursor\"}");
        });
        try (var db = new DatabaseManager(":memory:")) {
            Binding binding = bind(db, 1, origin(server));
            var pages = new SQLiteChangePageStore(db);
            var outbox = new SQLiteOutboxStore(db);
            var tasks = new SyncingTaskRepository(db, binding.syncAccountId());
            pages.applyPage(binding.syncAccountId(), () -> true, null,
                    ChangePage.decode(page("saved", false, remoteEvent(remote, 1, "Saved task")), null));
            tasks.insert(new Task("Pending local task", null, null, Priority.LOW));
            UUID operation = outbox.peek(binding.syncAccountId()).operationUuid();
            Observer observer = new Observer();
            try (var engine = engine(db, observer, clock, scheduler)) {
                engine.activate(binding, token(binding, "access", clock));
                await(() -> observer.state(SyncStatus.State.ATTENTION_NEEDED));
                assertEquals("invalid_cursor", observer.status.get().pullError());
                assertEquals(operation, outbox.peek(binding.syncAccountId()).operationUuid());
                assertEquals("saved", pages.readCursor(binding.syncAccountId()));
                assertTrue(tasks.findAll().stream().anyMatch(task -> task.syncId().equals(remote)
                        && task.title().equals("Saved task")));

                engine.trigger();
                scheduler.awaitWorker();
                assertEquals(1, pushes.get());
                assertEquals(List.of("saved"), List.copyOf(pulls));
                scheduler.fire(Duration.ofSeconds(10), clock);
                await(() -> outbox.peek(binding.syncAccountId()) == null);
                assertEquals(2, pushes.get());
                assertEquals(List.of("saved"), List.copyOf(pulls));
                assertEquals("saved", pages.readCursor(binding.syncAccountId()));
                assertTrue(observer.state(SyncStatus.State.ATTENTION_NEEDED));
                assertFalse(observer.sawSynced.get());
                engine.triggerManualSync();
                await(() -> pulls.size() == 2 && observer.state(SyncStatus.State.ATTENTION_NEEDED));
                assertEquals(List.of("saved", "saved"), List.copyOf(pulls));
                assertEquals("saved", pages.readCursor(binding.syncAccountId()));
            }
        } finally {
            scheduler.shutdownNow();
            server.stop(0);
        }
    }

    @Test
    void switchingAccountsDiscardsAnInFlightPageAndAnAlreadyQueuedReloadForTheOldWorkspace() throws Exception {
        var stalePullStarted = new CountDownLatch(1);
        var releaseStalePull = new CountDownLatch(1);
        var staleHandlerFinished = new CountDownLatch(1);
        UUID oldTask = UUID.randomUUID();
        UUID staleTask = UUID.randomUUID();
        UUID newTask = UUID.randomUUID();
        HttpServer server = server(exchange -> ChangeFeedClientTest.reply(exchange, 501, ""), exchange -> {
            if ("Bearer new".equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                reply(exchange, 200, page("new-cursor", false, remoteEvent(newTask, 1, "New workspace")));
            } else if (after(exchange) == null) {
                reply(exchange, 200, page("old-cursor", true, remoteEvent(oldTask, 1, "Old workspace")));
            } else {
                stalePullStarted.countDown();
                try {
                    if (ChangeFeedClientTest.waitFor(releaseStalePull)) {
                        reply(exchange, 200, page("stale-cursor", false, remoteEvent(staleTask, 2, "Stale")));
                    }
                } catch (IOException cancelled) {
                    // Switching accounts can close the server's connection before the stale response.
                } finally {
                    staleHandlerFinished.countDown();
                }
            }
        });
        try (var db = new DatabaseManager(":memory:")) {
            Binding first = bind(db, 1, origin(server));
            Binding second = bind(db, 2, origin(server));
            var pages = new SQLiteChangePageStore(db);
            Observer observer = new Observer();
            try (var engine = engine(db, observer)) {
                engine.activate(first, token(first, "old"));
                assertTrue(ChangeFeedClientTest.waitFor(stalePullStarted));
                Binding queuedReload = observer.reloadedBindings.remove();
                assertEquals(first, queuedReload);
                assertTrue(engine.isCurrent(queuedReload));
                engine.activate(second, token(second, "new"));
                await(() -> second.equals(observer.binding.get()) && observer.state(SyncStatus.State.SYNCED));
                releaseStalePull.countDown();
                assertTrue(ChangeFeedClientTest.waitFor(staleHandlerFinished));

                // The JavaFX callback uses this binding check when it runs, after the workspace switch.
                assertFalse(engine.isCurrent(queuedReload));
                assertEquals(second, observer.reloadedBindings.remove());
                assertTrue(observer.reloadedBindings.isEmpty());
                assertEquals("old-cursor", pages.readCursor(first.syncAccountId()));
                assertEquals("new-cursor", pages.readCursor(second.syncAccountId()));
                var firstTasks = new SyncingTaskRepository(db, first.syncAccountId()).findAll();
                var secondTasks = new SyncingTaskRepository(db, second.syncAccountId()).findAll();
                assertEquals(List.of(oldTask), firstTasks.stream().map(Task::syncId).toList());
                assertEquals(List.of(newTask), secondTasks.stream().map(Task::syncId).toList());
            }
        } finally {
            releaseStalePull.countDown();
            server.stop(0);
        }
    }

    private static ObjectNode remoteEvent(UUID task, long version, String title) {
        return event(Long.toString(version), change("upsert", liveTask(task, version).put("title", title)));
    }

    private static OutboundSyncEngine engine(DatabaseManager db, Observer observer) {
        return new OutboundSyncEngine(new SQLiteOutboxStore(db), new SQLiteChangePageStore(db),
                new OutboxDeliveryClient(Duration.ofSeconds(5)), new ChangeFeedClient(Duration.ofSeconds(5)), observer);
    }

    private static OutboundSyncEngine engine(DatabaseManager db, Observer observer, Clock clock,
                                             ControlledScheduler scheduler) {
        return new OutboundSyncEngine(new SQLiteOutboxStore(db), new SQLiteChangePageStore(db),
                new OutboxDeliveryClient(Duration.ofSeconds(5)), new ChangeFeedClient(Duration.ofSeconds(5)), observer,
                clock, TEST_IDLE_POLL, scheduler);
    }

    private static Binding bind(DatabaseManager db, long version, String origin) {
        UUID id = UUID.randomUUID();
        long local = new AccountWorkspaceService(db).openAccount(origin, id, "test");
        return new Binding(version, local, origin, id);
    }

    private static Account token(Binding binding, String value) {
        return token(binding, value, Clock.systemUTC());
    }

    private static Account token(Binding binding, String value, Clock clock) {
        return new Account(value, clock.instant().plusSeconds(120), binding.accountUuid(), "test");
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
        while (!condition.getAsBoolean() && System.nanoTime() < end) Thread.sleep(10);
        assertTrue(condition.getAsBoolean());
    }

    private static HttpServer server(com.sun.net.httpserver.HttpHandler handler) throws IOException {
        return server(handler, exchange -> {
            String after = after(exchange);
            reply(exchange, 200, page(after == null ? "cursor-zero" : after, false));
        });
    }

    private static HttpServer server(com.sun.net.httpserver.HttpHandler taskHandler,
                                     com.sun.net.httpserver.HttpHandler changeHandler) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/tasks", taskHandler);
        server.createContext("/api/v1/changes", changeHandler);
        server.setExecutor(command -> Thread.startVirtualThread(command));
        server.start();
        return server;
    }

    private static String after(HttpExchange exchange) {
        return queryParameter(exchange.getRequestURI().getRawQuery(), "after");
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

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> time;
        private final ZoneId zone;

        MutableClock() {
            this(new AtomicReference<>(Instant.parse("2026-12-01T00:00:00Z")), ZoneOffset.UTC);
        }

        private MutableClock(AtomicReference<Instant> time, ZoneId zone) {
            this.time = time;
            this.zone = zone;
        }

        @Override public ZoneId getZone() { return zone; }
        @Override public Clock withZone(ZoneId zone) { return new MutableClock(time, zone); }
        @Override public Instant instant() { return time.get(); }

        void advance(Duration duration) {
            time.updateAndGet(now -> now.plus(duration));
        }
    }

    private static final class ControlledScheduler extends ScheduledThreadPoolExecutor {
        private final AtomicReference<Wake> scheduled = new AtomicReference<>();

        ControlledScheduler() {
            super(1);
        }

        @Override
        public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
            if (delay == 0) return super.schedule(command, delay, unit);
            var future = super.schedule(command, 1, TimeUnit.DAYS);
            scheduled.set(new Wake(command, Duration.ofNanos(unit.toNanos(delay)), future));
            return future;
        }

        void awaitWorker() throws Exception {
            submit(() -> null).get(5, TimeUnit.SECONDS);
        }

        void fire(Duration delay, MutableClock clock) throws Exception {
            awaitWorker();
            var wake = scheduled.get();
            assertNotNull(wake);
            assertEquals(delay, wake.delay());
            assertTrue(wake.future().cancel(false));
            clock.advance(delay);
            execute(wake.command());
        }

        private record Wake(Runnable command, Duration delay, ScheduledFuture<?> future) { }
    }

    private static final class Observer implements OutboundSyncEngine.Listener {
        final AtomicReference<Binding> binding = new AtomicReference<>();
        final AtomicReference<SyncStatus> status = new AtomicReference<>();
        final AtomicReference<String> rejected = new AtomicReference<>();
        final AtomicInteger renewals = new AtomicInteger();
        final AtomicInteger reloads = new AtomicInteger();
        final LinkedBlockingQueue<Binding> reloadedBindings = new LinkedBlockingQueue<>();
        final AtomicBoolean sawSynced = new AtomicBoolean();

        @Override public void status(Binding binding, SyncStatus status) {
            if (status.state() == SyncStatus.State.SYNCED) sawSynced.set(true);
            this.binding.set(binding);
            this.status.set(status);
        }

        @Override public void reload(Binding binding) {
            reloadedBindings.add(binding);
            reloads.incrementAndGet();
        }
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
