package com.daymark.server;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.json.JsonMapper;

import javax.sql.DataSource;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** Exercises the outbound wire contract against a live server and disposable PostgreSQL. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class OutboundPushReceiptIT {
    private static final String TASKS = "/api/v1/tasks";
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    @DynamicPropertySource
    static void settings(DynamicPropertyRegistry properties) {
        PostgresHttpTestSupport.database(properties);
        DeviceAuthenticationIT.authSettings("101,202").forEach((key, value) -> properties.add(key, () -> value));
    }

    @LocalServerPort int port;
    @Autowired DaymarkTokens tokens;
    @Autowired DataSource dataSource;
    @Autowired JsonMapper json;

    @Test
    void replayAfterLostAcknowledgmentPreservesReceiptsForAllWriteMethods() throws Exception {
        UUID account = account(), task = UUID.randomUUID();
        UUID post = UUID.randomUUID(), put = UUID.randomUUID(), delete = UUID.randomUUID();
        String create = PostgresHttpTestSupport.createBody(task, "first");
        String edit = PostgresHttpTestSupport.updateBody("edited", false, "NONE");
        var created = request(account, "POST", TASKS, post, create);
        assertStatus(created, 201);
        var updated = request(account, "PUT", TASKS + "/" + task, put, edit);
        assertStatus(updated, 200);
        var deleted = request(account, "DELETE", TASKS + "/" + task, delete, null);
        assertStatus(deleted, 200);
        assertEquals(task.toString(), json.readTree(deleted.body()).path("id").stringValue());
        assertFalse(json.readTree(deleted.body()).path("deleted_at").isNull());
        assertReplay(created, request(account, "POST", TASKS, post, create));
        assertReplay(updated, request(account, "PUT", TASKS + "/" + task, put, edit));
        assertReplay(deleted, request(account, "DELETE", TASKS + "/" + task, delete, null));
        assertTotals(account, 1, 3, 3);
    }

    @Test
    void completionCreatesSuccessorThatCanBeUpdatedAndReplayed() throws Exception {
        UUID account = account();
        UUID parent = UUID.fromString("16e7a8dd-2166-4c2f-b2f4-dcb8060e6908");
        UUID successor = UUID.fromString("27c52644-98bc-5bcd-941c-6da63e68750a");
        String create = PostgresHttpTestSupport.createBody(parent, "recurring")
                .replace("\"title\":\"recurring\"", "\"title\":\"recurring\",\"recurrence\":\"DAILY\"");
        assertStatus(request(account, "POST", TASKS, UUID.randomUUID(), create), 201);
        UUID completionKey = UUID.randomUUID();
        String completion = PostgresHttpTestSupport.updateBody("recurring", true, "DAILY");
        var completed = request(account, "PUT", TASKS + "/" + parent, completionKey, completion);
        assertStatus(completed, 200);
        assertEquals(parent.toString(), json.readTree(completed.body()).path("id").stringValue());
        assertReplay(completed, request(account, "PUT", TASKS + "/" + parent, completionKey, completion));
        UUID successorKey = UUID.randomUUID();
        String edit = PostgresHttpTestSupport.updateBody("successor edit", false, "DAILY");
        var updated = request(account, "PUT", TASKS + "/" + successor, successorKey, edit);
        assertStatus(updated, 200);
        assertEquals(successor.toString(), json.readTree(updated.body()).path("id").stringValue());
        assertReplay(updated, request(account, "PUT", TASKS + "/" + successor, successorKey, edit));
        assertTotals(account, 2, 3, 3);
    }

    @Test
    void conflictsValidationAndAccountIsolationDoNotMutateOtherReceipts() throws Exception {
        UUID alice = account(), bob = account(), task = UUID.randomUUID(), key = UUID.randomUUID();
        String aliceBody = PostgresHttpTestSupport.createBody(task, "alice");
        String bobBody = PostgresHttpTestSupport.createBody(task, "bob");
        var aliceCreated = request(alice, "POST", TASKS, key, aliceBody);
        var bobCreated = request(bob, "POST", TASKS, key, bobBody);
        assertStatus(aliceCreated, 201);
        assertStatus(bobCreated, 201);
        assertError(request(alice, "POST", TASKS, key, bobBody), 409, "idempotency_key_reused");
        assertError(request(alice, "POST", TASKS, UUID.randomUUID(), aliceBody), 409, "task_exists");
        String invalid = PostgresHttpTestSupport.createBody(UUID.randomUUID(), "invalid")
                .replace("\"title\":\"invalid\"", "\"title\":\"invalid\",\"due_date\":\"0000-12-31\"");
        assertError(request(alice, "POST", TASKS, UUID.randomUUID(), invalid), 422, "validation_failed");
        UUID privateTask = UUID.randomUUID();
        assertStatus(request(alice, "POST", TASKS, UUID.randomUUID(),
                PostgresHttpTestSupport.createBody(privateTask, "private")), 201);
        assertError(request(bob, "DELETE", TASKS + "/" + privateTask, UUID.randomUUID(), null), 404, "task_not_found");
        assertStatus(request(alice, "DELETE", TASKS + "/" + task, UUID.randomUUID(), null), 200);
        assertError(request(alice, "PUT", TASKS + "/" + task, UUID.randomUUID(),
                PostgresHttpTestSupport.updateBody("edited", false, "NONE")), 409, "task_deleted");
        assertReplay(aliceCreated, request(alice, "POST", TASKS, key, aliceBody));
        assertReplay(bobCreated, request(bob, "POST", TASKS, key, bobBody));
        assertTotals(alice, 2, 3, 3);
        assertTotals(bob, 1, 1, 1);
    }

    private UUID account() throws Exception {
        UUID id = UUID.randomUUID();
        try (var connection = dataSource.getConnection();
             var insert = connection.prepareStatement("INSERT INTO accounts(account_id) VALUES (?)")) {
            insert.setObject(1, id);
            insert.executeUpdate();
        }
        return id;
    }

    private HttpResponse<String> request(UUID account, String method, String path, UUID key, String body) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(20)).header("Authorization", "Bearer " + tokens.issue(account))
                .header("Idempotency-Key", key.toString());
        if (body != null) builder.header("Content-Type", "application/json");
        return HTTP.send(builder.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private static void assertStatus(HttpResponse<String> response, int status) {
        assertEquals(status, response.statusCode(), response.body());
    }

    private static void assertReplay(HttpResponse<String> first, HttpResponse<String> replay) {
        assertEquals(first.statusCode(), replay.statusCode(), replay.body());
        assertEquals(first.body(), replay.body());
    }

    private void assertError(HttpResponse<String> response, int status, String code) {
        assertStatus(response, status);
        assertEquals(code, json.readTree(response.body()).path("code").stringValue());
    }

    private void assertTotals(UUID account, long tasks, long events, long receipts) throws Exception {
        try (var connection = dataSource.getConnection()) {
            for (var expected : new Object[][] {{"tasks", tasks}, {"change_events", events}, {"operation_receipts", receipts}}) {
                try (var query = connection.prepareStatement("SELECT count(*) FROM " + expected[0] + " WHERE account_id = ?")) {
                    query.setObject(1, account);
                    try (var rows = query.executeQuery()) {
                        assertTrue(rows.next());
                        assertEquals(expected[1], rows.getLong(1), expected[0].toString());
                    }
                }
            }
        }
    }
}
