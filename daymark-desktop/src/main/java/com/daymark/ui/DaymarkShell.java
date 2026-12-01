package com.daymark.ui;

import com.daymark.auth.DeviceAuthClient.Account;
import com.daymark.persistence.AccountWorkspaceService;
import com.daymark.persistence.DatabaseManager;
import com.daymark.persistence.SyncingTaskRepository;
import com.daymark.service.TaskService;
import javafx.scene.control.Alert;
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
        Theme.apply(this);

        accountController.setAccountCallbacks(this::onSignedIn, this::onSignedOut);
    }

    private void onSignedIn(Account account, String origin) {
        try {
            long accountId = workspace.openAccount(origin, account.id(), account.login());
            List<AccountWorkspaceService.Candidate> unowned = workspace.preview(accountId);
            if (!unowned.isEmpty()) {
                Window owner = getScene() == null ? null : getScene().getWindow();
                LegacyLinkDialog.showAndWait(owner, account.login(), origin, workspace, accountId, db);
            }
            TaskService accountService = new TaskService(new SyncingTaskRepository(db, accountId));
            setCenter(new TaskBrowser(accountService, accountController));
        } catch (IllegalStateException ex) {
            showWorkspaceError("Could not open the account workspace: " + ex.getMessage());
            onSignedOut();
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
