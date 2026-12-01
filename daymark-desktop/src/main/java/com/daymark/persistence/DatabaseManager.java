package com.daymark.persistence;

import org.sqlite.SQLiteConfig;
import org.sqlite.SQLiteErrorCode;
import org.sqlite.SQLiteException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.Supplier;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

public class DatabaseManager implements AutoCloseable {

    static final String DATABASE_NAME = "daymark.db";

    private final Connection connection;
    private int transactionDepth;
    private final List<Runnable> afterCommitHooks = new ArrayList<>();

    public DatabaseManager() {
        this(defaultAppDataDirectory());
    }

    public static Path defaultAppDataDirectory() {
        return appDataDirectory(System.getProperty("os.name"),
                Path.of(System.getProperty("user.home")), System::getenv);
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
                } catch (SQLException roFailure) {
                    if (!isHotJournalFailure(roFailure)) {
                        throw roFailure;
                    }
                    // A hot rollback journal blocks mode=ro with SQLITE_READONLY_ROLLBACK.
                    // Open rw without creating and verify inside BEGIN IMMEDIATE so only journal recovery runs.
                    try (Connection recovering = openConfiguredConnection("jdbc:sqlite:" + uri + "?mode=rw")) {
                        SQLiteSchemaMigration.checkSupportedInTransaction(recovering);
                    }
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

    private static boolean isHotJournalFailure(SQLException failure) {
        return failure instanceof SQLiteException sqlite
                && sqlite.getResultCode() == SQLiteErrorCode.SQLITE_READONLY_ROLLBACK;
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
        return transactionDepth > 0;
    }

    /**
     * Registers an action to run after the outermost write transaction commits.
     * Runs immediately if no write transaction is active, and is discarded if its
     * enclosing savepoint or outermost transaction rolls back.
     */
    public synchronized void afterCommit(Runnable action) {
        Objects.requireNonNull(action, "action");
        if (transactionDepth == 0) {
            action.run();
        } else {
            afterCommitHooks.add(action);
        }
    }

    /**
     * Runs a group of writes on the same connection. Nested calls run inside a SQLite savepoint
     * so an inner failure rolls back cleanly without leaking partial writes into the outer transaction.
     */
    public synchronized <T> T write(Supplier<T> work) {
        if (transactionDepth > 0) {
            String savepoint = "sp_" + transactionDepth;
            executeStatement("SAVEPOINT " + savepoint, "Could not start database savepoint");
            int hooksBefore = afterCommitHooks.size();
            transactionDepth++;
            try {
                T result = work.get();
                executeStatement("RELEASE SAVEPOINT " + savepoint, "Could not release database savepoint");
                return result;
            } catch (RuntimeException | Error failure) {
                while (afterCommitHooks.size() > hooksBefore) {
                    afterCommitHooks.removeLast();
                }
                rollbackToSavepoint(savepoint, failure);
                throw failure;
            } finally {
                transactionDepth--;
            }
        }

        executeStatement("BEGIN IMMEDIATE", "Could not begin database transaction");
        transactionDepth = 1;
        List<Runnable> hooksToRun = List.of();
        try {
            T result = work.get();
            commitTransaction();
            hooksToRun = List.copyOf(afterCommitHooks);
            return result;
        } catch (RuntimeException | Error failure) {
            rollback(failure);
            throw failure;
        } finally {
            afterCommitHooks.clear();
            transactionDepth = 0;
            for (Runnable hook : hooksToRun) {
                hook.run();
            }
        }
    }

    private void executeStatement(String sql, String errorMessage) {
        try (Statement stmt = connection.createStatement()) {
            stmt.execute(sql);
        } catch (SQLException e) {
            throw new IllegalStateException(errorMessage, e);
        }
    }

    private void commitTransaction() {
        try (Statement stmt = connection.createStatement()) {
            stmt.execute("COMMIT");
        } catch (SQLException failure) {
            throw new IllegalStateException("Could not commit database transaction", failure);
        }
    }

    private void rollbackToSavepoint(String savepoint, Throwable failure) {
        try (Statement stmt = connection.createStatement()) {
            stmt.execute("ROLLBACK TO SAVEPOINT " + savepoint);
            stmt.execute("RELEASE SAVEPOINT " + savepoint);
        } catch (SQLException rollbackFailure) {
            String message = rollbackFailure.getMessage();
            if (message != null && (message.toLowerCase(Locale.ROOT).contains("no transaction is active")
                    || message.toLowerCase(Locale.ROOT).contains("no such savepoint"))) {
                return;
            }
            failure.addSuppressed(rollbackFailure);
            closeAfterFailure(failure);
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
