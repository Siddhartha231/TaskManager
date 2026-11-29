package com.daymark.server;

import com.jayway.jsonpath.JsonPath;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@Import(PostgresContractIT.TestClock.class)
class PostgresContractIT {
    // Official multi-platform digest for PostgreSQL 18.7 on Debian bookworm.
    @Container
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(DockerImageName.parse(
            "postgres@sha256:e742a2668255221388004f3a42b6150a2103f5054ab3a4a93ae9e4f01e551c35"));

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        properties.add("spring.datasource.username", POSTGRES::getUsername);
        properties.add("spring.datasource.password", POSTGRES::getPassword);
        properties.add("spring.datasource.hikari.jdbc-url", POSTGRES::getJdbcUrl);
        properties.add("spring.datasource.hikari.username", POSTGRES::getUsername);
        properties.add("spring.datasource.hikari.password", POSTGRES::getPassword);
        properties.add("spring.flyway.url", POSTGRES::getJdbcUrl);
        properties.add("spring.flyway.user", POSTGRES::getUsername);
        properties.add("spring.flyway.password", POSTGRES::getPassword);
        properties.add("daymark.cursors.active-key-id", () -> "test");
        properties.add("daymark.cursors.keys.test", () -> "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA");
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class TestClock {
        @Bean
        @Primary
        Clock fixedClock() {
            return Clock.fixed(Instant.parse("2026-12-01T00:30:00Z"), ZoneOffset.UTC);
        }
    }

    @Autowired MockMvc mvc;
    @Autowired TaskMutationService mutations;
    @Autowired PlatformTransactionManager transactions;
    @Autowired JsonMapper json;
    @Autowired Flyway flyway;

    private static RequestPostProcessor account(UUID id) {
        return jwt().jwt(token -> token.subject(id.toString()));
    }
    private static String createBody(UUID id, String title) {
        return "{\"id\":\"" + id + "\",\"created_at\":\"2026-02-28T09:00:00\",\"title\":\"" + title + "\"}";
    }
    private static String updateBody(String title, boolean done, String recurrence) {
        return "{\"title\":\"" + title + "\",\"description\":null,\"due_date\":\"2028-02-29\","
                + "\"priority\":\"HIGH\",\"recurrence\":\"" + recurrence + "\",\"done\":" + done + "}";
    }
    private MvcResult create(UUID account, UUID op, String body) throws Exception {
        return mvc.perform(post("/api/v1/tasks").with(account(account)).header("Idempotency-Key", op)
                .contentType(MediaType.APPLICATION_JSON).content(body)).andReturn();
    }
    private MvcResult update(UUID account, UUID id, UUID op, String body) throws Exception {
        return mvc.perform(put("/api/v1/tasks/{id}", id).with(account(account)).header("Idempotency-Key", op)
                .contentType(MediaType.APPLICATION_JSON).content(body)).andReturn();
    }
    private MvcResult deleteTask(UUID account, UUID id, UUID op) throws Exception {
        return mvc.perform(delete("/api/v1/tasks/{id}", id).with(account(account)).header("Idempotency-Key", op)).andReturn();
    }
    private static String body(MvcResult result) throws Exception { return result.getResponse().getContentAsString(); }
    private static void code(MvcResult result, int status, String code) throws Exception {
        assertEquals(status, result.getResponse().getStatus(), body(result));
        assertEquals(code, JsonPath.read(body(result), "$.code"));
    }

