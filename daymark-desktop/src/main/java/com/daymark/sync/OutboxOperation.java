package com.daymark.sync;

import com.daymark.domain.SyncLimits;
import com.daymark.domain.Task;
import com.daymark.domain.TaskValidation;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** Immutable, normalized request snapshot stored for retry-safe task synchronization. */
public record OutboxOperation(UUID operationUuid, UUID taskUuid, String method,
                              String requestPath, String body, int formatVersion) {
    public static final int CURRENT_FORMAT_VERSION = 1;
    private static final ObjectMapper JSON = new ObjectMapper();

    public OutboxOperation {
        Objects.requireNonNull(operationUuid, "operationUuid");
        Objects.requireNonNull(taskUuid, "taskUuid");
        Objects.requireNonNull(method, "method");
        Objects.requireNonNull(requestPath, "requestPath");
        Objects.requireNonNull(body, "body");
        if (formatVersion != CURRENT_FORMAT_VERSION) {
            throw new IllegalArgumentException("Unsupported outbox format version: " + formatVersion);
        }
        int bodyBytes = body.getBytes(StandardCharsets.UTF_8).length;
        if (bodyBytes > SyncLimits.MAX_REQUEST_BYTES) {
            throw new IllegalArgumentException("Task sync payload exceeds the 2 MiB limit ("
                    + bodyBytes + " bytes > " + SyncLimits.MAX_REQUEST_BYTES + " bytes).");
        }
    }

    /** Builds a fresh create, replacement, or delete operation from the task's current values. */
    public static OutboxOperation fromTask(String method, Task task) {
        return fromTask(method, task, null);
    }

    /**
     * Like {@link #fromTask(String, Task)}, adding {@code completion_local_date} to a PUT that marks a
     * task done, so the server derives a recurring successor from the user's local date.
     */
    public static OutboxOperation fromTask(String method, Task task, LocalDate completionLocalDate) {
        Objects.requireNonNull(task, "task");
        String normalizedMethod = Objects.requireNonNull(method, "method").trim().toUpperCase(Locale.ROOT);
        if (!normalizedMethod.equals("POST") && !normalizedMethod.equals("PUT")
                && !normalizedMethod.equals("DELETE")) {
            throw new IllegalArgumentException("Outbox method must be POST, PUT, or DELETE");
        }
        UUID taskUuid = task.syncId();
        String path = normalizedMethod.equals("POST") ? "/api/v1/tasks" : "/api/v1/tasks/" + taskUuid;
        String body = "";
        if (!normalizedMethod.equals("DELETE")) {
            String title = TaskValidation.checkTitle(task.title());
            String description = TaskValidation.cleanDescription(task.description());
            TaskValidation.checkDueDate(task.dueDate());
            Objects.requireNonNull(task.priority(), "priority");
            Objects.requireNonNull(task.recurrence(), "recurrence");
            if (normalizedMethod.equals("POST")) {
                TaskValidation.checkCreatedAt(task.createdAt());
            }
            if (normalizedMethod.equals("POST")) {
                Map<String, Object> values = new LinkedHashMap<>();
                values.put("id", taskUuid.toString());
                values.put("created_at", task.createdAt().toString());
                values.put("title", title);
                values.put("description", description);
                values.put("due_date", task.dueDate() == null ? null : task.dueDate().toString());
                values.put("priority", task.priority().name());
                values.put("recurrence", task.recurrence().name());
                values.put("done", task.done());
                body = encode(values);
            } else {
                Map<String, Object> values = new LinkedHashMap<>();
                values.put("title", title);
                values.put("description", description);
                values.put("due_date", task.dueDate() == null ? null : task.dueDate().toString());
                values.put("priority", task.priority().name());
                values.put("recurrence", task.recurrence().name());
                values.put("done", task.done());
                if (completionLocalDate != null) {
                    if (!task.done()) {
                        throw new IllegalArgumentException("Only a completion carries completion_local_date");
                    }
                    values.put("completion_local_date", completionLocalDate.toString());
                }
                body = encode(values);
            }
        }
        return new OutboxOperation(UUID.randomUUID(), taskUuid, normalizedMethod, path,
                body, CURRENT_FORMAT_VERSION);
    }

    /** Overlays a stored POST or PUT on the current projected task. DELETE carries no task fields. */
    public static Task projectWrite(String method, UUID taskUuid, int formatVersion, byte[] body, Task base) {
        if (formatVersion != CURRENT_FORMAT_VERSION || !(method.equals("POST") || method.equals("PUT"))) {
            throw new IllegalStateException("Unsupported outbox write");
        }
        if (base == null && method.equals("PUT")) {
            throw new IllegalStateException("Outbox update has no task to project");
        }
        JsonNode node = ServerTaskSnapshot.JSON.readTree(body);
        LocalDateTime createdAt = base == null
                ? LocalDateTime.parse(ServerTaskSnapshot.requiredString(node, "created_at")) : base.createdAt();
        return ServerTaskSnapshot.readLiveTask(node, taskUuid, createdAt);
    }

    private static String encode(Map<String, Object> values) {
        try {
            return JSON.writeValueAsString(values);
        } catch (JacksonException e) {
            throw new IllegalStateException("Could not serialize task sync operation", e);
        }
    }
}
