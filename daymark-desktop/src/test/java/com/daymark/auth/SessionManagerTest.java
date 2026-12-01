package com.daymark.auth;

import com.daymark.auth.DeviceAuthClient.Account;
import com.daymark.domain.Priority;
import com.daymark.domain.Task;
import com.daymark.persistence.AccountWorkspaceService;
import com.daymark.persistence.DatabaseManager;
import com.daymark.persistence.DesktopSessionRepository;
import com.daymark.persistence.SyncingTaskRepository;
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
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class SessionManagerTest {
    private static final UUID ALICE = UUID.fromString("123e4567-e89b-12d3-a456-426614174001");
    private static final UUID BOB = UUID.fromString("123e4567-e89b-12d3-a456-426614174002");
    private final TestCredentials credentials = new TestCredentials();
    private final AtomicInteger tokenStatus = new AtomicInteger(200);
    private final AtomicReference<String> tokenRetryAfter = new AtomicReference<>();
    private final AtomicReference<Runnable> beforeTokenReply = new AtomicReference<>();
    private final AtomicInteger signOutStatus = new AtomicInteger(204);
    private final AtomicInteger refreshCalls = new AtomicInteger();
    private final AtomicReference<String> refreshProof = new AtomicReference<>();
    private final AtomicReference<String> signOutProof = new AtomicReference<>();
    private HttpServer server;
    private String origin;

    @TempDir Path directory;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        origin = "http://127.0.0.1:" + server.getAddress().getPort();
        server.createContext("/api/v1/auth/token", exchange -> {
            refreshCalls.incrementAndGet();
            refreshProof.set(exchange.getRequestHeaders().getFirst("Authorization"));
            Runnable hook = beforeTokenReply.getAndSet(null);
            if (hook != null) {
                hook.run();
            }
            String retryAfter = tokenRetryAfter.get();
            if (retryAfter != null) {
                exchange.getResponseHeaders().set("Retry-After", retryAfter);
            }
            int status = tokenStatus.get();
            String body = switch (status) {
                case 200 -> """
                        {"access_token":"access-2","token_type":"Bearer","expires_in":900,
                         "refresh_token":"refresh-2","account":{"id":"%s","github_login":"alice"}}
                        """.formatted(ALICE);
                case 401 -> "{\"code\":\"invalid_grant\"}";
                case 403 -> "{\"code\":\"account_not_allowed\"}";
                default -> "{}";
            };
            reply(exchange, status, body);
        });
        server.createContext("/api/v1/auth/sign-out", exchange -> {
            signOutProof.set(exchange.getRequestHeaders().getFirst("Authorization"));
            reply(exchange, signOutStatus.get(), "");
        });
        server.start();
    }

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void restartOpensTheSameWorkspaceWithItsQueuedEditWithoutContactingTheApi() throws Exception {
        Path file = directory.resolve("session.db");
        long id;
        Task task;
        List<String> queued;
        tokenStatus.set(503);
        try (var db = new DatabaseManager(file.toString()); var sessions = manager(db)) {
            var update = sessions.signIn(origin, alice());
            id = update.workspace().id();
            assertEquals(origin, remembered(db).orElseThrow().origin());
            assertNull(update.access().refreshToken());
            task = insertTask(db, id);
            queued = outbox(db);
        }

        try (var db = new DatabaseManager(file.toUri() + "?mode=rw"); var sessions = manager(db)) {
            var restored = sessions.restore();
            assertEquals(remembered(db).orElseThrow(), restored.workspace());
            assertEquals(id, restored.workspace().id());
            assertEquals(ALICE, restored.workspace().accountId());
            assertNull(restored.access());
            assertTrue(restored.canRenew());
            assertEquals(List.of(task), new SyncingTaskRepository(db, id).findAll());
            assertEquals(queued, outbox(db));
            assertEquals(0, refreshCalls.get());
        }
    }

    @Test
    void renewalReturnsTheNewAccessTokenAfterSavingTheRotatedGrant() throws Exception {
        try (var db = database(); var sessions = manager(db)) {
            var signedIn = sessions.signIn(origin, alice());
            var renewed = sessions.renew();
            assertEquals("DeviceGrant refresh-1", refreshProof.get());
            assertEquals("access-2", renewed.access().token());
            assertNull(renewed.access().refreshToken());
            assertEquals(Optional.of("refresh-2"), credentials.load(origin, ALICE));
            assertEquals(signedIn.workspace(), remembered(db).orElseThrow());
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {401, 403})
    void rejectedRenewalClearsTheSessionAndGrantButKeepsTasksAndQueue(int status) throws Exception {
        tokenStatus.set(status);
        try (var db = database(); var sessions = manager(db)) {
            long id = sessions.signIn(origin, alice()).workspace().id();
            Task task = insertTask(db, id);
            List<String> queued = outbox(db);

            var rejected = sessions.renew();
            assertNull(rejected.workspace());
            assertEquals(status == 401 ? "Your Daymark sign-in is no longer valid. Please sign in again."
                    : "This GitHub account is not allowed to sign in.", rejected.notice());
            assertTrue(credentials.load(origin, ALICE).isEmpty());
            assertTrue(remembered(db).isEmpty());
            assertEquals(List.of(task), new SyncingTaskRepository(db, id).findAll());
            assertEquals(queued, outbox(db));
        }
    }

    @Test
    void networkFailureKeepsTheWorkspaceGrantTaskAndQueue() throws Exception {
        try (var db = database(); var sessions = manager(db)) {
            var workspace = sessions.signIn(origin, alice()).workspace();
            Task task = insertTask(db, workspace.id());
            List<String> queued = outbox(db);
            server.stop(0);
            server = null;

            var offline = sessions.renew();
            assertEquals(workspace, offline.workspace());
            assertNull(offline.access());
            assertTrue(offline.canRenew());
            assertEquals(Optional.of("refresh-1"), credentials.load(origin, ALICE));
            assertEquals(workspace, remembered(db).orElseThrow());
            assertEquals(List.of(task), new SyncingTaskRepository(db, workspace.id()).findAll());
            assertEquals(queued, outbox(db));
        }
    }

    @Test
    void explicitSignOutClearsLocalStateWhenRevocationFailsAndTheNextAccountIsIsolated() throws Exception {
        signOutStatus.set(503);
        try (var db = database(); var sessions = manager(db)) {
            long aliceId = sessions.signIn(origin, alice()).workspace().id();
            Task task = insertTask(db, aliceId);
            List<String> queued = outbox(db);

            sessions.signOut(() -> {
                assertTrue(credentials.load(origin, ALICE).isEmpty());
                assertTrue(remembered(db).isEmpty());
                assertNull(signOutProof.get());
            });
            assertEquals("DeviceGrant refresh-1", signOutProof.get());
            assertTrue(credentials.load(origin, ALICE).isEmpty());
            assertTrue(remembered(db).isEmpty());
            assertNull(sessions.restore().workspace());

            var bob = sessions.signIn(origin, new Account("bob-access", expiry(), BOB, "bob", "bob-grant"));
            assertNotEquals(aliceId, bob.workspace().id());
            assertEquals(bob.workspace(), remembered(db).orElseThrow());
            assertEquals(Optional.of("bob-grant"), credentials.load(origin, BOB));
            assertTrue(new SyncingTaskRepository(db, bob.workspace().id()).findAll().isEmpty());
            assertEquals(List.of(task), new SyncingTaskRepository(db, aliceId).findAll());
            assertEquals(queued, outbox(db));
        }
    }

    @Test
    void credentialStoreUnavailableAtSignInUsesTheGrantForThisRunOnly() throws Exception {
        credentials.unavailable = true;
        try (var db = database(); var sessions = manager(db); var restarted = manager(db)) {
            var local = sessions.signIn(origin, alice());
            assertNotNull(local.workspace());
            assertTrue(local.notice().contains("will not survive a restart"));
            assertTrue(remembered(db).isEmpty());
            assertNull(restarted.restore().workspace());
            assertEquals("access-2", sessions.renew().access().token());
            sessions.signOut(() -> { });
            assertEquals("DeviceGrant refresh-2", signOutProof.get());
        }
    }

    @Test
    void aStoreFailureDuringRotationKeepsTheNewGrantForThisRunOnly() throws Exception {
        try (var db = database(); var sessions = manager(db)) {
            var workspace = sessions.signIn(origin, alice()).workspace();
            credentials.unavailable = true;
            var renewed = sessions.renew();
            assertEquals(workspace, renewed.workspace());
            assertEquals("access-2", renewed.access().token());
            assertTrue(renewed.notice().contains("will not survive a restart"));
            assertTrue(remembered(db).isEmpty());

            // Rejection still removes local access even while the credential store cannot delete.
            tokenStatus.set(401);
            assertNull(sessions.renew().workspace());
            assertEquals("DeviceGrant refresh-2", refreshProof.get());
            assertTrue(remembered(db).isEmpty());
        }
    }

    @Test
    void unavailableStoreAtStartupLeavesTheWorkspaceClosedUntilAGrantCanBeRead() throws Exception {
        try (var db = database(); var sessions = manager(db); var restarted = manager(db)) {
            var workspace = sessions.signIn(origin, alice()).workspace();
            credentials.unavailable = true;
            var unavailable = restarted.restore();
            assertNull(unavailable.workspace());
            assertTrue(unavailable.notice().contains("credential store is unavailable"));
            assertEquals(workspace, remembered(db).orElseThrow());
            credentials.unavailable = false;
            assertEquals(workspace, restarted.restore().workspace());
            assertEquals(0, refreshCalls.get());
        }
    }

    @Test
    void restartClearsAWorkspaceReferenceWithNoMatchingGrant() throws Exception {
        try (var db = database(); var sessions = manager(db); var restarted = manager(db)) {
            sessions.signIn(origin, alice());
            credentials.delete(origin, ALICE);
            credentials.save(origin, BOB, "other-account-grant");

            assertNull(restarted.restore().workspace());
            assertTrue(remembered(db).isEmpty());
            assertEquals(Optional.of("other-account-grant"), credentials.load(origin, BOB));
            assertEquals(0, refreshCalls.get());
        }
    }

    @Test
    void signedOutRestartKeepsTheAccountsTasksAndQueue() throws Exception {
        Path file = directory.resolve("session.db");
        long id;
        Task task;
        List<String> queued;
        try (var db = database(); var sessions = manager(db)) {
            id = sessions.signIn(origin, alice()).workspace().id();
            task = insertTask(db, id);
            queued = outbox(db);
            sessions.signOut(() -> { });
            assertTrue(remembered(db).isEmpty());
        }
        try (var db = new DatabaseManager(file.toUri() + "?mode=rw"); var sessions = manager(db)) {
            assertNull(sessions.restore().workspace());
            assertEquals(id, sessions.signIn(origin, alice()).workspace().id());
            assertEquals(List.of(task), new SyncingTaskRepository(db, id).findAll());
            assertEquals(queued, outbox(db));
        }
    }

    @Test
    void retryAfterHeaderIsPropagatedWithoutClearingTheSessionAndDefaultsWhenAbsent() throws Exception {
        try (var db = database(); var sessions = manager(db)) {
            var workspace = sessions.signIn(origin, alice()).workspace();

            tokenStatus.set(429);
            tokenRetryAfter.set("45");
            var rateLimited = sessions.renew();
            assertEquals(workspace, rateLimited.workspace());
            assertNull(rateLimited.access());
            assertTrue(rateLimited.canRenew());
            assertEquals(45, rateLimited.retryAfterSeconds());
            assertEquals(Optional.of("refresh-1"), credentials.load(origin, ALICE));
            assertEquals(workspace, remembered(db).orElseThrow());

            tokenStatus.set(503);
            tokenRetryAfter.set(null);
            var unavailable = sessions.renew();
            assertEquals(workspace, unavailable.workspace());
            assertNull(unavailable.access());
            assertTrue(unavailable.canRenew());
            assertEquals(DeviceAuthClient.DEFAULT_REFRESH_RETRY_SECONDS, unavailable.retryAfterSeconds());
        }
    }

    @Test
    void persistentRenewalReloadsGrantFromStoreBeforeSendingRefresh() throws Exception {
        InMemoryCredentialStore store = new InMemoryCredentialStore();
        try (var db = database();
             var sessions = new SessionManager(db, new AccountWorkspaceService(db), store, new DeviceAuthClient())) {
            sessions.signIn(origin, alice());
            store.save(origin, ALICE, "refresh-from-store");

            var renewed = sessions.renew();
            assertEquals("DeviceGrant refresh-from-store", refreshProof.get());
            assertEquals("access-2", renewed.access().token());
            assertEquals(Optional.of("refresh-2"), store.load(origin, ALICE));
        }
    }

    @Test
    void rejectedRenewalPreservesNewerGrantAndSwitchedAccountSession() throws Exception {
        InMemoryCredentialStore store = new InMemoryCredentialStore();
        try (var db = database();
             var sessions = new SessionManager(db, new AccountWorkspaceService(db), store, new DeviceAuthClient())) {
            var aliceWorkspace = sessions.signIn(origin, alice()).workspace();
            tokenStatus.set(401);

            // Case 1: another writer replaced Alice's grant in the store while refresh-1 was in flight.
            beforeTokenReply.set(() -> store.save(origin, ALICE, "refresh-newer"));
            var staleRejected = sessions.renew();
            assertNull(staleRejected.workspace());
            assertEquals("DeviceGrant refresh-1", refreshProof.get());
            assertEquals(Optional.of("refresh-newer"), store.load(origin, ALICE));
            assertEquals(aliceWorkspace, remembered(db).orElseThrow());

            // Case 2: restore Alice with the newer grant, then switch desktop_session to Bob mid-flight.
            var restoredAlice = sessions.restore();
            assertEquals(aliceWorkspace, restoredAlice.workspace());
            long bobAccountId = new AccountWorkspaceService(db).openAccount(origin, BOB, "bob");
            store.save(origin, BOB, "bob-grant");
            beforeTokenReply.set(() -> new DesktopSessionRepository(db).remember(bobAccountId));

            var switchedRejected = sessions.renew();
            assertNull(switchedRejected.workspace());
            assertEquals("DeviceGrant refresh-newer", refreshProof.get());
            assertTrue(store.load(origin, ALICE).isEmpty());
            assertEquals(Optional.of("bob-grant"), store.load(origin, BOB));
            assertEquals(BOB, remembered(db).orElseThrow().accountId());
        }
    }

    @Test
    void discardClearsLocalStateWithoutRevokingTheGrantRemotely() throws Exception {
        try (var db = database(); var sessions = manager(db)) {
            sessions.signIn(origin, alice());
            sessions.discard();
            assertTrue(credentials.load(origin, ALICE).isEmpty());
            assertTrue(remembered(db).isEmpty());
            assertNull(signOutProof.get());
        }
    }

    private DatabaseManager database() {
        return new DatabaseManager(directory.resolve("session.db").toString());
    }

    private SessionManager manager(DatabaseManager db) {
        return new SessionManager(db, new AccountWorkspaceService(db), credentials, new DeviceAuthClient());
    }

    private static Optional<DesktopSessionRepository.Workspace> remembered(DatabaseManager db) {
        return new DesktopSessionRepository(db).find();
    }

    private static Account alice() {
        return new Account("access-1", expiry(), ALICE, "alice", "refresh-1");
    }

    private static Instant expiry() {
        return Instant.now().plusSeconds(900);
    }

    private static Task insertTask(DatabaseManager db, long workspace) {
        var tasks = new SyncingTaskRepository(db, workspace);
        tasks.insert(new Task("Keep this task", null, null, Priority.MEDIUM));
        return tasks.findAll().getFirst();
    }

    private static List<String> outbox(DatabaseManager db) throws Exception {
        String sql = """
                SELECT sync_account_id, task_uuid, operation_uuid, hex(body), state
                FROM sync_outbox JOIN sync_outbox_delivery USING(sequence)
                """;
        try (var statement = db.getConnection().createStatement(); var row = statement.executeQuery(sql)) {
            assertTrue(row.next());
            var envelope = List.of(row.getString(1), row.getString(2), row.getString(3),
                    row.getString(4), row.getString(5));
            assertFalse(row.next());
            return envelope;
        }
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

    private static final class TestCredentials implements CredentialStore {
        private final InMemoryCredentialStore store = new InMemoryCredentialStore();
        private boolean unavailable;

        @Override
        public Optional<String> load(String origin, UUID accountId) {
            checkAvailable();
            return store.load(origin, accountId);
        }

        @Override
        public void save(String origin, UUID accountId, String refreshToken) {
            checkAvailable();
            store.save(origin, accountId, refreshToken);
        }

        @Override
        public void delete(String origin, UUID accountId) {
            checkAvailable();
            store.delete(origin, accountId);
        }

        @Override
        public boolean deleteIfMatches(String origin, UUID accountId, String expectedToken) {
            checkAvailable();
            return store.deleteIfMatches(origin, accountId, expectedToken);
        }

        private void checkAvailable() {
            if (unavailable) {
                throw new CredentialStoreException("Synthetic credential-store failure");
            }
        }
    }
}
