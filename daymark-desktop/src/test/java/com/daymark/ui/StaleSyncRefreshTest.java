package com.daymark.ui;

import com.daymark.auth.DeviceAuthClient;
import com.daymark.auth.InMemoryCredentialStore;
import com.daymark.auth.SessionManager;
import com.daymark.domain.Priority;
import com.daymark.domain.Recurrence;
import com.daymark.domain.Task;
import com.daymark.persistence.AccountWorkspaceService;
import com.daymark.persistence.DatabaseManager;
import com.daymark.persistence.RemoteChangeApplier;
import com.daymark.persistence.SQLiteChangePageStore;
import com.daymark.sync.ChangeFeedClient;
import com.daymark.sync.OutboundSyncEngine;
import com.daymark.sync.OutboundSyncEngine.Binding;
import com.daymark.sync.OutboxDeliveryClient;
import com.daymark.sync.SyncStatus;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import javafx.scene.Scene;
import javafx.scene.control.Label;
import javafx.scene.control.MenuItem;
import javafx.scene.control.TableView;
import javafx.stage.Stage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.testfx.api.FxRobot;
import org.testfx.framework.junit5.ApplicationExtension;
import org.testfx.framework.junit5.Start;
import org.testfx.util.WaitForAsyncUtils;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static com.daymark.sync.SyncStatus.State.ATTENTION_NEEDED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * Drives the real shell through two GitHub device sign-ins against a fake API and checks that sync callbacks for the
 * previous session never reach the newly signed-in workspace. The shell's own sync worker runs throughout; the test
 * only delivers the previous session's callbacks late, as a worker that raced sign-out would.
 */
@ExtendWith(ApplicationExtension.class)
class StaleSyncRefreshTest {
    private static final String ORIGIN_PROPERTY = "daymark.api-origin";
    private static final UUID ALICE = UUID.fromString("123e4567-e89b-12d3-a456-426614174001");
    private static final UUID BOB = UUID.fromString("123e4567-e89b-12d3-a456-426614174002");
    private static final SyncStatus STALE_STATUS = new SyncStatus(ATTENTION_NEEDED, 0, 7, 0);

    @TempDir Path temp;

    private final Queue<UUID> approvedAccounts = new ConcurrentLinkedQueue<>();
    private final Map<UUID, List<Binding>> bindings = new ConcurrentHashMap<>();
    private volatile OutboundSyncEngine.Listener shellListener;
    private String previousOrigin;
    private HttpServer server;
    private String origin;
    private DatabaseManager db;
    private AccountController accountController;
    private DaymarkShell shell;
    private Stage stage;

    @Start
    private void start(Stage stage) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        origin = "http://127.0.0.1:" + server.getAddress().getPort();
        server.createContext("/api/v1/auth/github/device/sessions", this::deviceSignIn);
        server.createContext("/api/v1/auth/token", exchange -> reply(exchange, 503, "{\"code\":\"storage_unavailable\"}"));
        server.createContext("/api/v1/auth/sign-out", exchange -> reply(exchange, 204, ""));
        // Keep every workspace offline so the shell's own worker never pulls or acknowledges anything.
        server.createContext("/api/v1/", exchange -> {
            exchange.getResponseHeaders().set("Retry-After", "3600");
            reply(exchange, 503, "{\"code\":\"storage_unavailable\"}");
        });
        server.start();
        previousOrigin = System.setProperty(ORIGIN_PROPERTY, origin);

