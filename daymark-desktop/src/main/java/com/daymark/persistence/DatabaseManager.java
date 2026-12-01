package com.daymark.persistence;

import org.sqlite.SQLiteConfig;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Locale;
import java.util.function.Function;
import java.util.function.Supplier;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

public class DatabaseManager implements AutoCloseable {

    static final String DATABASE_NAME = "daymark.db";

    private final Connection connection;
    private boolean writeTransactionActive;

    public DatabaseManager() {
        this(appDataDirectory(System.getProperty("os.name"),
                Path.of(System.getProperty("user.home")), System::getenv));
    }

    DatabaseManager(Path dataDirectory) {
        connection = openApplicationDatabase(dataDirectory);
    }

    // path can also be ":memory:" which is handy for tests
    public DatabaseManager(String path) {
        try {
            connection = openDatabase(path);
        } catch (SQLException e) {
            throw new IllegalStateException("Could not open the Daymark database at " + path + ". " + e.getMessage(), e);
        }
    }

    static Path appDataDirectory(String osName, Path home, Function<String, String> environment) {
        String os = osName.toLowerCase(Locale.ROOT);
        if (os.startsWith("windows")) {
            return dataRoot(environment.apply("LOCALAPPDATA"), home.resolve("AppData/Local")).resolve("Daymark");
        }
        if (os.startsWith("mac")) {
            return home.resolve("Library/Application Support/Daymark");
        }
        return dataRoot(environment.apply("XDG_DATA_HOME"), home.resolve(".local/share")).resolve("daymark");
    }

    private static Path dataRoot(String value, Path fallback) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        try {
            Path configured = Path.of(value);
            return configured.isAbsolute() ? configured : fallback;
        } catch (InvalidPathException e) {
            return fallback;
        }
    }

    private static Connection openApplicationDatabase(Path dataDirectory) {
        Path appData = dataDirectory.toAbsolutePath().normalize();
        Path destination = appData.resolve(DATABASE_NAME);
        try {
            Files.createDirectories(appData);
            String uri = destination.toUri().toString();
            if (!Files.notExists(destination, NOFOLLOW_LINKS)) {
                // Reject unsupported schemas before opening the file for writes.
                try (Connection existing = openConfiguredConnection("jdbc:sqlite:" + uri + "?mode=ro")) {
                    SQLiteSchemaMigration.checkSupported(existing);
                }
                // Fail if the checked file disappears before the writable open.
                uri += "?mode=rw";
            }
            return openDatabase(uri);
        } catch (IOException | SQLException e) {
            throw new IllegalStateException("Could not open the Daymark database at " + destination
                    + ". " + e.getMessage(), e);
        }
    }

    private static Connection openDatabase(String path) throws SQLException {
        Connection opened = openConfiguredConnection("jdbc:sqlite:" + path);
        try {
            SQLiteSchemaMigration.initialize(opened);
            return opened;
        } catch (SQLException e) {
            try {
                opened.close();
            } catch (SQLException closeFailure) {
                e.addSuppressed(closeFailure);
            }
            throw e;
        }
    }

    private static Connection openConfiguredConnection(String path) throws SQLException {
        SQLiteConfig config = new SQLiteConfig();
        config.enforceForeignKeys(true);
        config.setTransactionMode(SQLiteConfig.TransactionMode.IMMEDIATE);
        return DriverManager.getConnection(path, config.toProperties());
    }

    /**
     * Reports whether this manager is currently inside a {@link #write(Supplier)} transaction.
     */
    public synchronized boolean inWriteTransaction() {
        return writeTransactionActive;
    }

    /**
     * Runs a group of writes on the same connection. Nested calls join the outer transaction.
     */
    public synchronized <T> T write(Supplier<T> work) {
        if (writeTransactionActive) {
            return work.get();
        }
        try (Statement stmt = connection.createStatement()) {
            stmt.execute("BEGIN IMMEDIATE");
        } catch (SQLException e) {
            throw new IllegalStateException("Could not begin database transaction", e);
        }

        writeTransactionActive = true;
        try {
            T result = work.get();
            commitTransaction();
            return result;
        } catch (RuntimeException | Error failure) {
            rollback(failure);
            throw failure;
        } finally {
            writeTransactionActive = false;
        }
    }

    private void commitTransaction() {
        try (Statement stmt = connection.createStatement()) {
            stmt.execute("COMMIT");
        } catch (SQLException failure) {
            throw new IllegalStateException("Could not commit database transaction", failure);
        }
    }

    private void rollback(Throwable failure) {
        try (Statement stmt = connection.createStatement()) {
            stmt.execute("ROLLBACK");
        } catch (SQLException rollbackFailure) {
            String message = rollbackFailure.getMessage();
            if (message != null && message.toLowerCase(Locale.ROOT).contains("no transaction is active")) {
                return;
            }
            failure.addSuppressed(rollbackFailure);
            closeAfterFailure(failure);
        }
    }

    private void closeAfterFailure(Throwable failure) {
        try {
            connection.close();
        } catch (SQLException closeFailure) {
            failure.addSuppressed(closeFailure);
        }
    }

    public Connection getConnection() {
        return connection;
    }

    @Override
    public void close() {
        try {
            connection.close();
        } catch (SQLException e) {
            e.printStackTrace();
        }
    }
}
