package com.daymark.persistence;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/** Versioned, transactional SQLite schema upgrades for Daymark. */
final class SQLiteSchemaMigration {
    static final int CURRENT_VERSION = 1;

    private SQLiteSchemaMigration() {}

    static void migrate(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("BEGIN IMMEDIATE");
            try {
                int version;
                try (ResultSet result = statement.executeQuery("PRAGMA user_version")) {
                    version = result.next() ? result.getInt(1) : 0;
                }
                if (version > CURRENT_VERSION) {
                    throw new SQLException("Database schema version " + version + " is newer than this application supports.");
                }
                if (version == CURRENT_VERSION) {
                    createDesktopSession(statement);
                    statement.execute("COMMIT");
                    return;
                }
                statement.execute("CREATE TABLE IF NOT EXISTS sync_accounts (" +
                        "id INTEGER PRIMARY KEY AUTOINCREMENT, api_origin TEXT NOT NULL, account_uuid TEXT NOT NULL, " +
                        "github_login TEXT, pull_cursor TEXT, UNIQUE(api_origin, account_uuid))");
                migrateTasks(connection, statement);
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

    private static void createDesktopSession(Statement statement) throws SQLException {
        statement.execute("""
                CREATE TABLE IF NOT EXISTS desktop_session (
                    id INTEGER PRIMARY KEY CHECK(id = 1),
                    sync_account_id INTEGER NOT NULL REFERENCES sync_accounts(id)
                )
                """);
    }

    private static void migrateTasks(Connection connection, Statement statement) throws SQLException {
        boolean hasLegacyTasksTable = false;
        try (ResultSet result = statement.executeQuery(
                "SELECT 1 FROM sqlite_schema WHERE type = 'table' AND name = 'tasks' COLLATE NOCASE")) {
            hasLegacyTasksTable = result.next();
        }
        Set<String> columns = new HashSet<>();
        if (hasLegacyTasksTable) {
            try (ResultSet result = statement.executeQuery("PRAGMA table_info(tasks)")) {
                while (result.next()) columns.add(result.getString("name").toLowerCase(Locale.ROOT));
            }
        }
        long priorSequence = 0;
        if (hasLegacyTasksTable) {
            try (ResultSet result = statement.executeQuery("SELECT seq FROM sqlite_sequence WHERE name = 'tasks'")) {
                if (result.next()) priorSequence = result.getLong(1);
            } catch (SQLException ignored) {
                // sqlite_sequence is absent only when tasks has never used AUTOINCREMENT.
            }
        }

        statement.execute("DROP TABLE IF EXISTS tasks_v1_migration");
        statement.execute("DROP TABLE IF EXISTS task_rows");
        statement.execute("CREATE TABLE tasks_v1_migration ("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT," +
                "title TEXT NOT NULL, description TEXT, due_date TEXT, priority TEXT, " +
                "done INTEGER DEFAULT 0, created_at TEXT, recurrence TEXT DEFAULT 'NONE', " +
                "sync_id TEXT NOT NULL UNIQUE, sync_account_id INTEGER REFERENCES sync_accounts(id), " +
                "hidden INTEGER NOT NULL DEFAULT 0, upload_block_reason TEXT, " +
                "provisional_of TEXT, " +
                "UNIQUE(sync_account_id, sync_id))");
        if (hasLegacyTasksTable && columns.contains("id") && columns.contains("title")) {
            String recurrence = columns.contains("recurrence") ? "recurrence" : "'NONE'";
            String done = columns.contains("done") ? "done" : "0";
            String description = columns.contains("description") ? "description" : "NULL";
            String dueDate = columns.contains("due_date") ? "due_date" : "NULL";
            String priority = columns.contains("priority") ? "priority" : "NULL";
            String createdAt = columns.contains("created_at") ? "created_at" : "NULL";
            try (ResultSet rows = statement.executeQuery("SELECT id FROM tasks ORDER BY id")) {
                while (rows.next()) {
                    long id = rows.getLong(1);
                    String sql = "INSERT INTO tasks_v1_migration " +
                            "(id,title,description,due_date,priority,done,created_at,recurrence,sync_id) " +
                            "SELECT id,title," + description + "," + dueDate + "," + priority + "," + done + "," +
                            createdAt + "," + recurrence + ",? FROM tasks WHERE id=?";
                    try (var insert = connection.prepareStatement(sql)) {
                        insert.setString(1, UUID.randomUUID().toString());
                        insert.setLong(2, id);
                        insert.executeUpdate();
                    }
                }
            }
        }
        if (hasLegacyTasksTable) {
            statement.execute("DROP TABLE tasks");
        } else {
            statement.execute("DROP VIEW IF EXISTS tasks");
        }
        statement.execute("ALTER TABLE tasks_v1_migration RENAME TO task_rows");
        // Older desktop builds try to ALTER TABLE tasks ADD COLUMN recurrence, so a view fails closed at startup.
        statement.execute("CREATE VIEW tasks AS "
                + "SELECT 'This database was upgraded by a newer Daymark version.' AS upgrade_required WHERE 0");
        if (priorSequence > 0) {
            try (var update = connection.prepareStatement("UPDATE sqlite_sequence SET seq=MAX(seq,?) WHERE name='task_rows'")) {
                update.setLong(1, priorSequence);
                if (update.executeUpdate() == 0) {
                    try (var insert = connection.prepareStatement("INSERT INTO sqlite_sequence(name,seq) VALUES('task_rows',?)")) {
                        insert.setLong(1, priorSequence);
                        insert.executeUpdate();
                    }
                }
            }
            statement.execute("DELETE FROM sqlite_sequence WHERE name = 'tasks'");
        }
    }

    private static void createSyncTables(Statement statement) throws SQLException {
        statement.execute("CREATE TABLE IF NOT EXISTS sync_confirmed_tasks (" +
                "sync_account_id INTEGER NOT NULL REFERENCES sync_accounts(id) ON DELETE CASCADE, " +
                "task_uuid TEXT NOT NULL, version INTEGER NOT NULL, updated_at TEXT NOT NULL, deleted_at TEXT, " +
                "task_json TEXT NOT NULL, PRIMARY KEY(sync_account_id,task_uuid))");
        statement.execute("CREATE TABLE IF NOT EXISTS sync_outbox (" +
                "sequence INTEGER PRIMARY KEY AUTOINCREMENT, " +
                "sync_account_id INTEGER NOT NULL REFERENCES sync_accounts(id), " +
                "operation_uuid TEXT NOT NULL UNIQUE, task_uuid TEXT NOT NULL, " +
                "method TEXT NOT NULL CHECK(method IN ('POST','PUT','DELETE')), " +
                "request_path TEXT NOT NULL, body BLOB, format_version INTEGER NOT NULL, " +
                "CHECK((method = 'DELETE' AND body IS NULL) OR " +
                "(method <> 'DELETE' AND typeof(body) = 'blob')))");
        statement.execute("CREATE TABLE IF NOT EXISTS sync_outbox_delivery (" +
                "sequence INTEGER PRIMARY KEY REFERENCES sync_outbox(sequence) ON DELETE CASCADE, " +
                "state TEXT NOT NULL, error_code TEXT)");
        statement.execute("CREATE TABLE IF NOT EXISTS sync_local_successors (" +
                "parent_uuid TEXT NOT NULL UNIQUE, successor_uuid TEXT NOT NULL UNIQUE, " +
                "CHECK(parent_uuid <> successor_uuid))");
        statement.execute("CREATE INDEX IF NOT EXISTS task_rows_scope_visibility_order " +
                "ON task_rows(sync_account_id, hidden, id)");
        statement.execute("CREATE INDEX IF NOT EXISTS sync_confirmed_updated " +
                "ON sync_confirmed_tasks(sync_account_id, updated_at)");
        statement.execute("CREATE INDEX IF NOT EXISTS sync_outbox_account_order " +
                "ON sync_outbox(sync_account_id, sequence)");
        statement.execute("CREATE INDEX IF NOT EXISTS sync_outbox_delivery_state " +
                "ON sync_outbox_delivery(state, sequence)");
        statement.execute("CREATE TRIGGER IF NOT EXISTS sync_outbox_create_delivery " +
                "AFTER INSERT ON sync_outbox BEGIN " +
                "INSERT INTO sync_outbox_delivery(sequence, state, error_code) VALUES (NEW.sequence, 'pending', NULL); " +
                "END");
        statement.execute("CREATE TRIGGER IF NOT EXISTS sync_outbox_immutable_update " +
                "BEFORE UPDATE ON sync_outbox BEGIN SELECT RAISE(ABORT,'sync_outbox rows are immutable'); END");
    }
}
