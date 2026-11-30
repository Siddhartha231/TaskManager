package com.daymark.server;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

class AccessAndPaginationIT extends PostgresHttpTestSupport {
    private static final String EXPECTED_401_BODY =
            "{\"code\":\"unauthorized\",\"message\":\"Authentication required.\"}";
    private static final List<String> INVALID_LIMITS =
            List.of("0", "201", "-1", "abc", "1.5", "", "99999999999");

    @Test
    void allFiveEndpointsRejectMissingAndBogusBearerTokensWithoutPersistingState() throws Exception {
        UUID owner = UUID.randomUUID();
        UUID ownerTask = UUID.randomUUID();
        assertEquals(201, create(owner, UUID.randomUUID(), createBody(ownerTask, "protected")).getResponse().getStatus());
        long[] ownerBefore = committedTotals(owner);

        UUID unauthTask = UUID.randomUUID();
        UUID unauthOp = UUID.randomUUID();
        List<Supplier<MockHttpServletRequestBuilder>> endpoints = List.of(
                () -> get("/api/v1/tasks"),
                () -> post("/api/v1/tasks")
                        .header("Idempotency-Key", unauthOp)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createBody(unauthTask, "should-not-exist")),
                () -> put("/api/v1/tasks/{id}", ownerTask)
                        .header("Idempotency-Key", unauthOp)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(updateBody("hijacked", true, "DAILY")),
                () -> delete("/api/v1/tasks/{id}", ownerTask)
                        .header("Idempotency-Key", unauthOp),
                () -> get("/api/v1/changes")
        );

        for (Supplier<MockHttpServletRequestBuilder> factory : endpoints) {
            assertExactUnauthorized(perform(factory.get()));
            assertExactUnauthorized(perform(factory.get()
                    .header(HttpHeaders.AUTHORIZATION, "Bearer not-a-real-token")));
        }