    @Test
    void committedStateAndCursorSurviveAnApplicationRestart() throws Exception {
        UUID account = UUID.randomUUID();
        UUID task = UUID.randomUUID();
        UUID operation = UUID.randomUUID();
        byte[] response = create(account, operation, createBody(task, "durable"))
                .getResponse().getContentAsByteArray();

        String[] settings = {
                "--spring.datasource.url=" + POSTGRES.getJdbcUrl(),
                "--spring.datasource.username=" + POSTGRES.getUsername(),
                "--spring.datasource.password=" + POSTGRES.getPassword(),
                "--spring.datasource.hikari.jdbc-url=" + POSTGRES.getJdbcUrl(),
                "--spring.datasource.hikari.username=" + POSTGRES.getUsername(),
                "--spring.datasource.hikari.password=" + POSTGRES.getPassword(),
                "--spring.flyway.url=" + POSTGRES.getJdbcUrl(),
                "--spring.flyway.user=" + POSTGRES.getUsername(),
                "--spring.flyway.password=" + POSTGRES.getPassword(),
                "--daymark.cursors.active-key-id=test",
                "--daymark.cursors.keys.test=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",
                "--spring.jackson.serialization.indent-output=true",
                "--server.port=0"
        };
        String cursor;
        try (var first = new SpringApplicationBuilder(DaymarkServer.class).run(settings)) {
            first.getBean(Flyway.class).validate();
            cursor = first.getBean(PageTokens.class).issueChange(account, 1);
        }
        try (var restarted = new SpringApplicationBuilder(DaymarkServer.class).run(settings)) {
            var store = restarted.getBean(PostgresTaskRepository.class);
            assertEquals("durable", store.find(account, task).orElseThrow().title());
            assertArrayEquals(response, store.findReceipt(account, operation).orElseThrow().body());
            var replay = restarted.getBean(TaskMutationService.class).execute(account, operation,
                    TaskMutationService.Method.POST, task, TaskWrite.parse(json.readTree(createBody(task, "durable")), null));
            assertEquals(201, replay.status());
            assertArrayEquals(response, replay.body());
            assertEquals(1L, restarted.getBean(PageTokens.class).readChange(cursor, account));
            assertTrue(store.findEventsAfter(account, 1, 1).isEmpty());
        }
    }

