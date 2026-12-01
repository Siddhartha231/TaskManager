package com.daymark.ui;

import com.daymark.persistence.DatabaseManager;
import com.daymark.persistence.DesktopSessionRepository.Workspace;
import com.daymark.persistence.SyncingTaskRepository;
import com.daymark.service.TaskService;
import javafx.geometry.Insets;
import javafx.scene.control.Alert;
import javafx.scene.control.Label;
import javafx.scene.layout.BorderPane;

import java.util.function.Consumer;

/**
 * Top-level application shell that switches between the signed-out home page and
 * the signed-in account's TaskBrowser.
 */
public final class DaymarkShell extends BorderPane {
    private final AccountController accountController;
    private final HomePage homePage;
    private TaskBrowser currentBrowser;

    public DaymarkShell(DatabaseManager db, AccountController accountController) {
        this.accountController = accountController;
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
                new WorkspaceHost() {
                    @Override
                    public void openBrowser(TaskService service) {
                        currentBrowser = new TaskBrowser(service, accountController);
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

        WorkspaceCoordinator(DatabaseManager db, Consumer<String> discardWorkspace, WorkspaceHost host) {
            this.db = db;
            this.discardWorkspace = discardWorkspace;
            this.host = host;
        }

        void onSignedIn(Workspace account) {
            host.closeBrowser();
            try {
                TaskService accountService = new TaskService(new SyncingTaskRepository(db, account.id()));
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
