package com.daymark.persistence;

import com.daymark.domain.Priority;
import com.daymark.domain.Recurrence;
import com.daymark.domain.Task;
import com.daymark.sync.ChangeEvent;
import com.daymark.sync.ChangePage;
import com.daymark.sync.ServerTaskSnapshot;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

final class SyncStorageFixtures {
    private static final String TIME = "2026-12-01T00:00:00Z";
    private static final ObjectMapper JSON = new ObjectMapper();

    private SyncStorageFixtures() { }

    static Task task(UUID id, String title) {
        return new Task(0, title, null, null, Priority.MEDIUM, false,
                LocalDateTime.of(2026, 1, 1, 0, 0), Recurrence.NONE, id);
    }

    static ServerTaskSnapshot live(Task task, long version) {
        var json = JSON.createObjectNode();
        json.put("id", task.syncId().toString());
        json.put("title", task.title());
        json.put("description", task.description());
        json.put("due_date", task.dueDate() == null ? null : task.dueDate().toString());
        json.put("priority", task.priority().name());
        json.put("recurrence", task.recurrence().name());
        json.put("done", task.done());
        json.put("created_at", task.createdAt().toString());
        json.put("updated_at", TIME);
        json.putNull("deleted_at");
        json.put("version", Long.toString(version));
        return ServerTaskSnapshot.decode(json, task.syncId());
    }

    static ServerTaskSnapshot tombstone(UUID taskUuid, long version) {
        return ServerTaskSnapshot.decode("""
                {"id":"%s","version":"%s","updated_at":"%s","deleted_at":"%s"}
                """.formatted(taskUuid, version, TIME, TIME), taskUuid);
    }

    static ChangePage page(String nextCursor, ChangeEvent... events) {
        return new ChangePage(List.of(events), nextCursor, false);
    }

    static ChangeEvent event(ServerTaskSnapshot... snapshots) {
        return new ChangeEvent(snapshots[0].version(), List.of(snapshots).stream()
                .map(snapshot -> new ChangeEvent.Change(
                        snapshot.isTombstone() ? ChangeEvent.Kind.DELETE : ChangeEvent.Kind.UPSERT, snapshot))
                .toList());
    }
}
