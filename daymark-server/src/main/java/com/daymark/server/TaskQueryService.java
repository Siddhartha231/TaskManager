package com.daymark.server;

import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

@Service
class TaskQueryService {
    static final String TASKS_PATH = "/api/v1/tasks";
    private static final int DEFAULT_LIMIT = 50;
    private static final int MAXIMUM_LIMIT = 200;

    private final TaskRepository repository;
    private final PageTokens tokens;

    TaskQueryService(TaskRepository repository, PageTokens tokens) {
        this.repository = repository;
        this.tokens = tokens;
    }

    Page list(UUID accountId, String limit, String pageToken) {
        Objects.requireNonNull(accountId, "accountId");
        int count = pageSize(limit);
        UUID after = pageToken == null ? null : tokens.read(pageToken, accountId, TASKS_PATH);
        List<TaskEntry> rows = repository.findLiveAfter(accountId, after, count + 1);
        boolean more = rows.size() > count;
        List<TaskEntry> visible = more ? rows.subList(0, count) : rows;
        String nextPage = more ? tokens.issue(accountId, TASKS_PATH, visible.getLast().id()) : null;
        return new Page(List.copyOf(visible), nextPage);
    }

    private static int pageSize(String limit) {
        int count;
        try {
            count = limit == null ? DEFAULT_LIMIT : Integer.parseInt(limit);
        } catch (NumberFormatException ex) {
            throw new InvalidLimitException();
        }
        if (count < 1 || count > MAXIMUM_LIMIT) {
            throw new InvalidLimitException();
        }
        return count;
    }

    record Page(List<TaskEntry> items, String nextPage) { }

    static final class InvalidLimitException extends RuntimeException { }
}
