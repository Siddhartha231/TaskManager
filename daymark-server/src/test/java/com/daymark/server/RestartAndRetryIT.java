package com.daymark.server;

import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.http.MediaType;
import org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

class RestartAndRetryIT extends PostgresHttpTestSupport {

    @Test
    void httpCursorAndIdempotentReplaySurviveApplicationRestart() throws Exception {
        UUID account = UUID.randomUUID();
        UUID firstTask = UUID.randomUUID();
        UUID secondTask = UUID.randomUUID();
        UUID secondOperation = UUID.randomUUID();
        String secondBody = createBody(secondTask, "after cursor");

        String originalCursor;
        byte[] secondPostBytes;
        try (ConfigurableApplicationContext appA = new SpringApplicationBuilder(DaymarkServer.class)
                .run(applicationSettings())) {
            MockMvc mvcA = mockMvc(appA);

            MvcResult firstPost = mvcA.perform(post(TaskController.TASKS_PATH)
                    .with(account(account))
                    .header("Idempotency-Key", UUID.randomUUID())
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(createBody(firstTask, "before cursor"))).andReturn();
            assertEquals(201, firstPost.getResponse().getStatus(), body(firstPost));

            MvcResult initialChanges = mvcA.perform(get(ChangeController.CHANGES_PATH)
                    .with(account(account))).andReturn();
            assertEquals(200, initialChanges.getResponse().getStatus(), body(initialChanges));
            originalCursor = JsonPath.read(body(initialChanges), "$.next_cursor");

            MvcResult secondPost = mvcA.perform(post(TaskController.TASKS_PATH)
                    .with(account(account))
                    .header("Idempotency-Key", secondOperation)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(secondBody)).andReturn();
            assertEquals(201, secondPost.getResponse().getStatus(), body(secondPost));
            secondPostBytes = secondPost.getResponse().getContentAsByteArray();
        }

        try (ConfigurableApplicationContext appB = new SpringApplicationBuilder(DaymarkServer.class)
                .run(applicationSettings())) {
            MockMvc mvcB = mockMvc(appB);

            MvcResult afterOriginal = mvcB.perform(get(ChangeController.CHANGES_PATH)
                    .with(account(account))
                    .param("after", originalCursor)).andReturn();
            assertEquals(200, afterOriginal.getResponse().getStatus(), body(afterOriginal));
            String afterOriginalBody = body(afterOriginal);
            assertEquals(List.of("2"), JsonPath.read(afterOriginalBody, "$.events[*].version"));
            assertFalse(JsonPath.<Boolean>read(afterOriginalBody, "$.has_more"));
            assertEquals("upsert", JsonPath.read(afterOriginalBody, "$.events[0].changes[0].kind"));
            assertEquals(secondTask.toString(), JsonPath.read(afterOriginalBody, "$.events[0].changes[0].task.id"));
            String nextCursor = JsonPath.read(afterOriginalBody, "$.next_cursor");

            MvcResult emptyPoll = mvcB.perform(get(ChangeController.CHANGES_PATH)
                    .with(account(account))
                    .param("after", nextCursor)).andReturn();
            assertEquals(200, emptyPoll.getResponse().getStatus(), body(emptyPoll));
            String emptyPollBody = body(emptyPoll);
            assertTrue(JsonPath.<List<?>>read(emptyPollBody, "$.events").isEmpty());
            assertEquals(nextCursor, JsonPath.read(emptyPollBody, "$.next_cursor"));
            assertFalse(JsonPath.<Boolean>read(emptyPollBody, "$.has_more"));

            MvcResult reread = mvcB.perform(get(ChangeController.CHANGES_PATH)
                    .with(account(account))
                    .param("after", originalCursor)).andReturn();
            assertEquals(200, reread.getResponse().getStatus(), body(reread));
            String rereadBody = body(reread);
            assertEquals(List.of("2"), JsonPath.read(rereadBody, "$.events[*].version"));
            assertFalse(JsonPath.<Boolean>read(rereadBody, "$.has_more"));
            assertEquals(afterOriginalBody, rereadBody);

            MvcResult taskList = mvcB.perform(get(TaskController.TASKS_PATH)
                    .with(account(account))).andReturn();
            assertEquals(200, taskList.getResponse().getStatus(), body(taskList));
            String taskListBody = body(taskList);
            assertEquals(2, JsonPath.<List<?>>read(taskListBody, "$.items").size());
            assertEquals(Set.of(firstTask.toString(), secondTask.toString()),
                    Set.copyOf(JsonPath.read(taskListBody, "$.items[*].id")));

            MvcResult replayedPost = mvcB.perform(post(TaskController.TASKS_PATH)
                    .with(account(account))
                    .header("Idempotency-Key", secondOperation)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(secondBody)).andReturn();
            assertEquals(201, replayedPost.getResponse().getStatus(), body(replayedPost));
            assertArrayEquals(secondPostBytes, replayedPost.getResponse().getContentAsByteArray());
            assertArrayEquals(new long[] {2, 2, 2}, committedTotals(account));
        }
    }

