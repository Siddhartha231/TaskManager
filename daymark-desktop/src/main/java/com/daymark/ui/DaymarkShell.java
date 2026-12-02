package com.daymark.ui;

import com.daymark.persistence.DatabaseManager;
import com.daymark.persistence.DesktopSessionRepository.Workspace;
import com.daymark.persistence.SQLiteChangePageStore;
import com.daymark.persistence.SyncingTaskRepository;
import com.daymark.persistence.SQLiteOutboxStore;
import com.daymark.sync.ChangeFeedClient;
import com.daymark.sync.OutboundSyncEngine;
import com.daymark.sync.OutboxDeliveryClient;
import com.daymark.sync.SyncStatus;
import javafx.application.Platform;
import com.daymark.service.TaskService;
import javafx.geometry.Insets;
import javafx.scene.control.Alert;
import javafx.scene.control.Label;
import javafx.scene.layout.BorderPane;

import java.util.function.BiFunction;
import java.util.function.Consumer;

/**
 * Top-level application shell that switches between the signed-out home page and
 * the signed-in account's TaskBrowser.
 */
public final class DaymarkShell extends BorderPane {
    private final AccountController accountController;
    private final HomePage homePage;
    private TaskBrowser currentBrowser;
    private final OutboundSyncEngine syncEngine;
    private final SQLiteOutboxStore outboxStore;

    public DaymarkShell(DatabaseManager db, AccountController accountController) {
        this(db, accountController, (outbox, listener) -> new OutboundSyncEngine(outbox, new SQLiteChangePageStore(db),
                new OutboxDeliveryClient(), new ChangeFeedClient(), listener));
    }

    /** Lets UI tests observe the shell's sync listener. The listener's guards are the behavior under test. */
    DaymarkShell(DatabaseManager db, AccountController accountController,
                 BiFunction<SQLiteOutboxStore, OutboundSyncEngine.Listener, OutboundSyncEngine> syncEngines) {
        this.accountController = accountController;
        this.outboxStore = new SQLiteOutboxStore(db);
        this.syncEngine = syncEngines.apply(outboxStore, new OutboundSyncEngine.Listener() {
            @Override public void status(OutboundSyncEngine.Binding binding, SyncStatus status) {
                Platform.runLater(() -> {
                    if (isCurrentWorkspace(binding)) currentBrowser.updateSyncStatus(status);
                });
            }
            @Override public void reload(OutboundSyncEngine.Binding binding) {
                Platform.runLater(() -> {
                    if (isCurrentWorkspace(binding)) currentBrowser.reloadFromStorage();
                });
            }
            @Override public void renew(OutboundSyncEngine.Binding binding, String rejectedToken) {
                Platform.runLater(() -> accountController.requestTokenRenewal(binding, rejectedToken));
            }
        });
        accountController.setSyncEngine(syncEngine);
        this.homePage = new HomePage(accountController);

        setCenter(homePage);
        Label notice = new Label();
        notice.getStyleClass().add("status-label");
        notice.setWrapText(true);
        notice.textProperty().bind(accountController.noticeProperty());
        notice.visibleProperty().bind(notice.textProperty().isNotEmpty());
        notice.managedProperty().bind(notice.visibleProperty());
        BorderPane.setMargin(notice, new Insets(4, 12, 8, 12));
        setBottom(notice);
        Theme.apply(this);

        WorkspaceCoordinator coordinator = new WorkspaceCoordinator(db, accountController::discardWorkspace,
                syncEngine::trigger, new WorkspaceHost() {
                    @Override
                    public void openBrowser(TaskService service) {
                        currentBrowser = new TaskBrowser(service, accountController, () -> {
                            Workspace workspace = accountController.currentWorkspace();
                            return workspace == null ? java.util.List.of() : outboxStore.issues(workspace.id());
                        });
                        setCenter(currentBrowser);
                    }

                    @Override
                    public void closeBrowser() {
                        if (currentBrowser != null) {
                            currentBrowser.close();
                            currentBrowser = null;
                        }
                    }

                    @Override
                    public void showHome() {
                        homePage.refreshTheme();
                        Theme.apply(DaymarkShell.this);
                        setCenter(homePage);
                    }

                    @Override
                    public void showWorkspaceError(String message) {
                        DaymarkShell.this.showWorkspaceError(message);
                    }
                });
        accountController.setWorkspaceCallbacks(coordinator::onSignedIn, coordinator::onSignedOut);
    }

    public void closeSyncEngine() { syncEngine.close(); }

    private boolean isCurrentWorkspace(OutboundSyncEngine.Binding binding) {
        return currentBrowser != null && accountController.isCurrentBinding(binding) && syncEngine.isCurrent(binding);
    }

    private void showWorkspaceError(String message) {
        Alert error = new Alert(Alert.AlertType.ERROR);
        if (getScene() != null && getScene().getWindow() != null) {
            error.initOwner(getScene().getWindow());
        }
        error.setTitle("Account workspace unavailable");
        error.setHeaderText("Daymark could not open your account workspace");
        error.setContentText(message);
        Theme.apply(error);
        error.show();
    }

    interface WorkspaceHost {
        void openBrowser(TaskService service);
        void closeBrowser();
        void showHome();
        void showWorkspaceError(String message);
    }

    static final class WorkspaceCoordinator {
        private final DatabaseManager db;
        private final Consumer<String> discardWorkspace;
        private final WorkspaceHost host;
        private final Runnable afterCommit;

        WorkspaceCoordinator(DatabaseManager db, Consumer<String> discardWorkspace, WorkspaceHost host) {
            this(db, discardWorkspace, () -> { }, host);
        }

        WorkspaceCoordinator(DatabaseManager db, Consumer<String> discardWorkspace, Runnable afterCommit, WorkspaceHost host) {
            this.db = db;
            this.discardWorkspace = discardWorkspace;
            this.afterCommit = afterCommit;
            this.host = host;
        }

        void onSignedIn(Workspace account) {
            host.closeBrowser();
            try {
                TaskService accountService = new TaskService(new SyncingTaskRepository(db, account.id(), afterCommit),
                        java.time.Clock.system(TimeZonePreference.zone()));
                host.openBrowser(accountService);
            } catch (IllegalStateException ex) {
                discardWorkspace.accept("");
                host.showWorkspaceError("Could not open the account workspace: " + ex.getMessage());
            }
        }

        void onSignedOut() {
            host.closeBrowser();
            host.showHome();
        }
    }
}
