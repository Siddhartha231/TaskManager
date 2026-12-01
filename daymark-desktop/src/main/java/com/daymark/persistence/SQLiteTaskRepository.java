package com.daymark.persistence;

import com.daymark.domain.Priority;
import com.daymark.domain.Recurrence;
import com.daymark.domain.SuccessorIds;
import com.daymark.domain.Task;
import com.daymark.domain.TaskValidation;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

public abstract class SQLiteTaskRepository implements TaskRepository {

    protected final DatabaseManager db;
    private final Connection conn;
    protected final long accountId;

    SQLiteTaskRepository(DatabaseManager db, long accountId) {
        this.db = db;
        this.conn = db.getConnection();
        this.accountId = accountId;
    }

    @Override
    public <T> T inTransaction(Function<TaskRepository, T> action) {
        return db.write(() -> action.apply(this));
    }

    @Override
    public void afterCommit(Runnable action) {
        db.afterCommit(action);
    }

    protected Task insertRow(Task task, UUID provisionalOf) {
        if (ConfirmedTaskProjector.hasTombstone(conn, accountId, task.syncId())) {
            if (provisionalOf != null) {
                return null;
            }
            throw new IllegalStateException("A deleted task UUID cannot be reused.");
        }
        Task clean = validateEditableFields(task);
        TaskValidation.checkCreatedAt(clean.createdAt());
        String sql = """
                INSERT INTO task_rows (title, description, due_date, priority, done, recurrence,
                                       created_at, sync_id, sync_account_id, provisional_of)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING id
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            bindEditableFields(ps, clean);
            ps.setString(7, clean.createdAt().toString());
            ps.setString(8, clean.syncId().toString());
            ps.setLong(9, accountId);
            ps.setString(10, provisionalOf == null ? null : provisionalOf.toString());
            try (ResultSet keys = ps.executeQuery()) {
                if (!keys.next()) {
                    throw new SQLException("Task insert returned no local ID");
                }
                return clean.withId(keys.getInt(1));
            }
        } catch (SQLException e) {
            throw storageFailure(e);
        }
    }

    @Override
    public Task insertProvisionalSuccessor(Task parent, Task successor) {
        Objects.requireNonNull(parent, "parent");
        Objects.requireNonNull(successor, "successor");
        UUID expectedSuccessorId = SuccessorIds.forParent(parent.syncId());
        if (!expectedSuccessorId.equals(successor.syncId())) {
            throw new IllegalArgumentException(
                    "Provisional successor syncId must match SuccessorIds.forParent(parent.syncId())");
        }
        return db.write(() -> {
            if (!isDoneParentInAccount(parent.syncId())) {
                throw new IllegalArgumentException(
                        "Provisional successor requires an existing completed parent task in this account");
            }
            if (existsInAccount(successor.syncId())) {
                return null;
            }
            return insertRow(successor, parent.syncId());
        });
    }

    private boolean isDoneParentInAccount(UUID parentSyncId) {
        String sql = "SELECT done FROM task_rows WHERE sync_account_id = ? AND sync_id = ? AND hidden = 0";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, accountId);
            ps.setString(2, parentSyncId.toString());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getInt(1) == 1;
            }
        } catch (SQLException e) {
            throw storageFailure(e);
        }
    }

    private boolean existsInAccount(UUID syncId) {
        String sql = "SELECT 1 FROM task_rows WHERE sync_account_id = ? AND sync_id = ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, accountId);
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
                    + "WHERE id = ? AND sync_account_id = ? AND hidden = 0";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setInt(1, id);
                ps.setLong(2, accountId);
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
                    + "WHERE sync_account_id = ? AND hidden = 0 AND provisional_of IS NOT NULL";
            Set<Integer> ids = new HashSet<>();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setLong(1, accountId);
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

    protected void updateRow(Task task) {
        String sql = """
                UPDATE task_rows SET title = ?, description = ?, due_date = ?, priority = ?,
                                     done = ?, recurrence = ?
                WHERE id = ? AND sync_account_id = ? AND sync_id = ? AND hidden = 0
                """;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            bindEditableFields(ps, validateEditableFields(task));
            ps.setInt(7, task.id());
            ps.setLong(8, accountId);
            ps.setString(9, task.syncId().toString());
            requireOneRow(ps.executeUpdate());
        } catch (SQLException e) {
            throw storageFailure(e);
        }
    }

    private static Task validateEditableFields(Task task) {
        TaskValidation.checkDueDate(task.dueDate());
        return task.withTitle(TaskValidation.checkTitle(task.title()))
                .withDescription(TaskValidation.cleanDescription(task.description()));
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

    private PreparedStatement scopedRow(int id) throws SQLException {
        PreparedStatement ps = conn.prepareStatement(
                "SELECT * FROM task_rows WHERE id = ? AND sync_account_id = ? AND hidden = 0");
        try {
            ps.setInt(1, id);
            ps.setLong(2, accountId);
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
                    "SELECT * FROM task_rows WHERE sync_account_id = ? AND hidden = 0 ORDER BY id")) {
                ps.setLong(1, accountId);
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

    protected void hideRow(int id) {
        String sql = "UPDATE task_rows SET hidden = 1 WHERE id = ? AND sync_account_id = ? AND hidden = 0";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, id);
            ps.setLong(2, accountId);
            requireOneRow(ps.executeUpdate());
        } catch (SQLException e) {
            throw storageFailure(e);
        }
    }

    protected Task restoreHiddenRow(Task deleted) {
        String sql = "SELECT * FROM task_rows WHERE id = ? AND sync_account_id = ? AND sync_id = ? AND hidden = 1";
        Task stored;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, deleted.id());
            ps.setLong(2, accountId);
            ps.setString(3, deleted.syncId().toString());
            try (ResultSet rows = ps.executeQuery()) {
                if (!rows.next()) {
                    throw new IllegalStateException("The selected task changed or is no longer in this workspace.");
                }
                stored = rowToTask(rows);
            }
        } catch (SQLException e) {
            throw storageFailure(e);
        }
        return insertRow(stored.asNewTask(), null);
    }

    static void requireOneRow(int count) {
        if (count != 1) {
            throw new IllegalStateException("The selected task changed or is no longer in this workspace.");
        }
    }

    static IllegalStateException storageFailure(SQLException cause) {
        return new IllegalStateException("Could not complete the Daymark database operation.", cause);
    }

    static Task rowToTask(ResultSet rs) throws SQLException {
        String due = rs.getString("due_date");
        return new Task(
                rs.getInt("id"),
                rs.getString("title"),
                rs.getString("description"),
                due == null ? null : LocalDate.parse(due),
                Priority.valueOf(rs.getString("priority")),
                rs.getInt("done") == 1,
                LocalDateTime.parse(rs.getString("created_at")),
                Recurrence.valueOf(rs.getString("recurrence")),
                UUID.fromString(rs.getString("sync_id"))
        );
    }
}
