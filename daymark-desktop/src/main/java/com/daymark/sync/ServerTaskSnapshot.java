package com.daymark.sync;

import com.daymark.domain.Priority;
import com.daymark.domain.Recurrence;
import com.daymark.domain.Task;
import com.daymark.domain.TaskValidation;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.UUID;

/** A validated live task or tombstone from a receipt or the change feed. */
public final class ServerTaskSnapshot {
    static final ObjectReader JSON = JsonMapper.builder().build().reader()
            .with(StreamReadFeature.STRICT_DUPLICATE_DETECTION).with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private final UUID taskUuid;
    private final long version;
    private final String updatedAt;
    private final String deletedAt;
    private final Task task;
    private final String taskJson;

    private ServerTaskSnapshot(UUID taskUuid, long version, String updatedAt, String deletedAt,
                               Task task, String taskJson) {
        this.taskUuid = taskUuid;
        this.version = version;
        this.updatedAt = updatedAt;
        this.deletedAt = deletedAt;
        this.task = task;
        this.taskJson = taskJson;
    }

    public UUID taskUuid() { return taskUuid; }
    public long version() { return version; }
    public String updatedAt() { return updatedAt; }
    public String deletedAt() { return deletedAt; }
    public Task task() { return task; }
    public String taskJson() { return taskJson; }
    public boolean isTombstone() { return deletedAt != null; }

    public static ServerTaskSnapshot decode(String json, UUID expectedId) {
        return decode(JSON.readTree(json), expectedId, json);
    }

    public static ServerTaskSnapshot decode(byte[] json, UUID expectedId) {
        return decode(JSON.readTree(json), expectedId, new String(json, StandardCharsets.UTF_8));
    }

    public static ServerTaskSnapshot decode(JsonNode node, UUID expectedId) {
        return decode(node, expectedId, null);
    }

    private static ServerTaskSnapshot decode(JsonNode node, UUID expectedId, String rawJson) {
        String idText = requiredString(node, "id");
        UUID id = UUID.fromString(idText);
        if (!id.toString().equals(idText) || (expectedId != null && !expectedId.equals(id))) {
            throw new IllegalArgumentException("Invalid server task ID");
        }
        long version = positiveVersion(node);
        String updated = requiredString(node, "updated_at");
        String deleted = nullableString(node, "deleted_at");
        try {
            Instant.parse(updated);
            Task task = null;
            if (deleted != null) {
                Instant.parse(deleted);
            } else {
                task = readLiveTask(node, id, LocalDateTime.parse(requiredString(node, "created_at")));
                TaskValidation.checkTitle(task.title());
            }
            return new ServerTaskSnapshot(id, version, updated, deleted, task,
                    rawJson == null ? node.toString() : rawJson);
        } catch (DateTimeParseException invalid) {
            throw new IllegalArgumentException("Invalid server task date or timestamp", invalid);
        }
    }

    static Task readLiveTask(JsonNode node, UUID id, LocalDateTime createdAt) {
        if (!node.path("done").isBoolean()) {
            throw new IllegalArgumentException("Invalid task field: done");
        }
        String due = nullableString(node, "due_date");
        return new Task(0, requiredString(node, "title"), nullableString(node, "description"),
                due == null ? null : LocalDate.parse(due), Priority.valueOf(requiredString(node, "priority")),
                node.path("done").booleanValue(), createdAt, Recurrence.valueOf(requiredString(node, "recurrence")), id);
    }

    static long positiveVersion(JsonNode node) {
        String value = requiredString(node, "version");
        if (!value.matches("[1-9][0-9]*")) {
            throw new IllegalArgumentException("Invalid change version");
        }
        return Long.parseLong(value);
    }

    static String requiredString(JsonNode node, String key) {
        JsonNode value = node.path(key);
        if (!value.isString()) {
            throw new IllegalArgumentException("Invalid or missing field: " + key);
        }
        return value.stringValue();
    }

    private static String nullableString(JsonNode node, String key) {
        return node.path(key).isNull() ? null : requiredString(node, key);
    }
}
