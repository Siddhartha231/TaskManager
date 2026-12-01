package com.daymark.persistence;

import com.daymark.auth.DeviceAuthClient;
import com.daymark.domain.Recurrence;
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
    static final String INVALID_DUE_DATE = "Change or clear the malformed due date before upload.";
    static final String INVALID_TITLE = "Give this task a valid title before upload.";
    static final String INVALID_CREATED_AT = "This task has no valid historical creation timestamp.";

    private final DatabaseManager db;
    private final Connection connection;
    private final SQLiteTaskRepository deviceTasks;

    public AccountWorkspaceService(DatabaseManager db) {
        this.db = db;
        connection = db.getConnection();
        deviceTasks = new SQLiteTaskRepository(db);
    }

    public record Candidate(
            int id,
            UUID taskUuid,
            String title,
            boolean done,
            String blockedReason,
            Task snapshot,
            Integer nextOccurrenceId,
            Integer parentId) {
        public Candidate(int id, UUID taskUuid, String title, boolean done, String blockedReason, Task snapshot) {
            this(id, taskUuid, title, done, blockedReason, snapshot, null, null);
        }
    }

    public enum RecurringPairChoice {
        STOP_REPEATING,
        KEEP_PARENT_LOCAL
    }

    public record RecurringPair(Candidate parent, Candidate nextOccurrence) {}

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
        String sql = """
                SELECT t.*, next_t.id AS next_occurrence_id, parent_t.id AS parent_id
                FROM task_rows t
                LEFT JOIN sync_local_successors sls_next ON sls_next.parent_uuid = t.sync_id
                LEFT JOIN task_rows next_t ON next_t.sync_id = sls_next.successor_uuid
                    AND next_t.sync_account_id IS NULL AND next_t.hidden = 0
                LEFT JOIN sync_local_successors sls_parent ON sls_parent.successor_uuid = t.sync_id
                LEFT JOIN task_rows parent_t ON parent_t.sync_id = sls_parent.parent_uuid
                    AND parent_t.sync_account_id IS NULL AND parent_t.hidden = 0
                WHERE t.sync_account_id IS NULL AND t.hidden = 0
                ORDER BY t.id
                """;
        try (PreparedStatement ps = connection.prepareStatement(sql); ResultSet result = ps.executeQuery()) {
            List<Candidate> candidates = new ArrayList<>();
            while (result.next()) {
                Task task = deviceTasks.rowToTask(result);
                candidates.add(new Candidate(
                        task.id(),
                        task.syncId(),
                        task.title(),
                        task.done(),
                        blockReason(task, result.getString("due_date"), result.getString("created_at")),
                        task,
                        nullableInt(result, "next_occurrence_id"),
                        nullableInt(result, "parent_id")));
            }
            return List.copyOf(candidates);
        } catch (SQLException e) {
            throw storageFailure(e);
        }
    }

    private static Integer nullableInt(ResultSet result, String column) throws SQLException {
        int value = result.getInt(column);
        return result.wasNull() ? null : value;
    }

    public static List<RecurringPair> findRecurringPairs(List<Candidate> selection) {
        Map<Integer, Candidate> byId = new HashMap<>();
        for (Candidate candidate : selection) {
            byId.put(candidate.id(), candidate);
        }
        List<RecurringPair> pairs = new ArrayList<>();
        for (Candidate candidate : selection) {
            if (candidate.nextOccurrenceId() != null && candidate.snapshot().recurrence() != Recurrence.NONE) {
                Candidate next = byId.get(candidate.nextOccurrenceId());
                if (next != null) {
                    pairs.add(new RecurringPair(candidate, next));
                }
            }
        }
        return List.copyOf(pairs);
    }

    public void link(long accountId, List<Candidate> selection) {
        link(accountId, selection, null);
    }

    public void link(long accountId, List<Candidate> selection, RecurringPairChoice pairChoice) {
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
            List<RecurringPair> pairs = findRecurringPairs(selection);
            if (!pairs.isEmpty() && pairChoice == null) {
                throw new IllegalStateException("Choose how to handle recurring task pairs before linking.");
            }
            Set<Integer> pairedParentIds = new HashSet<>();
            for (RecurringPair pair : pairs) {
                pairedParentIds.add(pair.parent().id());
            }
            for (Candidate candidate : selection.stream().sorted(Comparator.comparingInt(Candidate::id)).toList()) {
                boolean isPairedParent = pairedParentIds.contains(candidate.id());
                if (isPairedParent && pairChoice == RecurringPairChoice.KEEP_PARENT_LOCAL) {
                    continue;
                }
                boolean stopRepeating = isPairedParent && pairChoice == RecurringPairChoice.STOP_REPEATING;
                linkRow(accountId, candidate, stopRepeating);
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

    private void linkRow(long accountId, Candidate candidate, boolean stopRepeating) {
        Task toLink = stopRepeating ? candidate.snapshot().withRecurrence(Recurrence.NONE) : candidate.snapshot();
        String sql = """
                UPDATE task_rows SET sync_account_id = ?, upload_block_reason = ?, recurrence = ?
                WHERE id = ? AND sync_id = ? AND sync_account_id IS NULL AND hidden = 0
                """;
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setLong(1, accountId);
            ps.setString(2, candidate.blockedReason());
            ps.setString(3, toLink.recurrence().name());
            ps.setInt(4, candidate.id());
            ps.setString(5, candidate.taskUuid().toString());
            requireOneRow(ps.executeUpdate());
            if (candidate.blockedReason() == null) {
                SQLiteOutbox.enqueue(db, accountId, "POST", toLink);
            }
        } catch (SQLException e) {
            throw storageFailure(e);
        }
    }

    static String blockReason(Task task, String rawDate, String rawCreatedAt) {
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
