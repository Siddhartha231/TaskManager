package com.daymark.ui;

import com.daymark.auth.DeviceAuthClient;
import com.daymark.auth.DeviceAuthClient.Account;
import com.daymark.auth.DeviceAuthClient.Session;
import com.daymark.auth.SessionManager;
import com.daymark.persistence.DesktopSessionRepository.Workspace;
import com.daymark.sync.OutboundSyncEngine;
import com.daymark.sync.OutboundSyncEngine.Binding;
import javafx.animation.PauseTransition;
import javafx.application.Platform;
import javafx.beans.property.ReadOnlyStringProperty;
import javafx.beans.property.ReadOnlyStringWrapper;
import javafx.geometry.Insets;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.Menu;
import javafx.scene.control.MenuItem;
import javafx.scene.control.SeparatorMenuItem;
import javafx.scene.layout.VBox;
import javafx.stage.Modality;
import javafx.stage.Stage;
import javafx.util.Duration;

import java.time.Instant;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;

/** Owns in-memory account state and the lifetime of the sign-in dialog. */
public final class AccountController implements AutoCloseable {
    private final Consumer<String> openBrowser;
    private final Function<String, DeviceAuthClient> clientFactory;
    private final SessionCoordinator coordinator;
    private final Object attemptLock = new Object();
    private final ScheduledExecutorService workers = Executors.newScheduledThreadPool(2, runnable -> {
        Thread thread = new Thread(runnable, "daymark-device-auth");
        thread.setDaemon(true);
        return thread;
    });
    private final Menu menu = new Menu("Account");
    private final MenuItem status = new MenuItem("Not signed in");
    private final MenuItem signIn = new MenuItem("Sign in with GitHub...");
    private final MenuItem signOut = new MenuItem("Sign out");
    private final MenuItem syncNow = new MenuItem("Sync Now");
    private OutboundSyncEngine syncEngine;
    private Binding binding;
    private final PauseTransition expiry = new PauseTransition();
    private final ReadOnlyStringWrapper notice = new ReadOnlyStringWrapper("");
    private volatile long generation;
    private volatile DeviceAuthClient client;
    private String clientOrigin;
    private final java.util.List<DeviceAuthClient> retiredClients = new java.util.ArrayList<>();
    private Session session;
    private ScheduledFuture<?> pending;
    private Stage dialog;
    private Label message;
    private Button browserButton;
    private Button retryButton;
    private BiConsumer<Account, String> signedIn = (account, origin) -> { };
    private Consumer<Workspace> workspaceOpened = workspace -> { };
    private Runnable signedOut = () -> { };
    private String authenticatedOrigin;

    public AccountController(Consumer<String> openBrowser) {
        this(openBrowser, DeviceAuthClient::new);
    }

    public AccountController(Consumer<String> openBrowser, SessionManager sessionManager) {
        this(openBrowser, DeviceAuthClient::new, sessionManager);
    }

    AccountController(Consumer<String> openBrowser, Function<String, DeviceAuthClient> clientFactory) {
        this(openBrowser, clientFactory, null);
    }

    private AccountController(Consumer<String> openBrowser, Function<String, DeviceAuthClient> clientFactory,
                              SessionManager sessionManager) {
        this.openBrowser = openBrowser;
        this.clientFactory = clientFactory;
        this.coordinator = new SessionCoordinator(sessionManager, Platform::runLater,
                this::scheduleSessionTick, new SessionCoordinator.Listener() {
                    @Override
                    public void onWorkspaceOpened(Workspace opened) {
                        workspaceOpened.accept(opened);
                    }

                    @Override
                    public void onWorkspaceOpened(Workspace opened, long version) {
                        if (syncEngine != null) syncEngine.deactivate();
                        binding = new Binding(version, opened.id(), opened.origin(), opened.accountId());
                        workspaceOpened.accept(opened);
                        if (binding != null && syncEngine != null) syncEngine.activate(binding, null);
                    }

                    @Override
                    public void onSignedOut(String reason) {
                        if (syncEngine != null) syncEngine.deactivate();
                        binding = null;
                        cancelAttempt();
                        signedOut.run();
                    }

                    @Override
                    public void onMenuStateChanged(String statusText, boolean signInDisabled, boolean signOutDisabled) {
                        status.setText(statusText);
                        signIn.setDisable(signInDisabled);
                        signOut.setDisable(signOutDisabled);
                        syncNow.setDisable(signOutDisabled || coordinatorClosed());
                    }

                    @Override
                    public void onNoticeChanged(String text) {
                        notice.set(text);
                    }

                    @Override
                    public void onAccessUpdated(Account access, boolean needsSignIn) {
                        // Tracked by SessionCoordinator.
                    }

                    @Override
                    public void onAccessUpdated(Account access, boolean needsSignIn, long version) {
                        if (binding != null && binding.sessionVersion() == version && syncEngine != null) {
                            syncEngine.activate(binding, access);
                        }
                    }
                });
        status.setDisable(true);
        signOut.setDisable(true);
        syncNow.setDisable(true);
        syncNow.setOnAction(event -> { if (syncEngine != null) syncEngine.triggerManualSync(); });
        signIn.setOnAction(event -> showSignIn());
        signOut.setOnAction(event -> signOut());
        menu.getItems().addAll(status, new SeparatorMenuItem(), signIn, signOut, syncNow);
    }

