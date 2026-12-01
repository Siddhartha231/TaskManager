package com.daymark.sync;

import com.daymark.domain.Priority;
import com.daymark.domain.Recurrence;
import com.daymark.domain.SyncLimits;
import com.daymark.domain.Task;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import tools.jackson.core.json.JsonWriteFeature;
import tools.jackson.databind.ObjectWriter;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class OutboxDeliveryClientTest {
    private HttpServer server;
    private final UUID task = UUID.randomUUID();
    private final UUID operation = UUID.randomUUID();
    private final byte[] body = "{\"title\":\"café\"}".getBytes(StandardCharsets.UTF_8);

    @AfterEach void stop() { if (server != null) server.stop(0); }

    private String serve(com.sun.net.httpserver.HttpHandler handler) throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/tasks", handler);
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }
    private OutboxDeliveryClient.Request request(String method) {
        return new OutboxDeliveryClient.Request(1, 2, operation, task, method,
                method.equals("POST") ? "/api/v1/tasks" : "/api/v1/tasks/" + task, method.equals("DELETE") ? null : body, 1);
    }
    private static void respond(com.sun.net.httpserver.HttpExchange exchange, int code, String body) throws java.io.IOException {
        respondBytes(exchange, code, body.getBytes(StandardCharsets.UTF_8));
    }
    private static void respondBytes(com.sun.net.httpserver.HttpExchange exchange, int code, byte[] bytes) throws java.io.IOException {
        exchange.sendResponseHeaders(code, bytes.length);
        try (var out = exchange.getResponseBody()) {
            out.write(bytes);
        } catch (IOException ignored) {
            // Expected when BoundedBody cancels an oversized response stream early.
        }
    }
    private String live(UUID id) {
        return "{\"id\":\"" + id + "\",\"title\":\"Task\",\"description\":\"\",\"due_date\":null,"
                + "\"priority\":\"MEDIUM\",\"recurrence\":\"NONE\",\"done\":false,"
                + "\"created_at\":\"2026-01-01T00:00:00\",\"updated_at\":\"2026-01-01T00:00:00Z\","
                + "\"deleted_at\":null,\"version\":\"1\"}";
    }
    @Test void sendsExactRequestAndParsesReceipt() throws Exception {
        AtomicReference<byte[]> received = new AtomicReference<>();
        String origin = serve(exchange -> {
            assertEquals("POST", exchange.getRequestMethod());
            assertEquals("Bearer secret", exchange.getRequestHeaders().getFirst("Authorization"));
            assertEquals(operation.toString(), exchange.getRequestHeaders().getFirst("Idempotency-Key"));
            assertEquals("application/json", exchange.getRequestHeaders().getFirst("Content-Type"));
            received.set(exchange.getRequestBody().readAllBytes());
            respond(exchange, 201, live(task));
        });
        try (var client = new OutboxDeliveryClient()) {
            var request = request("POST");
            byte[] copy = request.body(); copy[0] = 0;
            assertFalse(request.toString().contains("café"));
            assertInstanceOf(OutboxDeliveryClient.AckLiveTask.class, client.send(origin, "secret", request).get());
            assertArrayEquals(body, received.get());
        }
    }
    @Test void deleteHasNoBodyOrContentTypeAndParsesTombstone() throws Exception {
        String origin = serve(exchange -> {
            assertEquals("DELETE", exchange.getRequestMethod());
            assertNull(exchange.getRequestHeaders().getFirst("Content-Type"));
            assertEquals(0, exchange.getRequestBody().readAllBytes().length);
            respond(exchange, 200, "{\"id\":\"" + task + "\",\"version\":\"2\","
                    + "\"updated_at\":\"2026-01-01T00:00:00Z\",\"deleted_at\":\"2026-01-01T00:00:00Z\"}");
        });
        try (var client = new OutboxDeliveryClient()) {
            assertInstanceOf(OutboxDeliveryClient.AckTombstone.class, client.send(origin, "secret", request("DELETE")).get());
        }
    }
    @Test void classifiesRetriesErrorsAndInvalidReceipts() throws Exception {
        var status = new java.util.concurrent.atomic.AtomicInteger(429);
        String origin = serve(exchange -> {
            if (status.get() == 429) exchange.getResponseHeaders().add("Retry-After", "7");
            respond(exchange, status.get(), status.get() == 409 ? "{\"code\":\"task_deleted\"}" : live(UUID.randomUUID()));
        });
        try (var client = new OutboxDeliveryClient()) {
            assertEquals(new OutboxDeliveryClient.RetryLater(Duration.ofSeconds(7)), client.send(origin, "s", request("POST")).get());
            status.set(503);
            assertEquals(new OutboxDeliveryClient.RetryLater(Duration.ofSeconds(30)), client.send(origin, "s", request("POST")).get());
            status.set(409);
            assertEquals(new OutboxDeliveryClient.TerminalFailure("task_deleted"), client.send(origin, "s", request("POST")).get());
            status.set(401);
            assertInstanceOf(OutboxDeliveryClient.Unauthorized.class, client.send(origin, "s", request("POST")).get());
            status.set(201);
            assertInstanceOf(OutboxDeliveryClient.TransportFailure.class, client.send(origin, "s", request("POST")).get());
        }
    }

    @Test void classifies413PayloadTooLargeAsTerminalFailure() throws Exception {
        var payload = new AtomicReference<>("{\"code\":\"payload_too_large\",\"message\":\"Too large\"}");
        String origin = serve(exchange -> {
            exchange.getRequestBody().readAllBytes();
            respond(exchange, 413, payload.get());
        });
        try (var client = new OutboxDeliveryClient()) {
            assertEquals(new OutboxDeliveryClient.TerminalFailure("payload_too_large"),
                    client.send(origin, "s", request("POST")).get());
            assertEquals(new OutboxDeliveryClient.TerminalFailure("payload_too_large"),
                    client.send(origin, "s", request("PUT")).get());
            payload.set("{\"message\":\"Fallback code\"}");
            assertEquals(new OutboxDeliveryClient.TerminalFailure("http_413"),
                    client.send(origin, "s", request("POST")).get());
        }
    }
    @Test void invalidSuccessReceiptsAreRetryableTransportFailures() throws Exception {
        var payload = new AtomicReference<String>();
        String origin = serve(exchange -> {
            exchange.getRequestBody().readAllBytes();
            respond(exchange, exchange.getRequestMethod().equals("POST") ? 201 : 200, payload.get());
        });
        try (var client = new OutboxDeliveryClient()) {
            for (String method : java.util.List.of("POST", "PUT", "DELETE")) {
                String receipt = method.equals("DELETE")
                        ? """
                        {"id":"%s","updated_at":"2026-01-01T00:00:00Z","deleted_at":"2026-01-01T00:00:00Z","version":"1"}
                        """.formatted(task)
                        : live(task);
                for (String body : java.util.List.of("{broken", receipt.replace(",\"version\":\"1\"", ""),
                        receipt.replace(task.toString(), UUID.randomUUID().toString()))) {
                    payload.set(body);
                    assertInstanceOf(OutboxDeliveryClient.TransportFailure.class,
                            client.send(origin, "test-access", request(method)).get(3, TimeUnit.SECONDS));
                }
            }
        }
    }

    @Test void acceptsAReceiptEchoingALargeValidDescription() throws Exception {
        String title = "Café \ud83d\ude00";
        String description = "é".repeat(40_000);
        byte[] receipt = escapedReceipt(task, title, description);
        String origin = serve(exchange -> {
            exchange.getRequestBody().readAllBytes();
            respondBytes(exchange, 201, receipt);
        });
        try (var client = new OutboxDeliveryClient()) {
            Task entity = new Task(0, title, description, null, Priority.MEDIUM, false,
                    LocalDateTime.of(2026, 1, 1, 0, 0), Recurrence.NONE, task);
            byte[] largeBody = OutboxOperation.fromTask("POST", entity).body().getBytes(StandardCharsets.UTF_8);
            var request = new OutboxDeliveryClient.Request(1, 2, operation, task, "POST", "/api/v1/tasks", largeBody, 1);
            var ack = assertInstanceOf(OutboxDeliveryClient.AckLiveTask.class, client.send(origin, "test-access", request).get());
            assertEquals(title, ack.task().title());
            assertEquals(description, ack.task().description());
        }
    }

    @Test void acceptsEscapedMaximumSizeUnicodeReceiptAndRejectsOverBound() throws Exception {
        String title = "é".repeat(20) + "\ud83d\ude00".repeat(40);
        String unit = "é\ud83d\ude00";
        int unitBytes = unit.getBytes(StandardCharsets.UTF_8).length;
        int pairs = (SyncLimits.MAX_REQUEST_BYTES - 512) / unitBytes;
        String description = unit.repeat(pairs);
        byte[] receipt = escapedReceipt(task, title, description);
        Task entity = new Task(0, title, description, null, Priority.MEDIUM, false,
                LocalDateTime.of(2026, 1, 1, 0, 0), Recurrence.NONE, task);
        byte[] maxRequestBody = OutboxOperation.fromTask("POST", entity).body().getBytes(StandardCharsets.UTF_8);
        assertTrue(maxRequestBody.length <= SyncLimits.MAX_REQUEST_BYTES);
        assertTrue(receipt.length <= SyncLimits.maxReceiptBytes(maxRequestBody.length));

        String smallDescription = "é".repeat(40_000);
        byte[] smallRequestBody = OutboxOperation.fromTask("POST", entity.withDescription(smallDescription))
                .body().getBytes(StandardCharsets.UTF_8);
        int perRequestBound = SyncLimits.maxReceiptBytes(smallRequestBody.length);

        var responseBody = new AtomicReference<>(receipt);
        String origin = serve(exchange -> {
            exchange.getRequestBody().readAllBytes();
            respondBytes(exchange, 201, responseBody.get());
        });
        try (var client = new OutboxDeliveryClient()) {
            var maxRequest = new OutboxDeliveryClient.Request(1, 2, operation, task, "POST",
                    "/api/v1/tasks", maxRequestBody, 1);
            var ack = assertInstanceOf(OutboxDeliveryClient.AckLiveTask.class,
                    client.send(origin, "test-access", maxRequest).get(10, TimeUnit.SECONDS));
            assertEquals(title, ack.task().title());
            assertEquals(description, ack.task().description());

            byte[] overRequestBound = new byte[perRequestBound + 1];
            Arrays.fill(overRequestBound, (byte) ' ');
            responseBody.set(overRequestBound);
            var smallRequest = new OutboxDeliveryClient.Request(2, 2, operation, task, "POST",
                    "/api/v1/tasks", smallRequestBody, 1);
            assertInstanceOf(OutboxDeliveryClient.TransportFailure.class,
                    client.send(origin, "test-access", smallRequest).get(10, TimeUnit.SECONDS));

            byte[] overCeiling = new byte[SyncLimits.MAX_RECEIPT_BYTES + 1];
            Arrays.fill(overCeiling, (byte) ' ');
            responseBody.set(overCeiling);
            assertInstanceOf(OutboxDeliveryClient.TransportFailure.class,
                    client.send(origin, "test-access", maxRequest).get(10, TimeUnit.SECONDS));
        }
    }

    private static byte[] escapedReceipt(UUID id, String title, String description) {
        ObjectWriter escaped = JsonMapper.builder().build().writer().with(JsonWriteFeature.ESCAPE_NON_ASCII);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("id", id.toString());
        payload.put("title", title);
        payload.put("description", description);
        payload.put("due_date", null);
        payload.put("priority", "MEDIUM");
        payload.put("recurrence", "NONE");
        payload.put("done", false);
        payload.put("created_at", "2026-01-01T00:00:00");
        payload.put("updated_at", "2026-01-01T00:00:00Z");
        payload.put("deleted_at", null);
        payload.put("version", "1");
        return escaped.writeValueAsBytes(payload);
    }

    @Test void invalidStoredEnvelopeIsTerminalAndNeverSent() throws Exception {
        var attempts = new java.util.concurrent.atomic.AtomicInteger();
        String origin = serve(exchange -> {
            attempts.incrementAndGet();
            respond(exchange, 201, live(task));
        });
        try (var client = new OutboxDeliveryClient()) {
            var invalid = new OutboxDeliveryClient.Request(1, 2, operation, task, "POST",
                    "/api/v1/tasks/elsewhere", body, 1);
            assertEquals(new OutboxDeliveryClient.TerminalFailure("invalid_outbox_request"),
                    client.send(origin, "test-access", invalid).get());
            assertEquals(0, attempts.get());
        }
    }

    @Test void incompleteThrottlingBodyKeepsTheServerRetryWindow() throws Exception {
        var mode = new AtomicReference<String>("interrupted");
        String origin = serve(exchange -> {
            exchange.getResponseHeaders().set("Retry-After", "120");
            switch (mode.get()) {
                case "interrupted" -> {
                    exchange.sendResponseHeaders(503, 100);
                    exchange.getResponseBody().write("{\"co".getBytes(StandardCharsets.UTF_8));
                    exchange.getResponseBody().flush();
                    exchange.close();
                }
                case "stalled" -> {
                    exchange.sendResponseHeaders(429, 100);
                    exchange.getResponseBody().flush();
                    try { Thread.sleep(500); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                    exchange.close();
                }
                default -> respond(exchange, 503, "x".repeat(SyncLimits.ERROR_RESPONSE_LIMIT_BYTES + 1));
            }
        });
        try (var client = new OutboxDeliveryClient(Duration.ofMillis(250))) {
            var expected = new OutboxDeliveryClient.RetryLater(Duration.ofSeconds(120));
            assertEquals(expected, client.send(origin, "s", request("PUT")).get(3, TimeUnit.SECONDS));
            mode.set("oversized");
            assertEquals(expected, client.send(origin, "s", request("PUT")).get(3, TimeUnit.SECONDS));
            // Last: the stalled handler occupies the fixture server's only thread until it closes.
            mode.set("stalled");
            assertEquals(expected, client.send(origin, "s", request("PUT")).get(3, TimeUnit.SECONDS));
        }
    }

    @Test void boundsBodyAndEntireResponseTime() throws Exception {
        var large = new java.util.concurrent.atomic.AtomicBoolean(true);
        String origin = serve(exchange -> {
            if (large.get()) respond(exchange, 201, "x".repeat(65_537));
            else {
                exchange.sendResponseHeaders(201, 100);
                try { Thread.sleep(500); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                exchange.close();
            }
        });
        try (var client = new OutboxDeliveryClient(Duration.ofMillis(150))) {
            assertInstanceOf(OutboxDeliveryClient.TransportFailure.class, client.send(origin, "s", request("POST")).get(3, TimeUnit.SECONDS));
            large.set(false);
            assertInstanceOf(OutboxDeliveryClient.TransportFailure.class, client.send(origin, "s", request("POST")).get(3, TimeUnit.SECONDS));
        }
    }
}
