package com.daymark.server;

import com.jayway.jsonpath.JsonPath;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.json.JsonMapper;

import javax.sql.DataSource;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * Shared real-PostgreSQL HTTP fixture. Subclasses share one disposable container and one cached Spring context, so
 * every test must use fresh random account UUIDs and never assume an empty database. Test principals are injected
 * through MockMvc only; production authentication is untouched.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import(PostgresHttpTestSupport.FixedClock.class)
abstract class PostgresHttpTestSupport {
    // Same pinned PostgreSQL 18.7 image as the other integration tests. Started once; Testcontainers' Ryuk removes it.
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(DockerImageName.parse(
            "postgres@sha256:e742a2668255221388004f3a42b6150a2103f5054ab3a4a93ae9e4f01e551c35"));
    static final String CURSOR_KEY_ID = "test";
    static final String CURSOR_KEY = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA";
    static final Instant NOW = Instant.parse("2026-12-01T00:30:00Z");

    static {
        POSTGRES.start();
    }

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        properties.add("spring.datasource.username", POSTGRES::getUsername);
        properties.add("spring.datasource.password", POSTGRES::getPassword);
        properties.add("spring.flyway.url", POSTGRES::getJdbcUrl);
        properties.add("spring.flyway.user", POSTGRES::getUsername);
        properties.add("spring.flyway.password", POSTGRES::getPassword);
        properties.add("daymark.cursors.active-key-id", () -> CURSOR_KEY_ID);
        properties.add("daymark.cursors.keys." + CURSOR_KEY_ID, () -> CURSOR_KEY);
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class FixedClock {
        @Bean
        @Primary
        Clock fixedClock() {
            return Clock.fixed(NOW, ZoneOffset.UTC);
        }
    }

    /** Command-line settings that point a separately started application at the same database and signing keys. */
    static String[] applicationSettings() {
        return new String[] {
                "--spring.datasource.url=" + POSTGRES.getJdbcUrl(),
                "--spring.datasource.username=" + POSTGRES.getUsername(),
                "--spring.datasource.password=" + POSTGRES.getPassword(),
                "--spring.flyway.url=" + POSTGRES.getJdbcUrl(),
                "--spring.flyway.user=" + POSTGRES.getUsername(),
                "--spring.flyway.password=" + POSTGRES.getPassword(),
                "--daymark.cursors.active-key-id=" + CURSOR_KEY_ID,
                "--daymark.cursors.keys." + CURSOR_KEY_ID + "=" + CURSOR_KEY,
                "--server.port=0"
        };
    }

    @Autowired MockMvc mvc;
    @Autowired JsonMapper json;
    @Autowired DataSource dataSource;

    RequestPostProcessor account(UUID id) {
        org.springframework.jdbc.core.simple.JdbcClient.create(dataSource)
                .sql("INSERT INTO accounts(account_id) VALUES (?) ON CONFLICT DO NOTHING").param(id).update();
        return jwt().jwt(token -> token.subject(id.toString()));
    }

    static String createBody(UUID id, String title) {
        return "{\"id\":\"" + id + "\",\"created_at\":\"2026-02-28T09:00:00\",\"title\":\"" + title + "\"}";
    }

    static String updateBody(String title, boolean done, String recurrence) {
        return "{\"title\":\"" + title + "\",\"description\":null,\"due_date\":\"2028-02-29\","
                + "\"priority\":\"HIGH\",\"recurrence\":\"" + recurrence + "\",\"done\":" + done + "}";
    }

    MvcResult perform(MockHttpServletRequestBuilder request) throws Exception {
        return mvc.perform(request).andReturn();
    }

    MvcResult create(UUID account, UUID operation, String body) throws Exception {
        return perform(post("/api/v1/tasks").with(account(account)).header("Idempotency-Key", operation)
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    MvcResult update(UUID account, UUID id, UUID operation, String body) throws Exception {
        return perform(put("/api/v1/tasks/{id}", id).with(account(account)).header("Idempotency-Key", operation)
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    MvcResult deleteTask(UUID account, UUID id, UUID operation) throws Exception {
        return perform(delete("/api/v1/tasks/{id}", id).with(account(account)).header("Idempotency-Key", operation));
    }

    MvcResult tasks(UUID account, String limit, String page) throws Exception {
        var request = get("/api/v1/tasks").with(account(account));
        if (limit != null) request.param("limit", limit);
        if (page != null) request.param("page", page);
        return perform(request);
    }

    MvcResult changes(UUID account, String limit, String after) throws Exception {
        var request = get("/api/v1/changes").with(account(account));
        if (limit != null) request.param("limit", limit);
        if (after != null) request.param("after", after);
        return perform(request);
    }

    static String body(MvcResult result) throws Exception {
        return result.getResponse().getContentAsString();
    }

    static void code(MvcResult result, int status, String code) throws Exception {
        assertEquals(status, result.getResponse().getStatus(), body(result));
        assertEquals(code, JsonPath.read(body(result), "$.code"));
    }

    /** Counts through a separate pooled connection, so only committed rows are visible. */
    long committedCount(String sql, Object... values) throws Exception {
        try (var connection = dataSource.getConnection(); var query = connection.prepareStatement(sql)) {
            for (int i = 0; i < values.length; i++) query.setObject(i + 1, values[i]);
            try (var rows = query.executeQuery()) {
                rows.next();
                return rows.getLong(1);
            }
        }
    }

    /** Committed tasks (including tombstones), events and receipts for one account, in that order. */
    long[] committedTotals(UUID account) throws Exception {
        return new long[] {
                committedCount("SELECT count(*) FROM tasks WHERE account_id = ?", account),
                committedCount("SELECT count(*) FROM change_events WHERE account_id = ?", account),
                committedCount("SELECT count(*) FROM operation_receipts WHERE account_id = ?", account)
        };
    }
}