    @Test
    void lostCreateResponseReplaysIdenticalBytesForNormalizedEquivalentPayload() throws Exception {
        UUID account = UUID.randomUUID();
        UUID task = UUID.randomUUID();
        UUID operation = UUID.randomUUID();

        MvcResult groundTruth = create(account, operation, createBody(task, "  Draft outline  "));
        assertEquals(201, groundTruth.getResponse().getStatus(), body(groundTruth));
        byte[] originalBytes = groundTruth.getResponse().getContentAsByteArray();

        assertArrayEquals(new long[] {1, 1, 1}, committedTotals(account));

        String normalizedEquivalent = "{"
                + "\"done\":false,"
                + "\"recurrence\":\"NONE\","
                + "\"priority\":\"MEDIUM\","
                + "\"description\":\"   \","
                + "\"due_date\":null,"
                + "\"title\":\"Draft outline\","
                + "\"created_at\":\"2026-02-28T09:00\","
                + "\"id\":\"" + task + "\""
                + "}";

        MvcResult retried = create(account, operation, normalizedEquivalent);
        assertEquals(201, retried.getResponse().getStatus(), body(retried));
        assertArrayEquals(originalBytes, retried.getResponse().getContentAsByteArray());
        assertArrayEquals(originalBytes, receiptBody(account, operation));
        assertArrayEquals(new long[] {1, 1, 1}, committedTotals(account));
    }

    @Test
    void reusingIdempotencyKeyWithChangedPayloadTargetOrMethodReturns409WithoutWriting() throws Exception {
        UUID account = UUID.randomUUID();
        UUID taskA = UUID.randomUUID();
        UUID taskB = UUID.randomUUID();
        UUID postOperation = UUID.randomUUID();
        UUID putOperation = UUID.randomUUID();

        MvcResult createdA = create(account, postOperation, createBody(taskA, "alpha"));
        assertEquals(201, createdA.getResponse().getStatus(), body(createdA));
        MvcResult createdB = create(account, UUID.randomUUID(), createBody(taskB, "beta"));
        assertEquals(201, createdB.getResponse().getStatus(), body(createdB));
        String editPayload = updateBody("updated", false, "NONE");
        MvcResult updatedA = update(account, taskA, putOperation, editPayload);
        assertEquals(200, updatedA.getResponse().getStatus(), body(updatedA));
        assertArrayEquals(new long[] {2, 3, 3}, committedTotals(account));

        code(create(account, postOperation, createBody(taskA, "different title")), 409, "idempotency_key_reused");
        code(create(account, postOperation, createBody(UUID.randomUUID(), "alpha")), 409, "idempotency_key_reused");
        code(update(account, taskB, putOperation, editPayload), 409, "idempotency_key_reused");
        code(update(account, taskA, putOperation, updateBody("changed payload", false, "NONE")), 409,
                "idempotency_key_reused");
        code(deleteTask(account, taskA, postOperation), 409, "idempotency_key_reused");

        assertArrayEquals(new long[] {2, 3, 3}, committedTotals(account));
        MvcResult feed = changes(account, null, null);
        assertEquals(200, feed.getResponse().getStatus(), body(feed));
        assertEquals(List.of("1", "2", "3"), JsonPath.read(body(feed), "$.events[*].version"));

        // A DELETE key reused on a different task conflicts, and the rejected reuses leave the originals replayable.
        UUID deleteOperation = UUID.randomUUID();
        MvcResult deletedB = deleteTask(account, taskB, deleteOperation);
        assertEquals(200, deletedB.getResponse().getStatus(), body(deletedB));
        code(deleteTask(account, taskA, deleteOperation), 409, "idempotency_key_reused");
        assertArrayEquals(createdA.getResponse().getContentAsByteArray(),
                create(account, postOperation, createBody(taskA, "alpha")).getResponse().getContentAsByteArray());
        assertArrayEquals(updatedA.getResponse().getContentAsByteArray(),
                update(account, taskA, putOperation, editPayload).getResponse().getContentAsByteArray());
        assertArrayEquals(deletedB.getResponse().getContentAsByteArray(),
                deleteTask(account, taskB, deleteOperation).getResponse().getContentAsByteArray());
        assertArrayEquals(new long[] {2, 4, 4}, committedTotals(account));
    }

