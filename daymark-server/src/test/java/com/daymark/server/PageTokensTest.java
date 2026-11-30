package com.daymark.server;

import org.junit.jupiter.api.Test;

import java.util.Base64;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class PageTokensTest {
    private static final UUID ACCOUNT = new UUID(3, 7);
    private static final UUID TASK = new UUID(42, 4);
    private static final String TEST_KEY = key(0);
    private static final String NEXT_KEY = key(1);

    @Test
    void cursorsSurviveRestartAndKeyRotation() {
        PageTokens first = fixedTokens();
        String feed = first.issueChange(ACCOUNT, Long.MAX_VALUE);
        String browse = first.issue(ACCOUNT, TaskQueryService.TASKS_PATH, TASK);

        PageTokens restarted = fixedTokens();
        assertEquals(Long.MAX_VALUE, restarted.readChange(feed, ACCOUNT));
        assertEquals(TASK, restarted.read(browse, ACCOUNT, TaskQueryService.TASKS_PATH));

        PageTokens rotated = tokens("new", Map.of("test", TEST_KEY, "new", NEXT_KEY));
        assertEquals(Long.MAX_VALUE, rotated.readChange(feed, ACCOUNT));
        assertEquals(TASK, rotated.read(browse, ACCOUNT, TaskQueryService.TASKS_PATH));
        String updated = rotated.issueChange(ACCOUNT, Long.MAX_VALUE);
        assertNotEquals(feed, updated);
        assertEquals(Long.MAX_VALUE, rotated.readChange(updated, ACCOUNT));
        assertThrows(PageTokens.InvalidPageException.class, () -> first.readChange(updated, ACCOUNT));
    }

    @Test
    void signatureBindsSameLengthTokensToTheirEndpointAndAccount() {
        // Both reads use a 16-byte boundary, so only the HMAC's endpoint and account binding can reject them.
        PageTokens tokens = fixedTokens();
        String browse = tokens.issue(ACCOUNT, TaskQueryService.TASKS_PATH, TASK);
        assertEquals(TASK, tokens.read(browse, ACCOUNT, TaskQueryService.TASKS_PATH));
        assertThrows(PageTokens.InvalidPageException.class,
                () -> tokens.read(browse, ACCOUNT, ChangeController.CHANGES_PATH));
        assertThrows(PageTokens.InvalidPageException.class,
                () -> tokens.read(browse, ACCOUNT, TaskQueryService.TASKS_PATH + "/"));
        assertThrows(PageTokens.InvalidPageException.class,
                () -> tokens.read(browse, new UUID(3, 8), TaskQueryService.TASKS_PATH));
        assertThrows(PageTokens.InvalidPageException.class,
                () -> otherTokens().read(browse, ACCOUNT, TaskQueryService.TASKS_PATH));
    }

    @Test
    void rejectsMalformedKeyConfiguration() {
        assertThrows(IllegalArgumentException.class, () -> tokens("missing", Map.of("test", TEST_KEY)));
        assertThrows(IllegalArgumentException.class, () -> tokens("test", Map.of("test", "short")));
        assertThrows(IllegalArgumentException.class, () -> tokens("bad.id", Map.of("bad.id", TEST_KEY)));
    }

    static PageTokens fixedTokens() {
        return tokens("test", Map.of("test", TEST_KEY));
    }

    static PageTokens otherTokens() {
        return tokens("test", Map.of("test", NEXT_KEY));
    }

    private static PageTokens tokens(String active, Map<String, String> keys) {
        return new PageTokens(new PageTokens.Keys(active, keys));
    }

    private static String key(int firstByte) {
        byte[] bytes = new byte[32];
        bytes[0] = (byte) firstByte;
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
