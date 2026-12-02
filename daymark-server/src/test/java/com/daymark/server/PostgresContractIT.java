package com.daymark.server;

import com.jayway.jsonpath.JsonPath;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.stream.LongStream;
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
            return Clock.fixed(Instant.parse("2026-12-01T00:30:00.123456789Z"), ZoneOffset.ofHours(-8));
        }
    }

    @Autowired MockMvc mvc;
    @Autowired TaskMutationService mutations;
    @Autowired PlatformTransactionManager transactions;
    @Autowired JsonMapper json;
    @Autowired Flyway flyway;

    private RequestPostProcessor account(UUID id) {
        new JdbcTemplate(dataSource).update("INSERT INTO accounts(account_id) VALUES (?) ON CONFLICT DO NOTHING", id);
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

    @ParameterizedTest
    @ValueSource(strings = {"0001-01-01", "9999-12-31", "2028-02-29"})
    void dueDatesRoundTripThroughCreateListUpdateAndDelete(String dueDate) throws Exception {
        UUID account = UUID.randomUUID();
        UUID task = UUID.randomUUID();
        String request = createBody(task, "calendar date")
                .replace("}", ",\"due_date\":\"" + dueDate + "\"}");
        MvcResult created = create(account, UUID.randomUUID(), request);
        assertEquals(201, created.getResponse().getStatus(), body(created));
        assertEquals(dueDate, JsonPath.read(body(created), "$.due_date"));
        mvc.perform(get("/api/v1/tasks").with(account(account)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].due_date").value(dueDate));

        String edit = updateBody("updated", false, "NONE").replace("2028-02-29", dueDate);
        MvcResult updated = update(account, task, UUID.randomUUID(), edit);
        assertEquals(200, updated.getResponse().getStatus(), body(updated));
        assertEquals(dueDate, JsonPath.read(body(updated), "$.due_date"));
        mvc.perform(get("/api/v1/tasks").with(account(account)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].title").value("updated"))
                .andExpect(jsonPath("$.items[0].due_date").value(dueDate));

        MvcResult deleted = deleteTask(account, task, UUID.randomUUID());
        assertEquals(200, deleted.getResponse().getStatus(), body(deleted));
        assertEquals(task.toString(), JsonPath.read(body(deleted), "$.id"));
        mvc.perform(get("/api/v1/tasks").with(account(account)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(0));
    }

    @Test
    void readsAndDeletesAnExistingYearZeroLeapDayWithoutRewritingIt() throws Exception {
        UUID account = UUID.randomUUID();
        UUID task = UUID.randomUUID();
        String creationTime = "0000-02-29T09:00:00.123456789";
        String request = createBody(task, "legacy date").replace("2026-02-28T09:00:00", creationTime);
        assertEquals(201, create(account, UUID.randomUUID(), request).getResponse().getStatus());

        try (var connection = dataSource.getConnection();
             var statement = connection.prepareStatement("""
                     UPDATE tasks SET due_date = DATE '0001-02-29 BC' WHERE account_id = ? AND task_id = ?
                     """)) {
            statement.setObject(1, account);
            statement.setObject(2, task);
            assertEquals(1, statement.executeUpdate());
        }

        mvc.perform(get("/api/v1/tasks").with(account(account)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].due_date").value("0000-02-29"))
                .andExpect(jsonPath("$.items[0].created_at").value(creationTime));
        assertEquals(200, deleteTask(account, task, UUID.randomUUID()).getResponse().getStatus());
        mvc.perform(get("/api/v1/tasks").with(account(account)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(0));
        try (var connection = dataSource.getConnection();
             var statement = connection.prepareStatement("""
                     SELECT due_date = DATE '0001-02-29 BC' AS preserved FROM tasks
                     WHERE account_id = ? AND task_id = ? AND deleted_at IS NOT NULL
                     """)) {
            statement.setObject(1, account);
            statement.setObject(2, task);
            try (var rows = statement.executeQuery()) {
                assertTrue(rows.next());
                assertTrue(rows.getBoolean("preserved"));
            }
        }
    }

    @Test
    void readsAndDeletesTheEarliestFinitePostgresDueDateWithoutRewritingIt() throws Exception {
        UUID account = UUID.randomUUID();
        UUID task = UUID.randomUUID();
        String storedDate = "4714-11-24 BC";
        createWithStoredDueDate(account, task, storedDate);

        // ISO proleptic years count 1 BC as year zero, so 4714 BC is year -4713.
        mvc.perform(get("/api/v1/tasks").with(account(account)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].due_date").value("-4713-11-24"));
        MvcResult deleted = deleteTask(account, task, UUID.randomUUID());
        assertEquals(200, deleted.getResponse().getStatus(), body(deleted));
        assertEquals(storedDate, tombstonedDueDate(account, task));
    }

    @ParameterizedTest
    @CsvSource({"infinity, +999999999-12-31", "-infinity, -999999999-01-01"})
    void listsStoredInfiniteDueDatesIncludingAsLookahead(String storedDate, String wireDate) throws Exception {
        UUID account = UUID.randomUUID();
        UUID first = UUID.fromString("00000000-0000-0000-0000-000000000001");
        UUID second = UUID.fromString("00000000-0000-0000-0000-000000000002");
        assertEquals(201, create(account, UUID.randomUUID(), createBody(first, "first")).getResponse().getStatus());
        createWithStoredDueDate(account, second, storedDate);

        String page = body(mvc.perform(get("/api/v1/tasks").with(account(account)).param("limit", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].id").value(first.toString()))
                .andExpect(jsonPath("$.next_page").isString()).andReturn());
        String nextPage = JsonPath.read(page, "$.next_page");
        mvc.perform(get("/api/v1/tasks").with(account(account)).param("limit", "1").param("page", nextPage))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].id").value(second.toString()))
                .andExpect(jsonPath("$.items[0].due_date").value(wireDate));
        mvc.perform(get("/api/v1/tasks").with(account(account)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[1].due_date").value(wireDate));
    }

    @ParameterizedTest
    @ValueSource(strings = {"infinity", "-infinity"})
    void replacesAStoredInfiniteDueDateOnPut(String storedDate) throws Exception {
        UUID account = UUID.randomUUID();
        UUID task = UUID.randomUUID();
        createWithStoredDueDate(account, task, storedDate);

        MvcResult updated = update(account, task, UUID.randomUUID(), updateBody("updated", false, "NONE"));
        assertEquals(200, updated.getResponse().getStatus(), body(updated));
        assertEquals("2028-02-29", JsonPath.read(body(updated), "$.due_date"));
        // The response is built from the request, so also prove PostgreSQL stored the replacement.
        assertEquals(1L, committedCount(
                "SELECT count(*) FROM tasks WHERE account_id = ? AND task_id = ? AND due_date = DATE '2028-02-29'",
                account, task));
        mvc.perform(get("/api/v1/tasks").with(account(account)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].due_date").value("2028-02-29"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"infinity", "-infinity"})
    void deletesATaskWithoutRewritingItsStoredInfiniteDueDate(String storedDate) throws Exception {
        UUID account = UUID.randomUUID();
        UUID task = UUID.randomUUID();
        createWithStoredDueDate(account, task, storedDate);

        MvcResult deleted = deleteTask(account, task, UUID.randomUUID());
        assertEquals(200, deleted.getResponse().getStatus(), body(deleted));
        assertEquals(storedDate, tombstonedDueDate(account, task));
    }

    private void createWithStoredDueDate(UUID account, UUID task, String storedDate) throws Exception {
        MvcResult created = create(account, UUID.randomUUID(), createBody(task, "legacy date"));
        assertEquals(201, created.getResponse().getStatus(), body(created));
        assertEquals(1, new JdbcTemplate(dataSource).update("""
                UPDATE tasks SET due_date = CAST(? AS date) WHERE account_id = ? AND task_id = ?
                """, storedDate, account, task));
    }

    private String tombstonedDueDate(UUID account, UUID task) {
        return new JdbcTemplate(dataSource).queryForObject("""
                SELECT due_date::text FROM tasks WHERE account_id = ? AND task_id = ? AND deleted_at IS NOT NULL
                """, String.class, account, task);
    }

    @Test
    void simultaneousNormalizedRetryStoresExactlyOneOperation() throws Exception {
        UUID account = UUID.randomUUID();
        account(account);
        UUID task = UUID.randomUUID();
        UUID operation = UUID.randomUUID();
        String firstBody = createBody(task, "  same  ");
        String equivalent = json.writeValueAsString(java.util.Map.of("title", "same", "id", task.toString(),
                "recurrence", "NONE", "priority", "MEDIUM", "done", false, "created_at", "2026-02-28T09:00"));
        TaskWrite firstWrite = TaskWrite.parse(json.readTree(firstBody), null);
        TaskWrite equivalentWrite = TaskWrite.parse(json.readTree(equivalent), null);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        Writer<TaskMutationService.Result> original = null, retry = null;
        try {
            // The account is new, so the original holds the uncommitted counter insertion and its receipt.
            original = new Writer<>(pool, true, () -> mutations.execute(account, operation,
                    TaskMutationService.Method.POST, task, firstWrite));
            original.awaitWritten();
            retry = new Writer<>(pool, false, () -> mutations.execute(account, operation,
                    TaskMutationService.Method.POST, task, equivalentWrite));
            awaitBlockedOnAccountCounter(account, retry.pid(), original.pid());
            assertEquals(0L, committedCount("SELECT count(*) FROM operation_receipts WHERE account_id = ?", account));
            assertFalse(retry.result.isDone(), "the retry must wait before it can look up the receipt");

            original.release.countDown();
            TaskMutationService.Result stored = original.result.get(15, TimeUnit.SECONDS);
            TaskMutationService.Result replayed = retry.result.get(15, TimeUnit.SECONDS);
            assertEquals(201, stored.status());
            assertEquals(201, replayed.status());
            assertArrayEquals(stored.body(), replayed.body());

            MvcResult httpReplay = create(account, operation, firstBody);
            assertEquals(201, httpReplay.getResponse().getStatus(), body(httpReplay));
            assertArrayEquals(stored.body(), httpReplay.getResponse().getContentAsByteArray());
        } finally {
            finish(pool, original, retry);
        }
        assertEquals(1L, committedCount("SELECT count(*) FROM tasks WHERE account_id = ?", account));
        assertEquals(1L, committedCount("SELECT count(*) FROM change_events WHERE account_id = ?", account));
        assertEquals(1L, committedCount("SELECT count(*) FROM operation_receipts WHERE account_id = ?", account));
        assertEquals(1L, committedCount("SELECT count(*) FROM operation_receipts WHERE account_id = ? AND operation_id = ?",
                account, operation));
        assertContiguousHistory(account, 1);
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
        UUID task = UUID.randomUUID();
        assertEquals(201, create(account, UUID.randomUUID(), createBody(task, "seed")).getResponse().getStatus());
        String cursor = JsonPath.read(changes(account, null), "$.next_cursor");
        TaskWrite firstRequest = TaskWrite.parse(json.readTree(updateBody(firstTitle, false, "NONE")), task);
        TaskWrite lastRequest = TaskWrite.parse(json.readTree(updateBody(lastTitle, false, "NONE")), task);

        ExecutorService pool = Executors.newFixedThreadPool(4);
        Writer<TaskMutationService.Result> first = null, next = null;
        try {
            first = new Writer<>(pool, true, () -> mutations.execute(account, UUID.randomUUID(),
                    TaskMutationService.Method.PUT, task, firstRequest));
            first.awaitWritten();
            next = new Writer<>(pool, false, () -> mutations.execute(account, UUID.randomUUID(),
                    TaskMutationService.Method.PUT, task, lastRequest));
            awaitBlockedOnAccountCounter(account, next.pid(), first.pid());
            assertOpenWriteIsIsolated(pool, account, cursor);
            assertFalse(next.result.isDone(), "the second writer must still be waiting");

            first.release.countDown();
            assertEquals(200, first.result.get(15, TimeUnit.SECONDS).status());
            assertEquals(200, next.result.get(15, TimeUnit.SECONDS).status());
        } finally {
            finish(pool, first, next);
        }
        String committed = changes(account, cursor);
        assertEquals(List.of("2", "3"), JsonPath.read(committed, "$.events[*].version"));
        assertEquals(firstTitle, JsonPath.read(committed, "$.events[0].changes[0].task.title"));
        assertEquals(lastTitle, JsonPath.read(committed, "$.events[1].changes[0].task.title"));
        String timestamp = JsonPath.read(committed, "$.events[0].changes[0].task.updated_at");
        assertEquals(timestamp, JsonPath.read(committed, "$.events[1].changes[0].task.updated_at"));
        assertContiguousHistory(account, 3);
        mvc.perform(get("/api/v1/tasks").with(account(account)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].title").value(lastTitle));
    }

    @Test
    void writersOfDifferentTasksInOneAccountSerializeOnTheAccountCounter() throws Exception {
        UUID account = UUID.randomUUID();
        UUID firstTask = UUID.fromString("f0000000-0000-0000-0000-000000000001");
        UUID secondTask = UUID.fromString("10000000-0000-0000-0000-000000000002");
        assertEquals(201, create(account, UUID.randomUUID(), createBody(UUID.randomUUID(), "seed")).getResponse().getStatus());
        String cursor = JsonPath.read(changes(account, null), "$.next_cursor");
        TaskWrite firstRequest = TaskWrite.parse(json.readTree(createBody(firstTask, "first")), null);
        TaskWrite secondRequest = TaskWrite.parse(json.readTree(createBody(secondTask, "second")), null);

        ExecutorService pool = Executors.newFixedThreadPool(4);
        Writer<TaskMutationService.Result> first = null, second = null;
        try {
            first = new Writer<>(pool, true, () -> mutations.execute(account, UUID.randomUUID(),
                    TaskMutationService.Method.POST, firstTask, firstRequest));
            first.awaitWritten();
            second = new Writer<>(pool, false, () -> mutations.execute(account, UUID.randomUUID(),
                    TaskMutationService.Method.POST, secondTask, secondRequest));
            // Neither task row exists before the writers start, so only the shared counter can block the second.
            awaitBlockedOnAccountCounter(account, second.pid(), first.pid());
            assertOpenWriteIsIsolated(pool, account, cursor);
            assertFalse(second.result.isDone(), "the second writer must still be waiting");

            first.release.countDown();
            assertEquals(201, first.result.get(15, TimeUnit.SECONDS).status());
            assertEquals(201, second.result.get(15, TimeUnit.SECONDS).status());
        } finally {
            finish(pool, first, second);
        }
        String committed = changes(account, cursor);
        assertEquals(List.of("2", "3"), JsonPath.read(committed, "$.events[*].version"));
        assertEquals(List.of(firstTask.toString(), secondTask.toString()),
                JsonPath.read(committed, "$.events[*].changes[0].task.id"));
        assertContiguousHistory(account, 3);
    }

    /** While a writer holds the account counter: other accounts commit and pulls finish without uncommitted data. */
    private void assertOpenWriteIsIsolated(ExecutorService pool, UUID account, String cursor) throws Exception {
        UUID other = UUID.randomUUID(), otherTask = UUID.randomUUID();
        var independent = pool.submit(() -> create(other, UUID.randomUUID(), createBody(otherTask, "independent")));
        MvcResult committedElsewhere = independent.get(10, TimeUnit.SECONDS);
        assertEquals(201, committedElsewhere.getResponse().getStatus(), body(committedElsewhere));
        assertEquals(1L, committedCount("SELECT count(*) FROM tasks WHERE account_id = ? AND task_id = ?", other, otherTask));

        String pulled = pool.submit(() -> changes(account, cursor)).get(5, TimeUnit.SECONDS);
        assertTrue(((List<?>) JsonPath.read(pulled, "$.events")).isEmpty(), "uncommitted events were returned");
        assertEquals(cursor, JsonPath.read(pulled, "$.next_cursor"), "the cursor advanced past uncommitted events");
        assertEquals(Boolean.FALSE, JsonPath.read(pulled, "$.has_more"));
        String fromStart = pool.submit(() -> changes(account, null)).get(5, TimeUnit.SECONDS);
        assertEquals(List.of("1"), JsonPath.read(fromStart, "$.events[*].version"));
    }

    /**
     * A writer whose work runs in its own bounded transaction on a pool thread. Its backend PID comes from the
     * connection bound to that transaction. A holding writer keeps the transaction open after its work until released.
     */
    private final class Writer<T> {
        final CompletableFuture<Integer> backend = new CompletableFuture<>();
        final CountDownLatch written = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final Future<T> result;

        Writer(ExecutorService pool, boolean hold, Supplier<T> work) {
            result = pool.submit(() -> {
                try {
                    return boundedTransaction().execute(status -> {
                        JdbcTemplate session = new JdbcTemplate(dataSource);
                        session.execute("SET LOCAL lock_timeout = '20s'");
                        session.execute("SET LOCAL statement_timeout = '30s'");
                        backend.complete(session.queryForObject("SELECT pg_backend_pid()", Integer.class));
                        T value;
                        try {
                            value = work.get();
                        } finally {
                            // Wakes a waiting test even on failure, so it reports this writer's real exception.
                            written.countDown();
                        }
                        if (hold) {
                            await(release, 45);
                        }
                        return value;
                    });
                } catch (RuntimeException | Error ex) {
                    backend.completeExceptionally(ex);
                    throw ex;
                }
            });
        }

        int pid() throws Exception {
            return backend.get(10, TimeUnit.SECONDS);
        }

        /** Waits until the work has run; rethrows the writer's own failure instead of a latch timeout. */
        void awaitWritten() throws Exception {
            await(written);
            if (result.isDone()) {
                result.get(0, TimeUnit.SECONDS);
            }
        }
    }

    /** Matches production: TaskMutationService declares READ_COMMITTED, which is ignored when it joins this one. */
    private TransactionTemplate boundedTransaction() {
        TransactionTemplate template = new TransactionTemplate(transactions);
        template.setTimeout(60);
        template.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_READ_COMMITTED);
        return template;
    }

    /** Releases every holder, then waits a bounded time for all writers to finish. */
    private static void finish(ExecutorService pool, Writer<?>... writers) throws InterruptedException {
        for (Writer<?> writer : writers) {
            if (writer != null) {
                writer.release.countDown();
            }
        }
        pool.shutdown();
        if (!pool.awaitTermination(60, TimeUnit.SECONDS)) {
            pool.shutdownNow();
            fail("concurrent writers did not finish");
        }
    }

    /**
     * Waits until the blocked backend is waiting only for the blocking backend, then checks that the wait is for the
     * blocker's transaction on the account counter and does not involve any task-row lock.
     * Supports exactly two writers per account: a third waiter queues on a tuple lock and has two blocking PIDs.
     */
    private void awaitBlockedOnAccountCounter(UUID account, int blocked, int blocking) throws Exception {
        assertNotEquals(blocked, blocking);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        String observed = "no activity row";
        while (System.nanoTime() < deadline) {
            try (var connection = dataSource.getConnection(); var query = connection.prepareStatement("""
                    SELECT pg_blocking_pids(pid) = ARRAY[?]::integer[], wait_event_type, state, query
                    FROM pg_stat_activity WHERE pid = ?
                    """)) {
                query.setInt(1, blocking);
                query.setInt(2, blocked);
                try (var rows = query.executeQuery()) {
                    if (rows.next()) {
                        observed = "blocked by expected writer=" + rows.getBoolean(1) + ", wait=" + rows.getString(2)
                                + ", state=" + rows.getString(3) + ", query=" + rows.getString(4);
                        if (rows.getBoolean(1) && "Lock".equals(rows.getString(2))) {
                            assertEquals("active", rows.getString(3));
                            assertTrue(rows.getString(4).contains("account_change_counters"), observed);
                            assertCounterLockDetails(connection, account, blocked, blocking);
                            return;
                        }
                    }
                }
            }
            Thread.sleep(10);
        }
        fail("backend " + blocked + " was not observed waiting for backend " + blocking + ": " + observed);
    }

    private static void assertCounterLockDetails(java.sql.Connection connection, UUID account, int blocked, int blocking)
            throws Exception {
        try (var query = connection.prepareStatement("""
                SELECT l.locktype, l.transactionid::text = h.backend_xid::text
                FROM pg_locks l JOIN pg_stat_activity h ON h.pid = ?
                WHERE l.pid = ? AND NOT l.granted
                """)) {
            query.setInt(1, blocking);
            query.setInt(2, blocked);
            try (var rows = query.executeQuery()) {
                assertTrue(rows.next(), "the blocked backend has no ungranted lock");
                assertEquals("transactionid", rows.getString(1));
                assertTrue(rows.getBoolean(2), "the blocked backend waits for a different transaction");
                assertFalse(rows.next(), "the blocked backend waits for more than one lock");
            }
        }
        try (var query = connection.prepareStatement("""
                SELECT (SELECT count(*) FROM pg_locks WHERE pid = ? AND relation = 'tasks'::regclass),
                       (SELECT state FROM pg_stat_activity WHERE pid = ?)
                """)) {
            query.setInt(1, blocked);
            query.setInt(2, blocking);
            try (var rows = query.executeQuery()) {
                rows.next();
                assertEquals(0L, rows.getLong(1), "the blocked writer must not be holding or waiting on task locks");
                assertEquals("idle in transaction", rows.getString(2), "the blocking writer must still be uncommitted");
            }
        }
        // Row locks are not listed in pg_locks. For an existing counter, the committed row's xmax names the
        // transaction that locked and updated it. A new account's counter row is still invisible here; the
        // transaction-id wait checked above is the proof in that case.
        try (var query = connection.prepareStatement("""
                SELECT c.xmax::text = h.backend_xid::text
                FROM account_change_counters c JOIN pg_stat_activity h ON h.pid = ?
                WHERE c.account_id = ?
                """)) {
            query.setInt(1, blocking);
            query.setObject(2, account);
            try (var rows = query.executeQuery()) {
                if (rows.next()) {
                    assertTrue(rows.getBoolean(1), "the blocking writer must hold the account counter row");
                }
            }
        }
    }

    /** Reads through a separate pooled connection, so only committed rows are visible. */
    private long committedCount(String sql, Object... values) throws Exception {
        try (var connection = dataSource.getConnection(); var query = connection.prepareStatement(sql)) {
            for (int i = 0; i < values.length; i++) {
                query.setObject(i + 1, values[i]);
            }
            try (var rows = query.executeQuery()) {
                rows.next();
                return rows.getLong(1);
            }
        }
    }

    /** The committed counter equals the newest event, and events run 1..counter without gaps. */
    private void assertContiguousHistory(UUID account, long expectedLast) throws Exception {
        assertEquals(expectedLast, committedCount(
                "SELECT last_version FROM account_change_counters WHERE account_id = ?", account));
        List<Long> versions = new java.util.ArrayList<>();
        try (var connection = dataSource.getConnection(); var query = connection.prepareStatement(
                "SELECT version FROM change_events WHERE account_id = ? ORDER BY version")) {
            query.setObject(1, account);
            try (var rows = query.executeQuery()) {
                while (rows.next()) {
                    versions.add(rows.getLong(1));
                }
            }
        }
        assertEquals(LongStream.rangeClosed(1, expectedLast).boxed().toList(), versions);
    }

    private String changes(UUID account, String cursor) throws Exception {
        var request = get("/api/v1/changes").with(account(account));
        if (cursor != null) {
            request.param("after", cursor);
        }
        return body(mvc.perform(request).andExpect(status().isOk()).andReturn());
    }

    private static void await(CountDownLatch latch) {
        await(latch, 15);
    }

    private static void await(CountDownLatch latch, long seconds) {
        try {
            assertTrue(latch.await(seconds, TimeUnit.SECONDS), "concurrent operation timed out");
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
    void lateFailureAfterAllFourWritesRollsBackEverything() throws Exception {
        proveLateRollback(false);
        proveLateRollback(true);
    }

    private record CommittedState(String titleJson, long taskVersion, String updatedAt, long counter, long events,
                                  long receipts) { }

    private CommittedState committedState(UUID account, UUID task) throws Exception {
        try (var connection = dataSource.getConnection(); var query = connection.prepareStatement("""
                SELECT t.title_json, t.version, t.updated_at::text, c.last_version,
                       (SELECT count(*) FROM change_events e WHERE e.account_id = c.account_id),
                       (SELECT count(*) FROM operation_receipts r WHERE r.account_id = c.account_id)
                FROM tasks t JOIN account_change_counters c ON c.account_id = t.account_id
                WHERE t.account_id = ? AND t.task_id = ?
                """)) {
            query.setObject(1, account);
            query.setObject(2, task);
            try (var rows = query.executeQuery()) {
                assertTrue(rows.next());
                return new CommittedState(rows.getString(1), rows.getLong(2), rows.getString(3), rows.getLong(4),
                        rows.getLong(5), rows.getLong(6));
            }
        }
    }

    /**
     * Runs a real PUT inside an outer test transaction, proves the task, counter, event and receipt are all written
     * and visible only inside that transaction, then fails it. Both failure mechanisms live only in this test: an
     * explicit rollback of the outer transaction, or a test-inserted row that violates a deferred reference at commit.
     */
    private void proveLateRollback(boolean deferredCommitFailure) throws Exception {
        UUID account = UUID.randomUUID(), task = UUID.randomUUID(), operation = UUID.randomUUID();
        assertEquals(201, create(account, UUID.randomUUID(), createBody(task, "before")).getResponse().getStatus());
        CommittedState before = committedState(account, task);
        assertEquals(new CommittedState("\"before\"", 1, before.updatedAt(), 1, 1, 1), before);
        String edit = updateBody("partial", false, "NONE");
        TaskWrite request = TaskWrite.parse(json.readTree(edit), task);

        TransactionTemplate outer = boundedTransaction();
        var callbackFinished = new java.util.concurrent.atomic.AtomicBoolean();
        Runnable failingTransaction = () -> outer.executeWithoutResult(status -> {
            JdbcTemplate inside = new JdbcTemplate(dataSource);
            inside.execute("SET LOCAL statement_timeout = '30s'");
            assertEquals(200, mutations.execute(account, operation, TaskMutationService.Method.PUT, task, request).status());

            assertEquals("\"partial\"", inside.queryForObject(
                    "SELECT title_json FROM tasks WHERE account_id = ? AND task_id = ? AND version = 2", String.class, account, task));
            assertEquals(2L, inside.queryForObject(
                    "SELECT last_version FROM account_change_counters WHERE account_id = ?", Long.class, account));
            assertEquals(1L, inside.queryForObject(
                    "SELECT count(*) FROM change_events WHERE account_id = ? AND version = 2", Long.class, account));
            assertEquals(2L, inside.queryForObject(
                    "SELECT event_version FROM operation_receipts WHERE account_id = ? AND operation_id = ?", Long.class,
                    account, operation));
            try {
                assertEquals(before, committedState(account, task), "uncommitted writes leaked to another connection");
            } catch (Exception ex) {
                throw new AssertionError(ex);
            }

            if (deferredCommitFailure) {
                inside.update("""
                        INSERT INTO operation_receipts(account_id, operation_id, method, target_id, fingerprint, status, body, event_version)
                        VALUES (?, ?, 'POST', ?, ?, 201, ?, 999)
                        """, account, UUID.randomUUID(), UUID.randomUUID(), new byte[33], new byte[] {1});
            } else {
                status.setRollbackOnly();
            }
            callbackFinished.set(true);
        });
        if (deferredCommitFailure) {
            RuntimeException failure = assertThrows(RuntimeException.class, failingTransaction::run);
            assertEquals("23503", sqlState(failure), String.valueOf(failure));
            assertTrue(callbackFinished.get(), "the deferred reference must fail at commit, not at the insert");
        } else {
            failingTransaction.run();
            assertTrue(callbackFinished.get());
        }

        assertEquals(before, committedState(account, task), "a partial write survived the rollback");
        assertEquals(0L, committedCount("SELECT count(*) FROM operation_receipts WHERE account_id = ? AND operation_id = ?",
                account, operation));
        assertContiguousHistory(account, 1);

        MvcResult retried = update(account, task, operation, edit);
        assertEquals(200, retried.getResponse().getStatus(), body(retried));
        assertEquals("2", JsonPath.read(body(retried), "$.version"));
        MvcResult replayed = update(account, task, operation, edit);
        assertArrayEquals(retried.getResponse().getContentAsByteArray(), replayed.getResponse().getContentAsByteArray());
        CommittedState after = committedState(account, task);
        assertEquals("\"partial\"", after.titleJson());
        assertEquals(2L, after.taskVersion());
        assertEquals(2L, after.events(), "the retry committed exactly one event");
        assertEquals(2L, after.receipts());
        assertContiguousHistory(account, 2);
    }

    private static String sqlState(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof java.sql.SQLException sql) {
                return sql.getSQLState();
            }
        }
        return null;
    }

    @Test
    void recurringCompletionIsOneEventWithStableSuccessorAcrossUndoAndRedo() throws Exception {
        UUID a = UUID.randomUUID(), parent = UUID.fromString("16e7a8dd-2166-4c2f-b2f4-dcb8060e6908");
        String expectedChild = "27c52644-98bc-5bcd-941c-6da63e68750a";
        String request = "{\"id\":\"" + parent + "\",\"created_at\":\"2026-02-28T09:00:00\",\"title\":\"recurring\",\"due_date\":\"2028-02-29\",\"recurrence\":\"DAILY\"}";
        assertEquals(201, create(a, UUID.randomUUID(), request).getResponse().getStatus());
        TaskWrite complete = TaskWrite.parse(json.readTree(updateBody("recurring", true, "DAILY")), parent);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        Writer<TaskMutationService.Result> first = null, second = null;
        try {
            // The first completion has written the parent and its successor; the second overlaps at the counter.
            first = new Writer<>(pool, true, () -> mutations.execute(a, UUID.randomUUID(),
                    TaskMutationService.Method.PUT, parent, complete));
            first.awaitWritten();
            second = new Writer<>(pool, false, () -> mutations.execute(a, UUID.randomUUID(),
                    TaskMutationService.Method.PUT, parent, complete));
            awaitBlockedOnAccountCounter(a, second.pid(), first.pid());
            assertEquals(0L, committedCount("SELECT count(*) FROM tasks WHERE account_id = ? AND parent_id = ?", a, parent));

            first.release.countDown();
            assertEquals(200, first.result.get(15, TimeUnit.SECONDS).status());
            assertEquals(200, second.result.get(15, TimeUnit.SECONDS).status());
        } finally {
            finish(pool, first, second);
        }
        assertEquals(1L, committedCount("SELECT count(*) FROM tasks WHERE account_id = ? AND parent_id = ?", a, parent));
        assertContiguousHistory(a, 3);
        String feed = body(mvc.perform(get("/api/v1/changes").with(account(a)).param("limit", "1")).andExpect(status().isOk()).andReturn());
        String cursor = JsonPath.read(feed, "$.next_cursor");
        String completion = body(mvc.perform(get("/api/v1/changes").with(account(a)).param("after", cursor).param("limit", "1")).andExpect(status().isOk()).andReturn());
        assertEquals(2, ((List<?>) JsonPath.read(completion, "$.events[0].changes")).size());
        assertEquals(parent.toString(), JsonPath.read(completion, "$.events[0].changes[0].task.id"));
        assertEquals(Boolean.TRUE, JsonPath.read(completion, "$.events[0].changes[0].task.done"));
        assertEquals(expectedChild, JsonPath.read(completion, "$.events[0].changes[1].task.id"));
        assertEquals("2028-03-01", JsonPath.read(completion, "$.events[0].changes[1].task.due_date"));
        assertEquals("2", JsonPath.read(completion, "$.events[0].changes[1].task.version"),
                "parent and successor share one event version");
        String overlap = changes(a, JsonPath.read(completion, "$.next_cursor"));
        assertEquals(List.of("3"), JsonPath.read(overlap, "$.events[*].version"));
        assertEquals(1, ((List<?>) JsonPath.read(overlap, "$.events[0].changes")).size(),
                "the overlapping completion found the task already done and created no successor");
        UUID child = UUID.fromString(expectedChild);
        String childVersion = "SELECT version FROM tasks WHERE account_id = ? AND task_id = ?";
        assertEquals(200, update(a, parent, UUID.randomUUID(), updateBody("recurring", false, "DAILY")).getResponse().getStatus());
        assertEquals(200, update(a, parent, UUID.randomUUID(), updateBody("recurring", true, "DAILY")).getResponse().getStatus());
        assertEquals(1, lastEventChangeCount(a), "redo of a completed occurrence must not emit another successor");
        assertEquals(2L, committedCount(childVersion, a, child), "the existing successor must not be rewritten");
        String tasks = body(mvc.perform(get("/api/v1/tasks").with(account(a))).andExpect(status().isOk()).andReturn());
        assertEquals(2, ((List<?>) JsonPath.read(tasks, "$.items")).size());
        assertEquals(200, deleteTask(a, child, UUID.randomUUID()).getResponse().getStatus());
        long tombstoneVersion = committedCount(childVersion, a, child);
        assertEquals(200, update(a, parent, UUID.randomUUID(), updateBody("recurring", false, "DAILY")).getResponse().getStatus());
        assertEquals(200, update(a, parent, UUID.randomUUID(), updateBody("recurring", true, "DAILY")).getResponse().getStatus());
        assertEquals(1, lastEventChangeCount(a), "a tombstoned successor still counts as the one successor");
        tasks = body(mvc.perform(get("/api/v1/tasks").with(account(a))).andExpect(status().isOk()).andReturn());
        assertEquals(1, ((List<?>) JsonPath.read(tasks, "$.items")).size());
        assertEquals(1L, committedCount("SELECT count(*) FROM tasks WHERE account_id = ? AND parent_id = ?", a, parent));
        assertEquals(1L, committedCount(
                "SELECT count(*) FROM tasks WHERE account_id = ? AND parent_id = ? AND deleted_at IS NOT NULL", a, parent));
        assertEquals(tombstoneVersion, committedCount(childVersion, a, child), "the tombstone must stay unchanged");
        assertContiguousHistory(a, 8);
    }

    private int lastEventChangeCount(UUID account) throws Exception {
        List<List<?>> changeLists = JsonPath.read(changes(account, null), "$.events[*].changes");
        return changeLists.get(changeLists.size() - 1).size();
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
        assertEquals("2026-12-01T00:30:00.123456Z", JsonPath.read(feed, "$.events[2].changes[1].task.updated_at"));
        assertEquals("2026-12-01T00:30:00.123456", JsonPath.read(feed, "$.events[2].changes[1].task.created_at"));
    }

    @Test
    void completionLocalDateIsClampedAndDecidesTheSuccessorDate() throws Exception {
        // The fixed clock is 2026-12-01T00:30Z: UTC-12:00 shows 2026-11-30 and UTC+14:00 shows 2026-12-01.
        UUID account = UUID.randomUUID();
        java.util.Map<String, String> expected = new java.util.LinkedHashMap<>();
        expected.put("\"2026-11-30\"", "2026-12-01"); // a west-of-UTC device keeps its own today
        expected.put("\"2026-12-01\"", "2026-12-02");
        expected.put("\"2026-11-01\"", "2026-12-01"); // stale offline date raised to the earliest zone
        expected.put("\"2027-06-01\"", "2026-12-02"); // future date lowered to the latest zone
        expected.put("null", "2026-12-02");             // older clients keep the UTC rule
        int version = 0;
        for (var entry : expected.entrySet()) {
            UUID parent = UUID.randomUUID();
            assertEquals(201, create(account, UUID.randomUUID(), createBody(parent, "daily")).getResponse().getStatus());
            String edit = updateBody("daily", true, "DAILY").replace("\"2028-02-29\"", "null")
                    .replaceFirst("}$", ",\"completion_local_date\":" + entry.getKey() + "}");
            MvcResult completed = update(account, parent, UUID.randomUUID(), edit);
            assertEquals(200, completed.getResponse().getStatus(), body(completed));
            org.junit.jupiter.api.Assertions.assertFalse(body(completed).contains("completion_local_date"));
            version += 2;
            String feed = changes(account, null);
            List<String> successors = JsonPath.read(feed,
                    "$.events[?(@.version == '" + version + "')].changes[1].task.due_date");
            assertEquals(List.of(entry.getValue()), successors, entry.getKey());
        }

        UUID parent = UUID.randomUUID();
        assertEquals(201, create(account, UUID.randomUUID(), createBody(parent, "daily")).getResponse().getStatus());
        String malformed = updateBody("daily", true, "DAILY").replaceFirst("}$", ",\"completion_local_date\":\"2026-02-30\"}");
        MvcResult refused = update(account, parent, UUID.randomUUID(), malformed);
        assertEquals(422, refused.getResponse().getStatus(), body(refused));
        assertEquals("completion_local_date", JsonPath.read(body(refused), "$.errors[0].field"));
        assertEquals("invalid_date", JsonPath.read(body(refused), "$.errors[0].code"));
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

    private static String dueBody(UUID id, String dueDate, String recurrence) {
        return "{\"id\":\"" + id + "\",\"created_at\":\"2026-02-28T09:00:00\",\"title\":\"bounded\",\"due_date\":\""
                + dueDate + "\",\"recurrence\":\"" + recurrence + "\"}";
    }

    @Test
    void dueDatesAreAcceptedOnlyFromYearOneThroughYear9999Inclusive() throws Exception {
        UUID a = UUID.randomUUID(), early = UUID.randomUUID(), late = UUID.randomUUID();
        MvcResult first = create(a, UUID.randomUUID(), dueBody(early, "0001-01-01", "NONE"));
        assertEquals(201, first.getResponse().getStatus(), body(first));
        assertEquals("0001-01-01", JsonPath.read(body(first), "$.due_date"));
        MvcResult last = create(a, UUID.randomUUID(), dueBody(late, "9999-12-31", "NONE"));
        assertEquals(201, last.getResponse().getStatus(), body(last));
        assertEquals("9999-12-31", JsonPath.read(body(last), "$.due_date"));

        MvcResult tooEarly = create(a, UUID.randomUUID(), dueBody(UUID.randomUUID(), "0000-12-31", "NONE"));
        code(tooEarly, 422, "validation_failed");
        assertEquals("out_of_range", JsonPath.read(body(tooEarly), "$.errors[0].code"));
        code(create(a, UUID.randomUUID(), dueBody(UUID.randomUUID(), "10000-01-01", "NONE")), 422, "validation_failed");
        code(update(a, early, UUID.randomUUID(), updateBody("bounded", false, "NONE").replace("2028-02-29", "0000-12-31")),
                422, "validation_failed");
        code(update(a, late, UUID.randomUUID(), updateBody("bounded", false, "NONE").replace("2028-02-29", "+10000-01-01")),
                422, "validation_failed");

        String listing = body(mvc.perform(get("/api/v1/tasks").with(account(a))).andExpect(status().isOk()).andReturn());
        assertEquals(2, ((List<?>) JsonPath.read(listing, "$.items")).size());
        assertEquals(2, ((List<?>) JsonPath.read(changes(a, null), "$.events")).size());
    }

    @Test
    void completionReachingTheLastSupportedDateCreatesItsSuccessor() throws Exception {
        UUID a = UUID.randomUUID(), parent = UUID.randomUUID();
        assertEquals(201, create(a, UUID.randomUUID(), dueBody(parent, "9999-12-30", "DAILY")).getResponse().getStatus());
        MvcResult done = update(a, parent, UUID.randomUUID(),
                updateBody("bounded", true, "DAILY").replace("2028-02-29", "9999-12-30"));
        assertEquals(200, done.getResponse().getStatus(), body(done));
        assertEquals("9999-12-31", JsonPath.read(changes(a, null), "$.events[1].changes[1].task.due_date"));
    }

    @Test
    void completionWhoseSuccessorWouldPassTheLastSupportedDateRollsBackEntirely() throws Exception {
        for (String[] occurrence : List.of(new String[] {"9999-12-31", "DAILY"}, new String[] {"9999-12-25", "WEEKLY"},
                new String[] {"9999-12-01", "MONTHLY"})) {
            UUID a = UUID.randomUUID(), parent = UUID.randomUUID(), op = UUID.randomUUID();
            String due = occurrence[0], recurrence = occurrence[1];
            assertEquals(201, create(a, UUID.randomUUID(), dueBody(parent, due, recurrence)).getResponse().getStatus());
            String completion = updateBody("edited", true, recurrence).replace("2028-02-29", due);

            MvcResult rejected = update(a, parent, op, completion);
            code(rejected, 422, "validation_failed");
            assertEquals("due_date", JsonPath.read(body(rejected), "$.errors[0].field"));
            assertEquals("out_of_range", JsonPath.read(body(rejected), "$.errors[0].code"));

            // Parent edit, successor, change event, receipt, and account version all roll back together.
            String listing = body(mvc.perform(get("/api/v1/tasks").with(account(a))).andExpect(status().isOk()).andReturn());
            assertEquals(1, ((List<?>) JsonPath.read(listing, "$.items")).size(), recurrence);
            assertEquals("bounded", JsonPath.read(listing, "$.items[0].title"));
            assertEquals(Boolean.FALSE, JsonPath.read(listing, "$.items[0].done"));
            assertEquals("1", JsonPath.read(listing, "$.items[0].version"));
            assertEquals(1, ((List<?>) JsonPath.read(changes(a, null), "$.events")).size(), recurrence);
            try (java.sql.Connection c = dataSource.getConnection(); java.sql.PreparedStatement q = c.prepareStatement(
                    "SELECT count(*) FROM operation_receipts WHERE account_id = ? AND operation_id = ?")) {
                q.setObject(1, a);
                q.setObject(2, op);
                try (java.sql.ResultSet rows = q.executeQuery()) { rows.next(); assertEquals(0, rows.getInt(1)); }
            }

            // No receipt was kept, so a retry is evaluated again rather than replayed, with the same result.
            code(update(a, parent, op, completion), 422, "validation_failed");
            MvcResult next = update(a, parent, UUID.randomUUID(), updateBody("edited", false, recurrence).replace("2028-02-29", due));
            assertEquals(200, next.getResponse().getStatus(), body(next));
            assertEquals("2", JsonPath.read(body(next), "$.version"), recurrence);
        }
    }
}
