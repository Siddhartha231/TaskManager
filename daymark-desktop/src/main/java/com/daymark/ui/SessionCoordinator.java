package com.daymark.ui;

import com.daymark.auth.DeviceAuthClient.Account;
import com.daymark.auth.SessionManager;
import com.daymark.persistence.DesktopSessionRepository.Workspace;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;

/**
 * Coordinates workspace session lifecycle, background renewal scheduling, and immediate
 * sign-out workspace invalidation without requiring JavaFX toolkit controls.
 */
final class SessionCoordinator {
    interface Listener {
        void onWorkspaceOpened(Workspace workspace);
        default void onWorkspaceOpened(Workspace workspace, long version) { onWorkspaceOpened(workspace); }
        void onSignedOut(String notice);
        void onMenuStateChanged(String statusText, boolean signInDisabled, boolean signOutDisabled);
        void onNoticeChanged(String notice);
        void onAccessUpdated(Account access, boolean needsSignIn);
        default void onAccessUpdated(Account access, boolean needsSignIn, long version) { onAccessUpdated(access, needsSignIn); }
    }

    @FunctionalInterface
    interface TickScheduler {
        ScheduledTick schedule(Duration delay, Runnable action);
    }

    @FunctionalInterface
    interface ScheduledTick {
        void cancel();
    }

    private final SessionManager sessionManager;
    // Let queued local cleanup finish on app exit. Refresh and revocation use bounded HTTP calls.
    private final ExecutorService sessionWorker = Executors.newSingleThreadExecutor(
            runnable -> new Thread(runnable, "daymark-session"));
    private final Executor uiExecutor;
    private final TickScheduler tickScheduler;
    private final Listener listener;

    private volatile boolean closed;
    private long sessionVersion;
    private boolean openingWorkspace;
    private Workspace workspace;
    private Account account;
    private boolean needsSignIn;
    private ScheduledTick pendingTick;
    private String rejectedRenewalToken;
    private boolean renewalRequested;
    private boolean renewalInFlight;
    private boolean renewalRetryPending;

    SessionCoordinator(SessionManager sessionManager, Executor uiExecutor,
                       TickScheduler tickScheduler, Listener listener) {
        this.sessionManager = sessionManager;
        this.uiExecutor = Objects.requireNonNull(uiExecutor, "uiExecutor");
        this.tickScheduler = Objects.requireNonNull(tickScheduler, "tickScheduler");
        this.listener = Objects.requireNonNull(listener, "listener");
    }

    boolean isClosed() {
        return closed;
    }

    boolean isOpeningWorkspace() {
        return openingWorkspace;
    }

    Workspace workspace() {
        return workspace;
    }

    Account account() {
        return account;
    }

    boolean needsSignIn() {
        return needsSignIn;
    }

    void restoreSession() {
        if (!closed && sessionManager != null) {
            openWorkspace(sessionManager::restore, true);
        }
    }

    void completeSignIn(String origin, Account verified, Runnable fallbackSignedIn) {
        if (closed) {
            return;
        }
        if (sessionManager != null) {
            openWorkspace(() -> sessionManager.signIn(origin, verified), false);
            return;
        }
        account = verified;
        needsSignIn = false;
        listener.onMenuStateChanged("Signed in as " + verified.login(), true, false);
        scheduleExpiry();
        fallbackSignedIn.run();
    }

