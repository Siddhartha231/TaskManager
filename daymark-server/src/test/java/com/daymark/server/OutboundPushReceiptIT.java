package com.daymark.server;

import com.daymark.domain.SyncLimits;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.json.JsonMapper;

import javax.sql.DataSource;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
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

    @Test
    void enforcesRequestSizeLimitOnPostAndPutIncludingChunkedBodiesBeforeReceiptLookup() throws Exception {
        UUID account = account();
        UUID task = UUID.randomUUID();
        UUID exactPostKey = UUID.randomUUID();
        UUID exactPutKey = UUID.randomUUID();

        String exactCreate = sizedCreateBody(task, SyncLimits.MAX_REQUEST_BYTES);
        var created = request(account, "POST", TASKS, exactPostKey, exactCreate);
        assertStatus(created, 201);
        assertEquals("Exact limit", json.readTree(created.body()).path("title").stringValue());

        String exactUpdate = sizedUpdateBody(SyncLimits.MAX_REQUEST_BYTES);
        var updated = request(account, "PUT", TASKS + "/" + task, exactPutKey, exactUpdate);
        assertStatus(updated, 200);
        assertEquals("Exact put", json.readTree(updated.body()).path("title").stringValue());
        assertTotals(account, 1, 2, 2);

        String oversizedCreate = sizedCreateBody(UUID.randomUUID(), SyncLimits.MAX_REQUEST_BYTES + 1);
        String oversizedUpdate = sizedUpdateBody(SyncLimits.MAX_REQUEST_BYTES + 1);

        // Content-Length and chunked bodies over 2 MiB must return 413 payload_too_large before any DB/receipt work,
        // even when reusing a previously committed Idempotency-Key.
        assertError(request(account, "POST", TASKS, UUID.randomUUID(), oversizedCreate), 413, "payload_too_large");
        assertError(request(account, "POST", TASKS, exactPostKey, oversizedCreate), 413, "payload_too_large");
        assertError(requestChunked(account, "POST", TASKS, UUID.randomUUID(), oversizedCreate), 413, "payload_too_large");

        assertError(request(account, "PUT", TASKS + "/" + task, UUID.randomUUID(), oversizedUpdate),
                413, "payload_too_large");
        assertError(request(account, "PUT", TASKS + "/" + task, exactPutKey, oversizedUpdate),
                413, "payload_too_large");
        assertError(requestChunked(account, "PUT", TASKS + "/" + task, UUID.randomUUID(), oversizedUpdate),
                413, "payload_too_large");

        assertTotals(account, 1, 2, 2);
        assertReplay(updated, request(account, "PUT", TASKS + "/" + task, exactPutKey, exactUpdate));
    }

    private static String sizedCreateBody(UUID taskId, int targetBytes) {
        String prefix = "{\"id\":\"" + taskId + "\",\"created_at\":\"2026-02-28T09:00:00\","
                + "\"title\":\"Exact limit\",\"description\":\"";
        String suffix = "\"}";
        int fill = targetBytes - prefix.getBytes(StandardCharsets.UTF_8).length
                - suffix.getBytes(StandardCharsets.UTF_8).length;
        assertTrue(fill > 0);
        String body = prefix + "a".repeat(fill) + suffix;
        assertEquals(targetBytes, body.getBytes(StandardCharsets.UTF_8).length);
        return body;
    }

    private static String sizedUpdateBody(int targetBytes) {
        String prefix = "{\"title\":\"Exact put\",\"description\":\"";
        String suffix = "\",\"due_date\":null,\"priority\":\"MEDIUM\",\"recurrence\":\"NONE\",\"done\":false}";
        int fill = targetBytes - prefix.getBytes(StandardCharsets.UTF_8).length
                - suffix.getBytes(StandardCharsets.UTF_8).length;
        assertTrue(fill > 0);
        String body = prefix + "a".repeat(fill) + suffix;
        assertEquals(targetBytes, body.getBytes(StandardCharsets.UTF_8).length);
        return body;
    }

    private HttpResponse<String> requestChunked(UUID account, String method, String path, UUID key, String body)
            throws Exception {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(20)).header("Authorization", "Bearer " + tokens.issue(account))
                .header("Idempotency-Key", key.toString())
                .header("Content-Type", "application/json");
        return HTTP.send(builder.method(method,
                HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(bytes))).build(),
                HttpResponse.BodyHandlers.ofString());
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
