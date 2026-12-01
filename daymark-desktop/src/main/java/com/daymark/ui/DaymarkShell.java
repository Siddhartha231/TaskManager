package com.daymark.ui;

import com.daymark.persistence.AccountWorkspaceService;
import com.daymark.persistence.DatabaseManager;
import com.daymark.persistence.DesktopSessionRepository.Workspace;
import com.daymark.persistence.SyncingTaskRepository;
import com.daymark.service.TaskService;
import javafx.geometry.Insets;
import javafx.scene.control.Alert;
import javafx.scene.control.Label;
import javafx.scene.layout.BorderPane;
import javafx.stage.Window;

import java.util.List;

/**
 * Top-level application shell that switches between the signed-out home page and
 * the signed-in account's TaskBrowser.
 */
public final class DaymarkShell extends BorderPane {
    private final DatabaseManager db;
    private final AccountController accountController;
    private final AccountWorkspaceService workspace;
    private final HomePage homePage;

    public DaymarkShell(DatabaseManager db, AccountController accountController, AccountWorkspaceService workspace) {
        this.db = db;
        this.accountController = accountController;
        this.workspace = workspace;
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

        accountController.setWorkspaceCallbacks(this::onSignedIn, this::onSignedOut);
    }

    private void onSignedIn(Workspace account, boolean restored) {
        try {
            if (!restored) {
                List<AccountWorkspaceService.Candidate> unowned = workspace.preview(account.id());
                if (!unowned.isEmpty()) {
                    Window owner = getScene() == null ? null : getScene().getWindow();
                    LegacyLinkDialog.showAndWait(owner, account.login(), account.origin(), workspace, account.id(), db);
                }
            }
            TaskService accountService = new TaskService(new SyncingTaskRepository(db, account.id()));
            setCenter(new TaskBrowser(accountService, accountController));
        } catch (IllegalStateException ex) {
            accountController.discardWorkspace("");
            showWorkspaceError("Could not open the account workspace: " + ex.getMessage());
        }
    }

    private void onSignedOut() {
        homePage.refreshTheme();
        Theme.apply(this);
        setCenter(homePage);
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
}
