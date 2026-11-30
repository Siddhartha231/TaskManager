package com.daymark.server;

import com.jayway.jsonpath.JsonPath;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.MediaType;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * Upgrade regression for receipts written by the pre-range implementation (09a0b77). Each test gets its own
 * disposable database: migrated to V1 only, loaded with the historical rows exactly as that code committed them,
 * then upgraded by the application's own Flyway run (V2 backfills accounts) before the identical retries.
 */
@Testcontainers
class PreRangeReceiptReplayIT {
    @Container
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(DockerImageName.parse(
            "postgres@sha256:e742a2668255221388004f3a42b6150a2103f5054ab3a4a93ae9e4f01e551c35"));

    private String database;
    private String url;
    private ConfigurableApplicationContext app;

    @TestConfiguration(proxyBeanMethods = false)
    static class FixedClock {
        @Bean
        @Primary
        Clock fixedClock() {
            return Clock.fixed(Instant.parse("2026-12-01T00:30:00Z"), ZoneOffset.UTC);
        }
    }

    private static final UUID ACCOUNT = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID OTHER_ACCOUNT = UUID.fromString("99999999-9999-9999-9999-999999999999");
    private static final UUID TASK_POST = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final UUID TASK_PUT = UUID.fromString("22222222-2222-2222-2222-222222222223");
    private static final UUID POST_OP = UUID.fromString("33333333-3333-3333-3333-333333333333");
    private static final UUID PUT_OP = UUID.fromString("44444444-4444-4444-4444-444444444444");

    private static final String POST_BODY =
            "{\"id\":\"22222222-2222-2222-2222-222222222222\",\"created_at\":\"2026-02-28T09:00:00\","
                    + "\"title\":\"Year zero leap day\",\"due_date\":\"0000-02-29\"}";
    private static final String PUT_BODY =
            "{\"title\":\"Year zero year end\",\"description\":\"Stored before range rule\","
                    + "\"due_date\":\"0000-12-31\",\"priority\":\"HIGH\",\"recurrence\":\"NONE\",\"done\":false}";

    private static final byte[] EXPECTED_POST_BYTES = HexFormat.of().parseHex(
            "7b226964223a2232323232323232322d323232322d323232322d323232322d323232323232323232323232222c"
                    + "227469746c65223a2259656172207a65726f206c65617020646179222c"
                    + "226465736372697074696f6e223a6e756c6c2c"
                    + "226475655f64617465223a22303030302d30322d3239222c"
                    + "227072696f72697479223a224d454449554d222c"
                    + "22726563757272656e6365223a224e4f4e45222c"
                    + "22646f6e65223a66616c73652c"
                    + "22637265617465645f6174223a22323032362d30322d32385430393a30303a3030222c"
                    + "22757064617465645f6174223a22323032362d31322d30315430303a33303a30305a222c"
                    + "2264656c657465645f6174223a6e756c6c2c"
                    + "2276657273696f6e223a2231227d");
    private static final byte[] EXPECTED_PUT_BYTES = HexFormat.of().parseHex(
            "7b226964223a2232323232323232322d323232322d323232322d323232322d323232323232323232323233222c"
                    + "227469746c65223a2259656172207a65726f207965617220656e64222c"
                    + "226465736372697074696f6e223a2253746f726564206265666f72652072616e67652072756c65222c"
                    + "226475655f64617465223a22303030302d31322d3331222c"
                    + "227072696f72697479223a2248494748222c"
                    + "22726563757272656e6365223a224e4f4e45222c"
                    + "22646f6e65223a66616c73652c"
                    + "22637265617465645f6174223a22323032362d30322d32385430393a30303a3030222c"
                    + "22757064617465645f6174223a22323032362d31322d30315430303a33303a30305a222c"
                    + "2264656c657465645f6174223a6e756c6c2c"
                    + "2276657273696f6e223a2233227d");

    private MockMvc mvc;
    private DataSource dataSource;

