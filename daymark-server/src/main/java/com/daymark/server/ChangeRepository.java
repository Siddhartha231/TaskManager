package com.daymark.server;

import java.util.List;
import java.util.UUID;

interface ChangeRepository {
    /** Returns at most maximum committed events after the version in ascending order for this account. */
    List<Event> findEventsAfter(UUID accountId, long after, int maximum);

    record Event(long version, String changesJson) { }
}
