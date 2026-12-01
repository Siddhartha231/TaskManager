package com.daymark.ui;

import com.daymark.auth.DeviceAuthClient;
import com.daymark.auth.DeviceAuthClient.Account;
import com.daymark.auth.InMemoryCredentialStore;
import com.daymark.auth.SessionManager;
import com.daymark.persistence.AccountWorkspaceService;
import com.daymark.persistence.DatabaseManager;
import com.daymark.persistence.DesktopSessionRepository;
import com.daymark.persistence.DesktopSessionRepository.Workspace;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SessionCoordinatorTest {
    private static final UUID ALICE = UUID.fromString("123e4567-e89b-12d3-a456-426614174001");

    @TempDir Path temp;

    private HttpServer server;
    private String origin;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        origin = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void signOutHidesWorkspaceImmediatelyWhileRenewalIsStalledThenDeletesAndRevokesInOrder() throws Exception {
        CountDownLatch refreshStarted = new CountDownLatch(1);
        CountDownLatch releaseRefresh = new CountDownLatch(1);
        CountDownLatch signOutCalled = new CountDownLatch(1);
        List<String> events = Collections.synchronizedList(new ArrayList<>());
        AtomicReference<String> signOutAuth = new AtomicReference<>();

        server.createContext("/api/v1/auth/token", exchange -> {
            events.add("refresh-started");
            refreshStarted.countDown();
            try {
                assertTrue(releaseRefresh.await(10, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            events.add("refresh-replied");
            reply(exchange, 200, """
                    {"access_token":"access-2","token_type":"Bearer","expires_in":900,
                     "refresh_token":"refresh-2","account":{"id":"%s","github_login":"alice"}}
                    """.formatted(ALICE));
        });
        server.createContext("/api/v1/auth/sign-out", exchange -> {
            events.add("sign-out-called");
            signOutAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            reply(exchange, 204, "");
            signOutCalled.countDown();
        });
        server.start();

        InMemoryCredentialStore credentials = new InMemoryCredentialStore();
        Queue<Runnable> uiQueue = new ConcurrentLinkedQueue<>();
        RecordingScheduler scheduler = new RecordingScheduler();
        RecordingListener listener = new RecordingListener();

        try (var db = new DatabaseManager(temp.resolve("session.db").toString());
             var sessions = new SessionManager(db, new AccountWorkspaceService(db), credentials, new DeviceAuthClient())) {
            // Seed a remembered session so restoreSession opens the workspace and starts background renewal.
            long accountId = new AccountWorkspaceService(db).openAccount(origin, ALICE, "alice");
            new DesktopSessionRepository(db).remember(accountId);
            credentials.save(origin, ALICE, "refresh-1");

            SessionCoordinator coordinator = new SessionCoordinator(sessions, uiQueue::add, scheduler, listener);
            coordinator.restoreSession();
            assertTrue(drainUntil(uiQueue, () -> listener.workspace != null));
            assertEquals("alice", listener.workspace.login());

            // Wait until background renew() is blocked in the HTTP call on sessionWorker.
            assertTrue(refreshStarted.await(10, TimeUnit.SECONDS));
            coordinator.requestTokenRenewal(1, null);
            coordinator.requestTokenRenewal(1, null);

            // User signs out while renew() is stalled: workspace must hide immediately!
            coordinator.signOut();
            assertNull(coordinator.workspace());
            assertTrue(listener.signedOutCalled.get());
            assertEquals("Not signed in", listener.statusText);
            assertFalse(listener.signInDisabled);
            assertTrue(listener.signOutDisabled);
            assertEquals("Signing out...", listener.notice);
            // Credential deletion and server revocation are still queued behind the stalled renew().
            assertEquals(Optional.of("refresh-1"), credentials.load(origin, ALICE));
            assertEquals(1, signOutCalled.getCount());

            // Let the stalled renew() finish; queued sign-out must run next in order and revoke refresh-2.
            releaseRefresh.countDown();
            assertTrue(signOutCalled.await(10, TimeUnit.SECONDS));
            assertTrue(drainUntil(uiQueue, () -> listener.notice.isEmpty()));

            assertEquals(List.of("refresh-started", "refresh-replied", "sign-out-called"), events);
            assertEquals("DeviceGrant refresh-2", signOutAuth.get());
            assertTrue(credentials.load(origin, ALICE).isEmpty());
            assertTrue(new DesktopSessionRepository(db).find().isEmpty());
            assertTrue(listener.signedOutCalled.get());
            assertNull(coordinator.workspace());

            CountDownLatch closed = new CountDownLatch(1);
            coordinator.closeAfterSessionWork(closed::countDown);
            assertTrue(closed.await(10, TimeUnit.SECONDS));
        }
    }

    @Test
    void retryAfterDelayIsRespectedAndDefaultsToThirtySecondsWhenAbsent() throws Exception {
        AtomicInteger call = new AtomicInteger();
        server.createContext("/api/v1/auth/token", exchange -> {
            int attempt = call.incrementAndGet();
            if (attempt == 1) {
                exchange.getResponseHeaders().set("Retry-After", "45");
                reply(exchange, 429, "{\"code\":\"rate_limited\"}");
            } else if (attempt == 2) {
                reply(exchange, 503, "{\"code\":\"storage_unavailable\"}");
            } else {
                reply(exchange, 200, """
                        {"access_token":"access-fresh","token_type":"Bearer","expires_in":900,
                         "refresh_token":"refresh-2","account":{"id":"%s","github_login":"alice"}}
                        """.formatted(ALICE));
            }
        });
        server.start();

        InMemoryCredentialStore credentials = new InMemoryCredentialStore();
        Queue<Runnable> uiQueue = new ConcurrentLinkedQueue<>();
        RecordingScheduler scheduler = new RecordingScheduler();
        RecordingListener listener = new RecordingListener();

        try (var db = new DatabaseManager(temp.resolve("retry.db").toString());
             var sessions = new SessionManager(db, new AccountWorkspaceService(db), credentials, new DeviceAuthClient())) {
            long accountId = new AccountWorkspaceService(db).openAccount(origin, ALICE, "alice");
            new DesktopSessionRepository(db).remember(accountId);
            credentials.save(origin, ALICE, "refresh-1");

            SessionCoordinator coordinator = new SessionCoordinator(sessions, uiQueue::add, scheduler, listener);
            coordinator.restoreSession();

            // Startup restore -> background renew #1 hits 429 with Retry-After: 45.
            assertTrue(drainUntil(uiQueue, () -> scheduler.delays.size() == 1));
            assertEquals(Duration.ofSeconds(45), scheduler.delays.get(0));
            assertNotNull(coordinator.workspace());
            coordinator.requestTokenRenewal(1, null);
            coordinator.requestTokenRenewal(1, null);
            assertEquals(1, call.get());

            // Fire scheduled tick #1 -> background renew #2 hits 503 without Retry-After -> default 30s.
            scheduler.fireLast();
            assertTrue(drainUntil(uiQueue, () -> scheduler.delays.size() == 2));
            assertEquals(Duration.ofSeconds(DeviceAuthClient.DEFAULT_REFRESH_RETRY_SECONDS), scheduler.delays.get(1));

            // Fire scheduled tick #2 -> background renew #3 succeeds and schedules expiry (~900s).
            scheduler.fireLast();
            assertTrue(drainUntil(uiQueue, () -> listener.access != null));
            assertEquals("access-fresh", listener.access.token());
            assertEquals(Optional.of("refresh-2"), credentials.load(origin, ALICE));

            CountDownLatch closed = new CountDownLatch(1);
            coordinator.closeAfterSessionWork(closed::countDown);
            assertTrue(closed.await(10, TimeUnit.SECONDS));
        }
    }

    private static boolean drainUntil(Queue<Runnable> uiQueue, java.util.function.BooleanSupplier condition)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            Runnable next;
            while ((next = uiQueue.poll()) != null) {
                next.run();
            }
            if (condition.getAsBoolean()) {
                return true;
            }
            Thread.sleep(10);
        }
        return condition.getAsBoolean();
    }

    private static void reply(HttpExchange exchange, int status, String body) throws IOException {
        try (exchange) {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
            if (bytes.length > 0) {
                exchange.getResponseBody().write(bytes);
            }
        }
    }

    private static final class RecordingScheduler implements SessionCoordinator.TickScheduler {
        private final List<Duration> delays = new ArrayList<>();
        private Runnable lastAction;

        @Override
        public SessionCoordinator.ScheduledTick schedule(Duration delay, Runnable action) {
            delays.add(delay);
            lastAction = action;
            return () -> {
                if (lastAction == action) {
                    lastAction = null;
                }
            };
        }

        void fireLast() {
            Runnable action = lastAction;
            assertNotNull(action);
            action.run();
        }
    }

    private static final class RecordingListener implements SessionCoordinator.Listener {
        private Workspace workspace;
        private Account access;
        private String statusText = "";
        private boolean signInDisabled;
        private boolean signOutDisabled = true;
        private String notice = "";
        private final AtomicBoolean signedOutCalled = new AtomicBoolean();

        @Override
        public void onWorkspaceOpened(Workspace opened) {
            this.workspace = opened;
        }

        @Override
        public void onSignedOut(String reason) {
            this.workspace = null;
            this.access = null;
            this.signedOutCalled.set(true);
        }

        @Override
        public void onMenuStateChanged(String statusText, boolean signInDisabled, boolean signOutDisabled) {
            this.statusText = statusText;
            this.signInDisabled = signInDisabled;
            this.signOutDisabled = signOutDisabled;
        }

        @Override
        public void onNoticeChanged(String notice) {
            this.notice = notice;
        }

        @Override
        public void onAccessUpdated(Account access, boolean needsSignIn) {
            this.access = access;
        }
    }
}
