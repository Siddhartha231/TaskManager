package com.daymark.app;

import com.daymark.persistence.DatabaseManager;
import com.daymark.persistence.SQLiteTaskRepository;
import com.daymark.persistence.AccountWorkspaceService;
import com.daymark.persistence.SyncingTaskRepository;
import com.daymark.service.TaskService;
import com.daymark.ui.AccountController;
import com.daymark.ui.TaskBrowser;
import javafx.application.Application;
import javafx.application.Platform;
import javafx.scene.Scene;
import javafx.scene.control.Alert;
import javafx.stage.Stage;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;

import static java.nio.file.StandardOpenOption.CREATE_NEW;

public class DaymarkApplication extends Application {

    private DatabaseManager db;
    private AccountController accountController;
    private Path startupMarker;
    private Path startupRuntimeMarker;
    private String startupDatabasePath;

    @Override
    public void start(Stage stage) throws SQLException {
        String startupCheck = getParameters().getNamed().get("startup-check");
        try {
            db = new DatabaseManager();
        } catch (IllegalStateException e) {
            if (startupCheck != null) {
                throw e;
            }
            e.printStackTrace();
            Alert error = new Alert(Alert.AlertType.ERROR);
            error.setTitle("Daymark startup error");
            error.setHeaderText("Daymark could not open your tasks");
            error.setContentText(e.getMessage());
            error.showAndWait();
            Platform.exit();
            return;
        }
        SQLiteTaskRepository repo = new SQLiteTaskRepository(db);
        accountController = new AccountController(getHostServices()::showDocument);
        AccountWorkspaceService workspace = new AccountWorkspaceService(db);
        TaskBrowser browser = new TaskBrowser(new TaskService(repo), accountController, workspace);
        accountController.setAccountCallbacks((account, origin) -> {
            try {
                long accountId = workspace.openAccount(origin, account.id(), account.login());
                browser.useAccountWorkspace(workspace, accountId, account.login() + " at " + origin,
                        new TaskService(new SyncingTaskRepository(db, accountId)));
            } catch (IllegalStateException ex) {
                showWorkspaceError("Could not open the account workspace: " + ex.getMessage());
                browser.useService(new TaskService(new SQLiteTaskRepository(db)));
            }
        }, () -> browser.useService(new TaskService(new SQLiteTaskRepository(db))));
        Scene scene = new Scene(browser, 900, 600);
        scene.getStylesheets().add(getClass().getResource("/com/daymark/ui/daymark.css").toExternalForm());

        stage.setTitle("Daymark");
        stage.setScene(scene);
        stage.show();
        if (startupCheck != null) {
            // Report the file opened by SQLite to the packaged smoke test.
            try (var statement = db.getConnection().createStatement();
                 var row = statement.executeQuery("SELECT file FROM pragma_database_list WHERE name = 'main'")) {
                if (!row.next()) {
                    throw new SQLException("Startup check could not identify the open database.");
                }
                startupDatabasePath = row.getString(1);
            }
            startupMarker = Path.of(startupCheck);
            String runtimeCheck = getParameters().getNamed().get("startup-runtime-check");
            if (runtimeCheck != null) {
                startupRuntimeMarker = Path.of(runtimeCheck);
            }
            Platform.runLater(Platform::exit);
        }
    }

    private static void showWorkspaceError(String message) {
        Alert error = new Alert(Alert.AlertType.ERROR);
        error.setTitle("Account workspace unavailable");
        error.setHeaderText("Daymark switched back to device-only tasks");
        error.setContentText(message);
        error.show();
    }

    @Override
    public void stop() throws IOException {
        if (accountController != null) {
            accountController.close();
        }
        if (db != null) {
            db.close();
        }
        if (startupMarker != null) {
            Files.writeString(startupMarker, startupDatabasePath, CREATE_NEW);
        }
        if (startupRuntimeMarker != null) {
            Path runtimeHome = Path.of(System.getProperty("java.home")).toRealPath();
            Files.writeString(startupRuntimeMarker, runtimeHome.toString(), CREATE_NEW);
        }
    }

    public static void main(String[] args) {
        launch(args);
    }
}
