package com.daymark.server;

import com.daymark.domain.Priority;
import com.daymark.domain.Recurrence;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.core.json.JsonWriteFeature;
import tools.jackson.databind.ObjectWriter;
import tools.jackson.databind.json.JsonMapper;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

@Repository
class PostgresTaskRepository implements TaskRepository, ChangeRepository {
    record Receipt(String method, UUID target, byte[] fingerprint, int status, byte[] body) { }

    private final JdbcClient jdbc;
    private final JsonMapper json;
    private final ObjectWriter taskText;

    PostgresTaskRepository(JdbcClient jdbc, JsonMapper json) {
        this.jdbc = Objects.requireNonNull(jdbc);
        this.json = Objects.requireNonNull(json);
        this.taskText = json.writer().with(JsonWriteFeature.ESCAPE_NON_ASCII);
    }

    @Override
    public List<TaskEntry> findLiveAfter(UUID account, UUID after, int maximum) {
        Objects.requireNonNull(account);
        positive(maximum);
        var query = jdbc.sql("""
                SELECT *, CASE WHEN isfinite(due_date) THEN due_date - DATE '1970-01-01' END AS due_epoch_day,
                due_date::text AS due_date_text
                FROM tasks WHERE account_id = :account AND deleted_at IS NULL
                AND (CAST(:after AS uuid) IS NULL OR task_id > CAST(:after AS uuid)) ORDER BY task_id LIMIT :maximum
                """).param("account", account).param("after", after, java.sql.Types.OTHER).param("maximum", maximum);
        return query.query(this::task).list();
    }

    Optional<TaskEntry> find(UUID account, UUID id) {
        return jdbc.sql("""
                SELECT *, CASE WHEN isfinite(due_date) THEN due_date - DATE '1970-01-01' END AS due_epoch_day,
                due_date::text AS due_date_text
                FROM tasks WHERE account_id = :account AND task_id = :id
                """)
                .param("account", Objects.requireNonNull(account)).param("id", Objects.requireNonNull(id))
                .query(this::task).optional();
    }

    void lockAccount(UUID account) {
        Objects.requireNonNull(account);
        jdbc.sql("INSERT INTO account_change_counters(account_id) VALUES (:account) ON CONFLICT DO NOTHING")
                .param("account", account).update();
        jdbc.sql("SELECT last_version FROM account_change_counters WHERE account_id = :account FOR UPDATE")
                .param("account", account).query(Long.class).single();
    }

    long advanceVersion(UUID account) {
        return jdbc.sql("UPDATE account_change_counters SET last_version = last_version + 1 WHERE account_id = :account RETURNING last_version")
                .param("account", Objects.requireNonNull(account)).query(Long.class).single();
    }