        db = new DatabaseManager(temp.resolve("daymark.db").toString());
        var sessions = new SessionManager(db, new AccountWorkspaceService(db), new InMemoryCredentialStore(),
                new DeviceAuthClient());
        accountController = new AccountController(url -> { }, sessions);
        shell = new DaymarkShell(db, accountController, (outbox, listener) -> {
            shellListener = listener;
            return new OutboundSyncEngine(outbox, new SQLiteChangePageStore(db), new OutboxDeliveryClient(),
                    new ChangeFeedClient(), new RecordingListener(listener));
        });
        Scene scene = new Scene(shell, 900, 600);
        scene.getStylesheets().add(getClass().getResource("/com/daymark/ui/daymark.css").toExternalForm());
        stage.setScene(scene);
        stage.show();
        stage.toFront();
        this.stage = stage;
    }

    @AfterEach
    void tearDown() throws Exception {
        WaitForAsyncUtils.asyncFx(() -> {
            shell.closeSyncEngine();
            accountController.close();
            stage.close();
        }).get(10, TimeUnit.SECONDS);
        if (previousOrigin == null) System.clearProperty(ORIGIN_PROPERTY);
        else System.setProperty(ORIGIN_PROPERTY, previousOrigin);
        server.stop(0);
        db.close();
    }

    @ParameterizedTest(name = "Next account is the same account: {0}")
    @ValueSource(booleans = {false, true})
    void previousSessionRefreshAndStatusNeverReachTheNewlySignedInWorkspace(boolean sameAccount, FxRobot robot)
            throws Exception {
        UUID next = sameAccount ? ALICE : BOB;
        signIn(robot, ALICE);
        Binding previous = awaitBinding(ALICE, 1);
        Label firstLabel = robot.lookup("#syncStatusLabel").queryAs(Label.class);

        WaitForAsyncUtils.asyncFx(() -> menuItem("Sign out").fire()).get(10, TimeUnit.SECONDS);
        WaitForAsyncUtils.waitFor(10, TimeUnit.SECONDS, () -> robot.lookup("#signInButton").tryQuery().isPresent());
        signIn(robot, next);
        Binding current = awaitBinding(next, sameAccount ? 2 : 1);
        assertNotEquals(previous, current);

        Label label = robot.lookup("#syncStatusLabel").queryAs(Label.class);
        TableView<?> table = robot.lookup("#taskTable").queryAs(TableView.class);
        assertNotEquals(firstLabel, label, "the new sign-in opens a new task browser");
        WaitForAsyncUtils.waitFor(10, TimeUnit.SECONDS, () -> !label.getText().isEmpty());
        String currentStatus = label.getText();
        assertEquals(0, table.getItems().size());

        // A pull commits a task to the new workspace in storage without notifying the window.
        new RemoteChangeApplier(db, current.syncAccountId()).applyConfirmedTask(
                new Task(0, "Pulled for the new session", null, null, Priority.MEDIUM, false,
                        LocalDateTime.of(2026, 12, 1, 9, 0), Recurrence.NONE,
                        UUID.randomUUID()));

        // The previous session's worker delivers its callbacks after the new workspace is showing.
        Thread late = new Thread(() -> {
            shellListener.status(previous, STALE_STATUS);
            shellListener.reload(previous);
        });
        late.start();
        late.join(10_000);
        WaitForAsyncUtils.waitForFxEvents();

        assertEquals(currentStatus, label.getText(), "a stale status must not replace the new session's status");
        assertEquals(0, table.getItems().size(), "a stale refresh must not reload the new workspace");

        // The same callbacks for the current session do reach the window.
        Thread fresh = new Thread(() -> {
            shellListener.status(current, STALE_STATUS);
            shellListener.reload(current);
        });
        fresh.start();
        fresh.join(10_000);
        WaitForAsyncUtils.waitForFxEvents();
        assertEquals(STALE_STATUS.label(), label.getText());
        assertEquals(1, table.getItems().size());
    }

    private void signIn(FxRobot robot, UUID account) throws Exception {
        approvedAccounts.add(account);
        robot.clickOn("#signInButton");
        // The fake API approves the device code on the first poll, one second after the dialog opens.
        WaitForAsyncUtils.waitFor(15, TimeUnit.SECONDS, () -> robot.lookup("#taskTable").tryQuery().isPresent()
                && accountController.currentWorkspace() != null
                && accountController.currentWorkspace().accountId().equals(account));
        WaitForAsyncUtils.waitForFxEvents();
    }

    private Binding awaitBinding(UUID account, int count) throws Exception {
        WaitForAsyncUtils.waitFor(10, TimeUnit.SECONDS,
                () -> bindings.getOrDefault(account, List.of()).size() >= count);
        Binding binding = bindings.get(account).get(count - 1);
        assertNotNull(binding);
        return binding;
    }

    private MenuItem menuItem(String text) {
        return accountController.menu().getItems().stream().filter(item -> text.equals(item.getText()))
                .findFirst().orElseThrow();
    }

    private void deviceSignIn(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        if (path.endsWith("/poll")) {
            UUID account = approvedAccounts.remove();
            String login = account.equals(ALICE) ? "alice" : "bob";
            reply(exchange, 200, """
                    {"access_token":"access-%s","token_type":"Bearer","expires_in":900,
                     "refresh_token":"refresh-%s","account":{"id":"%s","github_login":"%s"}}
                    """.formatted(UUID.randomUUID(), UUID.randomUUID(), account, login));
        } else if ("DELETE".equals(exchange.getRequestMethod())) {
            reply(exchange, 204, "");
        } else {
            reply(exchange, 201, """
                    {"session_id":"%s","session_secret":"secret","user_code":"ABCD-EFGH",
                     "verification_uri":"%s","expires_at":"%s","poll_after_seconds":1}
                    """.formatted(UUID.randomUUID(), DeviceAuthClient.VERIFICATION_URI,
                    Instant.now().plusSeconds(600)));
        }
    }

    private static void reply(HttpExchange exchange, int status, String body) throws IOException {
        try (exchange) {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
            if (bytes.length > 0) exchange.getResponseBody().write(bytes);
        }
    }

    /** Records each session's binding as the worker reports it, then forwards to the shell. */
    private final class RecordingListener implements OutboundSyncEngine.Listener {
        private final OutboundSyncEngine.Listener shell;

        RecordingListener(OutboundSyncEngine.Listener shell) { this.shell = shell; }

        private void record(Binding binding) {
            List<Binding> seen = bindings.computeIfAbsent(binding.accountUuid(), id -> new CopyOnWriteArrayList<>());
            if (!seen.contains(binding)) seen.add(binding);
        }

        @Override public void status(Binding binding, SyncStatus status) { record(binding); shell.status(binding, status); }
        @Override public void reload(Binding binding) { record(binding); shell.reload(binding); }
        @Override public void renew(Binding binding, String rejectedToken) { record(binding); shell.renew(binding, rejectedToken); }
    }
}