    private boolean coordinatorClosed() { return coordinator != null && coordinator.isClosed(); }

    Workspace currentWorkspace() { return coordinator.workspace(); }
    void setSyncEngine(OutboundSyncEngine engine) { this.syncEngine = engine; }
    boolean isCurrentBinding(Binding candidate) { return binding != null && binding.equals(candidate) && !coordinator.isClosed(); }
    void requestTokenRenewal(Binding candidate, String token) {
        if (isCurrentBinding(candidate)) coordinator.requestTokenRenewal(candidate.sessionVersion(), token);
    }

    public Menu menu() { return menu; }

    public boolean needsSignIn() { return coordinator.needsSignIn(); }

    public ReadOnlyStringProperty noticeProperty() { return notice.getReadOnlyProperty(); }

    public void setAccountCallbacks(BiConsumer<Account, String> signedIn, Runnable signedOut) {
        this.signedIn = signedIn == null ? (account, origin) -> { } : signedIn;
        this.signedOut = signedOut == null ? () -> { } : signedOut;
    }

    void setWorkspaceCallbacks(Consumer<Workspace> workspaceOpened, Runnable signedOut) {
        this.workspaceOpened = workspaceOpened;
        this.signedOut = signedOut;
    }

    public void restoreSession() {
        coordinator.restoreSession();
    }

    public void showSignIn() {
        if (coordinator.isClosed() || coordinator.isOpeningWorkspace() || coordinator.workspace() != null) { return; }
        if (dialog != null) { dialog.toFront(); return; }
        dialog = new Stage();
        dialog.setTitle("Sign in with GitHub");
        dialog.initModality(Modality.NONE);
        message = new Label();
        message.setId("device-sign-in-message");
        message.setWrapText(true);
        browserButton = new Button("Open GitHub in browser");
        browserButton.setId("device-open-browser");
        browserButton.setDisable(true);
        browserButton.setOnAction(event -> openBrowser.accept(DeviceAuthClient.VERIFICATION_URI));
        retryButton = new Button("Try again");
        retryButton.setVisible(false);
        retryButton.managedProperty().bind(retryButton.visibleProperty());
        retryButton.setOnAction(event -> begin());
        Button cancel = new Button("Cancel");
        cancel.setOnAction(event -> dialog.close());
        VBox content = new VBox(12, message, browserButton, retryButton, cancel);
        content.setPadding(new Insets(20));
        dialog.setScene(new Scene(content, 440, 240));
        dialog.setOnHidden(event -> { dialog = null; cancelAttempt(); });
        dialog.show();
        begin();
    }

    private void begin() {
        cancelAttempt();
        final long attempt = generation;
        message.setText("Starting GitHub sign-in...");
        retryButton.setVisible(false);
        browserButton.setDisable(true);
        String origin = System.getProperty("daymark.api-origin", "http://127.0.0.1:8080");
        try {
            DeviceAuthClient.validateOrigin(origin);
        } catch (IllegalArgumentException ex) {
            fail("Invalid daymark.api-origin. Use an HTTPS origin or literal HTTP loopback origin.");
            return;
        }
        authenticatedOrigin = origin;
        // Once a start is sent, let it return the proof needed to cancel even if the dialog closes.
        workers.execute(() -> {
            if (coordinator.isClosed() || generation != attempt) return;
            try {
                DeviceAuthClient activeClient = getClient(origin);
                if (coordinator.isClosed() || generation != attempt) return;
                Session created = activeClient.start();
                boolean cancelled;
                synchronized (attemptLock) {
                    cancelled = coordinator.isClosed() || generation != attempt;
                    if (!cancelled) session = created;
                }
                if (cancelled) { cancelRemote(activeClient, created); return; }
                Platform.runLater(() -> {
                    if (!active(attempt)) return;
                    message.setText("Enter " + created.code() + " at\n" + DeviceAuthClient.VERIFICATION_URI
                            + "\n\nApprove only the code shown on the device in front of you. Waiting for authorization.");
                    browserButton.setDisable(false);
                    schedulePoll(attempt, created.pollSeconds());
                });
            } catch (Exception ex) {
                Platform.runLater(() -> { if (active(attempt)) fail("Could not start sign-in. Check the API connection and try again."); });
            }
        });
    }