    boolean hasSuccessor(UUID account, UUID parent) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM tasks WHERE account_id = :account AND parent_id = :parent)")
                .param("account", Objects.requireNonNull(account)).param("parent", Objects.requireNonNull(parent))
                .query(Boolean.class).single();
    }

    void insert(TaskEntry task, UUID parentNullable) {
        Objects.requireNonNull(task);
        int count = values(jdbc.sql("""
                INSERT INTO tasks(account_id,task_id,title_json,description_json,due_date,priority,recurrence,done,created_at,updated_at,deleted_at,version,parent_id)
                VALUES (:account,:id,:title,:description,:due,:priority,:recurrence,:done,:created,:updated,:deleted,:version,:parent)
                """), task).param("created", task.createdAt().toString()).param("parent", parentNullable, java.sql.Types.OTHER).update();
        requireOne(count);
    }

    void update(TaskEntry task) {
        Objects.requireNonNull(task);
        int count = values(jdbc.sql("""
                UPDATE tasks SET title_json=:title, description_json=:description, due_date=:due,
                priority=:priority, recurrence=:recurrence, done=:done, updated_at=:updated,
                deleted_at=:deleted, version=:version WHERE account_id=:account AND task_id=:id
                """), task).update();
        requireOne(count);
    }

    void markDeleted(UUID account, UUID id, Instant deletedAt, long version) {
        requireOne(jdbc.sql("""
                UPDATE tasks SET updated_at=:deleted, deleted_at=:deleted, version=:version
                WHERE account_id=:account AND task_id=:id
                """).param("account", Objects.requireNonNull(account)).param("id", Objects.requireNonNull(id))
                .param("deleted", Objects.requireNonNull(deletedAt).atOffset(ZoneOffset.UTC))
                .param("version", version).update());
    }

    Optional<Receipt> findReceipt(UUID account, UUID operation) {
        return jdbc.sql("SELECT method,target_id,fingerprint,status,body FROM operation_receipts WHERE account_id=:account AND operation_id=:operation")
                .param("account", Objects.requireNonNull(account)).param("operation", Objects.requireNonNull(operation))
                .query((rs, row) -> new Receipt(rs.getString(1), rs.getObject(2, UUID.class), rs.getBytes(3), rs.getInt(4), rs.getBytes(5))).optional();
    }

    void storeReceipt(UUID account, UUID operation, Receipt receipt, Long eventVersionNullable) {
        Objects.requireNonNull(receipt);
        if (Objects.requireNonNull(receipt.fingerprint()).length != 33) throw new IllegalArgumentException("Fingerprint must contain a version byte and 32 hash bytes");
        requireOne(jdbc.sql("""
                INSERT INTO operation_receipts(account_id,operation_id,method,target_id,fingerprint,status,body,event_version)
                VALUES (:account,:operation,:method,:target,:fingerprint,:status,:body,:version)
                """).param("account", Objects.requireNonNull(account)).param("operation", Objects.requireNonNull(operation))
                .param("method", Objects.requireNonNull(receipt.method())).param("target", Objects.requireNonNull(receipt.target()))
                .param("fingerprint", receipt.fingerprint()).param("status", receipt.status()).param("body", Objects.requireNonNull(receipt.body()))
                .param("version", eventVersionNullable, java.sql.Types.BIGINT).update());
    }

    void appendEvent(UUID account, long version, String changesJson) {
        requireOne(jdbc.sql("INSERT INTO change_events(account_id,version,changes) VALUES (:account,:version,CAST(:changes AS json))")
                .param("account", Objects.requireNonNull(account)).param("version", version)
                .param("changes", Objects.requireNonNull(changesJson)).update());
    }

    @Override
    public List<ChangeRepository.Event> findEventsAfter(UUID account, long after, int maximum) {
        positive(maximum);
        return jdbc.sql("SELECT version,changes::text FROM change_events WHERE account_id=:account AND version>:after ORDER BY version LIMIT :maximum")
                .param("account", Objects.requireNonNull(account)).param("after", after).param("maximum", maximum)
                .query((rs, row) -> new ChangeRepository.Event(rs.getLong(1), rs.getString(2))).list();
    }

    private JdbcClient.StatementSpec values(JdbcClient.StatementSpec s, TaskEntry t) {
        return s.param("account", Objects.requireNonNull(t.accountId())).param("id", Objects.requireNonNull(t.id()))
                .param("title", taskText.writeValueAsString(Objects.requireNonNull(t.title())))
                .param("description", t.description() == null ? null : taskText.writeValueAsString(t.description()), java.sql.Types.VARCHAR)
                .param("due", t.dueDate(), java.sql.Types.DATE).param("priority", Objects.requireNonNull(t.priority()).name())
                .param("recurrence", Objects.requireNonNull(t.recurrence()).name()).param("done", t.done())
                .param("updated", Objects.requireNonNull(t.updatedAt()).atOffset(ZoneOffset.UTC))
                .param("deleted", t.deletedAt() == null ? null : t.deletedAt().atOffset(ZoneOffset.UTC), java.sql.Types.TIMESTAMP_WITH_TIMEZONE)
                .param("version", t.version());
    }

    private TaskEntry task(ResultSet rs, int row) throws SQLException {
        String description = rs.getString("description_json");
        OffsetDateTime deleted = rs.getObject("deleted_at", OffsetDateTime.class);
        // Read the day number to avoid pgJDBC's text-date conversion of legacy BCE leap dates.
        Integer dueEpochDay = rs.getObject("due_epoch_day", Integer.class);
        LocalDate dueDate = dueEpochDay != null ? LocalDate.ofEpochDay(dueEpochDay) : switch (rs.getString("due_date_text")) {
            case null -> null;
            case "infinity" -> LocalDate.MAX;
            case "-infinity" -> LocalDate.MIN;
            default -> throw new SQLException("Expected an infinite or null PostgreSQL due date");
        };
        return new TaskEntry(rs.getObject("account_id", UUID.class), rs.getObject("task_id", UUID.class),
                json.readValue(rs.getString("title_json"), String.class), description == null ? null : json.readValue(description, String.class),
                dueDate,
                Priority.valueOf(rs.getString("priority")), Recurrence.valueOf(rs.getString("recurrence")),
                rs.getBoolean("done"), LocalDateTime.parse(rs.getString("created_at")), rs.getObject("updated_at", OffsetDateTime.class).toInstant(),
                deleted == null ? null : deleted.toInstant(), rs.getLong("version"));
    }

    private static void positive(int maximum) {
        if (maximum <= 0) throw new IllegalArgumentException("maximum must be positive");
    }

    private static void requireOne(int count) {
        if (count != 1) throw new IllegalStateException("Expected exactly one affected row, got " + count);
    }
}
