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
            e.printStackTrace();
            if (startupCheck != null) {
                // Report the error to the smoke script without opening a launcher dialog.
                try {
                    Files.writeString(Path.of(startupCheck), e.getMessage(), CREATE_NEW);
                } catch (IOException markerFailure) {
                    markerFailure.printStackTrace();
                }
            } else {
                Alert error = new Alert(Alert.AlertType.ERROR);
                error.setTitle("Daymark startup error");
                error.setHeaderText("Daymark could not open your tasks");
                error.setContentText(e.getMessage());
                error.showAndWait();
            }
            Platform.exit();
            return;
        }
        AccountWorkspaceService workspace = new AccountWorkspaceService(db);
        SessionManager sessions = new SessionManager(db, workspace, new KeyringCredentialStore(), new DeviceAuthClient());
        accountController = new AccountController(getHostServices()::showDocument, sessions);
        DaymarkShell shell = new DaymarkShell(db, accountController);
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
        if (accountController != null) {
            accountController.closeAfterSessionWork(db::close);
        } else if (db != null) {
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
