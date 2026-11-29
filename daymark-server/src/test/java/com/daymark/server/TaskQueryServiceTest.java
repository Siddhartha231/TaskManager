package com.daymark.server;

import com.daymark.domain.Priority;
import com.daymark.domain.Recurrence;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TaskQueryServiceTest {
    private static final UUID ACCOUNT = new UUID(1, 1);
    private static final UUID OTHER_ACCOUNT = new UUID(2, 2);
    private final PageTokens tokens = PageTokensTest.fixedTokens();
    private final RecordingRepository repository = new RecordingRepository();
    private final TaskQueryService service = new TaskQueryService(repository, tokens);

    @Test
    void forwardsAccountCursorAndLookaheadForDefaultAndBoundaryLimits() {
        repository.entries.addAll(entries(210));
        UUID boundary = new UUID(0, 7);
        String token = tokens.issue(ACCOUNT, TaskQueryService.TASKS_PATH, boundary);

        assertEquals(50, service.list(ACCOUNT, null, token).items().size());
        assertEquals(1, service.list(ACCOUNT, "1", null).items().size());
        assertEquals(200, service.list(ACCOUNT, "200", null).items().size());
        assertTrue(service.list(OTHER_ACCOUNT, "1", null).items().isEmpty());
        assertEquals(List.of(new Call(ACCOUNT, boundary, 51), new Call(ACCOUNT, null, 2),
                new Call(ACCOUNT, null, 201), new Call(OTHER_ACCOUNT, null, 2)), repository.calls);
    }

    @Test
    void rejectsAnUnscopedQuery() {
        assertThrows(NullPointerException.class, () -> service.list(null, "1", null));
        assertTrue(repository.calls.isEmpty());
    }

    @Test
    void rejectsInvalidLimitsBeforeQuerying() {
        for (String limit : List.of("", "0", "-1", "201", "1.5", "abc", "999999999999999999999")) {
            assertThrows(TaskQueryService.InvalidLimitException.class, () -> service.list(ACCOUNT, limit, null), limit);
        }
        assertTrue(repository.calls.isEmpty());
    }

    @Test
    void emptyAndExactPagesHaveNoNextToken() {
        TaskQueryService.Page empty = service.list(ACCOUNT, "2", null);
        assertEquals(List.of(), empty.items());
        assertNull(empty.nextPage());

        repository.entries.addAll(entries(2));
        TaskQueryService.Page exact = service.list(ACCOUNT, "2", null);
        assertEquals(repository.entries, exact.items());
        assertNull(exact.nextPage());
    }

    @Test
    void extraRowCreatesTokenForLastVisibleItemWithAccountAndEndpointScope() {
        repository.entries.addAll(entries(3));
        TaskQueryService.Page page = service.list(ACCOUNT, "2", null);
        assertEquals(repository.entries.subList(0, 2), page.items());
        assertNotNull(page.nextPage());
        assertEquals(repository.entries.get(1).id(), tokens.read(page.nextPage(), ACCOUNT, TaskQueryService.TASKS_PATH));
        assertThrows(PageTokens.InvalidPageException.class,
                () -> tokens.read(page.nextPage(), OTHER_ACCOUNT, TaskQueryService.TASKS_PATH));
        assertThrows(PageTokens.InvalidPageException.class,
                () -> tokens.read(page.nextPage(), ACCOUNT, "/api/v1/changes"));
    }

    @Test
    void walksUnchangedSequenceWithoutLossOrDuplication() {
        repository.entries.addAll(entries(7));
        List<TaskEntry> all = new ArrayList<>();
        String token = null;
        int pages = 0;
        do {
            TaskQueryService.Page page = service.list(ACCOUNT, "2", token);
            all.addAll(page.items());
            token = page.nextPage();
            pages++;
            assertTrue(pages <= 4, "pagination must terminate");
        } while (token != null);
        assertEquals(4, pages);
        assertEquals(repository.entries, all);
        assertEquals(List.of(new Call(ACCOUNT, null, 3), new Call(ACCOUNT, new UUID(0, 2), 3),
                new Call(ACCOUNT, new UUID(0, 4), 3), new Call(ACCOUNT, new UUID(0, 6), 3)), repository.calls);
    }

    @Test
    void rejectsInvalidTokensBeforeQuerying() {
        String valid = tokens.issue(ACCOUNT, TaskQueryService.TASKS_PATH, new UUID(0, 1));
        String tampered = (valid.charAt(0) == 'A' ? 'B' : 'A') + valid.substring(1);
        String wrongEndpoint = tokens.issue(ACCOUNT, "/api/v1/changes", new UUID(0, 1));
        for (String invalid : List.of("", "bad", tampered, wrongEndpoint)) {
            assertThrows(PageTokens.InvalidPageException.class, () -> service.list(ACCOUNT, "1", invalid));
        }
        assertThrows(PageTokens.InvalidPageException.class, () -> service.list(OTHER_ACCOUNT, "1", valid));
        assertTrue(repository.calls.isEmpty());
    }

    private static List<TaskEntry> entries(int count) {
        return IntStream.rangeClosed(1, count).mapToObj(i -> new TaskEntry(ACCOUNT, new UUID(0, i),
                "Task " + i, null, null, Priority.MEDIUM, Recurrence.NONE, false,
                LocalDateTime.parse("2026-11-28T09:00:00"), Instant.parse("2026-11-28T14:00:05Z"), null, i)).toList();
    }

    private record Call(UUID account, UUID after, int maximum) { }

    private static final class RecordingRepository implements TaskRepository {
        private final List<TaskEntry> entries = new ArrayList<>();
        private final List<Call> calls = new ArrayList<>();

        @Override
        public List<TaskEntry> findLiveAfter(UUID accountId, UUID after, int maximum) {
            calls.add(new Call(accountId, after, maximum));
            return entries.stream().filter(entry -> entry.accountId().equals(accountId))
                    .filter(entry -> after == null || entry.id().toString().compareTo(after.toString()) > 0)
                    .limit(maximum).toList();
        }
    }
}
