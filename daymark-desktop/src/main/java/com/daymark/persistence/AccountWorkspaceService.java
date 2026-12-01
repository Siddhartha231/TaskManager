package com.daymark.persistence;

import com.daymark.auth.DeviceAuthClient;
import com.daymark.domain.Task;

import java.net.URI;
import java.net.URISyntaxException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static com.daymark.domain.TaskValidation.checkTitle;
import static com.daymark.domain.TaskValidation.hasUnsupportedDueDate;
import static com.daymark.persistence.SQLiteTaskRepository.requireOneRow;
import static com.daymark.persistence.SQLiteTaskRepository.storageFailure;

public final class AccountWorkspaceService {
    static final String UNSUPPORTED_DATE = "Change or clear the out-of-range due date before upload.";
    private static final String INVALID_DUE_DATE = "Change or clear the malformed due date before upload.";
    private static final String INVALID_TITLE = "Give this task a valid title before upload.";
    private static final String INVALID_CREATED_AT = "This task has no valid historical creation timestamp.";

    private final DatabaseManager db;
    private final Connection connection;
    private final SQLiteTaskRepository deviceTasks;

    public AccountWorkspaceService(DatabaseManager db) {
        this.db = db;
        connection = db.getConnection();
        deviceTasks = new SQLiteTaskRepository(db);
    }

    public record Candidate(int id, UUID taskUuid, String title, boolean done, String blockedReason, Task snapshot) {}

    public long openAccount(String origin, UUID accountUuid, String githubLogin) {
        String normalizedOrigin = normalizeOrigin(origin);
        return db.write(() -> {
            String sql = """
                    INSERT INTO sync_accounts(api_origin, account_uuid, github_login) VALUES (?, ?, ?)
                    ON CONFLICT(api_origin, account_uuid) DO UPDATE SET github_login = excluded.github_login
                    RETURNING id
                    """;
            try (PreparedStatement ps = connection.prepareStatement(sql)) {
                ps.setString(1, normalizedOrigin);
                ps.setString(2, accountUuid.toString());
                ps.setString(3, githubLogin);
                try (ResultSet result = ps.executeQuery()) {
                    if (!result.next()) {
                        throw new SQLException("Account association returned no ID");
                    }
                    return result.getLong(1);
                }
            } catch (SQLException e) {
                throw storageFailure(e);
            }
        });
    }

    static String normalizeOrigin(String origin) {
        URI uri = DeviceAuthClient.validateOrigin(origin);
        String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
        int port = uri.getPort();
        if ((scheme.equals("https") && port == 443) || (scheme.equals("http") && port == 80)) {
            port = -1;
        }
        try {
            return new URI(scheme, null, uri.getHost().toLowerCase(Locale.ROOT), port, null, null, null)
                    .toASCIIString();
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException("Invalid Daymark API origin", e);
        }
    }

    public List<Candidate> preview(long accountId) {
        synchronized (db) {
            requireAccount(accountId);
            return readCandidates();
        }
    }

    private List<Candidate> readCandidates() {
        String sql = "SELECT * FROM tasks WHERE sync_account_id IS NULL AND hidden = 0 ORDER BY id";
        try (PreparedStatement ps = connection.prepareStatement(sql); ResultSet result = ps.executeQuery()) {
            List<Candidate> candidates = new ArrayList<>();
            while (result.next()) {
                Task task = deviceTasks.rowToTask(result);
                candidates.add(new Candidate(task.id(), task.syncId(), task.title(), task.done(),
                        blockReason(task, result.getString("due_date"), result.getString("created_at")), task));
            }
            return List.copyOf(candidates);
        } catch (SQLException e) {
            throw storageFailure(e);
        }
    }

    public void link(long accountId, List<Candidate> selection) {
        db.write(() -> {
            requireAccount(accountId);
            Map<Integer, Candidate> current = new HashMap<>();
            readCandidates().forEach(candidate -> current.put(candidate.id(), candidate));
            Set<Integer> selected = new HashSet<>();
            for (Candidate candidate : selection) {
                if (!selected.add(candidate.id()) || !candidate.equals(current.get(candidate.id()))) {
                    throw new IllegalStateException("The local tasks changed. Refresh the upload preview and try again.");
                }
            }
            for (Candidate candidate : selection.stream().sorted(Comparator.comparingInt(Candidate::id)).toList()) {
                linkRow(accountId, candidate);
            }
            return null;
        });
    }

    private void requireAccount(long accountId) {
        try (PreparedStatement ps = connection.prepareStatement("SELECT 1 FROM sync_accounts WHERE id = ?")) {
            ps.setLong(1, accountId);
            try (ResultSet result = ps.executeQuery()) {
                if (!result.next()) {
                    throw new IllegalStateException("The destination account workspace is unavailable.");
                }
            }
        } catch (SQLException e) {
            throw storageFailure(e);
        }
    }

    private void linkRow(long accountId, Candidate candidate) {
        String sql = """
                UPDATE tasks SET sync_account_id = ?, upload_block_reason = ?
                WHERE id = ? AND sync_id = ? AND sync_account_id IS NULL AND hidden = 0
                """;
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setLong(1, accountId);
            ps.setString(2, candidate.blockedReason());
            ps.setInt(3, candidate.id());
            ps.setString(4, candidate.taskUuid().toString());
            requireOneRow(ps.executeUpdate());
            if (candidate.blockedReason() == null) {
                SQLiteOutbox.enqueue(connection, accountId, "POST", candidate.snapshot());
            }
        } catch (SQLException e) {
            throw storageFailure(e);
        }
    }

    private static String blockReason(Task task, String rawDate, String rawCreatedAt) {
        try {
            LocalDateTime.parse(rawCreatedAt == null ? "" : rawCreatedAt);
        } catch (DateTimeParseException e) {
            return INVALID_CREATED_AT;
        }
        if (rawDate != null) {
            try {
                LocalDate.parse(rawDate);
            } catch (DateTimeParseException e) {
                return INVALID_DUE_DATE;
            }
        }
        return updatedBlock(null, task);
    }

    static String updatedBlock(String previousBlock, Task task) {
        if (INVALID_CREATED_AT.equals(previousBlock)) {
            return previousBlock;
        }
        if (hasUnsupportedDueDate(task)) {
            return UNSUPPORTED_DATE;
        }
        try {
            checkTitle(task.title());
            return null;
        } catch (IllegalArgumentException e) {
            return INVALID_TITLE;
        }
    }
}
