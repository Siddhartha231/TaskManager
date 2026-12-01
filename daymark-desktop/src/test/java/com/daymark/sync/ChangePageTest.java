package com.daymark.sync;

import com.daymark.domain.SuccessorIds;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

import static com.daymark.sync.ServerTaskSnapshotTest.liveTask;
import static com.daymark.sync.ServerTaskSnapshotTest.tombstone;
import static org.junit.jupiter.api.Assertions.*;

class ChangePageTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final UUID PARENT = UUID.fromString("16e7a8dd-2166-4c2f-b2f4-dcb8060e6908");
    private static final UUID SUCCESSOR = SuccessorIds.forParent(PARENT);

    @Test
    void decodesTheServerWirePageAndKeepsARecurringPairInOneEvent() {
        ObjectNode parent = liveTask(PARENT, 9).put("done", true).put("recurrence", "DAILY");
        ObjectNode successor = liveTask(SUCCESSOR, 9).put("recurrence", "DAILY");
        var wire = page("opaque-next", true, event("9", change("upsert", parent), change("upsert", successor)),
                event("10", change("delete", tombstone(PARENT, 10))));
        var page = ChangePage.decode(wire.toString().getBytes(StandardCharsets.UTF_8), "opaque-before");
        assertTrue(page.hasMore());
        assertEquals("opaque-next", page.nextCursor());
        assertEquals(9L, page.events().getFirst().version());
        var changes = page.events().getFirst().changes();
        assertEquals(PARENT, changes.getFirst().snapshot().taskUuid());
        assertEquals(SUCCESSOR, changes.getLast().snapshot().taskUuid());
        assertEquals(ChangeEvent.Kind.DELETE, page.events().getLast().changes().getFirst().kind());
    }

    @Test
    void rejectsUnknownKindsMissingFieldsAndInvalidChangeShapes() {
        ObjectNode change = change("upsert", liveTask(PARENT, 1));
        for (ObjectNode event : new ObjectNode[]{
                event("1", change("merge", liveTask(PARENT, 1))),
                event("1", change("delete", liveTask(PARENT, 1))),
                event("1", change("upsert", tombstone(PARENT, 1))),
                event("1", change("upsert", liveTask(PARENT, 2))),
                event("1", JSON.createObjectNode().put("kind", "upsert")),
                event("1"), event("0", change), event("1", change).put("version", 1),
                JSON.createObjectNode().put("version", "1")
        }) {
            assertThrows(IllegalArgumentException.class, () -> ChangePage.decode(page("next", false, event), null),
                    event::toString);
        }

        for (String field : new String[]{"events", "next_cursor", "has_more"}) {
            ObjectNode wire = page("next", false);
            wire.remove(field);
            assertThrows(IllegalArgumentException.class, () -> ChangePage.decode(wire, null));
        }
        assertThrows(IllegalArgumentException.class,
                () -> ChangePage.decode(page("next", false).put("has_more", "false"), null));
    }

    @Test
    void rejectsSplitRecurringVersionsAndUnrelatedTasksInOneEvent() {
        ObjectNode parent = change("upsert", liveTask(PARENT, 1).put("done", true).put("recurrence", "DAILY"));
        ObjectNode unrelated = change("upsert", liveTask(UUID.randomUUID(), 1).put("recurrence", "DAILY"));
        ObjectNode wrongVersion = change("upsert", liveTask(SUCCESSOR, 2).put("recurrence", "DAILY"));
        ObjectNode valid = change("upsert", liveTask(SUCCESSOR, 1).put("recurrence", "DAILY"));
        for (ObjectNode entry : new ObjectNode[]{event("1", parent, unrelated), event("1", parent, wrongVersion),
                event("1", parent, valid, unrelated)}) {
            assertThrows(IllegalArgumentException.class, () -> ChangePage.decode(page("next", false, entry), null));
        }
    }

    @Test
    void requiresIncreasingEventVersionsAndCursorProgress() {
        ObjectNode one = event("1", change("upsert", liveTask(PARENT, 1)));
        ObjectNode two = event("2", change("upsert", liveTask(PARENT, 2)));
        assertThrows(IllegalArgumentException.class, () -> ChangePage.decode(page("next", false, two, one), null));
        assertThrows(IllegalArgumentException.class, () -> ChangePage.decode(page("next", false, one, one), null));
        assertThrows(IllegalArgumentException.class, () -> ChangePage.decode(page("same", true, one), "same"));
        assertThrows(IllegalArgumentException.class, () -> ChangePage.decode(page("same", false, one), "same"));
        assertThrows(IllegalArgumentException.class, () -> ChangePage.decode(page("next", true), "same"));
        assertThrows(IllegalArgumentException.class, () -> ChangePage.decode(page("next", false), "same"));
        assertThrows(IllegalArgumentException.class, () -> ChangePage.decode(page("", false), null));
        assertEquals("zero", ChangePage.decode(page("zero", false), null).nextCursor());
        assertEquals("same", ChangePage.decode(page("same", false), "same").nextCursor());
    }

    private static ObjectNode page(String cursor, boolean more, ObjectNode... events) {
        ObjectNode object = JSON.createObjectNode().put("next_cursor", cursor).put("has_more", more);
        var entries = object.putArray("events");
        for (ObjectNode event : events) entries.add(event);
        return object;
    }

    private static ObjectNode event(String version, ObjectNode... changes) {
        ObjectNode object = JSON.createObjectNode().put("version", version);
        var entries = object.putArray("changes");
        for (ObjectNode change : changes) entries.add(change);
        return object;
    }

    private static ObjectNode change(String kind, ObjectNode task) {
        return JSON.createObjectNode().put("kind", kind).set("task", task);
    }
}
