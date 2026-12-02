package com.daymark.persistence;

import com.daymark.sync.ChangeEvent;
import com.daymark.sync.ChangePage;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import static com.daymark.persistence.SQLiteTaskRepository.requireOneRow;
import static com.daymark.persistence.SQLiteTaskRepository.storageFailure;

/** Persists a validated change-feed page and its cursor as one account-scoped write. */
public final class SQLiteChangePageStore {
    public enum ApplyResult { APPLIED, SUPERSEDED }

    private final DatabaseManager db;
    private final Connection connection;
    private final ConfirmedTaskProjector projector;
    private final Runnable onTasksChanged;

    public SQLiteChangePageStore(DatabaseManager db) {
        this(db, () -> { });
    }

    public SQLiteChangePageStore(DatabaseManager db, Runnable onTasksChanged) {
        this.db = Objects.requireNonNull(db);
        this.connection = db.getConnection();
        this.projector = new ConfirmedTaskProjector(db);
        this.onTasksChanged = Objects.requireNonNull(onTasksChanged);
    }

    /** Returns null before the first successful pull for the account. */
    public String readCursor(long accountId) {
        synchronized (db) {
            Cursor cursor = loadCursor(accountId);
            if (cursor == null) {
                throw new IllegalStateException("Sync account no longer exists.");
            }
            return cursor.value();
        }
    }

    /**
     * The caller serializes apply with session replacement. The fence is checked inside the
     * transaction and should be side-effect-free and must not perform network I/O.
     */
    public ApplyResult applyPage(long accountId, BooleanSupplier sessionIsCurrent, String requestCursor,
                                 ChangePage page) {
        return applyPage(accountId, sessionIsCurrent, requestCursor, page, () -> { });
    }

    /** Also notifies the caller of a visible task change, with the caller's session context. */
    public ApplyResult applyPage(long accountId, BooleanSupplier sessionIsCurrent, String requestCursor,
                                 ChangePage page, Runnable onPageTasksChanged) {
        Objects.requireNonNull(sessionIsCurrent);
        Objects.requireNonNull(onPageTasksChanged);
        page.validate(requestCursor);
        return db.write(() -> {
            Cursor saved = loadCursor(accountId);
            if (saved == null || !Objects.equals(saved.value(), requestCursor) || !sessionIsCurrent.getAsBoolean()) {
                return ApplyResult.SUPERSEDED;
            }
            Set<UUID> affected = new LinkedHashSet<>();
            Map<UUID, Long> pulledVersions = new LinkedHashMap<>();
            for (ChangeEvent event : page.events()) {
                for (ChangeEvent.Change change : event.changes()) {
                    UUID taskUuid = change.snapshot().taskUuid();
                    pulledVersions.merge(taskUuid, change.snapshot().version(), Math::max);
                    if (projector.recordSnapshot(accountId, change.snapshot())) {
                        affected.add(taskUuid);
                    }
                }
            }
            boolean tasksChanged = false;
            for (UUID taskUuid : affected) {
                tasksChanged |= projector.project(accountId, taskUuid);
            }
            // The feed has now caught up on these tasks, so any successor the server created is recorded.
            for (Map.Entry<UUID, Long> pulled : pulledVersions.entrySet()) {
                if (projector.confirmedVersion(accountId, pulled.getKey()) <= pulled.getValue()) {
                    tasksChanged |= projector.dropUncreatedSuccessor(accountId, pulled.getKey());
                }
            }
            if (!page.nextCursor().equals(requestCursor)) {
                saveCursor(accountId, page.nextCursor());
            }
            if (tasksChanged) {
                db.afterCommit(onTasksChanged);
                db.afterCommit(onPageTasksChanged);
            }
            return ApplyResult.APPLIED;
        });
    }

    private Cursor loadCursor(long accountId) {
        String sql = "SELECT pull_cursor FROM sync_accounts WHERE id = ?";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setLong(1, accountId);
            try (ResultSet row = ps.executeQuery()) {
                return row.next() ? new Cursor(row.getString(1)) : null;
            }
        } catch (SQLException e) {
            throw storageFailure(e);
        }
    }

    private void saveCursor(long accountId, String cursor) {
        try (PreparedStatement ps = connection.prepareStatement("UPDATE sync_accounts SET pull_cursor = ? WHERE id = ?")) {
            ps.setString(1, cursor);
            ps.setLong(2, accountId);
            requireOneRow(ps.executeUpdate());
        } catch (SQLException e) {
            throw storageFailure(e);
        }
    }

    private record Cursor(String value) { }
}
