package com.daymark.persistence;

import com.daymark.domain.Priority;
import com.daymark.domain.Task;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class DatabaseManagerTest {

    @Test
    void testWindowsDataDirectory(@TempDir Path home) {
        Path localAppData = home.resolve("local-app-data");
        assertEquals(localAppData.resolve("Daymark"),
                DatabaseManager.appDataDirectory("Windows 11", home, Map.of("LOCALAPPDATA", localAppData.toString())::get));
        Path fallback = home.resolve("AppData/Local/Daymark");
        assertEquals(fallback, DatabaseManager.appDataDirectory("Windows 11", home, name -> null));
        assertEquals(fallback,
                DatabaseManager.appDataDirectory("Windows 11", home, Map.of("LOCALAPPDATA", "relative")::get));
    }

    @Test
    void testMacDataDirectory(@TempDir Path home) {
        assertEquals(home.resolve("Library/Application Support/Daymark"),
                DatabaseManager.appDataDirectory("Mac OS X", home, name -> null));
    }

    @Test
    void testLinuxDataDirectory(@TempDir Path home) {
        Path xdgDataHome = home.resolve("xdg-data");
        assertEquals(xdgDataHome.resolve("daymark"),
                DatabaseManager.appDataDirectory("Linux", home, Map.of("XDG_DATA_HOME", xdgDataHome.toString())::get));
        Path fallback = home.resolve(".local/share/daymark");
        assertEquals(fallback, DatabaseManager.appDataDirectory("Linux", home, name -> null));
        assertEquals(fallback, DatabaseManager.appDataDirectory("Linux", home, Map.of("XDG_DATA_HOME", "")::get));
        assertEquals(fallback,
                DatabaseManager.appDataDirectory("Linux", home, Map.of("XDG_DATA_HOME", "relative")::get));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void freshDatabaseCreatesAndReopensAnAccountWorkspace(boolean existingEmptyFile, @TempDir Path folder)
            throws Exception {
        Path data = folder.resolve("app data #1");
        Path file = data.resolve("daymark.db");
        if (existingEmptyFile) {
            Files.createDirectories(data);
            Files.createFile(file);
        }
        Task saved;
        try (var db = new DatabaseManager(data)) {
            var repo = repository(db);
            assertTrue(repo.findAll().isEmpty());
            saved = repo.insert(new Task("First account task", null, null, Priority.MEDIUM));
        }

        assertTrue(Files.isRegularFile(file));
        try (var db = new DatabaseManager(data)) {
            assertEquals(List.of(saved), repository(db).findAll());
        }
    }

    @Test
    void taskRowsRequireAnExistingAccount() throws SQLException {
        try (var db = new DatabaseManager(":memory:");
             var statement = db.getConnection().createStatement()) {
            String insert = """
                    INSERT INTO task_rows (title, priority, created_at, sync_id, sync_account_id)
                    VALUES ('Fixture', 'MEDIUM', '2026-01-01T00:00:00', 'fixture', %s)
                    """;
            var missing = assertThrows(SQLException.class, () -> statement.execute(insert.formatted("NULL")));
            assertTrue(missing.getMessage().contains("NOT NULL constraint failed: task_rows.sync_account_id"));
            var unknown = assertThrows(SQLException.class, () -> statement.execute(insert.formatted("999")));
            assertTrue(unknown.getMessage().contains("FOREIGN KEY constraint failed"));
            try (var rows = statement.executeQuery("SELECT COUNT(*) FROM task_rows")) {
                assertTrue(rows.next());
                assertEquals(0, rows.getInt(1));
            }
        }
    }

    @Test
    void rejectsOlderAndUnknownSchemasWithoutChangingTheFile(@TempDir Path folder) throws Exception {
        for (int version : List.of(0, 1, SQLiteSchemaMigration.CURRENT_VERSION + 1)) {
            Path data = Files.createDirectory(folder.resolve("version-" + version));
            Path file = data.resolve(DatabaseManager.DATABASE_NAME);
            try (var connection = DriverManager.getConnection("jdbc:sqlite:" + file.toUri());
                 var statement = connection.createStatement()) {
                statement.execute("CREATE TABLE tasks (title TEXT NOT NULL)");
                statement.execute("INSERT INTO tasks VALUES ('Old fixture')");
                statement.execute("PRAGMA user_version = " + version);
            }
            byte[] original = Files.readAllBytes(file);

            var error = assertThrows(IllegalStateException.class, () -> new DatabaseManager(data));
            assertTrue(error.getMessage().contains("Unsupported Daymark database schema version " + version + "."));
            assertArrayEquals(original, Files.readAllBytes(file));
        }
    }

    @Test
    void rejectsForeignSchemasMarkedVersion2WithoutChangingTheFile(@TempDir Path folder) throws Exception {
        Path foreignWithoutAppId = Files.createDirectory(folder.resolve("foreign-no-app-id"));
        Path file1 = foreignWithoutAppId.resolve(DatabaseManager.DATABASE_NAME);
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + file1.toUri());
             var statement = connection.createStatement()) {
            statement.execute("CREATE TABLE tasks (title TEXT NOT NULL)");
            statement.execute("INSERT INTO tasks VALUES ('Foreign fixture')");
            statement.execute("PRAGMA user_version = " + SQLiteSchemaMigration.CURRENT_VERSION);
        }
        byte[] original1 = Files.readAllBytes(file1);
        var error1 = assertThrows(IllegalStateException.class, () -> new DatabaseManager(foreignWithoutAppId));
        assertTrue(error1.getMessage().contains("application_id"), error1.getMessage());
        assertArrayEquals(original1, Files.readAllBytes(file1));

        Path foreignWithAppId = Files.createDirectory(folder.resolve("foreign-with-app-id"));
        Path file2 = foreignWithAppId.resolve(DatabaseManager.DATABASE_NAME);
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + file2.toUri());
             var statement = connection.createStatement()) {
            statement.execute("CREATE TABLE tasks (title TEXT NOT NULL)");
            statement.execute("PRAGMA application_id = " + SQLiteSchemaMigration.APPLICATION_ID);
            statement.execute("PRAGMA user_version = " + SQLiteSchemaMigration.CURRENT_VERSION);
        }
        byte[] original2 = Files.readAllBytes(file2);
        var error2 = assertThrows(IllegalStateException.class, () -> new DatabaseManager(foreignWithAppId));
        assertTrue(error2.getMessage().contains("missing table"), error2.getMessage());
        assertArrayEquals(original2, Files.readAllBytes(file2));

        Path missingColumn = Files.createDirectory(folder.resolve("missing-column"));
        Path file3 = missingColumn.resolve(DatabaseManager.DATABASE_NAME);
        try (var db = new DatabaseManager(missingColumn)) {
            assertEquals(SQLiteSchemaMigration.APPLICATION_ID,
                    readPragmaInt(db.getConnection(), "PRAGMA application_id"));
        }
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + file3.toUri());
             var statement = connection.createStatement()) {
            statement.execute("ALTER TABLE task_rows DROP COLUMN provisional_of");
        }
        byte[] original3 = Files.readAllBytes(file3);
        var error3 = assertThrows(IllegalStateException.class, () -> new DatabaseManager(missingColumn));
        assertTrue(error3.getMessage().contains("missing expected columns"), error3.getMessage());
        assertArrayEquals(original3, Files.readAllBytes(file3));
    }

    @Test
    void nestedWriteSavepointRollsBackInnerFailureAndDefersAfterCommitUntilOutermostCommit() {
        try (DatabaseManager db = new DatabaseManager(":memory:")) {
            var repo = repository(db);
            List<String> events = new ArrayList<>();

            db.write(() -> {
                Task outer = repo.insert(new Task("Outer task", null, null, Priority.MEDIUM));
                db.afterCommit(() -> events.add("outer:" + outer.title()));

                assertThrows(IllegalStateException.class, () -> db.write(() -> {
                    repo.insert(new Task("Inner failed", null, null, Priority.HIGH));
                    db.afterCommit(() -> events.add("inner-failed"));
                    throw new IllegalStateException("inner boom");
                }));

                // Inner failure rolled back its task and discarded its hook without affecting outer state.
                assertEquals(List.of("Outer task"), repo.findAll().stream().map(Task::title).toList());
                assertTrue(events.isEmpty(), "after-commit hooks must wait for outermost commit");
                return null;
            });

            assertEquals(List.of("outer:Outer task"), events);
            assertEquals(List.of("Outer task"), repo.findAll().stream().map(Task::title).toList());
        }
    }

    private static int readPragmaInt(Connection connection, String pragma) throws SQLException {
        try (var statement = connection.createStatement();
             var rs = statement.executeQuery(pragma)) {
            assertTrue(rs.next());
            return rs.getInt(1);
        }
    }

    @Test
    void failedTransactionBeginLeavesDatabaseManagerUsableForLaterWrites(@TempDir Path folder) throws Exception {
        Path file = folder.resolve("busy-lock.db");
        try (DatabaseManager db = new DatabaseManager(file.toString())) {
            try (Statement pragma = db.getConnection().createStatement()) {
                pragma.execute("PRAGMA busy_timeout = 50");
            }
            var repo = repository(db);
            try (Connection holder = DriverManager.getConnection("jdbc:sqlite:" + file);
                 Statement holderStmt = holder.createStatement()) {
                holderStmt.execute("BEGIN IMMEDIATE");
                try {
                    IllegalStateException failure = assertThrows(IllegalStateException.class,
                            () -> repo.insert(new Task("Blocked write", null, null, Priority.MEDIUM)));
                    assertEquals("Could not begin database transaction", failure.getMessage());
                    assertTrue(db.getConnection().getAutoCommit());
                    assertFalse(db.inWriteTransaction());
                } finally {
                    holderStmt.execute("ROLLBACK");
                }
            }

            Task saved = repo.insert(new Task("Saved after lock release", null, null, Priority.HIGH));
            assertTrue(saved.id() > 0);
            assertTrue(db.getConnection().getAutoCommit());
            try (Connection observer = DriverManager.getConnection("jdbc:sqlite:" + file);
                 Statement observerStmt = observer.createStatement();
                 var rows = observerStmt.executeQuery("SELECT title FROM task_rows WHERE id = " + saved.id())) {
                assertTrue(rows.next());
                assertEquals("Saved after lock release", rows.getString(1));
                assertFalse(rows.next());
            }
        }
    }

    private static SyncingTaskRepository repository(DatabaseManager db) {
        long accountId = new AccountWorkspaceService(db).openAccount(
                "https://daymark.example", new UUID(0, 1), "fixture");
        return new SyncingTaskRepository(db, accountId);
    }
}
