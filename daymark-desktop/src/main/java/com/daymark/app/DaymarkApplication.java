package com.daymark.app;

import com.daymark.auth.DeviceAuthClient;
import com.daymark.auth.KeyringCredentialStore;
import com.daymark.auth.SessionManager;
import com.daymark.persistence.AccountWorkspaceService;
import com.daymark.persistence.DatabaseManager;
import com.daymark.ui.AccountController;
import com.daymark.ui.DaymarkShell;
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

    private SingleInstanceLock instanceLock;
    private DatabaseManager db;
    private AccountController accountController;
    private DaymarkShell shell;
    private Path startupMarker;
    private Path startupRuntimeMarker;
    private String startupDatabasePath;

    @Override
    public void start(Stage stage) throws SQLException {
        String startupCheck = getParameters().getNamed().get("startup-check");
        try {
            instanceLock = SingleInstanceLock.tryAcquire(DatabaseManager.defaultAppDataDirectory()).orElse(null);
        } catch (IOException e) {
            e.printStackTrace();
            reportStartupFailure(startupCheck, "Daymark startup error",
                    "Daymark could not open its profile lock", e.getMessage());
            Platform.exit();
            return;
        }
        if (instanceLock == null) {
            reportStartupFailure(startupCheck, "Daymark is already running",
                    "Another Daymark instance is already open",
                    "Close the existing Daymark window before opening another one.");
            Platform.exit();
            return;
        }
        try {
            db = new DatabaseManager();
        } catch (IllegalStateException e) {
            e.printStackTrace();
            reportStartupFailure(startupCheck, "Daymark startup error",
                    "Daymark could not open your tasks", e.getMessage());
            Platform.exit();
            return;
        }
        AccountWorkspaceService workspace = new AccountWorkspaceService(db);
        SessionManager sessions = new SessionManager(db, workspace, new KeyringCredentialStore(), new DeviceAuthClient());
        accountController = new AccountController(getHostServices()::showDocument, sessions);
        shell = new DaymarkShell(db, accountController);
        Scene scene = new Scene(shell, 900, 600);
        scene.getStylesheets().add(getClass().getResource("/com/daymark/ui/daymark.css").toExternalForm());

        stage.setTitle("Daymark");
        stage.setScene(scene);
        stage.show();
        if (startupCheck == null) {
            accountController.restoreSession();
        } else {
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

    @Override
    public void stop() throws IOException {
        if (shell != null) shell.closeSyncEngine();
        if (accountController != null) {
            accountController.closeAfterSessionWork(() -> {
                try {
                    db.close();
                } finally {
                    closeInstanceLock();
                }
            });
        } else {
            try {
                if (db != null) {
                    db.close();
                }
            } finally {
                closeInstanceLock();
            }
        }
        if (startupMarker != null) {
            Files.writeString(startupMarker, startupDatabasePath, CREATE_NEW);
        }
        if (startupRuntimeMarker != null) {
            Path runtimeHome = Path.of(System.getProperty("java.home")).toRealPath();
            Files.writeString(startupRuntimeMarker, runtimeHome.toString(), CREATE_NEW);
        }
    }

    private void closeInstanceLock() {
        if (instanceLock != null) {
            instanceLock.close();
            instanceLock = null;
        }
    }

    private static void reportStartupFailure(String startupCheck, String title, String header, String message) {
        if (startupCheck != null) {
            // Report the error to the smoke script without opening a launcher dialog.
            try {
                Files.writeString(Path.of(startupCheck), message, CREATE_NEW);
            } catch (IOException markerFailure) {
                markerFailure.printStackTrace();
            }
        } else {
            Alert error = new Alert(Alert.AlertType.ERROR);
            error.setTitle(title);
            error.setHeaderText(header);
            error.setContentText(message);
            error.showAndWait();
        }
    }

    public static void main(String[] args) {
        launch(args);
    }
}
