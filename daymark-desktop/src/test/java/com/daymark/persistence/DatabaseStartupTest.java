package com.daymark.persistence;

import com.daymark.domain.Priority;
import com.daymark.domain.Task;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/** Exercises the public startup path in a fresh JVM, with its own home and working directory. */
public class DatabaseStartupTest {
    private static final String CHILD_MODE = "database-startup-child";
    private static final String CRASH_CHILD_MODE = "database-startup-crash-child";
    private static final String SAVED_TASK = "Account task";

    @Test
    void createsCurrentDatabaseAndReopensItFromAnotherWorkingDirectory(@TempDir Path temp) throws Exception {
        Path home = Files.createDirectory(temp.resolve("home"));
        Path firstLaunch = Files.createDirectory(temp.resolve("first-launch"));
        Path secondLaunch = Files.createDirectory(temp.resolve("second-launch"));
        Path selectedData = Files.createDirectory(temp.resolve("selected-data"));
        Path database = dataDirectory(home, selectedData).resolve("daymark.db");
        assertFalse(Files.exists(database));

        assertSuccessfulStartup(firstLaunch, home, selectedData, "LOCALAPPDATA", "empty");

        assertTrue(Files.isRegularFile(database), "startup should create daymark.db in app data");
        assertEquals(List.of(database), databaseFiles(temp));

        try (var db = new DatabaseManager(database.toUri() + "?mode=rw")) {
            long account = new AccountWorkspaceService(db).openAccount(
                    "https://daymark.example", new UUID(0, 1), "fixture");
            new SyncingTaskRepository(db, account).insert(new Task(SAVED_TASK, null, null, Priority.MEDIUM));
        }

        // Windows launchers can use different casing for the same environment variable.
        assertSuccessfulStartup(secondLaunch, home, selectedData, "LocalAppData", SAVED_TASK);

        assertEquals(List.of(database), databaseFiles(temp), "reopening must use the same app-data file");
    }

    @Test
    void refusesOlderAppDataDatabaseAndLeavesItsBytesUnchanged(@TempDir Path temp) throws Exception {
        Path home = Files.createDirectory(temp.resolve("home"));
        Path work = Files.createDirectory(temp.resolve("work"));
        Path selectedData = Files.createDirectory(temp.resolve("selected-data"));
        Path appData = Files.createDirectories(dataDirectory(home, selectedData));
        Path database = appData.resolve("daymark.db");
        createOldDatabase(database);
        byte[] original = Files.readAllBytes(database);

        String output = runChild(work, home, selectedData, "LOCALAPPDATA", 1);

        assertTrue(output.contains("Unsupported Daymark database schema version 0."), output);
        assertArrayEquals(original, Files.readAllBytes(database));
        try (var entries = Files.list(appData)) {
            assertEquals(List.of(database), entries.toList());
        }
        assertEquals(List.of(database), databaseFiles(temp));
    }

    @Test
    void recoversHotRollbackJournalAfterMidTransactionCrash(@TempDir Path temp) throws Exception {
        Path home = Files.createDirectory(temp.resolve("home"));
        Path crashWork = Files.createDirectory(temp.resolve("crash-work"));
        Path reopenWork = Files.createDirectory(temp.resolve("reopen-work"));
        Path selectedData = Files.createDirectory(temp.resolve("selected-data"));
        Path appData = dataDirectory(home, selectedData);
        Path database = appData.resolve("daymark.db");
        Path journal = appData.resolve("daymark.db-journal");

        runChild(crashWork, home, selectedData, "LOCALAPPDATA", CRASH_CHILD_MODE, 42);
        assertTrue(Files.isRegularFile(database), "database file should exist after crash");
        assertTrue(Files.isRegularFile(journal), "hot rollback journal should remain after Runtime.halt");

        assertSuccessfulStartup(reopenWork, home, selectedData, "LOCALAPPDATA", "Committed before crash");
        assertFalse(Files.exists(journal), "reopening must recover and remove the hot rollback journal");

        try (var db = new DatabaseManager(database.toUri() + "?mode=rw");
             var stmt = db.getConnection().createStatement()) {
            long account = new AccountWorkspaceService(db).openAccount(
                    "https://daymark.example", new UUID(0, 99), "crash-user");
            List<Task> tasks = new SyncingTaskRepository(db, account).findAll();
            assertEquals(1, tasks.size());
            assertEquals("Committed before crash", tasks.getFirst().title());

            try (var outbox = stmt.executeQuery("SELECT task_uuid, method FROM sync_outbox")) {
                assertTrue(outbox.next());
                assertEquals(tasks.getFirst().syncId().toString(), outbox.getString(1));
                assertEquals("POST", outbox.getString(2));
                assertFalse(outbox.next(), "uncommitted outbox row must not survive crash");
            }
        }
    }