    @BeforeEach
    void upgradeHistoricalDatabase() throws Exception {
        database = "replay_" + UUID.randomUUID().toString().replace("-", "");
        try (Connection admin = java.sql.DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             Statement s = admin.createStatement()) {
            s.execute("CREATE DATABASE " + database);
        }
        url = "jdbc:postgresql://" + POSTGRES.getHost() + ":"
                + POSTGRES.getMappedPort(PostgreSQLContainer.POSTGRESQL_PORT) + "/" + database;
        dataSource = new DriverManagerDataSource(url, POSTGRES.getUsername(), POSTGRES.getPassword());

        // The schema the pre-range implementation ran against.
        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").target("1").load().migrate();
        try (Connection c = dataSource.getConnection(); Statement s = c.createStatement()) {
            ScriptUtils.executeSqlScript(c, new ClassPathResource("fixtures/pre-range-year-zero-receipts.sql"));
            try (ResultSet rs = s.executeQuery("SELECT to_regclass('public.accounts') IS NULL")) {
                rs.next();
                assertEquals(true, rs.getBoolean(1), "the fixture must be loaded before the accounts migration");
            }
        }

        // Starting the application applies the remaining migrations to the historical data.
        app = new SpringApplicationBuilder(DaymarkServer.class, FixedClock.class).run(
                "--spring.datasource.url=" + url,
                "--spring.datasource.username=" + POSTGRES.getUsername(),
                "--spring.datasource.password=" + POSTGRES.getPassword(),
                "--spring.flyway.url=" + url,
                "--spring.flyway.user=" + POSTGRES.getUsername(),
                "--spring.flyway.password=" + POSTGRES.getPassword(),
                "--daymark.cursors.active-key-id=test",
                "--daymark.cursors.keys.test=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",
                "--server.port=0");
        mvc = MockMvcBuilders.webAppContextSetup((WebApplicationContext) app)
                .apply(SecurityMockMvcConfigurers.springSecurity()).build();
        try (Connection c = dataSource.getConnection()) {
            assertEquals(1L, count(c, "SELECT count(*) FROM accounts WHERE account_id = ?", ACCOUNT),
                    "the accounts migration must backfill the historical account");
        }
    }

    @AfterEach
    void dropDatabase() throws Exception {
        if (app != null) {
            app.close();
        }
        try (Connection admin = java.sql.DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             Statement s = admin.createStatement()) {
            s.execute("DROP DATABASE IF EXISTS " + database + " WITH (FORCE)");
        }
    }

    @Test
    void identicalPostAndPutRetriesReplayStoredStatusAndBytesAndLeaveStateUnchanged() throws Exception {
        assertCommittedState(ACCOUNT, 3L, 2L, 3L, 3L);

        MvcResult postReplay = performPost(ACCOUNT, POST_OP, POST_BODY);
        assertEquals(201, postReplay.getResponse().getStatus(), body(postReplay));
        assertArrayEquals(EXPECTED_POST_BYTES, postReplay.getResponse().getContentAsByteArray());
        assertCommittedState(ACCOUNT, 3L, 2L, 3L, 3L);

        String normalizedPostBody = "{\"done\":false,\"recurrence\":\"NONE\",\"priority\":\"MEDIUM\","
                + "\"description\":\"   \",\"due_date\":\"0000-02-29\",\"title\":\"  Year zero leap day  \","
                + "\"created_at\":\"2026-02-28T09:00\",\"id\":\"" + TASK_POST + "\"}";
        MvcResult normalizedPostReplay = performPost(ACCOUNT, POST_OP, normalizedPostBody);
        assertEquals(201, normalizedPostReplay.getResponse().getStatus(), body(normalizedPostReplay));
        assertArrayEquals(EXPECTED_POST_BYTES, normalizedPostReplay.getResponse().getContentAsByteArray());
        assertCommittedState(ACCOUNT, 3L, 2L, 3L, 3L);

        MvcResult putReplay = performPut(ACCOUNT, TASK_PUT, PUT_OP, PUT_BODY);
        assertEquals(200, putReplay.getResponse().getStatus(), body(putReplay));
        assertArrayEquals(EXPECTED_PUT_BYTES, putReplay.getResponse().getContentAsByteArray());
        assertCommittedState(ACCOUNT, 3L, 2L, 3L, 3L);
    }

    @Test
    void replaysRemainIntactAfterSubsequentDeletes() throws Exception {
        MvcResult deletedPostTask = performDelete(ACCOUNT, TASK_POST, UUID.randomUUID());
        assertEquals(200, deletedPostTask.getResponse().getStatus(), body(deletedPostTask));
        MvcResult deletedPutTask = performDelete(ACCOUNT, TASK_PUT, UUID.randomUUID());
        assertEquals(200, deletedPutTask.getResponse().getStatus(), body(deletedPutTask));
        assertCommittedState(ACCOUNT, 5L, 2L, 5L, 5L);

        MvcResult postReplay = performPost(ACCOUNT, POST_OP, POST_BODY);
        assertEquals(201, postReplay.getResponse().getStatus(), body(postReplay));
        assertArrayEquals(EXPECTED_POST_BYTES, postReplay.getResponse().getContentAsByteArray());

        MvcResult putReplay = performPut(ACCOUNT, TASK_PUT, PUT_OP, PUT_BODY);
        assertEquals(200, putReplay.getResponse().getStatus(), body(putReplay));
        assertArrayEquals(EXPECTED_PUT_BYTES, putReplay.getResponse().getContentAsByteArray());

        assertCommittedState(ACCOUNT, 5L, 2L, 5L, 5L);
    }

