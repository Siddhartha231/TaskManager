package com.daymark.persistence;

import com.daymark.domain.Task;

import java.sql.SQLException;

import static com.daymark.domain.TaskValidation.hasUnsupportedDueDate;

public final class SyncingTaskRepository extends SQLiteTaskRepository {
    private final long accountId;

    public SyncingTaskRepository(DatabaseManager db, long accountId) {
        super(db, accountId);
        this.accountId = accountId;
    }

    @Override
    public boolean isLinkedWorkspace() {
        return true;
    }

    @Override
    public Task insert(Task task) {
        return restore(task, null);
    }

    @Override
    public Task restore(Task task, String uploadBlockReason) {
        return db.write(() -> {
            String blocked = uploadBlockReason;
            if (blocked == null && hasUnsupportedDueDate(task)) {
                blocked = AccountWorkspaceService.UNSUPPORTED_DATE;
            }
            Task saved = insertRow(task, blocked);
            if (blocked == null) {
                enqueue("POST", saved);
            }
            return saved;
        });
    }

    @Override
    public void update(Task task) {
        db.write(() -> {
            String previousBlock = uploadBlockReason(task.id());
            if (previousBlock == null) {
                updateRow(task, null);
                enqueue("PUT", task);
            } else {
                String blocked = AccountWorkspaceService.updatedBlock(previousBlock, task);
                updateRow(task, blocked);
                if (blocked == null) {
                    enqueue("POST", findById(task.id()));
                }
            }
            return null;
        });
    }

    @Override
    public void delete(int id) {
        db.write(() -> {
            Task task = findById(id);
            if (task == null) {
                return null;
            }
            boolean uploadBlocked = uploadBlockReason(id) != null;
            hideRow(id);
            if (!uploadBlocked) {
                enqueue("DELETE", task);
            }
            return null;
        });
    }

    private void enqueue(String method, Task task) {
        try {
            SQLiteOutbox.enqueue(conn, accountId, method, task);
        } catch (SQLException e) {
            throw storageFailure(e);
        }
    }
}
