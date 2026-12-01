package com.daymark.persistence;

import com.daymark.domain.Task;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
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
        return db.write(() -> {
            String blocked = hasUnsupportedDueDate(task) ? AccountWorkspaceService.UNSUPPORTED_DATE : null;
            Task saved = insertRow(task, blocked);
            if (blocked == null) {
                enqueue("POST", saved);
            }
            return saved;
        });
    }

    @Override
    public Task restoreDeleted(Task deleted) {
        return db.write(() -> {
            Task restored = super.restoreDeleted(deleted);
            String blocked = recomputeUploadBlockReason(restored.id(), restored);
            updateUploadBlockReason(restored.id(), blocked);
            if (blocked == null) {
                enqueue("POST", restored);
            }
            return restored;
        });
    }

    private String recomputeUploadBlockReason(int id, Task restored) {
        try (PreparedStatement ps = scopedRow(id); ResultSet rs = ps.executeQuery()) {
            if (!rs.next()) {
                throw new IllegalStateException("The selected task changed or is no longer in this workspace.");
            }
            return AccountWorkspaceService.blockReason(restored, rs.getString("due_date"), rs.getString("created_at"));
        } catch (SQLException e) {
            throw storageFailure(e);
        }
    }

    private void updateUploadBlockReason(int id, String uploadBlockReason) {
        String sql = "UPDATE task_rows SET upload_block_reason = ? WHERE id = ? AND sync_account_id IS ? AND hidden = 0";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, uploadBlockReason);
            ps.setInt(2, id);
            ps.setObject(3, accountId);
            requireOneRow(ps.executeUpdate());
        } catch (SQLException e) {
            throw storageFailure(e);
        }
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
            SQLiteOutbox.enqueue(db, accountId, method, task);
        } catch (SQLException e) {
            throw storageFailure(e);
        }
    }
}
