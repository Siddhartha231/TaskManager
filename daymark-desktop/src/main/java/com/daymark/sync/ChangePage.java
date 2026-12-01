package com.daymark.sync;

import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;

/** One immutable server page. Cursor tokens are opaque to the desktop. */
public record ChangePage(List<ChangeEvent> events, String nextCursor, boolean hasMore) {
    public ChangePage {
        events = List.copyOf(events);
        if (nextCursor == null || nextCursor.isBlank() || (events.isEmpty() && hasMore)) {
            throw new IllegalArgumentException("Invalid change page cursor");
        }
        long previous = 0;
        for (ChangeEvent event : events) {
            if (event.version() <= previous) {
                throw new IllegalArgumentException("Change events are out of order");
            }
            previous = event.version();
        }
    }

    /** Validates cursor progress against the cursor sent with this request (null for the first pull). */
    public ChangePage validate(String requestCursor) {
        if (events.isEmpty() && requestCursor != null && !nextCursor.equals(requestCursor)) {
            throw new IllegalArgumentException("Empty change page moved the cursor");
        }
        if (!events.isEmpty() && nextCursor.equals(requestCursor)) {
            throw new IllegalArgumentException("Change page did not advance the cursor");
        }
        return this;
    }

    public static ChangePage decode(byte[] json, String requestCursor) {
        return decode(ServerTaskSnapshot.JSON.readTree(json), requestCursor);
    }

    public static ChangePage decode(JsonNode page, String requestCursor) {
        JsonNode entries = page.path("events");
        JsonNode more = page.path("has_more");
        if (!entries.isArray() || !more.isBoolean()) {
            throw new IllegalArgumentException("Invalid or missing page events or has_more");
        }
        List<ChangeEvent> events = new ArrayList<>(entries.size());
        for (JsonNode event : entries) {
            events.add(ChangeEvent.decode(event));
        }
        return new ChangePage(events, ServerTaskSnapshot.requiredString(page, "next_cursor"), more.booleanValue())
                .validate(requestCursor);
    }
}
