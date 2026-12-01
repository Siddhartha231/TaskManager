package com.daymark.ui;

import com.daymark.auth.DeviceAuthClient;
import com.daymark.auth.DeviceAuthClient.Account;
import com.daymark.auth.DeviceAuthClient.Session;
import com.daymark.auth.SessionManager;
import com.daymark.persistence.DesktopSessionRepository.Workspace;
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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/** Owns in-memory account state and the lifetime of the sign-in dialog. */
public final class AccountController implements AutoCloseable {
    private static final Duration RENEW_RETRY = Duration.seconds(30);

    private final Consumer<String> openBrowser;
    private final Function<String, DeviceAuthClient> clientFactory;
    private final SessionManager sessionManager;
    // Let queued local cleanup finish on app exit. Refresh and revocation use bounded HTTP calls.
    private final ExecutorService sessionWorker = Executors.newSingleThreadExecutor(
            runnable -> new Thread(runnable, "daymark-session"));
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
    private final PauseTransition expiry = new PauseTransition();
    private final ReadOnlyStringWrapper notice = new ReadOnlyStringWrapper("");
    private volatile long generation;
    private volatile boolean closed;
    private volatile DeviceAuthClient client;
    private String clientOrigin;
    private final java.util.List<DeviceAuthClient> retiredClients = new java.util.ArrayList<>();
    private Session session;
    private Account account;
    private Workspace workspace;
    private long sessionVersion;
    private boolean openingWorkspace;
    private boolean needsSignIn;
    private ScheduledFuture<?> pending;
    private Stage dialog;
    private Label message;
    private Button browserButton;
    private Button retryButton;
    private BiConsumer<Account, String> signedIn = (account, origin) -> { };
    private BiConsumer<Workspace, Boolean> workspaceOpened = (workspace, restored) -> { };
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
        this.sessionManager = sessionManager;
        status.setDisable(true);
        signOut.setDisable(true);
        signIn.setOnAction(event -> showSignIn());
        signOut.setOnAction(event -> signOut());
        menu.getItems().addAll(status, new SeparatorMenuItem(), signIn, signOut);
    }

    public Menu menu() { return menu; }

    public boolean needsSignIn() { return needsSignIn; }

    public ReadOnlyStringProperty noticeProperty() { return notice.getReadOnlyProperty(); }

    public void setAccountCallbacks(BiConsumer<Account, String> signedIn, Runnable signedOut) {
        this.signedIn = signedIn == null ? (account, origin) -> { } : signedIn;
        this.signedOut = signedOut == null ? () -> { } : signedOut;
    }

    void setWorkspaceCallbacks(BiConsumer<Workspace, Boolean> workspaceOpened, Runnable signedOut) {
        this.workspaceOpened = workspaceOpened;
        this.signedOut = signedOut;
    }

    public void restoreSession() {
        if (sessionManager != null) {
            openWorkspace(sessionManager::restore, true);
        }
    }

    public void showSignIn() {
        if (closed || openingWorkspace || workspace != null) { return; }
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
            if (closed || generation != attempt) return;
            try {
                DeviceAuthClient activeClient = getClient(origin);
                if (closed || generation != attempt) return;
                Session created = activeClient.start();
                boolean cancelled;
                synchronized (attemptLock) {
                    cancelled = closed || generation != attempt;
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

    private boolean active(long attempt) { return !closed && dialog != null && generation == attempt; }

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
        if (sessionManager != null) {
            openWorkspace(() -> sessionManager.signIn(origin, verified), false);
        } else {
            account = verified;
            needsSignIn = false;
            updateSignedInMenu(verified.login());
            scheduleExpiry();
            signedIn.accept(account, origin);
        }
    }

    private void openWorkspace(Supplier<SessionManager.Update> open, boolean restored) {
        openingWorkspace = true;
        long version = ++sessionVersion;
        signIn.setDisable(true);
        sessionWorker.execute(() -> {
            try {
                var update = open.get();
                Platform.runLater(() -> {
                    if (!currentSession(version)) return;
                    openingWorkspace = false;
                    if (update.workspace() == null) {
                        signIn.setDisable(false);
                        notice.set(update.notice());
                        return;
                    }
                    workspace = update.workspace();
                    updateSignedInMenu(workspace.login());
                    notice.set(update.notice());
                    workspaceOpened.accept(workspace, restored);
                    if (currentSession(version)) {
                        applyAccess(update);
                        if (restored) {
                            renewSession();
                        }
                    }
                });
            } catch (IllegalStateException ex) {
                Platform.runLater(() -> {
                    if (currentSession(version)) {
                        showSignedOut("Could not open the account workspace.");
                    }
                });
            }
        });
    }

    private void updateSignedInMenu(String login) {
        status.setText("Signed in as " + login);
        signIn.setDisable(true);
        signOut.setDisable(false);
    }

    private boolean currentSession(long version) {
        return !closed && version == sessionVersion;
    }

    private void applyAccess(SessionManager.Update update) {
        account = update.access();
        needsSignIn = account == null;
        notice.set(update.notice());
        if (account != null) {
            scheduleExpiry();
        }
    }

    private void scheduleExpiry() {
        long millis = Math.max(1, java.time.Duration.between(Instant.now(), account.expiresAt()).toMillis());
        scheduleSessionTick(Duration.millis(millis));
    }

    private void scheduleSessionTick(Duration delay) {
        expiry.setDuration(delay);
        expiry.setOnFinished(event -> expireSession());
        expiry.playFromStart();
    }

    private void expireSession() {
        if (workspace != null) {
            account = null;
            needsSignIn = true;
            renewSession();
            return;
        }
        if (account == null) {
            return;
        }
        needsSignIn = true;
        account = new Account("", account.expiresAt(), account.id(), account.login());
        status.setText("Signed in as " + account.login() + " (sign in required for sync)");
        signIn.setDisable(false);
        signOut.setDisable(false);
    }

    private void renewSession() {
        long version = sessionVersion;
        sessionWorker.execute(() -> {
            try {
                var update = sessionManager.renew();
                Platform.runLater(() -> {
                    if (!currentSession(version)) return;
                    if (update.workspace() == null) {
                        showSignedOut(update.notice());
                    } else {
                        applyAccess(update);
                        if (account == null && update.canRenew()) {
                            scheduleSessionTick(RENEW_RETRY);
                        }
                    }
                });
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (IllegalStateException ex) {
                Platform.runLater(() -> {
                    if (currentSession(version)) {
                        discardWorkspace("Could not update the saved account session.");
                    }
                });
            }
        });
    }

    private void failAndCancel(String text) { cancelAttempt(); fail(text); }
    private void fail(String text) {
        message.setText(text);
        browserButton.setDisable(true);
        retryButton.setVisible(true);
    }

    private void signOut() {
        if (workspace == null) {
            showSignedOut("");
            return;
        }
        long version = ++sessionVersion;
        expiry.stop();
        account = null;
        signOut.setDisable(true);
        notice.set("Signing out...");
        sessionWorker.execute(() -> {
            try {
                sessionManager.signOut(() -> Platform.runLater(() -> {
                    if (currentSession(version)) {
                        showSignedOut("");
                    }
                }));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (IllegalStateException ex) {
                reportCleanupError(version + 1);
            }
        });
    }

    void discardWorkspace(String reason) {
        long version = sessionVersion + 1;
        sessionWorker.execute(() -> {
            try {
                sessionManager.discard();
            } catch (IllegalStateException ex) {
                reportCleanupError(version);
            }
        });
        showSignedOut(reason);
    }

    private void reportCleanupError(long version) {
        Platform.runLater(() -> {
            if (currentSession(version)) {
                notice.set("Could not remove the saved account session.");
            }
        });
    }

    private void showSignedOut(String reason) {
        cancelAttempt();
        sessionVersion++;
        openingWorkspace = false;
        expiry.stop();
        account = null;
        workspace = null;
        needsSignIn = false;
        notice.set(reason);
        status.setText("Not signed in");
        signIn.setDisable(false);
        signOut.setDisable(true);
        signedOut.run();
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
        if (closed) {
            return;
        }
        closed = true;
        cancelAttempt();
        expiry.stop();
        account = null;
        needsSignIn = false;
        if (sessionManager != null) {
            sessionWorker.execute(() -> {
                try {
                    sessionManager.close();
                } finally {
                    afterSessionWork.run();
                }
            });
        } else {
            afterSessionWork.run();
        }
        sessionWorker.shutdown();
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
