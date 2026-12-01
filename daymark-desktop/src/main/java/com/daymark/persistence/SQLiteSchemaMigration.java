package com.daymark.persistence;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Locale;

/** Creates the account database schema and checks its version on subsequent opens. */
final class SQLiteSchemaMigration {
    static final int CURRENT_VERSION = 2;

    private SQLiteSchemaMigration() {}

    static void checkSupported(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            checkedVersion(statement);
        }
    }

    static void initialize(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("BEGIN IMMEDIATE");
            try {
                if (checkedVersion(statement) == CURRENT_VERSION) {
                    statement.execute("COMMIT");
                    return;
                }
                statement.execute("""
                        CREATE TABLE sync_accounts (
                            id INTEGER PRIMARY KEY AUTOINCREMENT,
                            api_origin TEXT NOT NULL,
                            account_uuid TEXT NOT NULL,
                            github_login TEXT,
                            pull_cursor TEXT,
                            UNIQUE(api_origin, account_uuid)
                        )
                        """);
                createTasks(statement);
                createSyncTables(statement);
                createDesktopSession(statement);
                statement.execute("PRAGMA user_version = " + CURRENT_VERSION);
                statement.execute("COMMIT");
            } catch (SQLException | RuntimeException failure) {
                try {
                    statement.execute("ROLLBACK");
                } catch (SQLException rollbackFailure) {
                    String message = rollbackFailure.getMessage();
                    if (message == null || !message.toLowerCase(Locale.ROOT).contains("no transaction is active")) {
                        failure.addSuppressed(rollbackFailure);
                    }
                }
                throw failure;
            }
        }
    }

    private static int checkedVersion(Statement statement) throws SQLException {
        int version;
        try (ResultSet result = statement.executeQuery("PRAGMA user_version")) {
            version = result.next() ? result.getInt(1) : 0;
        }
        if (version != CURRENT_VERSION && (version != 0 || hasSchema(statement))) {
            throw new SQLException("Unsupported Daymark database schema version " + version
                    + ". This application requires schema version " + CURRENT_VERSION + ".");
        }
        return version;
    }

    private static boolean hasSchema(Statement statement) throws SQLException {
        try (ResultSet result = statement.executeQuery("SELECT 1 FROM sqlite_schema LIMIT 1")) {
            return result.next();
        }
    }

    private static void createDesktopSession(Statement statement) throws SQLException {
        statement.execute("""
                CREATE TABLE desktop_session (
                    id INTEGER PRIMARY KEY CHECK(id = 1),
                    sync_account_id INTEGER NOT NULL REFERENCES sync_accounts(id)
                )
                """);
    }

    private static void createTasks(Statement statement) throws SQLException {
        statement.execute("""
                CREATE TABLE task_rows (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    title TEXT NOT NULL,
                    description TEXT,
                    due_date TEXT,
                    priority TEXT NOT NULL,
                    done INTEGER NOT NULL DEFAULT 0,
                    created_at TEXT NOT NULL,
                    recurrence TEXT NOT NULL DEFAULT 'NONE',
                    sync_id TEXT NOT NULL UNIQUE,
                    sync_account_id INTEGER NOT NULL REFERENCES sync_accounts(id),
                    hidden INTEGER NOT NULL DEFAULT 0,
                    provisional_of TEXT,
                    UNIQUE(sync_account_id, sync_id)
                )
                """);
    }

    private static void createSyncTables(Statement statement) throws SQLException {
        statement.execute("CREATE TABLE sync_confirmed_tasks (" +
                "sync_account_id INTEGER NOT NULL REFERENCES sync_accounts(id) ON DELETE CASCADE, " +
                "task_uuid TEXT NOT NULL, version INTEGER NOT NULL, updated_at TEXT NOT NULL, deleted_at TEXT, " +
                "task_json TEXT NOT NULL, PRIMARY KEY(sync_account_id,task_uuid))");
        statement.execute("CREATE TABLE sync_outbox (" +
                "sequence INTEGER PRIMARY KEY AUTOINCREMENT, " +
                "sync_account_id INTEGER NOT NULL REFERENCES sync_accounts(id), " +
                "operation_uuid TEXT NOT NULL UNIQUE, task_uuid TEXT NOT NULL, " +
                "method TEXT NOT NULL CHECK(method IN ('POST','PUT','DELETE')), " +
                "request_path TEXT NOT NULL, body BLOB, format_version INTEGER NOT NULL, " +
                "CHECK((method = 'DELETE' AND body IS NULL) OR " +
                "(method <> 'DELETE' AND typeof(body) = 'blob')))");
        statement.execute("CREATE TABLE sync_outbox_delivery (" +
                "sequence INTEGER PRIMARY KEY REFERENCES sync_outbox(sequence) ON DELETE CASCADE, " +
                "state TEXT NOT NULL, error_code TEXT)");
        statement.execute("CREATE INDEX task_rows_scope_visibility_order " +
                "ON task_rows(sync_account_id, hidden, id)");
        statement.execute("CREATE INDEX sync_confirmed_updated " +
                "ON sync_confirmed_tasks(sync_account_id, updated_at)");
        statement.execute("CREATE INDEX sync_outbox_account_order " +
                "ON sync_outbox(sync_account_id, sequence)");
        statement.execute("CREATE INDEX sync_outbox_delivery_state " +
                "ON sync_outbox_delivery(state, sequence)");
        statement.execute("CREATE TRIGGER sync_outbox_create_delivery " +
                "AFTER INSERT ON sync_outbox BEGIN " +
                "INSERT INTO sync_outbox_delivery(sequence, state, error_code) VALUES (NEW.sequence, 'pending', NULL); " +
                "END");
        statement.execute("CREATE TRIGGER sync_outbox_immutable_update " +
                "BEFORE UPDATE ON sync_outbox BEGIN SELECT RAISE(ABORT,'sync_outbox rows are immutable'); END");
    }
}
