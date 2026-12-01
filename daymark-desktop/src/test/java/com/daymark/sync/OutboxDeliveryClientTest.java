package com.daymark.sync;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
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
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(code, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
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
        String description = "é".repeat(40_000);
        String origin = serve(exchange -> {
            exchange.getRequestBody().readAllBytes();
            respond(exchange, 201, live(task).replace("\"description\":\"\"", "\"description\":\"" + description + "\""));
        });
        try (var client = new OutboxDeliveryClient()) {
            byte[] largeBody = ("{\"description\":\"" + description + "\"}").getBytes(StandardCharsets.UTF_8);
            var request = new OutboxDeliveryClient.Request(1, 2, operation, task, "POST", "/api/v1/tasks", largeBody, 1);
            var ack = assertInstanceOf(OutboxDeliveryClient.AckLiveTask.class, client.send(origin, "test-access", request).get());
            assertEquals(description, ack.task().description());
        }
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
