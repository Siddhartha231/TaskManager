package com.daymark.server;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.time.format.DateTimeFormatter;

@JsonInclude(JsonInclude.Include.ALWAYS)
record TaskView(String id, String title, String description, @JsonProperty("due_date") String dueDate,
                String priority, String recurrence, boolean done,
                @JsonProperty("created_at") String createdAt, @JsonProperty("updated_at") String updatedAt,
                @JsonProperty("deleted_at") String deletedAt, String version) {
    static TaskView from(TaskEntry task) {
        return new TaskView(task.id().toString(), task.title(), task.description(),
                task.dueDate() == null ? null : task.dueDate().toString(), task.priority().name(),
                task.recurrence().name(), task.done(), DateTimeFormatter.ISO_LOCAL_DATE_TIME.format(task.createdAt()),
                task.updatedAt().toString(), null, Long.toString(task.version()));
    }
}

record TombstoneView(String id, @JsonProperty("updated_at") String updatedAt,
                     @JsonProperty("deleted_at") String deletedAt, String version) {
    static TombstoneView from(TaskEntry task) {
        return new TombstoneView(task.id().toString(), task.updatedAt().toString(), task.deletedAt().toString(),
                Long.toString(task.version()));
    }
}