    @Test
    void replayingCreateAndDeleteAfterDeletionReturnsOriginalBytesAndRejectsFreshCreate() throws Exception {
        UUID account = UUID.randomUUID();
        UUID task = UUID.randomUUID();
        UUID createOperation = UUID.randomUUID();
        UUID deleteOperation = UUID.randomUUID();
        String createPayload = createBody(task, "ephemeral");

        MvcResult created = create(account, createOperation, createPayload);
        assertEquals(201, created.getResponse().getStatus(), body(created));
        byte[] createdBytes = created.getResponse().getContentAsByteArray();

        MvcResult deleted = deleteTask(account, task, deleteOperation);
        assertEquals(200, deleted.getResponse().getStatus(), body(deleted));
        byte[] deletedBytes = deleted.getResponse().getContentAsByteArray();
        assertArrayEquals(new long[] {1, 2, 2}, committedTotals(account));

        MvcResult replayedCreate = create(account, createOperation, createPayload);
        assertEquals(201, replayedCreate.getResponse().getStatus(), body(replayedCreate));
        assertArrayEquals(createdBytes, replayedCreate.getResponse().getContentAsByteArray());

        MvcResult replayedDelete = deleteTask(account, task, deleteOperation);
        assertEquals(200, replayedDelete.getResponse().getStatus(), body(replayedDelete));
        assertArrayEquals(deletedBytes, replayedDelete.getResponse().getContentAsByteArray());

        code(create(account, UUID.randomUUID(), createPayload), 409, "task_deleted");

        assertArrayEquals(new long[] {1, 2, 2}, committedTotals(account));
        MvcResult feed = changes(account, null, null);
        assertEquals(200, feed.getResponse().getStatus(), body(feed));
        assertEquals(List.of("1", "2"), JsonPath.read(body(feed), "$.events[*].version"));

        MvcResult liveTasks = tasks(account, null, null);
        assertEquals(200, liveTasks.getResponse().getStatus(), body(liveTasks));
        assertTrue(JsonPath.<List<?>>read(body(liveTasks), "$.items").isEmpty());
    }

    private static MockMvc mockMvc(ConfigurableApplicationContext context) {
        return MockMvcBuilders.webAppContextSetup((WebApplicationContext) context)
                .apply(SecurityMockMvcConfigurers.springSecurity())
                .build();
    }

    private byte[] receiptBody(UUID account, UUID operation) throws Exception {
        try (var connection = dataSource.getConnection();
             var query = connection.prepareStatement(
                     "SELECT body FROM operation_receipts WHERE account_id = ? AND operation_id = ?")) {
            query.setObject(1, account);
            query.setObject(2, operation);
            try (var rows = query.executeQuery()) {
                assertTrue(rows.next(), "expected committed operation receipt");
                return rows.getBytes(1);
            }
        }
    }
}
