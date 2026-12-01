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
import java.time.Clock;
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
import java.util.Objects;
import java.util.Set;
import java.util.StringJoiner;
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
    private final Clock clock;

    public AccountWorkspaceService(DatabaseManager db) {
        this(db, Clock.systemDefaultZone());
    }

    public AccountWorkspaceService(DatabaseManager db, Clock clock) {
        this.db = db;
        this.connection = db.getConnection();
        this.deviceTasks = new SQLiteTaskRepository(db);
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    public record Candidate(
            int id,
            UUID taskUuid,
            String title,
            boolean done,
            String blockedReason,
            boolean invalidCreatedAt,
            Task snapshot,
            Integer nextOccurrenceId,
            Integer parentId) {
        public Candidate(int id, UUID taskUuid, String title, boolean done, String blockedReason, Task snapshot) {
            this(id, taskUuid, title, done, blockedReason,
                    INVALID_CREATED_AT.equals(blockedReason), snapshot, null, null);
        }

        public boolean isBroken() {
            return blockedReason != null && !blockedReason.isBlank();
        }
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

    public static String normalizeOrigin(String origin) {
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

    public void setCreatedAtToNow(int taskId) {
        db.write(() -> {
            String now = LocalDateTime.now(clock).toString();
            String sql = """
                    UPDATE task_rows SET created_at = ?
                    WHERE id = ? AND sync_account_id IS NULL AND hidden = 0
                    """;
            try (PreparedStatement ps = connection.prepareStatement(sql)) {
                ps.setString(1, now);
                ps.setInt(2, taskId);
                requireOneRow(ps.executeUpdate());
                return null;
            } catch (SQLException e) {
                throw storageFailure(e);
            }
        });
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
                String rawDate = result.getString("due_date");
                String rawCreatedAt = result.getString("created_at");
                boolean invalidCreatedAt = isInvalidCreatedAt(rawCreatedAt);
                candidates.add(new Candidate(
                        task.id(),
                        task.syncId(),
                        task.title(),
                        task.done(),
                        blockReason(task, rawDate, rawCreatedAt),
                        invalidCreatedAt,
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

    public static List<RecurringPair> findRecurringPairs(List<Candidate> candidates) {
        Map<Integer, Candidate> byId = new HashMap<>();
        for (Candidate candidate : candidates) {
            byId.put(candidate.id(), candidate);
        }
        List<RecurringPair> pairs = new ArrayList<>();
        for (Candidate candidate : candidates) {
            if (candidate.nextOccurrenceId() != null && candidate.snapshot().recurrence() != Recurrence.NONE) {
                Candidate next = byId.get(candidate.nextOccurrenceId());
                if (next != null) {
                    pairs.add(new RecurringPair(candidate, next));
                }
            }
        }
        return List.copyOf(pairs);
    }

    public void link(long accountId, List<Candidate> confirmed) {
        Objects.requireNonNull(confirmed, "confirmed");
        db.write(() -> {
            requireAccount(accountId);
            List<Candidate> current = readCandidates();
            Set<Integer> seenIds = new HashSet<>();
            List<Candidate> expected = new ArrayList<>(confirmed.size());
            for (Candidate candidate : confirmed) {
                if (!seenIds.add(candidate.id())) {
                    throw new IllegalStateException("The local tasks changed. Refresh and try again.");
                }
                expected.add(candidate);
            }
            expected.sort(Comparator.comparingInt(Candidate::id));
            if (!current.equals(expected)) {
                throw new IllegalStateException("The local tasks changed. Refresh and try again.");
            }
            for (Candidate candidate : current) {
                if (candidate.isBroken()) {
                    throw new IllegalStateException(
                            "Fix or delete all broken tasks before linking: " + candidate.blockedReason());
                }
            }
            List<RecurringPair> pairs = findRecurringPairs(current);
            Set<Integer> pairedParentIds = new HashSet<>();
            for (RecurringPair pair : pairs) {
                pairedParentIds.add(pair.parent().id());
            }
            for (Candidate candidate : current) {
                boolean stopRepeating = pairedParentIds.contains(candidate.id());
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
                UPDATE task_rows SET sync_account_id = ?, upload_block_reason = NULL, recurrence = ?
                WHERE id = ? AND sync_id = ? AND sync_account_id IS NULL AND hidden = 0
                """;
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setLong(1, accountId);
            ps.setString(2, toLink.recurrence().name());
            ps.setInt(3, candidate.id());
            ps.setString(4, candidate.taskUuid().toString());
            requireOneRow(ps.executeUpdate());
            SQLiteOutbox.enqueue(db, accountId, "POST", toLink);
        } catch (SQLException e) {
            throw storageFailure(e);
        }
    }

    private static boolean isInvalidCreatedAt(String rawCreatedAt) {
        if (rawCreatedAt == null) {
            return true;
        }
        try {
            LocalDateTime.parse(rawCreatedAt);
            return false;
        } catch (DateTimeParseException e) {
            return true;
        }
    }

    static String blockReason(Task task, String rawDate, String rawCreatedAt) {
        StringJoiner reasons = new StringJoiner(" ");
        if (isInvalidCreatedAt(rawCreatedAt)) {
            reasons.add(INVALID_CREATED_AT);
        }
        if (rawDate != null) {
            try {
                LocalDate.parse(rawDate);
            } catch (DateTimeParseException e) {
                reasons.add(INVALID_DUE_DATE);
            }
        }
        if (hasUnsupportedDueDate(task)) {
            reasons.add(UNSUPPORTED_DATE);
        }
        try {
            checkTitle(task.title());
        } catch (IllegalArgumentException e) {
            reasons.add(INVALID_TITLE);
        }
        return reasons.length() == 0 ? null : reasons.toString();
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
