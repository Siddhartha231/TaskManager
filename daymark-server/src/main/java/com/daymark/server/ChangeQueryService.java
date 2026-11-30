package com.daymark.server;

import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

@Service
class ChangeQueryService {
    static final String CHANGES_PATH = "/api/v1/changes";

    private final ChangeRepository repository;
    private final PageTokens tokens;

    ChangeQueryService(ChangeRepository repository, PageTokens tokens) {
        this.repository = repository;
        this.tokens = tokens;
    }

    Page list(UUID accountId, String limit, String after) {
        Objects.requireNonNull(accountId, "accountId");
        int count = TaskQueryService.pageSize(limit);
        long boundary = decode(after, accountId);
        List<ChangeRepository.Event> rows = repository.findEventsAfter(accountId, boundary, count + 1);
        boolean hasMore = rows.size() > count;
        List<ChangeRepository.Event> events = hasMore ? rows.subList(0, count) : rows;

        String nextCursor = after;
        if (!events.isEmpty()) {
            nextCursor = tokens.issueChange(accountId, events.getLast().version());
        } else if (after == null) {
            nextCursor = tokens.issueChange(accountId, boundary);
        }
        return new Page(List.copyOf(events), nextCursor, hasMore);
    }

    private long decode(String cursor, UUID accountId) {
        try {
            return cursor == null ? 0 : tokens.readChange(cursor, accountId);
        } catch (PageTokens.InvalidPageException ex) {
            throw new InvalidCursorException();
        }
    }

    record Page(List<ChangeRepository.Event> events, String nextCursor, boolean hasMore) { }

    static final class InvalidCursorException extends RuntimeException { }
}
