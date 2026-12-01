package com.daymark.sync;

import com.daymark.domain.SuccessorIds;
import com.daymark.domain.SyncLimits;
import com.daymark.sync.ChangeFeedClient.InvalidCursor;
import com.daymark.sync.ChangeFeedClient.Page;
import com.daymark.sync.ChangeFeedClient.RetryLater;
import com.daymark.sync.ChangeFeedClient.Terminal;
import com.daymark.sync.ChangeFeedClient.TransportFailure;
import com.daymark.sync.ChangeFeedClient.Unauthorized;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static com.daymark.sync.ChangePageTest.change;
import static com.daymark.sync.ChangePageTest.event;
import static com.daymark.sync.ChangePageTest.page;
import static com.daymark.sync.ServerTaskSnapshotTest.liveTask;
import static org.junit.jupiter.api.Assertions.*;

class ChangeFeedClientTest {
    @Test
    void omitsAfterInitiallyAndEncodesTheExactOpaqueCursorForTheNextPage() throws Exception {
        String cursor = "cur +/%?&=é#";
        var received = new LinkedBlockingQueue<List<String>>();
        UUID task = UUID.randomUUID();
        HttpServer server = server(exchange -> {
            String query = exchange.getRequestURI().getRawQuery();
            received.add(List.of(exchange.getRequestMethod(), query,
                    exchange.getRequestHeaders().getFirst("Authorization")));
            String after = queryParameter(query, "after");
            String body = after == null
                    ? page(cursor, true, event("1", change("upsert", liveTask(task, 1)))).toString()
                    : page(cursor, false).toString();
            reply(exchange, 200, body);
        });
        try (var client = new ChangeFeedClient()) {
            Page first = assertInstanceOf(Page.class, fetch(client, server, null, 25));
            assertEquals(cursor, first.page().nextCursor());
            assertTrue(first.page().hasMore());
            assertEquals(task, first.page().events().getFirst().changes().getFirst().snapshot().taskUuid());
            Page next = assertInstanceOf(Page.class, fetch(client, server, first.page().nextCursor(), 25));
            assertFalse(next.page().hasMore());
            assertEquals(cursor, next.page().nextCursor());
            assertEquals(List.of("GET", "limit=25", "Bearer synthetic"), received.remove());
            assertEquals(List.of("GET", "limit=25&after=cur+%2B%2F%25%3F%26%3D%C3%A9%23", "Bearer synthetic"),
                    received.remove());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void halvesOversizedPagesAtTheSameCursorAndAcceptsALargeRecurringEventAtLimitOne() throws Exception {
        String cursor = "resume+&=";
        UUID parent = UUID.randomUUID();
        String description = "é".repeat(SyncLimits.MAX_REQUEST_BYTES / 2 - 4096);
        var savedParent = liveTask(parent, 2).put("description", description).put("recurrence", "DAILY").put("done", true);
        var successor = liveTask(SuccessorIds.forParent(parent), 2).put("description", description).put("recurrence", "DAILY");
        String singleEvent = page("after-large-event", false,
                event("2", change("upsert", savedParent), change("upsert", successor))).toString();
        var received = new LinkedBlockingQueue<String>();
        HttpServer server = server(exchange -> {
            String query = exchange.getRequestURI().getRawQuery();
            received.add(query);
            if ("1".equals(queryParameter(query, "limit"))) {
                reply(exchange, 200, singleEvent);
            } else {
                oversized(exchange);
            }
        });
        try (var client = new ChangeFeedClient()) {
            Page result = assertInstanceOf(Page.class, fetch(client, server, cursor, 7));
            assertEquals(List.of("limit=7&after=resume%2B%26%3D", "limit=3&after=resume%2B%26%3D",
                    "limit=1&after=resume%2B%26%3D"), List.copyOf(received));
            assertEquals("after-large-event", result.page().nextCursor());
            assertEquals(2, result.page().events().getFirst().changes().size());
            assertEquals(description, result.page().events().getFirst().changes().getLast().snapshot().task().description());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void rejectsOversizedSinglePagesMalformedJsonAndInvalidCursorProgress() throws Exception {
        var responses = new LinkedBlockingQueue<HttpHandler>();
        responses.add(ChangeFeedClientTest::oversized);
        responses.add(exchange -> reply(exchange, 200, "{"));
        responses.add(exchange -> reply(exchange, 200, page("regressed", false).toString()));
        responses.add(exchange -> reply(exchange, 502, "{}"));
        HttpServer server = server(exchange -> responses.remove().handle(exchange));
        try (var client = new ChangeFeedClient()) {
            for (int i = 0; i < 4; i++) {
                assertInstanceOf(TransportFailure.class, fetch(client, server, "stored", 1));
            }
            assertTrue(responses.isEmpty());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void classifiesAuthenticationCursorErrorsAndServerRetryDelays() throws Exception {
        var responses = new LinkedBlockingQueue<HttpHandler>();
        responses.add(exchange -> reply(exchange, 401, ""));
        responses.add(exchange -> reply(exchange, 400, "{\"code\":\"invalid_cursor\"}"));
        responses.add(exchange -> reply(exchange, 403, "{\"code\":\"forbidden\"}"));
        responses.add(exchange -> reply(exchange, 404, "plain text"));
        responses.add(exchange -> retry(exchange, 429, "7"));
        responses.add(exchange -> retry(exchange, 503, "invalid"));
        responses.add(exchange -> retry(exchange, 503,
                ZonedDateTime.now(ZoneOffset.UTC).plusMinutes(1).format(DateTimeFormatter.RFC_1123_DATE_TIME)));
        HttpServer server = server(exchange -> responses.remove().handle(exchange));
        try (var client = new ChangeFeedClient()) {
            assertInstanceOf(Unauthorized.class, fetch(client, server, "stored", 1));
            assertInstanceOf(InvalidCursor.class, fetch(client, server, "stored", 1));
            assertEquals(new Terminal("forbidden"), fetch(client, server, null, 1));
            assertEquals(new Terminal("http_404"), fetch(client, server, null, 1));
            assertEquals(new RetryLater(Duration.ofSeconds(7)), fetch(client, server, null, 1));
            assertEquals(new RetryLater(Duration.ofSeconds(30)), fetch(client, server, null, 1));
            Duration delay = assertInstanceOf(RetryLater.class, fetch(client, server, null, 1)).delay();
            assertTrue(delay.compareTo(Duration.ofSeconds(45)) > 0);
            assertTrue(delay.compareTo(Duration.ofMinutes(1)) <= 0);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void cancellingAStartedPullCancelsItsResponseBody() throws Exception {
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var disconnected = new CountDownLatch(1);
        HttpServer server = server(exchange -> {
            exchange.sendResponseHeaders(200, 0);
            try (var output = exchange.getResponseBody()) {
                output.write('{');
                output.flush();
                started.countDown();
                if (!waitFor(release)) return;
                byte[] chunk = new byte[8192];
                for (int i = 0; i < 1024; i++) output.write(chunk);
            } catch (IOException closedByClient) {
                disconnected.countDown();
            }
        });
        try (var client = new ChangeFeedClient()) {
            var result = client.fetch(origin(server), "synthetic", null, 1);
            assertTrue(waitFor(started));
            assertTrue(result.cancel(true));
            assertTrue(result.isCancelled());
            release.countDown();
            assertTrue(waitFor(disconnected));
        } finally {
            release.countDown();
            server.stop(0);
        }
    }

    @Test
    void deadlineAlsoAppliesAfterHeadersArrive() throws Exception {
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        HttpServer server = server(exchange -> {
            exchange.sendResponseHeaders(200, 0);
            try (var output = exchange.getResponseBody()) {
                output.write('{');
                output.flush();
                started.countDown();
                waitFor(release);
            }
        });
        try (var client = new ChangeFeedClient(Duration.ofSeconds(2))) {
            var result = client.fetch(origin(server), "synthetic", null, 1);
            assertTrue(waitFor(started));
            assertInstanceOf(TransportFailure.class, result.get(5, TimeUnit.SECONDS));
        } finally {
            release.countDown();
            server.stop(0);
        }
    }

    @Test
    void incompleteThrottlingBodyKeepsTheServerRetryWindow() throws Exception {
        var release = new CountDownLatch(1);
        var stall = new java.util.concurrent.atomic.AtomicBoolean(false);
        HttpServer server = server(exchange -> {
            exchange.getResponseHeaders().set("Retry-After", "120");
            if (stall.get()) {
                exchange.sendResponseHeaders(429, 100);
                exchange.getResponseBody().flush();
                waitFor(release);
            } else {
                exchange.sendResponseHeaders(503, 100);
                exchange.getResponseBody().write("{\"co".getBytes(StandardCharsets.UTF_8));
                exchange.getResponseBody().flush();
            }
            exchange.close();
        });
        try (var client = new ChangeFeedClient(Duration.ofSeconds(2))) {
            assertEquals(new RetryLater(Duration.ofSeconds(120)), fetch(client, server, "kept", 1));
            stall.set(true);
            assertEquals(new RetryLater(Duration.ofSeconds(120)), fetch(client, server, "kept", 1));
        } finally {
            release.countDown();
            server.stop(0);
        }
    }

    private static void retry(HttpExchange exchange, int status, String retryAfter) throws IOException {
        exchange.getResponseHeaders().set("Retry-After", retryAfter);
        reply(exchange, status, "");
    }

    private static void oversized(HttpExchange exchange) throws IOException {
        exchange.sendResponseHeaders(200, 0);
        try (var output = exchange.getResponseBody()) {
            byte[] chunk = new byte[8192];
            for (int remaining = ChangeFeedClient.MAX_PAGE_BYTES + 1; remaining > 0; remaining -= chunk.length) {
                output.write(chunk, 0, Math.min(remaining, chunk.length));
            }
        } catch (IOException closedByClient) {
            // A bounded subscriber can close while the server writes the last chunk.
        }
    }

    private static ChangeFeedClient.Result fetch(ChangeFeedClient client, HttpServer server, String cursor, int limit)
            throws Exception {
        return client.fetch(origin(server), "synthetic", cursor, limit).get(10, TimeUnit.SECONDS);
    }

    private static String origin(HttpServer server) {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    static HttpServer server(HttpHandler handler) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/changes", handler);
        server.setExecutor(command -> Thread.startVirtualThread(command));
        server.start();
        return server;
    }

    static String queryParameter(String query, String key) {
        for (String parameter : query.split("&")) {
            if (parameter.startsWith(key + "=")) {
                return URLDecoder.decode(parameter.substring(key.length() + 1), StandardCharsets.UTF_8);
            }
        }
        return null;
    }

    static void reply(HttpExchange exchange, int status, String text) throws IOException {
        byte[] body = text.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
        try (var output = exchange.getResponseBody()) {
            if (body.length > 0) output.write(body);
        }
    }

    static boolean waitFor(CountDownLatch latch) {
        try {
            return latch.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