    void signOut() {
        if (closed) {
            return;
        }
        if (sessionManager == null || (workspace == null && !openingWorkspace)) {
            showSignedOut("");
            return;
        }
        // Invalidate and hide the workspace immediately on the UI thread instead of waiting
        // behind an in-flight renewal on sessionWorker.
        showSignedOut("Signing out...");
        long version = sessionVersion;
        sessionWorker.execute(() -> {
            try {
                sessionManager.signOut(() -> uiExecutor.execute(() -> {
                    if (currentSession(version)) {
                        listener.onNoticeChanged("");
                    }
                }));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (IllegalStateException ex) {
                reportCleanupError(version);
            }
        });
    }

    void discardWorkspace(String reason) {
        if (closed) {
            return;
        }
        showSignedOut(reason);
        if (sessionManager == null) {
            return;
        }
        long version = sessionVersion;
        sessionWorker.execute(() -> {
            try {
                sessionManager.discard();
            } catch (IllegalStateException ex) {
                reportCleanupError(version);
            }
        });
    }

    void closeAfterSessionWork(Runnable afterSessionWork) {
        if (closed) {
            return;
        }
        closed = true;
        cancelTick();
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
    }

    private void openWorkspace(Supplier<SessionManager.Update> open, boolean restored) {
        // Account switches go through sign-out, which invalidates the binding and renewal state.
        if (closed || workspace != null || openingWorkspace) {
            return;
        }
        openingWorkspace = true;
        long version = ++sessionVersion;
        listener.onMenuStateChanged("Not signed in", true, true);
        sessionWorker.execute(() -> {
            try {
                var update = open.get();
                uiExecutor.execute(() -> {
                    if (!currentSession(version)) {
                        return;
                    }
                    openingWorkspace = false;
                    if (update.workspace() == null) {
                        listener.onMenuStateChanged("Not signed in", false, true);
                        listener.onNoticeChanged(update.notice());
                        return;
                    }
                    workspace = update.workspace();
                    listener.onMenuStateChanged("Signed in as " + workspace.login(), true, false);
                    listener.onNoticeChanged(update.notice());
                    listener.onWorkspaceOpened(workspace, version);
                    if (currentSession(version)) {
                        applyAccess(update);
                        if (restored) {
                            renewSession();
                        }
                    }
                });
            } catch (IllegalStateException ex) {
                uiExecutor.execute(() -> {
                    if (currentSession(version)) {
                        showSignedOut("Could not open the account workspace.");
                    }
                });
            }
        });
    }

    private void applyAccess(SessionManager.Update update) {
        account = update.access();
        needsSignIn = account == null;
        listener.onNoticeChanged(update.notice());
        listener.onAccessUpdated(account, needsSignIn, sessionVersion);
        if (account != null) {
            scheduleExpiry();
        }
    }

    private void scheduleExpiry() {
        long millis = Math.max(1, Duration.between(Instant.now(), account.expiresAt()).toMillis());
        scheduleTick(Duration.ofMillis(millis));
    }

    private void scheduleTick(Duration delay) {
        cancelTick();
        pendingTick = tickScheduler.schedule(delay, this::expireSession);
    }

    private void cancelTick() {
        if (pendingTick != null) {
            pendingTick.cancel();
            pendingTick = null;
        }
    }

    private void expireSession() {
        if (closed) {
            return;
        }
        if (workspace != null) {
            renewalRetryPending = false;
            account = null;
            needsSignIn = true;
            listener.onAccessUpdated(null, true, sessionVersion);
            renewSession();
            return;
        }
        if (account == null) {
            return;
        }
        needsSignIn = true;
        account = new Account("", account.expiresAt(), account.id(), account.login());
        listener.onAccessUpdated(account, true, sessionVersion);
        listener.onMenuStateChanged("Signed in as " + account.login() + " (sign in required for sync)", false, false);
    }

    void requestTokenRenewal(long expectedVersion, String rejectedToken) {
        if (!currentSession(expectedVersion) || workspace == null) return;
        String currentToken = account == null ? null : account.token();
        if (!Objects.equals(rejectedToken, currentToken)) return;
        if (renewalRequested && Objects.equals(rejectedRenewalToken, rejectedToken)) return;
        renewalRequested = true;
        rejectedRenewalToken = rejectedToken;
        renewSession();
    }

    private void renewSession() {
        if (closed || sessionManager == null || renewalInFlight || renewalRetryPending) {
            return;
        }
        renewalInFlight = true;
        long version = sessionVersion;
        sessionWorker.execute(() -> {
            try {
                var update = sessionManager.renew();
                uiExecutor.execute(() -> {
                    if (!currentSession(version)) {
                        return;
                    }
                    renewalInFlight = false;
                    if (update.workspace() == null) {
                        showSignedOut(update.notice());
                    } else {
                        applyAccess(update);
                        if (account == null && update.canRenew()) {
                            renewalRetryPending = true;
                            scheduleTick(Duration.ofSeconds(Math.max(1, update.retryAfterSeconds())));
                        }
                    }
                });
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (IllegalStateException ex) {
                uiExecutor.execute(() -> {
                    if (currentSession(version)) {
                        discardWorkspace("Could not update the saved account session.");
                    }
                });
            }
        });
    }

    private void showSignedOut(String reason) {
        sessionVersion++;
        renewalRequested = false;
        renewalInFlight = false;
        renewalRetryPending = false;
        rejectedRenewalToken = null;
        openingWorkspace = false;
        cancelTick();
        account = null;
        workspace = null;
        needsSignIn = false;
        listener.onNoticeChanged(reason);
        listener.onMenuStateChanged("Not signed in", false, true);
        listener.onSignedOut(reason);
    }

    private void reportCleanupError(long version) {
        uiExecutor.execute(() -> {
            if (currentSession(version)) {
                listener.onNoticeChanged("Could not remove the saved account session.");
            }
        });
    }

    private boolean currentSession(long version) {
        return !closed && version == sessionVersion;
    }
}