    @Test
    void crudHistoryAndDurableReceipts() throws Exception {
        UUID a = UUID.randomUUID(), id = UUID.randomUUID(), op = UUID.randomUUID();
        String request = createBody(id, "  outline  ");
        MvcResult created = create(a, op, request);
        assertEquals(201, created.getResponse().getStatus(), body(created));
        assertEquals("outline", JsonPath.read(body(created), "$.title"));
        assertEquals("MEDIUM", JsonPath.read(body(created), "$.priority"));
        assertEquals("2026-02-28T09:00:00", JsonPath.read(body(created), "$.created_at"));
        assertTrue(((String) JsonPath.read(body(created), "$.updated_at")).endsWith("Z"));
        MvcResult changed = update(a, id, UUID.randomUUID(), updateBody("chapter", false, "NONE"));
        assertEquals(200, changed.getResponse().getStatus(), body(changed));
        assertEquals("2028-02-29", JsonPath.read(body(changed), "$.due_date"));
        MvcResult deleted = deleteTask(a, id, UUID.randomUUID());
        assertEquals(200, deleted.getResponse().getStatus(), body(deleted));
        assertEquals(JsonPath.<String>read(body(deleted), "$.updated_at"), JsonPath.<String>read(body(deleted), "$.deleted_at"));
        assertEquals(body(created), body(create(a, op, request)));
        code(create(a, op, createBody(id, "different")), 409, "idempotency_key_reused");
        code(create(a, UUID.randomUUID(), request), 409, "task_deleted");
        code(update(a, id, UUID.randomUUID(), updateBody("stale", false, "NONE")), 409, "task_deleted");
        assertEquals(body(deleted), body(deleteTask(a, id, UUID.randomUUID())));
        mvc.perform(get("/api/v1/tasks").with(account(a))).andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(0));
        String feed = body(mvc.perform(get("/api/v1/changes").with(account(a))).andExpect(status().isOk()).andReturn());
        List<?> events = JsonPath.read(feed, "$.events");
        assertEquals(3, events.size());
        assertEquals("outline", JsonPath.read(feed, "$.events[0].changes[0].task.title"));
        assertEquals("chapter", JsonPath.read(feed, "$.events[1].changes[0].task.title"));
        assertEquals("delete", JsonPath.read(feed, "$.events[2].changes[0].kind"));
        flyway.validate();
    }

    @Test
    void accountIsolationAuthenticationAndCursorBinding() throws Exception {
        UUID a = UUID.randomUUID(), b = UUID.randomUUID(), id = UUID.randomUUID(), op = UUID.randomUUID();
        assertEquals(201, create(a, op, createBody(id, "first")).getResponse().getStatus());
        assertEquals(201, create(b, op, createBody(id, "second")).getResponse().getStatus());
        UUID onlyA = UUID.randomUUID();
        assertEquals(201, create(a, UUID.randomUUID(), createBody(onlyA, "private")).getResponse().getStatus());
        code(update(b, onlyA, UUID.randomUUID(), updateBody("x", false, "NONE")), 404, "task_not_found");
        code(deleteTask(b, onlyA, UUID.randomUUID()), 404, "task_not_found");
        for (String path : List.of("/api/v1/tasks", "/api/v1/changes")) {
            mvc.perform(get(path)).andExpect(status().isUnauthorized()).andExpect(header().string("WWW-Authenticate", "Bearer"));
            mvc.perform(get(path).header("Authorization", "Bearer accidental-real-token")).andExpect(status().isUnauthorized());
        }
        mvc.perform(post("/api/v1/tasks").contentType(MediaType.APPLICATION_JSON).content(createBody(id, "x")))
                .andExpect(status().isUnauthorized());
        mvc.perform(put("/api/v1/tasks/{id}", id).contentType(MediaType.APPLICATION_JSON).content(updateBody("x", false, "NONE")))
                .andExpect(status().isUnauthorized());
        mvc.perform(delete("/api/v1/tasks/{id}", id)).andExpect(status().isUnauthorized());
        String page = body(mvc.perform(get("/api/v1/tasks").with(account(a)).param("limit", "1")).andExpect(status().isOk()).andReturn());
        String token = JsonPath.read(page, "$.next_page");
        mvc.perform(get("/api/v1/tasks").with(account(b)).param("page", token)).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("invalid_page"));
        mvc.perform(get("/api/v1/changes").with(account(a)).param("after", token)).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("invalid_cursor"));
        String first = body(mvc.perform(get("/api/v1/changes").with(account(a)).param("limit", "1")).andExpect(status().isOk()).andReturn());
        String cursor = JsonPath.read(first, "$.next_cursor");
        mvc.perform(get("/api/v1/changes").with(account(b)).param("after", cursor)).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("invalid_cursor"));
        mvc.perform(get("/api/v1/tasks").with(account(a)).param("page", cursor)).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("invalid_page"));
        String replay = body(mvc.perform(get("/api/v1/changes").with(account(a)).param("after", cursor)).andExpect(status().isOk()).andReturn());
        assertEquals(replay, body(mvc.perform(get("/api/v1/changes").with(account(a)).param("after", cursor)).andExpect(status().isOk()).andReturn()));
    }

    @Test
    void validatesWireInputsAndUuidOrdering() throws Exception {
        UUID a = UUID.randomUUID();
        for (String invalid : List.of("0", "201", "-1", "no")) for (String path : List.of("/api/v1/tasks", "/api/v1/changes"))
            mvc.perform(get(path).with(account(a)).param("limit", invalid)).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("invalid_limit"));
        UUID low = UUID.fromString("7fffffff-ffff-ffff-ffff-ffffffffffff"), high = UUID.fromString("80000000-0000-0000-0000-000000000000");
        assertEquals(201, create(a, UUID.randomUUID(), createBody(high, "high")).getResponse().getStatus());
        assertEquals(201, create(a, UUID.randomUUID(), createBody(low, "low")).getResponse().getStatus());
        String first = body(mvc.perform(get("/api/v1/tasks").with(account(a)).param("limit", "1")).andExpect(status().isOk()).andReturn());
        assertEquals(low.toString(), JsonPath.read(first, "$.items[0].id"));
        String nextPage = JsonPath.read(first, "$.next_page");
        mvc.perform(get("/api/v1/tasks").with(account(a)).param("limit", "1").param("page", nextPage))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].id").value(high.toString()));
        code(create(a, UUID.randomUUID(), createBody(UUID.randomUUID(), " ")), 422, "validation_failed");
        code(create(a, UUID.randomUUID(), createBody(UUID.randomUUID(), "x".repeat(101))), 422, "validation_failed");
        assertEquals(201, create(a, UUID.randomUUID(), createBody(UUID.randomUUID(), "😀".repeat(50))).getResponse().getStatus());
        code(create(a, UUID.randomUUID(), createBody(UUID.randomUUID(), "😀".repeat(51))), 422, "validation_failed");
        mvc.perform(post("/api/v1/tasks").with(account(a)).header("Idempotency-Key", "bad").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("invalid_idempotency_key"));
        mvc.perform(post("/api/v1/tasks").with(account(a)).header("Idempotency-Key", UUID.randomUUID()).contentType(MediaType.APPLICATION_JSON).content("{"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("malformed_json"));
        mvc.perform(post("/api/v1/tasks").with(account(a)).header("Idempotency-Key", UUID.randomUUID()).contentType(MediaType.TEXT_PLAIN).content("{}"))
                .andExpect(status().isUnsupportedMediaType()).andExpect(jsonPath("$.code").value("unsupported_media_type"));
    }

    @Autowired javax.sql.DataSource dataSource;

    @Test
    void simultaneousNormalizedRetryStoresExactlyOneOperation() throws Exception {
        UUID account = UUID.randomUUID();
        UUID task = UUID.randomUUID();
        UUID operation = UUID.randomUUID();
        String firstBody = createBody(task, "  same  ");
        String equivalent = json.writeValueAsString(java.util.Map.of("title", "same", "id", task.toString(),
                "recurrence", "NONE", "priority", "MEDIUM", "done", false, "created_at", "2026-02-28T09:00"));
        CountDownLatch start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> { await(start); return create(account, operation, firstBody); });
            var second = pool.submit(() -> { await(start); return create(account, operation, equivalent); });
            start.countDown();
            MvcResult original = first.get(15, TimeUnit.SECONDS);
            MvcResult replay = second.get(15, TimeUnit.SECONDS);
            assertEquals(201, original.getResponse().getStatus(), body(original));
            assertEquals(201, replay.getResponse().getStatus(), body(replay));
            assertArrayEquals(original.getResponse().getContentAsByteArray(),
                    replay.getResponse().getContentAsByteArray());
        }
        code(create(account, operation, createBody(UUID.randomUUID(), "same")), 409, "idempotency_key_reused");
        code(deleteTask(account, task, operation), 409, "idempotency_key_reused");
        mvc.perform(get("/api/v1/changes").with(account(account)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.events.length()").value(1));
    }

    @Test
    void actualWritersSerializeAroundAPullAndCommitOrderWinsAtEqualTimes() throws Exception {
        proveEditOrder("first", "second");
        proveEditOrder("second", "first");
    }

    private void proveEditOrder(String firstTitle, String lastTitle) throws Exception {
        UUID account = UUID.randomUUID();
        UUID other = UUID.randomUUID();
        UUID task = UUID.randomUUID();
        assertEquals(201, create(account, UUID.randomUUID(), createBody(task, "seed")).getResponse().getStatus());
        String seed = changes(account, null);
        String cursor = JsonPath.read(seed, "$.next_cursor");
        CountDownLatch firstWritten = new CountDownLatch(1);
        CountDownLatch allowCommit = new CountDownLatch(1);
        TaskWrite firstRequest = TaskWrite.parse(json.readTree(updateBody(firstTitle, false, "NONE")), task);

        try (var pool = Executors.newFixedThreadPool(3)) {
            var first = pool.submit(() -> new TransactionTemplate(transactions).execute(status -> {
                var result = mutations.execute(account, UUID.randomUUID(), TaskMutationService.Method.PUT, task,
                        firstRequest);
                firstWritten.countDown();
                await(allowCommit);
                return result;
            }));
            try {
                await(firstWritten);
                var next = pool.submit(() -> update(account, task, UUID.randomUUID(),
                        updateBody(lastTitle, false, "NONE")));
                assertTrue(waitForBlockedTransaction(), "second writer did not wait on the account counter");
                var independent = pool.submit(() -> create(other, UUID.randomUUID(),
                        createBody(UUID.randomUUID(), "independent")));
                assertEquals(201, independent.get(10, TimeUnit.SECONDS).getResponse().getStatus());

                String uncommitted = changes(account, cursor);
                List<?> before = JsonPath.read(uncommitted, "$.events");
                assertTrue(before.isEmpty());
                assertEquals(cursor, JsonPath.read(uncommitted, "$.next_cursor"));

                allowCommit.countDown();
                assertEquals(200, first.get(10, TimeUnit.SECONDS).status());
                assertEquals(200, next.get(10, TimeUnit.SECONDS).getResponse().getStatus());
            } finally {
                allowCommit.countDown();
            }
        }
        String committed = changes(account, cursor);
        assertEquals(List.of("2", "3"), JsonPath.read(committed, "$.events[*].version"));
        assertEquals(firstTitle, JsonPath.read(committed, "$.events[0].changes[0].task.title"));
        assertEquals(lastTitle, JsonPath.read(committed, "$.events[1].changes[0].task.title"));
        String timestamp = JsonPath.read(committed, "$.events[0].changes[0].task.updated_at");
        assertEquals(timestamp, JsonPath.read(committed, "$.events[1].changes[0].task.updated_at"));
        mvc.perform(get("/api/v1/tasks").with(account(account)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].title").value(lastTitle));
    }

    private boolean waitForBlockedTransaction() throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            try (var connection = dataSource.getConnection(); var query = connection.createStatement();
                 var rows = query.executeQuery("""
                         SELECT EXISTS (SELECT FROM pg_stat_activity
                         WHERE cardinality(pg_blocking_pids(pid)) > 0 AND datname = current_database())
                         """)) {
                rows.next();
                if (rows.getBoolean(1)) {
                    return true;
                }
            }
            Thread.sleep(25);
        }
        return false;
    }

    private String changes(UUID account, String cursor) throws Exception {
        var request = get("/api/v1/changes").with(account(account));
        if (cursor != null) {
            request.param("after", cursor);
        }
        return body(mvc.perform(request).andExpect(status().isOk()).andReturn());
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(15, TimeUnit.SECONDS), "concurrent operation timed out");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new AssertionError(ex);
        }
    }

    @Test
    void emptyFeedAndBothCommitOrdersOfEditAndDelete() throws Exception {
        UUID account = UUID.randomUUID();
        String first = changes(account, null);
        List<?> empty = JsonPath.read(first, "$.events");
        assertTrue(empty.isEmpty());
        assertEquals(Boolean.FALSE, JsonPath.read(first, "$.has_more"));
        String zero = JsonPath.read(first, "$.next_cursor");
        assertEquals(first, changes(account, zero));

        UUID editedFirst = UUID.randomUUID();
        UUID deletedFirst = UUID.randomUUID();
        create(account, UUID.randomUUID(), createBody(editedFirst, "a"));
        create(account, UUID.randomUUID(), createBody(deletedFirst, "b"));
        assertEquals(200, update(account, editedFirst, UUID.randomUUID(), updateBody("edited", false, "NONE"))
                .getResponse().getStatus());
        assertEquals(200, deleteTask(account, editedFirst, UUID.randomUUID()).getResponse().getStatus());
        assertEquals(200, deleteTask(account, deletedFirst, UUID.randomUUID()).getResponse().getStatus());
        code(update(account, deletedFirst, UUID.randomUUID(), updateBody("stale", false, "NONE")), 409,
                "task_deleted");
        assertEquals(List.of("upsert", "upsert", "upsert", "delete", "delete"),
                JsonPath.read(changes(account, zero), "$.events[*].changes[0].kind"));
    }

    @Test
    void databaseFailureRollsBackTaskEventCounterAndReceipt() throws Exception {
        UUID a = UUID.randomUUID(), id = UUID.randomUUID(), op = UUID.randomUUID();
        assertEquals(201, create(a, UUID.randomUUID(), createBody(UUID.randomUUID(), "seed")).getResponse().getStatus());
        try (java.sql.Connection c = dataSource.getConnection(); java.sql.Statement s = c.createStatement()) {
            s.execute("CREATE FUNCTION test_reject_change() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION 'test failpoint'; END $$");
            s.execute("CREATE TRIGGER test_reject_change BEFORE INSERT ON change_events FOR EACH ROW EXECUTE FUNCTION test_reject_change()");
        }
        try {
            code(create(a, op, createBody(id, "rolled back")), 500, "storage_error");
        } finally {
            try (java.sql.Connection c = dataSource.getConnection(); java.sql.Statement s = c.createStatement()) {
                s.execute("DROP TRIGGER test_reject_change ON change_events");
                s.execute("DROP FUNCTION test_reject_change()");
            }
        }
        try (java.sql.Connection c = dataSource.getConnection()) {
            for (String sql : List.of("SELECT count(*) FROM tasks WHERE account_id = ? AND task_id = ?", "SELECT count(*) FROM operation_receipts WHERE account_id = ? AND operation_id = ?")) {
                try (java.sql.PreparedStatement q = c.prepareStatement(sql)) {
                    q.setObject(1, a); q.setObject(2, sql.contains("tasks") ? id : op);
                    try (java.sql.ResultSet rows = q.executeQuery()) { rows.next(); assertEquals(0, rows.getInt(1)); }
                }
            }
        }
        MvcResult retried = create(a, op, createBody(id, "rolled back"));
        assertEquals(201, retried.getResponse().getStatus(), body(retried));
        assertEquals("2", JsonPath.read(body(retried), "$.version"));
    }

    @Test
    void recurringCompletionIsOneEventWithStableSuccessorAcrossUndoAndRedo() throws Exception {
        UUID a = UUID.randomUUID(), parent = UUID.fromString("16e7a8dd-2166-4c2f-b2f4-dcb8060e6908");
        String expectedChild = "27c52644-98bc-5bcd-941c-6da63e68750a";
        String request = "{\"id\":\"" + parent + "\",\"created_at\":\"2026-02-28T09:00:00\",\"title\":\"recurring\",\"due_date\":\"2028-02-29\",\"recurrence\":\"DAILY\"}";
        assertEquals(201, create(a, UUID.randomUUID(), request).getResponse().getStatus());
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var start = new java.util.concurrent.CountDownLatch(1);
            var first = pool.submit(() -> { start.await(); return update(a, parent, UUID.randomUUID(), updateBody("recurring", true, "DAILY")); });
            var second = pool.submit(() -> { start.await(); return update(a, parent, UUID.randomUUID(), updateBody("recurring", true, "DAILY")); });
            start.countDown();
            assertEquals(200, first.get(15, java.util.concurrent.TimeUnit.SECONDS).getResponse().getStatus());
            assertEquals(200, second.get(15, java.util.concurrent.TimeUnit.SECONDS).getResponse().getStatus());
        } finally { pool.shutdownNow(); }
        String feed = body(mvc.perform(get("/api/v1/changes").with(account(a)).param("limit", "1")).andExpect(status().isOk()).andReturn());
        String cursor = JsonPath.read(feed, "$.next_cursor");
        String completion = body(mvc.perform(get("/api/v1/changes").with(account(a)).param("after", cursor).param("limit", "1")).andExpect(status().isOk()).andReturn());
        assertEquals(2, ((List<?>) JsonPath.read(completion, "$.events[0].changes")).size());
        assertEquals(expectedChild, JsonPath.read(completion, "$.events[0].changes[1].task.id"));
        assertEquals("2028-03-01", JsonPath.read(completion, "$.events[0].changes[1].task.due_date"));
        assertEquals(200, update(a, parent, UUID.randomUUID(), updateBody("recurring", false, "DAILY")).getResponse().getStatus());
        assertEquals(200, update(a, parent, UUID.randomUUID(), updateBody("recurring", true, "DAILY")).getResponse().getStatus());
        String tasks = body(mvc.perform(get("/api/v1/tasks").with(account(a))).andExpect(status().isOk()).andReturn());
        assertEquals(2, ((List<?>) JsonPath.read(tasks, "$.items")).size());
        assertEquals(200, deleteTask(a, UUID.fromString(expectedChild), UUID.randomUUID()).getResponse().getStatus());
        assertEquals(200, update(a, parent, UUID.randomUUID(), updateBody("recurring", false, "DAILY")).getResponse().getStatus());
        assertEquals(200, update(a, parent, UUID.randomUUID(), updateBody("recurring", true, "DAILY")).getResponse().getStatus());
        tasks = body(mvc.perform(get("/api/v1/tasks").with(account(a))).andExpect(status().isOk()).andReturn());
        assertEquals(1, ((List<?>) JsonPath.read(tasks, "$.items")).size());
    }

    @Test
    void utcDeterminesTomorrowAndAlreadyDoneImportsCreateNoSuccessor() throws Exception {
        UUID account = UUID.randomUUID();
        UUID parent = UUID.randomUUID();
        UUID imported = UUID.randomUUID();
        String importedBody = createBody(imported, "imported").replaceFirst("\\{", "{\"done\":true,\"recurrence\":\"DAILY\",");
        assertEquals(201, create(account, UUID.randomUUID(), importedBody).getResponse().getStatus());

        String original = createBody(parent, "scheduled").replace("09:00:00", "09:00:00.123456789");
        assertEquals(201, create(account, UUID.randomUUID(), original).getResponse().getStatus());
        String edit = updateBody("scheduled", true, "DAILY").replace("\"2028-02-29\"", "null");
        MvcResult completed = update(account, parent, UUID.randomUUID(), edit);
        assertEquals(200, completed.getResponse().getStatus(), body(completed));
        assertEquals("2026-02-28T09:00:00.123456789", JsonPath.read(body(completed), "$.created_at"));

        String feed = changes(account, null);
        assertEquals(List.of("1", "2", "3"), JsonPath.read(feed, "$.events[*].version"));
        List<?> importChanges = JsonPath.read(feed, "$.events[0].changes");
        assertEquals(1, importChanges.size());
        assertEquals("2026-12-02", JsonPath.read(feed, "$.events[2].changes[1].task.due_date"));
        assertEquals("2026-12-01T00:30:00Z", JsonPath.read(feed, "$.events[2].changes[1].task.updated_at"));
    }

    @Test
    void recurringSuccessorCollisionLeavesParentUnchanged() throws Exception {
        UUID a = UUID.randomUUID(), parent = UUID.fromString("16e7a8dd-2166-4c2f-b2f4-dcb8060e6908");
        UUID child = UUID.fromString("27c52644-98bc-5bcd-941c-6da63e68750a");
        assertEquals(201, create(a, UUID.randomUUID(), createBody(child, "occupied")).getResponse().getStatus());
        String request = "{\"id\":\"" + parent + "\",\"created_at\":\"2026-02-28T09:00:00\",\"title\":\"parent\",\"recurrence\":\"DAILY\"}";
        assertEquals(201, create(a, UUID.randomUUID(), request).getResponse().getStatus());
        code(update(a, parent, UUID.randomUUID(), updateBody("parent", true, "DAILY")), 409, "task_exists");
        String feed = body(mvc.perform(get("/api/v1/changes").with(account(a))).andExpect(status().isOk()).andReturn());
        assertEquals(2, ((List<?>) JsonPath.read(feed, "$.events")).size());
        String listing = body(mvc.perform(get("/api/v1/tasks").with(account(a))).andExpect(status().isOk()).andReturn());
        assertEquals(Boolean.FALSE, JsonPath.read(listing, "$.items[0].done"));
        assertEquals(200, deleteTask(a, child, UUID.randomUUID()).getResponse().getStatus());
        code(update(a, parent, UUID.randomUUID(), updateBody("parent", true, "DAILY")), 409, "task_deleted");
        List<?> finalEvents = JsonPath.read(changes(a, null), "$.events");
        assertEquals(3, finalEvents.size());
    }
}
