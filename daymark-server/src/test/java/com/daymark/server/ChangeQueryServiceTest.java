package com.daymark.server;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.LongStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChangeQueryServiceTest {
    private static final UUID ACCOUNT = new UUID(1, 1);
    private static final UUID OTHER_ACCOUNT = new UUID(2, 2);
    private final PageTokens tokens = PageTokensTest.fixedTokens();
    private final RecordingRepository repository = new RecordingRepository();
    private final ChangeQueryService service = new ChangeQueryService(repository, tokens);

    @Test
    void forwardsAccountBoundaryAndLookaheadForDefaultAndBoundaryLimits() {
        repository.entries.put(ACCOUNT, events(210));
        String cursor = tokens.issueChange(ACCOUNT, 7);

        assertEquals(50, service.list(ACCOUNT, null, cursor).events().size());
        assertEquals(1, service.list(ACCOUNT, "1", null).events().size());
        assertEquals(200, service.list(ACCOUNT, "200", null).events().size());
        assertTrue(service.list(OTHER_ACCOUNT, "1", null).events().isEmpty());
        assertEquals(List.of(new Call(ACCOUNT, 7, 51), new Call(ACCOUNT, 0, 2),
                new Call(ACCOUNT, 0, 201), new Call(OTHER_ACCOUNT, 0, 2)), repository.calls);
    }

    @Test
    void advancesToTheLastReturnedEventAndKeepsTheLookaheadForTheNextPage() {
        List<ChangeRepository.Event> entries = events(4);
        repository.entries.put(ACCOUNT, entries);

        ChangeQueryService.Page first = service.list(ACCOUNT, "2", null);
        assertEquals(entries.subList(0, 2), first.events());
        assertTrue(first.hasMore());
        assertEquals(2, tokens.readChange(first.nextCursor(), ACCOUNT));

        ChangeQueryService.Page second = service.list(ACCOUNT, "2", first.nextCursor());
        assertEquals(entries.subList(2, 4), second.events());
        assertFalse(second.hasMore());
        assertEquals(4, tokens.readChange(second.nextCursor(), ACCOUNT));
        assertEquals(List.of(new Call(ACCOUNT, 0, 3), new Call(ACCOUNT, 2, 3)), repository.calls);
    }

    @Test
    void issuesAZeroCursorForAnEmptyFirstPageAndKeepsTheInputCursorOnEmptyPolls() {
        ChangeQueryService.Page first = service.list(ACCOUNT, "1", null);
        assertTrue(first.events().isEmpty());
        assertFalse(first.hasMore());
        assertEquals(0, tokens.readChange(first.nextCursor(), ACCOUNT));
        assertThrows(PageTokens.InvalidPageException.class,
                () -> tokens.readChange(first.nextCursor(), OTHER_ACCOUNT));
        assertEquals(first, service.list(ACCOUNT, "1", first.nextCursor()));

        String cursor = tokens.issueChange(ACCOUNT, 7);
        ChangeQueryService.Page poll = service.list(ACCOUNT, "1", cursor);
        assertTrue(poll.events().isEmpty());
        assertFalse(poll.hasMore());
        assertEquals(cursor, poll.nextCursor());
    }

    @Test
    void rejectsUnscopedQueriesAndInvalidLimitsBeforeReading() {
        assertThrows(NullPointerException.class, () -> service.list(null, "1", null));
        for (String invalid : List.of("", "0", "-1", "201", "1.5", "abc", "999999999999999999999")) {
            assertThrows(TaskQueryService.InvalidLimitException.class,
                    () -> service.list(ACCOUNT, invalid, null), invalid);
        }
        assertTrue(repository.calls.isEmpty());
    }

    @Test
    void rejectsInvalidCursorsBeforeReading() {
        String valid = tokens.issueChange(ACCOUNT, 7);
        int signatureIndex = valid.length() - 2;
        char replacement = valid.charAt(signatureIndex) == 'A' ? 'B' : 'A';
        String tampered = valid.substring(0, signatureIndex) + replacement + valid.substring(signatureIndex + 1);
        String wrongEndpoint = tokens.issue(ACCOUNT, TaskQueryService.TASKS_PATH, new UUID(0, 7));
        String wrongAccount = tokens.issueChange(OTHER_ACCOUNT, 7);
        String wrongSigningKey = PageTokensTest.otherTokens().issueChange(ACCOUNT, 7);

        for (String invalid : List.of("", "bad", tampered, wrongEndpoint, wrongAccount, wrongSigningKey)) {
            assertThrows(ChangeQueryService.InvalidCursorException.class,
                    () -> service.list(ACCOUNT, "1", invalid));
        }
        assertTrue(repository.calls.isEmpty());
    }

    private static List<ChangeRepository.Event> events(int count) {
        return LongStream.rangeClosed(1, count)
                .mapToObj(version -> new ChangeRepository.Event(version, "[{\"kind\":\"upsert\"}]")).toList();
    }

    private record Call(UUID account, long after, int maximum) { }

    private static final class RecordingRepository implements ChangeRepository {
        private final Map<UUID, List<Event>> entries = new HashMap<>();
        private final List<Call> calls = new ArrayList<>();

        @Override
        public List<Event> findEventsAfter(UUID accountId, long after, int maximum) {
            calls.add(new Call(accountId, after, maximum));
            return entries.getOrDefault(accountId, List.of()).stream()
                    .filter(event -> event.version() > after).limit(maximum).toList();
        }
    }
}
