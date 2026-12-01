import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.UUID;

/** SQLite fixture operations for packaged-application smoke tests. */
class SmokeDatabase {
    private static final String LEGACY_TASK = "Synthetic legacy task";
    private static final String RESTART_TASK = "Synthetic restart task";
    private static final String SECOND_RESTART_TASK = "Synthetic second restart task";

    public static void main(String[] args) throws Exception {
        Class.forName("org.sqlite.JDBC");
        String action = args[0];
        String mode = switch (action) {
            case "legacy" -> "rwc";
            case "insert" -> "rw";
            case "check-legacy", "check-restart", "check-legacy-restart" -> "ro";
            default -> throw new IllegalArgumentException(action);
        };
        var database = Path.of(args[1]).toAbsolutePath().toUri();
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + database + "?mode=" + mode)) {
            switch (action) {
                case "legacy" -> {
                    try (var statement = connection.createStatement()) {
                        statement.execute("CREATE TABLE tasks (id INTEGER PRIMARY KEY AUTOINCREMENT, title TEXT NOT NULL, "
                                + "description TEXT, due_date TEXT, priority TEXT, done INTEGER DEFAULT 0, created_at TEXT)");
                    }
                    insertTask(connection, LEGACY_TASK, false);
                }
                case "insert" -> {
                    insertTask(connection, RESTART_TASK, true);
                    insertTask(connection, SECOND_RESTART_TASK, true);
                }
                case "check-legacy" -> checkTasks(connection, LEGACY_TASK);
                case "check-restart" -> checkTasks(connection, RESTART_TASK, SECOND_RESTART_TASK);
                case "check-legacy-restart" -> checkTasks(connection, LEGACY_TASK, RESTART_TASK, SECOND_RESTART_TASK);
            }
        }
    }

    private static void insertTask(Connection connection, String title, boolean migrated) throws SQLException {
        String sql = migrated
                ? "INSERT INTO task_rows (title, priority, done, sync_id) VALUES (?, 'MEDIUM', 0, ?)"
                : "INSERT INTO tasks (title, priority, done) VALUES (?, 'MEDIUM', 0)";
        try (var statement = connection.prepareStatement(sql)) {
            statement.setString(1, title);
            if (migrated) {
                statement.setString(2, UUID.randomUUID().toString());
            }
            statement.executeUpdate();
        }
    }

    private static void checkTasks(Connection connection, String... expectedTitles) throws SQLException {
        try (var statement = connection.createStatement();
             var rows = statement.executeQuery("SELECT title, recurrence, sync_id FROM task_rows ORDER BY id")) {
            for (String title : expectedTitles) {
                if (!rows.next() || !title.equals(rows.getString("title")) || !"NONE".equals(rows.getString("recurrence"))) {
                    throw new IllegalStateException("Missing or invalid fixture: " + title);
                }
                UUID.fromString(rows.getString("sync_id"));
            }
            if (rows.next()) {
                throw new IllegalStateException("Unexpected additional task: " + rows.getString("title"));
            }
        }
    }
}
