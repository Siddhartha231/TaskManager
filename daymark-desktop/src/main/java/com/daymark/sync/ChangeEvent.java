package com.daymark.sync;

import com.daymark.domain.Recurrence;
import com.daymark.domain.SuccessorIds;
import com.daymark.domain.Task;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** The complete set of task changes committed at one server version. */
public record ChangeEvent(long version, List<Change> changes) {
    public enum Kind { UPSERT, DELETE }

    public record Change(Kind kind, ServerTaskSnapshot snapshot) {
        public Change {
            Objects.requireNonNull(kind);
            Objects.requireNonNull(snapshot);
            if ((kind == Kind.DELETE) != snapshot.isTombstone()) {
                throw new IllegalArgumentException("Change kind does not match task snapshot");
            }
        }
    }

    public ChangeEvent {
        changes = List.copyOf(changes);
        if (version <= 0 || changes.isEmpty() || changes.size() > 2) {
            throw new IllegalArgumentException("Invalid change event");
        }
        for (Change change : changes) {
            if (change.snapshot().version() != version) {
                throw new IllegalArgumentException("Task version does not match its event version");
            }
        }
        if (changes.size() == 2) {
            Task parent = changes.getFirst().snapshot().task();
            Task successor = changes.getLast().snapshot().task();
            if (parent == null || successor == null || !parent.done() || successor.done()
                    || parent.recurrence() == Recurrence.NONE || parent.recurrence() != successor.recurrence()
                    || !SuccessorIds.forParent(parent.syncId()).equals(successor.syncId())) {
                throw new IllegalArgumentException("Invalid recurring completion event");
            }
        }
    }

    static ChangeEvent decode(JsonNode event) {
        JsonNode entries = event.path("changes");
        if (!entries.isArray() || entries.isEmpty() || entries.size() > 2) {
            throw new IllegalArgumentException("Invalid event changes");
        }
        List<Change> changes = new ArrayList<>(entries.size());
        for (JsonNode entry : entries) {
            Kind kind = switch (ServerTaskSnapshot.requiredString(entry, "kind")) {
                case "upsert" -> Kind.UPSERT;
                case "delete" -> Kind.DELETE;
                default -> throw new IllegalArgumentException("Unknown change kind");
            };
            changes.add(new Change(kind, ServerTaskSnapshot.decode(entry.path("task"), null)));
        }
        return new ChangeEvent(ServerTaskSnapshot.positiveVersion(event), changes);
    }
}