        assertArrayEquals(ownerBefore, committedTotals(owner));
        assertEquals(0L, committedCount("SELECT count(*) FROM tasks WHERE task_id = ?", unauthTask));
        assertEquals(0L, committedCount("SELECT count(*) FROM operation_receipts WHERE operation_id = ?", unauthOp));
        assertEquals(0L, committedCount("SELECT count(*) FROM change_events WHERE account_id = ? AND version > 1", owner));
    }

    @Test
    void foreignLiveAndTombstonedTaskWritesMatchUnknownTask404ResponsesExactly() throws Exception {
        UUID owner = UUID.randomUUID();
        UUID intruder = UUID.randomUUID();
        UUID ownerLiveTask = UUID.randomUUID();
        UUID ownerDeletedTask = UUID.randomUUID();
        UUID neverCreatedTask = UUID.randomUUID();

        assertEquals(201, create(owner, UUID.randomUUID(), createBody(ownerLiveTask, "owner-live"))
                .getResponse().getStatus());
        assertEquals(201, create(owner, UUID.randomUUID(), createBody(ownerDeletedTask, "owner-deleted"))
                .getResponse().getStatus());
        assertEquals(200, deleteTask(owner, ownerDeletedTask, UUID.randomUUID()).getResponse().getStatus());
        long[] ownerBefore = committedTotals(owner);

        String putPayload = updateBody("intruder-edit", true, "NONE");
        MvcResult unknownPut = update(intruder, neverCreatedTask, UUID.randomUUID(), putPayload);
        MvcResult foreignLivePut = update(intruder, ownerLiveTask, UUID.randomUUID(), putPayload);
        MvcResult foreignDeletedPut = update(intruder, ownerDeletedTask, UUID.randomUUID(), putPayload);

        assertIdenticalNotFound(unknownPut, foreignLivePut);
        assertIdenticalNotFound(unknownPut, foreignDeletedPut);

        MvcResult unknownDelete = deleteTask(intruder, neverCreatedTask, UUID.randomUUID());
        MvcResult foreignLiveDelete = deleteTask(intruder, ownerLiveTask, UUID.randomUUID());
        MvcResult foreignDeletedDelete = deleteTask(intruder, ownerDeletedTask, UUID.randomUUID());

        assertIdenticalNotFound(unknownDelete, foreignLiveDelete);
        assertIdenticalNotFound(unknownDelete, foreignDeletedDelete);

        assertArrayEquals(ownerBefore, committedTotals(owner));
        assertArrayEquals(new long[] {0L, 0L, 0L}, committedTotals(intruder));

        JsonNode ownerListing = json.readTree(body(tasks(owner, null, null)));
        assertEquals(1, ownerListing.get("items").size());
        assertEquals(ownerLiveTask.toString(), ownerListing.get("items").get(0).get("id").stringValue());
        assertEquals("owner-live", ownerListing.get("items").get(0).get("title").stringValue());
        assertEquals("1", ownerListing.get("items").get(0).get("version").stringValue());
    }

    @Test
    void sameTaskUuidAndIdempotencyKeyAreIsolatedPerAccountAcrossWritesReadsAndFeeds() throws Exception {
        UUID accountA = UUID.randomUUID();
        UUID accountB = UUID.randomUUID();
        UUID sharedTaskId = UUID.randomUUID();
        UUID sharedCreateOp = UUID.randomUUID();
        UUID sharedPutOp = UUID.randomUUID();
        UUID onlyATask = UUID.randomUUID();
        UUID onlyBTask = UUID.randomUUID();

        MvcResult createA = create(accountA, sharedCreateOp, createBody(sharedTaskId, "alpha-initial"));
        MvcResult createB = create(accountB, sharedCreateOp, createBody(sharedTaskId, "beta-initial"));
        assertEquals(201, createA.getResponse().getStatus(), body(createA));
        assertEquals(201, createB.getResponse().getStatus(), body(createB));
        assertEquals("alpha-initial", json.readTree(body(createA)).get("title").stringValue());
        assertEquals("beta-initial", json.readTree(body(createB)).get("title").stringValue());
        assertEquals("1", json.readTree(body(createA)).get("version").stringValue());
        assertEquals("1", json.readTree(body(createB)).get("version").stringValue());

        // Each account's receipt stores its own response and fingerprint under the shared operation UUID.
        assertArrayEquals(createA.getResponse().getContentAsByteArray(),
                create(accountA, sharedCreateOp, createBody(sharedTaskId, "alpha-initial"))
                        .getResponse().getContentAsByteArray());
        assertArrayEquals(createB.getResponse().getContentAsByteArray(),
                create(accountB, sharedCreateOp, createBody(sharedTaskId, "beta-initial"))
                        .getResponse().getContentAsByteArray());
        code(create(accountB, sharedCreateOp, createBody(sharedTaskId, "alpha-initial")), 409, "idempotency_key_reused");

        assertEquals(200, update(accountA, sharedTaskId, sharedPutOp, updateBody("alpha-updated", false, "NONE"))
                .getResponse().getStatus());
        assertEquals(200, update(accountB, sharedTaskId, sharedPutOp, updateBody("beta-updated", true, "NONE"))
                .getResponse().getStatus());

        assertEquals(201, create(accountA, UUID.randomUUID(), createBody(onlyATask, "only-a")).getResponse().getStatus());
        assertEquals(201, create(accountB, UUID.randomUUID(), createBody(onlyBTask, "only-b")).getResponse().getStatus());
        assertEquals(200, deleteTask(accountA, sharedTaskId, UUID.randomUUID()).getResponse().getStatus());

        assertArrayEquals(new long[] {2L, 4L, 4L}, committedTotals(accountA));
        assertArrayEquals(new long[] {2L, 3L, 3L}, committedTotals(accountB));
        assertEquals(1L, committedCount(
                "SELECT count(*) FROM operation_receipts WHERE account_id = ? AND operation_id = ?",
                accountA, sharedCreateOp));
        assertEquals(1L, committedCount(
                "SELECT count(*) FROM operation_receipts WHERE account_id = ? AND operation_id = ?",
                accountB, sharedCreateOp));

        String listA = body(tasks(accountA, null, null));
        String listB = body(tasks(accountB, null, null));
        JsonNode itemsA = json.readTree(listA).get("items");
        JsonNode itemsB = json.readTree(listB).get("items");
        assertEquals(1, itemsA.size());
        assertEquals(onlyATask.toString(), itemsA.get(0).get("id").stringValue());
        assertFalse(listA.contains("beta-") || listA.contains("only-b") || listA.contains(onlyBTask.toString()));

        assertEquals(2, itemsB.size());
        Set<String> idsInB = Set.of(itemsB.get(0).get("id").stringValue(), itemsB.get(1).get("id").stringValue());
        assertEquals(Set.of(sharedTaskId.toString(), onlyBTask.toString()), idsInB);
        assertFalse(listB.contains("alpha-") || listB.contains("only-a") || listB.contains(onlyATask.toString()));

        String feedA = body(changes(accountA, null, null));
        String feedB = body(changes(accountB, null, null));
        assertEquals(4, json.readTree(feedA).get("events").size());
        assertEquals(3, json.readTree(feedB).get("events").size());
        assertFalse(feedA.contains("beta-") || feedA.contains("only-b") || feedA.contains(onlyBTask.toString()));
        assertFalse(feedB.contains("alpha-") || feedB.contains("only-a") || feedB.contains(onlyATask.toString()));
    }

    @Test
    void paginationWalksAllTasksAndChangesAtDefaultBoundaryAndStepLimits() throws Exception {
        UUID account = UUID.randomUUID();
        List<UUID> seededIds = new ArrayList<>(205);
        // Include UUIDs straddling the signed 64-bit MSB boundary alongside random UUIDs.
        seededIds.add(UUID.fromString("80000000-0000-0000-0000-000000000000"));
        seededIds.add(UUID.fromString("7fffffff-ffff-ffff-ffff-ffffffffffff"));
        while (seededIds.size() < 205) {
            seededIds.add(UUID.randomUUID());
        }

        for (int i = 0; i < seededIds.size(); i++) {
            MvcResult created = create(account, UUID.randomUUID(), createBody(seededIds.get(i), "task-" + (i + 1)));
            assertEquals(201, created.getResponse().getStatus(), body(created));
        }
        assertArrayEquals(new long[] {205L, 205L, 205L}, committedTotals(account));

        List<String> expectedSortedIds = seededIds.stream()
                .map(id -> id.toString().toLowerCase())
                .sorted(Comparator.naturalOrder())
                .toList();

        // Default limit (50), limit=1, and limit=200 on both endpoints.
        JsonNode defaultTasksPage = json.readTree(okBody(tasks(account, null, null)));
        assertEquals(50, defaultTasksPage.get("items").size());
        assertFalse(defaultTasksPage.get("next_page").isNull());

        JsonNode defaultChangesPage = json.readTree(okBody(changes(account, null, null)));
        assertEquals(50, defaultChangesPage.get("events").size());
        assertTrue(defaultChangesPage.get("has_more").booleanValue());

        JsonNode singleTaskPage = json.readTree(okBody(tasks(account, "1", null)));
        assertEquals(1, singleTaskPage.get("items").size());
        assertFalse(singleTaskPage.get("next_page").isNull());

        JsonNode singleChangePage = json.readTree(okBody(changes(account, "1", null)));
        assertEquals(1, singleChangePage.get("events").size());
        assertTrue(singleChangePage.get("has_more").booleanValue());

        JsonNode maxTasksPage = json.readTree(okBody(tasks(account, "200", null)));
        assertEquals(200, maxTasksPage.get("items").size());
        assertFalse(maxTasksPage.get("next_page").isNull());

        JsonNode maxChangesPage = json.readTree(okBody(changes(account, "200", null)));
        assertEquals(200, maxChangesPage.get("events").size());
        assertTrue(maxChangesPage.get("has_more").booleanValue());

        // Walk /api/v1/changes: 5 steps at limit=1, then full walks at limit=50 and limit=200.
        List<String> stepVersions = walkChangeSteps(account, "1", 5);
        assertEquals(List.of("1", "2", "3", "4", "5"), stepVersions);

        List<String> expectedAllVersions = java.util.stream.IntStream.rangeClosed(1, 205)
                .mapToObj(Integer::toString)
                .toList();
        assertEquals(expectedAllVersions, walkAllChanges(account, "50", List.of(50, 50, 50, 50, 5)));
        assertEquals(expectedAllVersions, walkAllChanges(account, "200", List.of(200, 5)));

        // Walk /api/v1/tasks: 5 steps at limit=1, then full walks at limit=50 and limit=200.
        List<String> stepTaskIds = walkTaskSteps(account, "1", 5);
        assertEquals(expectedSortedIds.subList(0, 5), stepTaskIds);

        assertEquals(expectedSortedIds, walkAllTasks(account, "50", List.of(50, 50, 50, 50, 5)));
        assertEquals(expectedSortedIds, walkAllTasks(account, "200", List.of(200, 5)));
    }

    @Test
    void invalidLimitsExactMultipleBoundaryAndCrossEndpointAccountOrTamperedTokensAreRejected() throws Exception {
        UUID accountA = UUID.randomUUID();
        UUID accountB = UUID.randomUUID();

        for (String invalid : INVALID_LIMITS) {
            code(tasks(accountA, invalid, null), 400, "invalid_limit");
            code(changes(accountA, invalid, null), 400, "invalid_limit");
        }

        assertEquals(201, create(accountA, UUID.randomUUID(), createBody(UUID.randomUUID(), "a1")).getResponse().getStatus());
        assertEquals(201, create(accountA, UUID.randomUUID(), createBody(UUID.randomUUID(), "a2")).getResponse().getStatus());
        assertEquals(201, create(accountB, UUID.randomUUID(), createBody(UUID.randomUUID(), "b1")).getResponse().getStatus());

        // Exact-multiple page boundary (2 rows with limit=2) terminates cleanly.
        JsonNode exactTasks = json.readTree(okBody(tasks(accountA, "2", null)));
        assertEquals(2, exactTasks.get("items").size());
        assertTrue(exactTasks.get("next_page").isNull());

        JsonNode exactChanges = json.readTree(okBody(changes(accountA, "2", null)));
        assertEquals(2, exactChanges.get("events").size());
        assertFalse(exactChanges.get("has_more").booleanValue());

        String browseTokenA = json.readTree(okBody(tasks(accountA, "1", null))).get("next_page").stringValue();
        String changeCursorA = json.readTree(okBody(changes(accountA, "1", null))).get("next_cursor").stringValue();
        assertNotNull(browseTokenA);
        assertNotNull(changeCursorA);

        // Wrong endpoint.
        code(changes(accountA, null, browseTokenA), 400, "invalid_cursor");
        code(tasks(accountA, null, changeCursorA), 400, "invalid_page");

        // Wrong account.
        code(tasks(accountB, null, browseTokenA), 400, "invalid_page");
        code(changes(accountB, null, changeCursorA), 400, "invalid_cursor");

        // Tampering: flip middle char, truncate, append char, empty string.
        for (String tampered : tamperedVariants(browseTokenA)) {
            code(tasks(accountA, null, tampered), 400, "invalid_page");
        }
        for (String tampered : tamperedVariants(changeCursorA)) {
            code(changes(accountA, null, tampered), 400, "invalid_cursor");
        }
    }

    private List<String> walkAllChanges(UUID account, String limit, List<Integer> expectedPageSizes) throws Exception {
        List<String> versions = new ArrayList<>();
        String after = null;
        for (int pageIndex = 0; pageIndex < expectedPageSizes.size(); pageIndex++) {
            JsonNode page = json.readTree(okBody(changes(account, limit, after)));
            JsonNode events = page.get("events");
            assertEquals(expectedPageSizes.get(pageIndex), events.size());
            boolean lastPage = pageIndex == expectedPageSizes.size() - 1;
            assertEquals(!lastPage, page.get("has_more").booleanValue());
            for (JsonNode event : events) {
                versions.add(event.get("version").stringValue());
            }
            after = page.get("next_cursor").stringValue();
            assertNotNull(after);
        }
        // Polling again at the tail returns no events, has_more=false, and keeps the cursor unchanged.
        JsonNode tailPoll = json.readTree(okBody(changes(account, limit, after)));
        assertEquals(0, tailPoll.get("events").size());
        assertFalse(tailPoll.get("has_more").booleanValue());
        assertEquals(after, tailPoll.get("next_cursor").stringValue());
        assertEquals(versions.size(), new HashSet<>(versions).size());
        return versions;
    }

    private List<String> walkChangeSteps(UUID account, String limit, int steps) throws Exception {
        List<String> versions = new ArrayList<>();
        String after = null;
        for (int i = 0; i < steps; i++) {
            JsonNode page = json.readTree(okBody(changes(account, limit, after)));
            assertEquals(1, page.get("events").size());
            assertTrue(page.get("has_more").booleanValue());
            versions.add(page.get("events").get(0).get("version").stringValue());
            after = page.get("next_cursor").stringValue();
            assertNotNull(after);
        }
        return versions;
    }

    private List<String> walkAllTasks(UUID account, String limit, List<Integer> expectedPageSizes) throws Exception {
        List<String> ids = new ArrayList<>();
        String pageToken = null;
        String previousPageLastId = null;
        for (int pageIndex = 0; pageIndex < expectedPageSizes.size(); pageIndex++) {
            JsonNode page = json.readTree(okBody(tasks(account, limit, pageToken)));
            JsonNode items = page.get("items");
            assertEquals(expectedPageSizes.get(pageIndex), items.size());
            boolean lastPage = pageIndex == expectedPageSizes.size() - 1;
            if (lastPage) {
                assertTrue(page.get("next_page").isNull());
                pageToken = null;
            } else {
                assertFalse(page.get("next_page").isNull());
                pageToken = page.get("next_page").stringValue();
            }

            String firstIdOnPage = items.get(0).get("id").stringValue();
            if (previousPageLastId != null) {
                assertTrue(firstIdOnPage.compareTo(previousPageLastId) > 0,
                        "Expected first ID on page " + pageIndex + " (" + firstIdOnPage
                                + ") > previous page last ID (" + previousPageLastId + ")");
            }
            String prevOnPage = null;
            for (JsonNode item : items) {
                String id = item.get("id").stringValue();
                assertEquals(id.toLowerCase(), id);
                if (prevOnPage != null) {
                    assertTrue(id.compareTo(prevOnPage) > 0);
                }
                ids.add(id);
                prevOnPage = id;
            }
            previousPageLastId = prevOnPage;
        }
        assertNull(pageToken);
        assertEquals(ids.size(), Set.copyOf(ids).size());
        return ids;
    }

    private List<String> walkTaskSteps(UUID account, String limit, int steps) throws Exception {
        List<String> ids = new ArrayList<>();
        String pageToken = null;
        for (int i = 0; i < steps; i++) {
            JsonNode page = json.readTree(okBody(tasks(account, limit, pageToken)));
            assertEquals(1, page.get("items").size());
            assertFalse(page.get("next_page").isNull());
            String id = page.get("items").get(0).get("id").stringValue();
            assertEquals(id.toLowerCase(), id);
            if (!ids.isEmpty()) {
                assertTrue(id.compareTo(ids.getLast()) > 0);
            }
            ids.add(id);
            pageToken = page.get("next_page").stringValue();
        }
        return ids;
    }

    private static List<String> tamperedVariants(String token) {
        int mid = token.length() / 2;
        char replacement = token.charAt(mid) == 'A' ? 'B' : 'A';
        String flipped = token.substring(0, mid) + replacement + token.substring(mid + 1);
        assertNotEquals(token, flipped);
        return List.of(
                flipped,
                token.substring(0, token.length() - 1),
                token + "A",
                ""
        );
    }

    private static String okBody(MvcResult result) throws Exception {
        assertEquals(200, result.getResponse().getStatus(), body(result));
        return body(result);
    }

    private static void assertExactUnauthorized(MvcResult result) throws Exception {
        assertEquals(401, result.getResponse().getStatus(), body(result));
        assertEquals(List.of("Bearer"), result.getResponse().getHeaders(HttpHeaders.WWW_AUTHENTICATE));
        assertEquals(MediaType.APPLICATION_JSON_VALUE, result.getResponse().getContentType());
        assertEquals(EXPECTED_401_BODY, body(result));
    }

    private static void assertIdenticalNotFound(MvcResult expected, MvcResult actual) throws Exception {
        assertEquals(404, expected.getResponse().getStatus(), body(expected));
        assertEquals(404, actual.getResponse().getStatus(), body(actual));
        assertEquals("task_not_found", com.jayway.jsonpath.JsonPath.read(body(actual), "$.code"));
        assertNotNull(expected.getResponse().getContentType());
        assertEquals(expected.getResponse().getContentType(), actual.getResponse().getContentType());
        assertArrayEquals(expected.getResponse().getContentAsByteArray(), actual.getResponse().getContentAsByteArray());
    }
}
