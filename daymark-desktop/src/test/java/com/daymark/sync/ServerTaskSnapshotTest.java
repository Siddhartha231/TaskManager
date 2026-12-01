package com.daymark.sync;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class ServerTaskSnapshotTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final UUID ID = UUID.fromString("16e7a8dd-2166-4c2f-b2f4-dcb8060e6908");
    private static final String TIME = "2026-12-01T00:00:00Z";

    @ParameterizedTest
    @ValueSource(strings = {"0000-12-31", "0001-01-01", "+10000-01-01", "+999999999-12-31", "-999999999-01-01"})
    void acceptsHistoricalDatesAndKeepsCreationHistory(String dueDate) {
        ObjectNode json = liveTask(ID, 41);
        json.put("due_date", dueDate);
        json.put("created_at", "-0001-02-03T04:05:06");
        ServerTaskSnapshot snapshot = ServerTaskSnapshot.decode(json, ID);
        assertFalse(snapshot.isTombstone());
        assertEquals(41, snapshot.version());
        assertEquals(LocalDate.parse(dueDate), snapshot.task().dueDate());
        assertEquals(LocalDateTime.of(-1, 2, 3, 4, 5, 6), snapshot.task().createdAt());
    }

    @Test
    void acceptsTheMinimalTombstoneAndLargestServerVersion() {
        var snapshot = ServerTaskSnapshot.decode(tombstone(ID, Long.MAX_VALUE).toString(), ID);
        assertEquals(ID, snapshot.taskUuid());
        assertTrue(snapshot.isTombstone());
        assertNull(snapshot.task());
        assertEquals(TIME, snapshot.deletedAt());
        assertEquals(Long.MAX_VALUE, snapshot.version());
    }

    @ParameterizedTest
    @ValueSource(strings = {"id", "title", "description", "due_date", "priority", "recurrence", "done",
            "created_at", "updated_at", "deleted_at", "version"})
    void rejectsMissingRequiredFields(String field) {
        ObjectNode json = liveTask(ID, 1);
        json.remove(field);
        assertThrows(IllegalArgumentException.class, () -> ServerTaskSnapshot.decode(json, ID));
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "1.5", "NaN", "+1", "9223372036854775808"})
    void rejectsInvalidVersionStrings(String value) {
        ObjectNode json = liveTask(ID, 1).put("version", value);
        assertThrows(IllegalArgumentException.class, () -> ServerTaskSnapshot.decode(json, ID));
    }

    @Test
    void rejectsWrongTypesMalformedDatesAndMismatchedIds() {
        for (ObjectNode invalid : new ObjectNode[]{
                liveTask(ID, 1).put("id", "1-2-3-4-5"),
                liveTask(ID, 1).put("id", UUID.randomUUID().toString()),
                liveTask(ID, 1).put("version", 1),
                liveTask(ID, 1).put("done", "false"),
                liveTask(ID, 1).put("description", 1),
                liveTask(ID, 1).put("due_date", false),
                liveTask(ID, 1).put("due_date", "2026-02-30"),
                liveTask(ID, 1).put("created_at", "2026-01-01T00:00:00Z"),
                liveTask(ID, 1).put("created_at", "invalid"),
                liveTask(ID, 1).put("updated_at", "2026-12-01T00:00:00"),
                liveTask(ID, 1).put("priority", "medium"),
                liveTask(ID, 1).put("recurrence", "once"),
                tombstone(ID, 1).put("deleted_at", "invalid"),
                tombstone(ID, 1).putNull("deleted_at")
        }) {
            assertThrows(IllegalArgumentException.class, () -> ServerTaskSnapshot.decode(invalid, ID),
                    invalid::toString);
        }
    }

    static ObjectNode liveTask(UUID id, long version) {
        return JSON.createObjectNode()
                .put("id", id.toString())
                .put("title", "Task")
                .putNull("description")
                .putNull("due_date")
                .put("priority", "MEDIUM")
                .put("recurrence", "NONE")
                .put("done", false)
                .put("created_at", "2026-01-01T00:00:00")
                .put("updated_at", TIME)
                .putNull("deleted_at")
                .put("version", Long.toString(version));
    }

    static ObjectNode tombstone(UUID id, long version) {
        return JSON.createObjectNode()
                .put("id", id.toString())
                .put("updated_at", TIME)
                .put("deleted_at", TIME)
                .put("version", Long.toString(version));
    }
}
