package com.daymark.ui;

import com.daymark.auth.DeviceAuthClient;
import com.daymark.auth.DeviceAuthClient.Account;
import com.daymark.auth.InMemoryCredentialStore;
import com.daymark.auth.SessionManager;
import com.daymark.domain.Priority;
import com.daymark.domain.Task;
import com.daymark.persistence.AccountWorkspaceService;
import com.daymark.persistence.DatabaseManager;
import com.daymark.persistence.DesktopSessionRepository;
import com.daymark.persistence.DesktopSessionRepository.Workspace;
import com.daymark.persistence.SyncingTaskRepository;
import com.daymark.service.TaskService;
import com.daymark.ui.DaymarkShell.WorkspaceCoordinator;
import com.daymark.ui.DaymarkShell.WorkspaceHost;
import com.daymark.ui.TaskBrowser.WorkspaceGuard;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DaymarkShellWiringTest {
    private static final UUID ALICE = UUID.fromString("123e4567-e89b-12d3-a456-426614174001");
    private static final UUID BOB = UUID.fromString("123e4567-e89b-12d3-a456-426614174002");

    @TempDir Path temp;

    private final AtomicInteger tokenStatus = new AtomicInteger(503);
    private final AtomicInteger signOutStatus = new AtomicInteger(204);
    private HttpServer server;
    private String origin;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        origin = "http://127.0.0.1:" + server.getAddress().getPort();
        server.createContext("/api/v1/auth/token", exchange -> {
            int status = tokenStatus.get();
            String body = switch (status) {
                case 200 -> """
                        {"access_token":"access-2","token_type":"Bearer","expires_in":900,
                         "refresh_token":"refresh-2","account":{"id":"%s","github_login":"alice"}}
                        """.formatted(ALICE);
                case 401 -> "{\"code\":\"invalid_grant\"}";
                case 403 -> "{\"code\":\"account_not_allowed\"}";
                default -> "{\"code\":\"storage_unavailable\"}";
            };
            reply(exchange, status, body);
        });
        server.createContext("/api/v1/auth/sign-out", exchange -> reply(exchange, signOutStatus.get(), ""));
        server.start();
    }

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void restoreAtStartupOpensWorkspaceOfflineAndSignOutHidesAndClosesIt() throws Exception {
        InMemoryCredentialStore credentials = new InMemoryCredentialStore();
        Queue<Runnable> uiQueue = new ConcurrentLinkedQueue<>();
        try (var db = new DatabaseManager(temp.resolve("shell.db").toString());
             var sessions = new SessionManager(db, new AccountWorkspaceService(db), credentials, new DeviceAuthClient())) {
            long aliceAccount = new AccountWorkspaceService(db).openAccount(origin, ALICE, "alice");
            new SyncingTaskRepository(db, aliceAccount)
                    .insert(new Task("Offline task", null, null, Priority.MEDIUM));
            new DesktopSessionRepository(db).remember(aliceAccount);
            credentials.save(origin, ALICE, "refresh-1");

            Harness harness = wireShell(db, sessions, uiQueue);
            harness.sessionCoordinator.restoreSession();

            assertTrue(drainUntil(uiQueue, () -> harness.host.browserOpen));
            assertNotNull(harness.host.activeService);
            assertNotNull(harness.host.activeGuard);
            assertFalse(harness.host.activeGuard.isClosed());
            assertEquals(List.of("Offline task"),
                    harness.host.activeService.getAllTasks().stream().map(Task::title).toList());
            // Background renewal hit 503 offline, so workspace stays open and credential remains.
            assertTrue(drainUntil(uiQueue, () -> harness.ticksScheduled.get() == 1));
            assertTrue(harness.host.browserOpen);
            assertEquals(Optional.of("refresh-1"), credentials.load(origin, ALICE));

            WorkspaceGuard openedGuard = harness.host.activeGuard;
            harness.sessionCoordinator.signOut();

            assertTrue(openedGuard.isClosed());
            assertFalse(harness.host.browserOpen);
            assertTrue(harness.host.homeShown);
            assertTrue(drainUntil(uiQueue, () -> harness.notice().isEmpty()));
            assertTrue(credentials.load(origin, ALICE).isEmpty());
            assertTrue(new DesktopSessionRepository(db).find().isEmpty());
            assertEquals(1, new SyncingTaskRepository(db, aliceAccount).findAll().size());
            assertEquals(1, outboxCount(db));

            close(harness.sessionCoordinator);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {401, 403})
    void rejectedRenewalHidesAndClosesWorkspaceWhileKeepingLocalTasksAndOutbox(int status) throws Exception {
        tokenStatus.set(status);
        InMemoryCredentialStore credentials = new InMemoryCredentialStore();
        Queue<Runnable> uiQueue = new ConcurrentLinkedQueue<>();
        try (var db = new DatabaseManager(temp.resolve("rejected-" + status + ".db").toString());
             var sessions = new SessionManager(db, new AccountWorkspaceService(db), credentials, new DeviceAuthClient())) {
            long aliceAccount = new AccountWorkspaceService(db).openAccount(origin, ALICE, "alice");
            new SyncingTaskRepository(db, aliceAccount)
                    .insert(new Task("Keep after rejection", null, null, Priority.HIGH));
            new DesktopSessionRepository(db).remember(aliceAccount);
            credentials.save(origin, ALICE, "refresh-1");

            Harness harness = wireShell(db, sessions, uiQueue);
            harness.sessionCoordinator.restoreSession();

            assertTrue(drainUntil(uiQueue, () -> harness.host.homeShown && !harness.host.browserOpen));
            assertTrue(harness.host.lastGuard.isClosed());
            assertFalse(harness.notice().isBlank());
            assertTrue(credentials.load(origin, ALICE).isEmpty());
            assertTrue(new DesktopSessionRepository(db).find().isEmpty());
            assertEquals(List.of("Keep after rejection"),
                    new SyncingTaskRepository(db, aliceAccount).findAll().stream().map(Task::title).toList());
            assertEquals(1, outboxCount(db));

            close(harness.sessionCoordinator);
        }
    }

    @Test
    void signingIntoAnotherAccountClosesThePreviousWorkspaceGuard() throws Exception {
        InMemoryCredentialStore credentials = new InMemoryCredentialStore();
        Queue<Runnable> uiQueue = new ConcurrentLinkedQueue<>();
        try (var db = new DatabaseManager(temp.resolve("switch.db").toString());
             var sessions = new SessionManager(db, new AccountWorkspaceService(db), credentials, new DeviceAuthClient())) {
            Harness harness = wireShell(db, sessions, uiQueue);

            harness.sessionCoordinator.completeSignIn(origin,
                    new Account("access-a", Instant.now().plusSeconds(900), ALICE, "alice", "refresh-a"),
                    () -> { });
            assertTrue(drainUntil(uiQueue, () -> harness.host.browserOpen));
            WorkspaceGuard aliceGuard = harness.host.activeGuard;
            harness.host.activeService.createTask("Alice task", null, null, Priority.LOW, null);

            harness.sessionCoordinator.signOut();
            assertTrue(aliceGuard.isClosed());
            assertTrue(drainUntil(uiQueue, () -> harness.notice().isEmpty()));

            harness.sessionCoordinator.completeSignIn(origin,
                    new Account("access-b", Instant.now().plusSeconds(900), BOB, "bob", "refresh-b"),
                    () -> { });
            assertTrue(drainUntil(uiQueue, () -> harness.host.browserOpen));
            assertTrue(aliceGuard.isClosed());
            assertFalse(harness.host.activeGuard.isClosed());
            assertTrue(harness.host.activeService.getAllTasks().isEmpty());

            // Switching directly into another account workspace closes the previous browser guard too.
            WorkspaceGuard bobGuard = harness.host.activeGuard;
            harness.workspaceCoordinator.onSignedIn(new Workspace(1L, origin, ALICE, "alice"));
            assertTrue(bobGuard.isClosed());
            assertFalse(harness.host.activeGuard.isClosed());
            assertEquals(List.of("Alice task"),
                    harness.host.activeService.getAllTasks().stream().map(Task::title).toList());

            close(harness.sessionCoordinator);
        }
    }

    private Harness wireShell(DatabaseManager db, SessionManager sessions, Queue<Runnable> uiQueue) {
        TestHost host = new TestHost();
        AtomicInteger ticks = new AtomicInteger();
        var ref = new Object() {
            SessionCoordinator coordinator;
            String notice = "";
        };
        WorkspaceCoordinator workspaceCoordinator = new WorkspaceCoordinator(
                db, reason -> ref.coordinator.discardWorkspace(reason), host);
        ref.coordinator = new SessionCoordinator(sessions, uiQueue::add, (delay, action) -> {
            ticks.incrementAndGet();
            return () -> { };
        }, new SessionCoordinator.Listener() {
            @Override
            public void onWorkspaceOpened(Workspace workspace) {
                workspaceCoordinator.onSignedIn(workspace);
            }

            @Override
            public void onSignedOut(String notice) {
                workspaceCoordinator.onSignedOut();
            }

            @Override
            public void onMenuStateChanged(String statusText, boolean signInDisabled, boolean signOutDisabled) {
            }

            @Override
            public void onNoticeChanged(String notice) {
                ref.notice = notice;
            }

            @Override
            public void onAccessUpdated(Account access, boolean needsSignIn) {
            }
        });
        return new Harness(ref.coordinator, workspaceCoordinator, host, ticks, () -> ref.notice);
    }

    private static void close(SessionCoordinator coordinator) throws InterruptedException {
        CountDownLatch closed = new CountDownLatch(1);
        coordinator.closeAfterSessionWork(closed::countDown);
        assertTrue(closed.await(10, TimeUnit.SECONDS));
    }

    private static int outboxCount(DatabaseManager db) throws Exception {
        try (var stmt = db.getConnection().createStatement();
             var rs = stmt.executeQuery("SELECT COUNT(*) FROM sync_outbox")) {
            assertTrue(rs.next());
            return rs.getInt(1);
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

    private static final class Harness {
        final SessionCoordinator sessionCoordinator;
        final WorkspaceCoordinator workspaceCoordinator;
        final TestHost host;
        final AtomicInteger ticksScheduled;
        private final java.util.function.Supplier<String> noticeSupplier;

        Harness(SessionCoordinator sessionCoordinator, WorkspaceCoordinator workspaceCoordinator,
                TestHost host, AtomicInteger ticksScheduled,
                java.util.function.Supplier<String> noticeSupplier) {
            this.sessionCoordinator = sessionCoordinator;
            this.workspaceCoordinator = workspaceCoordinator;
            this.host = host;
            this.ticksScheduled = ticksScheduled;
            this.noticeSupplier = noticeSupplier;
        }

        String notice() {
            return noticeSupplier.get();
        }
    }

    private static final class TestHost implements WorkspaceHost {
        private boolean browserOpen;
        private boolean homeShown;
        private TaskService activeService;
        private WorkspaceGuard activeGuard;
        private WorkspaceGuard lastGuard;

        @Override
        public void openBrowser(TaskService service) {
            this.activeService = service;
            this.activeGuard = new WorkspaceGuard();
            this.lastGuard = this.activeGuard;
            this.browserOpen = true;
            this.homeShown = false;
        }

        @Override
        public void closeBrowser() {
            if (activeGuard != null) {
                activeGuard.close();
                activeGuard = null;
            }
            activeService = null;
            browserOpen = false;
        }

        @Override
        public void showHome() {
            homeShown = true;
        }

        @Override
        public void showWorkspaceError(String message) {
        }
    }
}