    @Test
    void changedPayloadWithSameOperationKeyReturns409WithoutMutatingState() throws Exception {
        String changedPostBody = POST_BODY.replace("0000-02-29", "0000-03-01");
        assertError(performPost(ACCOUNT, POST_OP, changedPostBody), 409, "idempotency_key_reused");
        assertCommittedState(ACCOUNT, 3L, 2L, 3L, 3L);

        String changedPutBody = PUT_BODY.replace("0000-12-31", "0000-12-30");
        assertError(performPut(ACCOUNT, TASK_PUT, PUT_OP, changedPutBody), 409, "idempotency_key_reused");
        assertCommittedState(ACCOUNT, 3L, 2L, 3L, 3L);

        String inRangeChangedPutBody = PUT_BODY.replace("0000-12-31", "2026-12-31");
        assertError(performPut(ACCOUNT, TASK_PUT, PUT_OP, inRangeChangedPutBody), 409, "idempotency_key_reused");
        assertCommittedState(ACCOUNT, 3L, 2L, 3L, 3L);

        assertError(performDelete(ACCOUNT, TASK_POST, POST_OP), 409, "idempotency_key_reused");
        assertCommittedState(ACCOUNT, 3L, 2L, 3L, 3L);
    }

    @Test
    void freshOperationKeysWithYearZeroDueDateReturn422OutOfRangeWithoutMutatingState() throws Exception {
        UUID freshTask = UUID.randomUUID();
        String freshPostBody = "{\"id\":\"" + freshTask + "\",\"created_at\":\"2026-02-28T09:00:00\","
                + "\"title\":\"Fresh year zero\",\"due_date\":\"0000-02-29\"}";
        assertOutOfRange(performPost(ACCOUNT, UUID.randomUUID(), freshPostBody));
        assertCommittedState(ACCOUNT, 3L, 2L, 3L, 3L);

        assertOutOfRange(performPut(ACCOUNT, TASK_PUT, UUID.randomUUID(), PUT_BODY));
        assertCommittedState(ACCOUNT, 3L, 2L, 3L, 3L);
    }

    @Test
    void otherAccountCannotReplayFirstAccountsReceiptAndReceives422WithoutCreatingCounterOrRows() throws Exception {
        assertOutOfRange(performPost(OTHER_ACCOUNT, POST_OP, POST_BODY));
        assertNoCommittedState(OTHER_ACCOUNT);

        // Seed a task in the other account, then attempt PUT with the first account's PUT operation key and body.
        UUID otherTask = UUID.randomUUID();
        String seedBody = "{\"id\":\"" + otherTask + "\",\"created_at\":\"2026-02-28T09:00:00\","
                + "\"title\":\"Other account task\",\"due_date\":null}";
        MvcResult seeded = performPost(OTHER_ACCOUNT, UUID.randomUUID(), seedBody);
        assertEquals(201, seeded.getResponse().getStatus(), body(seeded));
        assertCommittedState(OTHER_ACCOUNT, 1L, 1L, 1L, 1L);

        assertOutOfRange(performPut(OTHER_ACCOUNT, otherTask, PUT_OP, PUT_BODY));
        assertCommittedState(OTHER_ACCOUNT, 1L, 1L, 1L, 1L);
        assertCommittedState(ACCOUNT, 3L, 2L, 3L, 3L);
    }

