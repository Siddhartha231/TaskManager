package com.daymark.persistence;

import com.daymark.domain.Priority;
import com.daymark.domain.Recurrence;
import com.daymark.domain.Task;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.UUID;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

public class SQLiteTaskRepository implements TaskRepository {

    protected final DatabaseManager db;
    protected final Connection conn;
    private final Long accountId;

    public SQLiteTaskRepository(DatabaseManager db) {
        this(db, null);
    }

    SQLiteTaskRepository(DatabaseManager db, Long accountId) {
        this.db = db;
        this.conn = db.getConnection();
        this.accountId = accountId;
    }

    @Override
    public <T> T inTransaction(java.util.function.Function<TaskRepository, T> action) {
        return db.write(() -> action.apply(this));
    }

    @Override
    public Task insert(Task task) {
        return db.write(() -> insertRow(task, null));
    }

    protected Task insertRow(Task task, String uploadBlockReason) {
        return insertRow(task, uploadBlockReason, null);
    }

    protected Task insertRow(Task task, String uploadBlockReason, UUID provisionalOf) {
        String sql = """
                INSERT INTO task_rows (title, description, due_date, priority, done, recurrence,
                                       created_at, sync_id, sync_account_id, upload_block_reason, provisional_of)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING id
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            bindEditableFields(ps, task);
            ps.setString(7, task.createdAt().toString());
            ps.setString(8, task.syncId().toString());
            ps.setObject(9, accountId);
            ps.setString(10, uploadBlockReason);
            ps.setString(11, provisionalOf == null ? null : provisionalOf.toString());
            try (ResultSet keys = ps.executeQuery()) {
                if (!keys.next()) {
                    throw new SQLException("Task insert returned no local ID");
                }
                return task.withId(keys.getInt(1));
            }
        } catch (SQLException e) {
            throw storageFailure(e);
        }
    }

    @Override
    public Task insertProvisionalSuccessor(Task parent, Task successor) {
        Objects.requireNonNull(parent, "parent");
        Objects.requireNonNull(successor, "successor");
        return db.write(() -> {
            if (existsInAccount(successor.syncId())) {
                return null;
            }
            return insertRow(successor, null, parent.syncId());
        });
    }

    private boolean existsInAccount(UUID syncId) {
        String sql = "SELECT 1 FROM task_rows WHERE sync_account_id IS ? AND sync_id = ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setObject(1, accountId);
            ps.setString(2, syncId.toString());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        } catch (SQLException e) {
            throw storageFailure(e);
        }
    }

    @Override
    public boolean isProvisional(int id) {
        synchronized (db) {
            String sql = "SELECT provisional_of IS NOT NULL FROM task_rows "
                    + "WHERE id = ? AND sync_account_id IS ? AND hidden = 0";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setInt(1, id);
                ps.setObject(2, accountId);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() && rs.getInt(1) == 1;
                }
            } catch (SQLException e) {
                throw storageFailure(e);
            }
        }
    }

    @Override
    public Set<Integer> provisionalTaskIds() {
        synchronized (db) {
            String sql = "SELECT id FROM task_rows "
                    + "WHERE sync_account_id IS ? AND hidden = 0 AND provisional_of IS NOT NULL";
            Set<Integer> ids = new HashSet<>();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setObject(1, accountId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        ids.add(rs.getInt(1));
                    }
                }
                return Set.copyOf(ids);
            } catch (SQLException e) {
                throw storageFailure(e);
            }
        }
    }

    @Override
    public void update(Task task) {
        db.write(() -> {
            updateRow(task, uploadBlockReason(task.id()));
            return null;
        });
    }

    protected void updateRow(Task task, String uploadBlockReason) {
        String sql = """
                UPDATE task_rows SET title = ?, description = ?, due_date = ?, priority = ?,
                                     done = ?, recurrence = ?, upload_block_reason = ?
                WHERE id = ? AND sync_account_id IS ? AND sync_id = ? AND hidden = 0
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            bindEditableFields(ps, task);
            ps.setString(7, uploadBlockReason);
            ps.setInt(8, task.id());
            ps.setObject(9, accountId);
            ps.setString(10, task.syncId().toString());
            requireOneRow(ps.executeUpdate());
        } catch (SQLException e) {
            throw storageFailure(e);
        }
    }

    private static void bindEditableFields(PreparedStatement ps, Task task) throws SQLException {
        ps.setString(1, task.title());
        ps.setString(2, task.description());
        ps.setString(3, task.dueDate() == null ? null : task.dueDate().toString());
        ps.setString(4, task.priority().name());
        ps.setInt(5, task.done() ? 1 : 0);
        ps.setString(6, task.recurrence().name());
    }

    @Override
    public Task findById(int id) {
        synchronized (db) {
            try (PreparedStatement ps = scopedRow(id); ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rowToTask(rs) : null;
            } catch (SQLException e) {
                throw storageFailure(e);
            }
        }
    }

    @Override
    public String uploadBlockReason(int id) {
        synchronized (db) {
            try (PreparedStatement ps = scopedRow(id); ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString("upload_block_reason") : null;
            } catch (SQLException e) {
                throw storageFailure(e);
            }
        }
    }

    protected PreparedStatement scopedRow(int id) throws SQLException {
        PreparedStatement ps = conn.prepareStatement(
                "SELECT * FROM task_rows WHERE id = ? AND sync_account_id IS ? AND hidden = 0");
        try {
            ps.setInt(1, id);
            ps.setObject(2, accountId);
            return ps;
        } catch (SQLException e) {
            ps.close();
            throw e;
        }
    }

    @Override
    public List<Task> findAll() {
        synchronized (db) {
            List<Task> tasks = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT * FROM task_rows WHERE sync_account_id IS ? AND hidden = 0 ORDER BY id")) {
                ps.setObject(1, accountId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        tasks.add(rowToTask(rs));
                    }
                }
                return tasks;
            } catch (SQLException e) {
                throw storageFailure(e);
            }
        }
    }

    @Override
    public void delete(int id) {
        db.write(() -> {
            hideRow(id);
            return null;
        });
    }

    protected void hideRow(int id) {
        String sql = "UPDATE task_rows SET hidden = 1 WHERE id = ? AND sync_account_id IS ? AND hidden = 0";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, id);
            ps.setObject(2, accountId);
            requireOneRow(ps.executeUpdate());
        } catch (SQLException e) {
            throw storageFailure(e);
        }
    }

    @Override
    public Task restoreDeleted(Task deleted) {
        return db.write(() -> {
            UUID freshSyncId = UUID.randomUUID();
            String sql = """
                    INSERT INTO task_rows (title, description, due_date, priority, done, recurrence,
                                           created_at, sync_id, sync_account_id, upload_block_reason, provisional_of)
                    SELECT title, description, due_date, priority, done, recurrence,
                           created_at, ?, sync_account_id, upload_block_reason, NULL
                    FROM task_rows
                    WHERE id = ? AND sync_account_id IS ? AND hidden = 1
                    RETURNING id
                    """;
            int restoredId;
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, freshSyncId.toString());
                ps.setInt(2, deleted.id());
                ps.setObject(3, accountId);
                try (ResultSet keys = ps.executeQuery()) {
                    if (!keys.next()) {
                        throw new IllegalStateException("The selected task changed or is no longer in this workspace.");
                    }
                    restoredId = keys.getInt(1);
                }
            } catch (SQLException e) {
                throw storageFailure(e);
            }
            Task restored = findById(restoredId);
            if (restored == null) {
                throw new IllegalStateException("The selected task changed or is no longer in this workspace.");
            }
            return restored;
        });
    }

    @Override
    public boolean hasLocalSuccessor(Task parent) {
        synchronized (db) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT 1 FROM sync_local_successors WHERE parent_uuid = ?")) {
                ps.setString(1, parent.syncId().toString());
                try (ResultSet result = ps.executeQuery()) {
                    return result.next();
                }
            } catch (SQLException e) {
                throw storageFailure(e);
            }
        }
    }

    @Override
    public void insertLocalSuccessor(Task parent, Task successor) {
        db.write(() -> {
            insert(successor);
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO sync_local_successors(parent_uuid, successor_uuid) VALUES (?, ?)")) {
                ps.setString(1, parent.syncId().toString());
                ps.setString(2, successor.syncId().toString());
                ps.executeUpdate();
            } catch (SQLException e) {
                throw storageFailure(e);
            }
            return null;
        });
    }

    static void requireOneRow(int count) {
        if (count != 1) {
            throw new IllegalStateException("The selected task changed or is no longer in this workspace.");
        }
    }

    static IllegalStateException storageFailure(SQLException cause) {
        return new IllegalStateException("Could not complete the Daymark database operation.", cause);
    }

    Task rowToTask(ResultSet rs) throws SQLException {
        String due = rs.getString("due_date");
        String created = rs.getString("created_at");
        return new Task(
                rs.getInt("id"),
                rs.getString("title"),
                rs.getString("description"),
                parseDueDate(due),
                Priority.valueOf(rs.getString("priority")),
                rs.getInt("done") == 1,
                parseCreatedAt(created),
                parseRecurrence(rs.getString("recurrence")),
                UUID.fromString(rs.getString("sync_id"))
        );
    }

    // same idea as the dates below - anything unexpected just means "doesn't repeat"
    private Recurrence parseRecurrence(String text) {
        if (text == null) {
            return Recurrence.NONE;
        }
        try {
            return Recurrence.valueOf(text);
        } catch (IllegalArgumentException e) {
            System.out.println("Ignoring unknown recurrence in database: " + text);
            return Recurrence.NONE;
        }
    }

    // If the stored text isn't a real date (file edited by hand, older version, etc.)
    // load the task without a due date instead of crashing the whole list.
    private LocalDate parseDueDate(String text) {
        if (text == null) {
            return null;
        }
        try {
            return LocalDate.parse(text);
        } catch (DateTimeParseException e) {
            System.out.println("Ignoring malformed due date in database: " + text);
            return null;
        }
    }

    private LocalDateTime parseCreatedAt(String text) {
        if (text == null) {
            return LocalDateTime.of(1970, 1, 1, 0, 0);
        }
        try {
            return LocalDateTime.parse(text);
        } catch (DateTimeParseException e) {
            System.out.println("Ignoring malformed created date in database: " + text);
            return LocalDateTime.of(1970, 1, 1, 0, 0);
        }
    }
}