    /** Child entry point: this deliberately invokes the real no-argument constructor. */
    public static void main(String[] args) throws Exception {
        if (args.length != 1) {
            throw new IllegalArgumentException("Expected child mode");
        }
        if (CRASH_CHILD_MODE.equals(args[0])) {
            DatabaseManager database = new DatabaseManager();
            long account = new AccountWorkspaceService(database).openAccount(
                    "https://daymark.example", new UUID(0, 99), "crash-user");
            SyncingTaskRepository repo = new SyncingTaskRepository(database, account);
            repo.insert(new Task("Committed before crash", null, null, Priority.MEDIUM));
            try (Statement statement = database.getConnection().createStatement()) {
                statement.execute("PRAGMA cache_size = 1");
            }
            database.write(() -> {
                repo.insert(new Task("Uncommitted crash write", "x".repeat(16_000), null, Priority.HIGH));
                Runtime.getRuntime().halt(42);
                return null;
            });
            return;
        }
        if (!CHILD_MODE.equals(args[0])) {
            throw new IllegalArgumentException("Expected child mode");
        }
        try (DatabaseManager database = new DatabaseManager();
             Statement statement = database.getConnection().createStatement()) {
            try (var version = statement.executeQuery("PRAGMA user_version")) {
                if (!version.next() || version.getInt(1) != SQLiteSchemaMigration.CURRENT_VERSION) {
                    throw new IllegalStateException("Startup did not open the current schema");
                }
            }
            try (var appId = statement.executeQuery("PRAGMA application_id")) {
                if (!appId.next() || appId.getInt(1) != SQLiteSchemaMigration.APPLICATION_ID) {
                    throw new IllegalStateException("Startup did not verify the Daymark application_id");
                }
            }
            try (var rows = statement.executeQuery("SELECT title FROM task_rows")) {
                String title = rows.next() ? rows.getString(1) : "empty";
                if (rows.next()) {
                    throw new IllegalStateException("Unexpected additional task after startup");
                }
                System.out.println("startup-ok|" + title);
            }
        }
    }

    private static void assertSuccessfulStartup(Path workingDirectory, Path home, Path dataRoot,
                                                String localAppDataKey, String expectedTitle) throws Exception {
        String output = runChild(workingDirectory, home, dataRoot, localAppDataKey, 0);
        String expected = "startup-ok|" + expectedTitle;
        assertTrue(output.lines().anyMatch(expected::equals), output);
    }

    private static String runChild(Path workingDirectory, Path home, Path dataRoot, String localAppDataKey,
                                   int expectedExitCode) throws Exception {
        return runChild(workingDirectory, home, dataRoot, localAppDataKey, CHILD_MODE, expectedExitCode);
    }

    private static String runChild(Path workingDirectory, Path home, Path dataRoot, String localAppDataKey,
                                   String mode, int expectedExitCode) throws Exception {
        String java = Path.of(System.getProperty("java.home"), "bin", isWindows() ? "java.exe" : "java").toString();
        ProcessBuilder builder = new ProcessBuilder(java, "-Duser.home=" + home,
                "-cp", absoluteClassPath(), DatabaseStartupTest.class.getName(), mode);
        builder.directory(workingDirectory.toFile());
        builder.environment().remove("JAVA_TOOL_OPTIONS");
        builder.environment().remove("JDK_JAVA_OPTIONS");
        builder.environment().remove("_JAVA_OPTIONS");
        if (isWindows()) {
            builder.environment().keySet().removeIf("LOCALAPPDATA"::equalsIgnoreCase);
            builder.environment().put(localAppDataKey, dataRoot.toString());
            builder.environment().put("APPDATA", home.resolve("roaming-data").toString());
            builder.environment().put("XDG_DATA_HOME", home.resolve("xdg-data").toString());
            builder.environment().put("USERPROFILE", home.toString());
        } else {
            builder.environment().put("XDG_DATA_HOME", dataRoot.toString());
            builder.environment().remove("HOME");
        }

        Path childLog = workingDirectory.resolve("child.log");
        builder.redirectErrorStream(true);
        builder.redirectOutput(childLog.toFile());
        Process child = builder.start();
        try {
            assertTrue(child.waitFor(30, TimeUnit.SECONDS), "Database startup child exceeded 30 seconds");
            String output = Files.readString(childLog);
            assertEquals(expectedExitCode, child.exitValue(), output);
            return output;
        } finally {
            if (child.isAlive()) {
                child.destroyForcibly();
                child.waitFor(5, TimeUnit.SECONDS);
            }
        }
    }

    private static void createOldDatabase(Path path) throws Exception {
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + path);
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE tasks (id INTEGER PRIMARY KEY, title TEXT NOT NULL, description TEXT, "
                    + "due_date TEXT, priority TEXT, done INTEGER DEFAULT 0, created_at TEXT)");
            statement.execute("INSERT INTO tasks (id, title, description, due_date, priority, done, created_at) "
                    + "VALUES (1, 'old-fixture-row', 'fixture', NULL, 'MEDIUM', 0, '2026-01-01T00:00:00')");
        }
    }

    private static String absoluteClassPath() {
        String classPath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        return Arrays.stream(classPath.split(Pattern.quote(File.pathSeparator)))
                .map(entry -> Path.of(entry).toAbsolutePath().normalize().toString())
                .collect(Collectors.joining(File.pathSeparator));
    }

    private static List<Path> databaseFiles(Path root) throws IOException {
        try (var paths = Files.walk(root)) {
            return paths.filter(Files::isRegularFile).filter(path -> path.getFileName().toString().contains(".db"))
                    .toList();
        }
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows");
    }

    private static Path dataDirectory(Path home, Path dataRoot) {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (os.startsWith("windows")) return dataRoot.resolve("Daymark");
        if (os.startsWith("mac")) return home.resolve("Library/Application Support/Daymark");
        return dataRoot.resolve("daymark");
    }
}