    private MvcResult performPost(UUID account, UUID operation, String body) throws Exception {
        return mvc.perform(post("/api/v1/tasks")
                        .with(account(account))
                        .header("Idempotency-Key", operation)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andReturn();
    }

    private MvcResult performPut(UUID account, UUID task, UUID operation, String body) throws Exception {
        return mvc.perform(put("/api/v1/tasks/{id}", task)
                        .with(account(account))
                        .header("Idempotency-Key", operation)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andReturn();
    }

    private MvcResult performDelete(UUID account, UUID task, UUID operation) throws Exception {
        return mvc.perform(delete("/api/v1/tasks/{id}", task)
                        .with(account(account))
                        .header("Idempotency-Key", operation))
                .andReturn();
    }

    /** A signed-in principal: like the other HTTP suites, make sure the account row exists first. */
    private RequestPostProcessor account(UUID id) {
        org.springframework.jdbc.core.simple.JdbcClient.create(dataSource)
                .sql("INSERT INTO accounts(account_id) VALUES (?) ON CONFLICT DO NOTHING").param(id).update();
        return jwt().jwt(token -> token.subject(id.toString()));
    }

    private static String body(MvcResult result) {
        return new String(result.getResponse().getContentAsByteArray(), StandardCharsets.UTF_8);
    }

    private static void assertError(MvcResult result, int expectedStatus, String expectedCode) {
        String content = body(result);
        assertEquals(expectedStatus, result.getResponse().getStatus(), content);
        assertEquals(expectedCode, JsonPath.read(content, "$.code"), content);
    }

    private static void assertOutOfRange(MvcResult result) {
        assertError(result, 422, "validation_failed");
        String content = body(result);
        assertEquals(List.of("due_date"), JsonPath.read(content, "$.errors[*].field"), content);
        assertEquals(List.of("out_of_range"), JsonPath.read(content, "$.errors[*].code"), content);
    }

    private void assertCommittedState(UUID account, long expectedCounter, long expectedTasks,
                                      long expectedEvents, long expectedReceipts) throws Exception {
        try (Connection c = dataSource.getConnection()) {
            assertEquals(1L, count(c, "SELECT count(*) FROM account_change_counters WHERE account_id = ?", account));
            assertEquals(expectedCounter, scalarLong(c,
                    "SELECT last_version FROM account_change_counters WHERE account_id = ?", account));
            assertEquals(expectedTasks, count(c, "SELECT count(*) FROM tasks WHERE account_id = ?", account));
            assertEquals(expectedEvents, count(c, "SELECT count(*) FROM change_events WHERE account_id = ?", account));
            assertEquals(expectedReceipts, count(c, "SELECT count(*) FROM operation_receipts WHERE account_id = ?", account));
            // When no write is expected between two checks, every committed row must be byte-for-byte unchanged.
            String rows = committedRows(c, account);
            var previous = lastCommittedRows.put(account, java.util.Map.entry(expectedCounter, rows));
            if (previous != null && previous.getKey() == expectedCounter) {
                assertEquals(previous.getValue(), rows, "committed rows changed without a new version");
            }
        }
    }

    private final java.util.Map<UUID, java.util.Map.Entry<Long, String>> lastCommittedRows = new java.util.HashMap<>();

    private static String committedRows(Connection c, UUID account) throws Exception {
        try (PreparedStatement s = c.prepareStatement("""
                SELECT string_agg(line, E'\\n' ORDER BY line) FROM (
                    SELECT 'counter ' || a::text AS line FROM account_change_counters a WHERE a.account_id = ?
                    UNION ALL SELECT 'task ' || t::text FROM tasks t WHERE t.account_id = ?
                    UNION ALL SELECT 'event ' || e::text FROM change_events e WHERE e.account_id = ?
                    UNION ALL SELECT 'receipt ' || r::text FROM operation_receipts r WHERE r.account_id = ?
                ) rows
                """)) {
            for (int i = 1; i <= 4; i++) {
                s.setObject(i, account);
            }
            try (ResultSet rs = s.executeQuery()) {
                rs.next();
                return rs.getString(1);
            }
        }
    }

    private void assertNoCommittedState(UUID account) throws Exception {
        try (Connection c = dataSource.getConnection()) {
            assertEquals(0L, count(c, "SELECT count(*) FROM account_change_counters WHERE account_id = ?", account));
            assertEquals(0L, count(c, "SELECT count(*) FROM tasks WHERE account_id = ?", account));
            assertEquals(0L, count(c, "SELECT count(*) FROM change_events WHERE account_id = ?", account));
            assertEquals(0L, count(c, "SELECT count(*) FROM operation_receipts WHERE account_id = ?", account));
        }
    }

    private static long count(Connection c, String sql, UUID account) throws Exception {
        return scalarLong(c, sql, account);
    }

    private static long scalarLong(Connection c, String sql, UUID account) throws Exception {
        try (PreparedStatement s = c.prepareStatement(sql)) {
            s.setObject(1, account);
            try (ResultSet rs = s.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }
}
