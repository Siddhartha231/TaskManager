import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.UUID;

/** SQLite fixture operations for packaged-application smoke tests. */
class SmokeDatabase {
    private static final String ACCOUNT_UUID = "00000000-0000-4000-8000-000000000001";
    private static final String RESTART_TASK = "Synthetic restart task";
    private static final String SECOND_RESTART_TASK = "Synthetic second restart task";

    public static void main(String[] args) throws Exception {
        Class.forName("org.sqlite.JDBC");
        String action = args[0];
        String mode = switch (action) {
            case "create-old" -> "rwc";
            case "insert" -> "rw";
            case "check-empty", "check-restart" -> "ro";
            default -> throw new IllegalArgumentException(action);
        };
        var database = Path.of(args[1]).toAbsolutePath().toUri();
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + database + "?mode=" + mode)) {
            try (var statement = connection.createStatement()) {
                statement.execute("PRAGMA foreign_keys = ON");
            }
            switch (action) {
                case "create-old" -> createOldDatabase(connection);
                case "insert" -> insertAccountTasks(connection);
                case "check-empty" -> checkTasks(connection);
                case "check-restart" -> checkTasks(connection, RESTART_TASK, SECOND_RESTART_TASK);
            }
        }
    }

    private static void createOldDatabase(Connection connection) throws SQLException {
        try (var statement = connection.createStatement()) {
            statement.execute("""
                    CREATE TABLE tasks (id INTEGER PRIMARY KEY, title TEXT NOT NULL,
                        description TEXT, due_date TEXT, priority TEXT, done INTEGER DEFAULT 0, created_at TEXT)
                    """);
            statement.execute("""
                    INSERT INTO tasks (title, priority, created_at)
                    VALUES ('Synthetic old task', 'MEDIUM', '2026-01-01T00:00:00')
                    """);
        }
    }

    private static void insertAccountTasks(Connection connection) throws SQLException {
        connection.setAutoCommit(false);
        try (var account = connection.prepareStatement("""
                INSERT INTO sync_accounts (api_origin, account_uuid, github_login)
                VALUES ('https://daymark.example', ?, 'fixture') RETURNING id
                """)) {
            account.setString(1, ACCOUNT_UUID);
            long accountId;
            try (var row = account.executeQuery()) {
                if (!row.next()) {
                    throw new SQLException("Fixture account insert returned no ID");
                }
                accountId = row.getLong(1);
            }
            insertTask(connection, accountId, RESTART_TASK);
            insertTask(connection, accountId, SECOND_RESTART_TASK);
        }
        connection.commit();
    }

    private static void insertTask(Connection connection, long accountId, String title) throws SQLException {
        try (var statement = connection.prepareStatement("""
                INSERT INTO task_rows (title, priority, created_at, sync_id, sync_account_id)
                VALUES (?, 'MEDIUM', '2026-01-01T00:00:00', ?, ?)
                """)) {
            statement.setString(1, title);
            statement.setString(2, UUID.randomUUID().toString());
            statement.setLong(3, accountId);
            statement.executeUpdate();
        }
    }

    private static void checkTasks(Connection connection, String... expectedTitles) throws SQLException {
        try (var statement = connection.createStatement();
             var rows = statement.executeQuery("""
                     SELECT title, recurrence, sync_id, account_uuid
                     FROM task_rows LEFT JOIN sync_accounts ON sync_accounts.id = task_rows.sync_account_id
                     ORDER BY task_rows.id
                     """)) {
            for (String title : expectedTitles) {
                if (!rows.next() || !title.equals(rows.getString("title"))
                        || !"NONE".equals(rows.getString("recurrence"))
                        || !ACCOUNT_UUID.equals(rows.getString("account_uuid"))) {
                    throw new IllegalStateException("Missing or invalid account task fixture: " + title);
                }
                UUID.fromString(rows.getString("sync_id"));
            }
            if (rows.next()) {
                throw new IllegalStateException("Unexpected additional task: " + rows.getString("title"));
            }
        }
    }
}
