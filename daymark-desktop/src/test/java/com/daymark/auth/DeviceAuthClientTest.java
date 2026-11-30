package com.daymark.auth;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.*;

class DeviceAuthClientTest {
    @Test void restrictsOrigins() {
        assertDoesNotThrow(() -> DeviceAuthClient.validateOrigin("http://127.0.0.1:8080"));
        assertDoesNotThrow(() -> DeviceAuthClient.validateOrigin("https://example.com"));
        for (String invalid : new String[] {"http://localhost:8080", "http://127.0.0.2", "https://example.com/path", "https://user@example.com", "https://example.com?x=y"}) {
            assertThrows(IllegalArgumentException.class, () -> DeviceAuthClient.validateOrigin(invalid), invalid);
        }
    }

    @Test
    void usesServerPollingDelaysAndDistinguishesDenialExpiryAndCancellation() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var status = new AtomicInteger(202);
        var body = new AtomicReference<>("{\"status\":\"pending\",\"poll_after_seconds\":7}");
        server.createContext("/api/v1/auth/github/device/sessions", exchange -> {
            try (exchange) {
                int responseStatus = status.get();
                if (responseStatus == 429 || responseStatus == 503) {
                    exchange.getResponseHeaders().set("Retry-After", "12");
                    exchange.sendResponseHeaders(responseStatus, -1);
                } else {
                    byte[] response = body.get().getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(responseStatus, response.length);
                    exchange.getResponseBody().write(response);
                }
            }
        });
        server.start();
        try {
            var client = new DeviceAuthClient("http://127.0.0.1:" + server.getAddress().getPort());
            var session = new DeviceAuthClient.Session(UUID.randomUUID(), "synthetic-proof", "ABCD-1234",
                    Instant.now().plusSeconds(600), 5);
            assertEquals(new DeviceAuthClient.PollResult(null, 7, null), client.poll(session));
            for (int retryable : new int[] {429, 503}) {
                status.set(retryable);
                assertEquals(new DeviceAuthClient.PollResult(null, 12, null), client.poll(session));
            }

            status.set(502);
            body.set("{\"code\":\"sign_in_interrupted\",\"message\":\"ignored\"}");
            assertEquals("GitHub may have completed sign-in, but the response was lost. Start sign-in again.", client.poll(session).error());
            // Unknown codes get fixed text, so proxy or server text is never shown to the user.
            body.set("{\"code\":\"future_error\",\"message\":\"synthetic proxy text\"}");
            assertEquals("GitHub sign-in must be restarted. Please try again.", client.poll(session).error());

            status.set(410);
            body.set("{\"code\":\"login_denied\",\"message\":\"synthetic upstream text\"}");
            assertEquals("GitHub authorization was denied. Please try again.", client.poll(session).error());
            body.set("{\"code\":\"login_expired\"}");
            assertEquals("Sign-in expired. Please try again.", client.poll(session).error());
            body.set("{\"code\":\"login_cancelled\"}");
            assertEquals("Sign-in was cancelled. Please try again.", client.poll(session).error());
            body.set("invalid response");
            assertEquals("This sign-in attempt ended. Please try again.", client.poll(session).error());
        } finally {
            server.stop(0);
        }
    }

    @Test void createsPollsAndCancelsWithSessionCredential() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicReference<String> authorization = new AtomicReference<>();
        server.createContext("/api/v1/auth/github/device/sessions", exchange -> {
            String path = exchange.getRequestURI().getPath();
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            String response;
            int status;
            if (path.endsWith("/poll")) {
                status = 200;
                response = "{\"access_token\":\"access\",\"token_type\":\"Bearer\",\"expires_in\":900,\"account\":{\"id\":\"123e4567-e89b-12d3-a456-426614174001\",\"github_login\":\"alice\"}}";
            } else if (exchange.getRequestMethod().equals("DELETE")) {
                exchange.sendResponseHeaders(204, -1); exchange.close(); return;
            } else {
                status = 201;
                response = "{\"session_id\":\"123e4567-e89b-12d3-a456-426614174000\",\"session_secret\":\"secret\",\"user_code\":\"ABCD-1234\",\"verification_uri\":\"https://github.com/login/device\",\"expires_at\":\"2999-01-01T00:00:00Z\",\"poll_after_seconds\":5}";
            }
            byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try {
            DeviceAuthClient client = new DeviceAuthClient("http://127.0.0.1:" + server.getAddress().getPort());
            var session = client.start();
            assertNull(authorization.get());
            assertEquals("ABCD-1234", session.code());
            assertEquals("alice", client.poll(session).account().login());
            assertEquals("DeviceSession secret", authorization.get());
            client.cancel(session);
            assertEquals("DeviceSession secret", authorization.get());
        } finally { server.stop(0); }
    }

    @Test
    void rejectsOversizedResponseBeforeParsing() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/auth/github/device/sessions", exchange -> {
            try (exchange) {
                byte[] body = new byte[32_768];
                exchange.sendResponseHeaders(201, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try {
            DeviceAuthClient client = new DeviceAuthClient("http://127.0.0.1:" + server.getAddress().getPort());
            var failure = assertThrows(IOException.class, client::start);
            assertEquals("Could not read the Daymark sign-in response.", failure.getMessage());
        } finally {
            server.stop(0);
        }
    }
}