    private synchronized DeviceAuthClient getClient(String origin) {
        if (client == null || !origin.equals(clientOrigin)) {
            // A queued cancel may still use the old client, so close it at shutdown instead of now.
            if (client != null) retiredClients.add(client);
            client = clientFactory.apply(origin);
            clientOrigin = origin;
        }
        return client;
    }

    private boolean active(long attempt) { return !coordinator.isClosed() && dialog != null && generation == attempt; }

    private void schedulePoll(long attempt, int seconds) {
        Session current = session;
        long remaining = java.time.Duration.between(Instant.now(), current.expiresAt()).toMillis();
        if (remaining <= 0) { failAndCancel("Sign-in expired. Please try again."); return; }
        long delay = Math.min(TimeUnit.SECONDS.toMillis(seconds), remaining);
        DeviceAuthClient activeClient = client;
        pending = workers.schedule(() -> {
            if (!current.expiresAt().isAfter(Instant.now())) {
                Platform.runLater(() -> { if (active(attempt)) failAndCancel("Sign-in expired. Please try again."); });
                return;
            }
            try {
                var result = activeClient.poll(current);
                Platform.runLater(() -> {
                    if (!active(attempt)) return;
                    if (!current.expiresAt().isAfter(Instant.now())) { failAndCancel("Sign-in expired. Please try again."); return; }
                    if (result.error() != null) { failAndCancel(result.error()); return; }
                    if (result.account() == null) { schedulePoll(attempt, result.retrySeconds()); return; }
                    completeSignIn(result.account());
                });
            } catch (Exception ex) {
                Platform.runLater(() -> { if (active(attempt)) failAndCancel("Connection interrupted. Please try again."); });
            }
        }, delay, TimeUnit.MILLISECONDS);
    }

    private void completeSignIn(Account verified) {
        session = null;
        String origin = authenticatedOrigin;
        dialog.close();
        coordinator.completeSignIn(origin, verified, () -> signedIn.accept(verified, origin));
    }

    private SessionCoordinator.ScheduledTick scheduleSessionTick(java.time.Duration delay, Runnable action) {
        expiry.stop();
        expiry.setDuration(Duration.millis(Math.max(1, delay.toMillis())));
        expiry.setOnFinished(event -> action.run());
        expiry.playFromStart();
        return expiry::stop;
    }

    private void failAndCancel(String text) { cancelAttempt(); fail(text); }
    private void fail(String text) {
        message.setText(text);
        browserButton.setDisable(true);
        retryButton.setVisible(true);
    }

    private void signOut() {
        coordinator.signOut();
    }

    void discardWorkspace(String reason) {
        coordinator.discardWorkspace(reason);
    }

    private void cancelAttempt() {
        Session previous;
        synchronized (attemptLock) {
            generation++;
            previous = session;
            session = null;
        }
        if (pending != null) pending.cancel(true);
        pending = null;
        DeviceAuthClient previousClient = client;
        if (previous != null && previousClient != null) cancelRemote(previousClient, previous);
    }
    private void cancelRemote(DeviceAuthClient activeClient, Session previous) {
        try {
            workers.execute(() -> { try { activeClient.cancel(previous); } catch (Exception ignored) { } });
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
            // A start response may arrive after shutdown, on a worker thread.
            try { activeClient.cancel(previous); } catch (Exception ignoredFailure) { }
        }
    }
    @Override public void close() {
        closeAfterSessionWork(() -> { });
    }

    public void closeAfterSessionWork(Runnable afterSessionWork) {
        if (coordinator.isClosed()) {
            return;
        }
        cancelAttempt();
        if (syncEngine != null) syncEngine.deactivate();
        binding = null;
        syncNow.setDisable(true);
        coordinator.closeAfterSessionWork(afterSessionWork);
        workers.shutdown();
        Thread cleanup = new Thread(() -> {
            try {
                while (!workers.awaitTermination(1, TimeUnit.DAYS)) { }
                synchronized (this) {
                    retiredClients.forEach(DeviceAuthClient::close);
                    retiredClients.clear();
                    if (client != null) client.close();
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }, "daymark-device-auth-cleanup");
        cleanup.setDaemon(true);
        cleanup.start();
    }
}
