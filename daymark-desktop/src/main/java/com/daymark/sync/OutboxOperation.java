package com.daymark.sync;

import com.daymark.domain.Task;
import com.daymark.domain.TaskValidation;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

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
    }

    /** Builds a fresh create, replacement, or delete operation from the task's current values. */
    public static OutboxOperation fromTask(String method, Task task) {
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
            if (normalizedMethod.equals("POST") && task.createdAt() == null) {
                throw new IllegalArgumentException("createdAt cannot be null");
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
                body = encode(values);
            }
        }
        return new OutboxOperation(UUID.randomUUID(), taskUuid, normalizedMethod, path,
                body, CURRENT_FORMAT_VERSION);
    }

    private static String encode(Map<String, Object> values) {
        try {
            return JSON.writeValueAsString(values);
        } catch (JacksonException e) {
            throw new IllegalStateException("Could not serialize task sync operation", e);
        }
    }
}
