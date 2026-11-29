package com.daymark.server;

import java.util.List;
import java.util.UUID;

interface TaskRepository {
    /** Returns at most maximum live tasks for the account in canonical ascending UUID order. */
    List<TaskEntry> findLiveAfter(UUID accountId, UUID after, int maximum);
}
