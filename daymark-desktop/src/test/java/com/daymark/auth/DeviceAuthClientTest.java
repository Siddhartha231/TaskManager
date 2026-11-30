package com.daymark.auth;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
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
