package com.daymark.persistence;

import com.daymark.domain.Task;

import java.sql.SQLException;
import java.time.LocalDate;

public final class SyncingTaskRepository extends SQLiteTaskRepository {
    private final Runnable onEnqueued;

    public SyncingTaskRepository(DatabaseManager db, long accountId) {
        this(db, accountId, () -> {});
    }

    public SyncingTaskRepository(DatabaseManager db, long accountId, Runnable onEnqueued) {
        super(db, accountId);
        this.onEnqueued = java.util.Objects.requireNonNull(onEnqueued);
    }

    @Override
    public Task insert(Task task) {
        return db.write(() -> {
            Task saved = insertRow(task, null);
            enqueue("POST", saved);
            return saved;
        });
    }

    @Override
    public Task restoreDeleted(Task deleted) {
        return db.write(() -> {
            Task restored = restoreHiddenRow(deleted);
            enqueue("POST", restored);
            return restored;
        });
    }

    @Override
    public void update(Task task) {
        db.write(() -> {
            updateRow(task);
            enqueue("PUT", task);
            return null;
        });
    }

    @Override
    public void complete(Task completed, LocalDate completionLocalDate) {
        db.write(() -> {
            updateRow(completed);
            enqueue("PUT", completed, completionLocalDate);
            return null;
        });
    }

    @Override
    public void delete(int id) {
        db.write(() -> {
            Task task = findById(id);
            if (task != null) {
                hideRow(id);
                enqueue("DELETE", task);
            }
            return null;
        });
    }

    private void enqueue(String method, Task task) {
        enqueue(method, task, null);
    }

    private void enqueue(String method, Task task, LocalDate completionLocalDate) {
        try {
            SQLiteOutbox.enqueue(db, accountId, method, task, completionLocalDate);
            db.afterCommit(onEnqueued);
        } catch (SQLException e) {
            throw storageFailure(e);
        }
    }
}
