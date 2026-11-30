package com.daymark.server;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.KeyPair;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(DeviceAuthenticationIT.TestClock.class)
class DeviceAuthenticationIT {
    private static final String TASKS = "/api/v1/tasks";
    private static final String CHANGES = "/api/v1/changes";
    private static final String SESSIONS = DeviceLoginController.SESSIONS;
    private static final String DEVICE_CODE = "1234567890123456789012345678901234567890";
    private static final GitHubDeviceClient.Approved APPROVED = new GitHubDeviceClient.Approved("synthetic_github_token");
    private static final KeyPair KEYS = DaymarkTokensTest.rsaKeys();
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    @LocalServerPort int port;
    @Autowired MutableClock clock;
    @Autowired JsonMapper json;
    @MockitoBean GitHubDeviceClient github;

    @DynamicPropertySource
    static void settings(DynamicPropertyRegistry properties) {
        PostgresHttpTestSupport.database(properties);
        properties.add("daymark.auth.enabled", () -> true);
        properties.add("daymark.auth.issuer", () -> "http://127.0.0.1:8080");
        properties.add("daymark.auth.github-client-id", () -> "syntheticClientId");
        properties.add("daymark.auth.active-key-id", () -> "local");
        properties.add("daymark.auth.private-key", () -> DaymarkTokensTest.encoded(KEYS.getPrivate()));
        properties.add("daymark.auth.public-keys.local", () -> DaymarkTokensTest.encoded(KEYS.getPublic()));
        properties.add("daymark.auth.allowed-github-ids", () -> "101,202");
    }

    @BeforeEach
    void startNewRateWindow() {
        clock.advance(3600);
        when(github.start()).thenReturn(new GitHubDeviceClient.DeviceCode(DEVICE_CODE, "ABCD-1234", 900, 5));
        when(github.poll(DEVICE_CODE)).thenReturn(APPROVED);
    }

    @Test
    void signedTokensAuthorizeOnlyTheirOwnTasksEventsCursorsAndReceipts() throws Exception {
        when(github.identify(APPROVED)).thenReturn(new GitHubDeviceClient.Identity(101, "alice"),
                new GitHubDeviceClient.Identity(202, "bob"), new GitHubDeviceClient.Identity(101, "new-alice"));
        Login alice = login();
        Login bob = login();
        Login renamed = login();
        assertNotEquals(alice.account, bob.account);
        assertEquals(alice.account, renamed.account);
        assertEquals("new-alice", renamed.login);

        UUID sharedId = UUID.randomUUID();
        UUID aliceOnly = UUID.randomUUID();
        UUID sharedOperation = UUID.randomUUID();
        String aliceBody = PostgresHttpTestSupport.createBody(sharedId, "Alice's task");
        String bobBody = PostgresHttpTestSupport.createBody(sharedId, "Bob's task");
        String aliceCreated = expect(api("POST", TASKS, alice, sharedOperation, aliceBody), 201).body();
        String bobCreated = expect(api("POST", TASKS, bob, sharedOperation, bobBody), 201).body();
        expect(api("POST", TASKS, alice, UUID.randomUUID(), PostgresHttpTestSupport.createBody(aliceOnly, "Private")), 201);
        expect(api("POST", TASKS, bob, sharedOperation, aliceBody), 409);
        assertEquals(bobCreated, expect(api("POST", TASKS, bob, sharedOperation, bobBody), 201).body());

        var alicePage = json.readTree(expect(api("GET", TASKS + "?limit=1", alice, null, null), 200).body());
        String page = alicePage.path("next_page").stringValue();
        var aliceChanges = json.readTree(expect(api("GET", CHANGES, alice, null, null), 200).body());
        String cursor = aliceChanges.path("next_cursor").stringValue();
        assertNotNull(page);
        assertNotNull(cursor);
        expect(api("GET", TASKS + "?page=" + page, bob, null, null), 400);
        expect(api("GET", CHANGES + "?after=" + cursor, bob, null, null), 400);
        var bobList = json.readTree(expect(api("GET", TASKS, bob, null, null), 200).body()).path("items");
        assertEquals(1, bobList.size());
        assertEquals("Bob's task", bobList.get(0).path("title").stringValue());

        String edited = PostgresHttpTestSupport.updateBody("Edited", false, "NONE");
        for (String method : new String[] {"PUT", "DELETE"}) {
            String body = method.equals("PUT") ? edited : null;
            var foreign = expect(api(method, TASKS + "/" + aliceOnly, bob, UUID.randomUUID(), body), 404);
            var missing = expect(api(method, TASKS + "/" + UUID.randomUUID(), bob, UUID.randomUUID(), body), 404);
            assertEquals(missing.body(), foreign.body());
        }
        expect(api("PUT", TASKS + "/" + sharedId, alice, UUID.randomUUID(), edited), 200);
        expect(api("DELETE", TASKS + "/" + sharedId, alice, UUID.randomUUID(), null), 200);
        assertEquals(aliceCreated, expect(api("POST", TASKS, renamed, sharedOperation, aliceBody), 201).body());
        assertTrue(expect(api("GET", CHANGES, alice, null, null), 200).body().contains("\"delete\""));
        assertFalse(expect(api("GET", CHANGES, bob, null, null), 200).body().contains("\"delete\""));
        clock.advance(931);
        expect(api("GET", TASKS, alice, null, null), 401);
    }

    @Test
    void proofExpiryRateAndRouteBoundariesFailClosed() throws Exception {
        assertEquals("Bearer", expect(send("GET", TASKS, null, null, null), 401)
                .headers().firstValue("WWW-Authenticate").orElseThrow());
        expect(send("GET", TASKS, "Bearer " + APPROVED.accessToken(), null, null), 401);
        expect(send("GET", SESSIONS, null, null, null), 401);
        expect(send("POST", SESSIONS, null, null, "{\"github_user_id\":101}"), 400);
        Session one = start();
        Session other = start();
        var wrongSession = expect(send("POST", one.path + "/poll", other.proof, null, null), 401);
        var unknown = expect(send("POST", SESSIONS + "/" + UUID.randomUUID() + "/poll", one.proof, null, null), 401);
        assertEquals(unknown.body(), wrongSession.body());
        assertEquals("DeviceSession", wrongSession.headers().firstValue("WWW-Authenticate").orElseThrow());
        expect(send("GET", TASKS, one.proof, null, null), 401);
        expect(send("POST", one.path + "/poll", one.proof, null, null), 429);
        verify(github, never()).poll(anyString());

        clock.advance(5);
        when(github.poll(DEVICE_CODE)).thenReturn(new GitHubDeviceClient.Pending(0), new GitHubDeviceClient.Pending(11));
        assertEquals(5, json.readTree(expect(send("POST", one.path + "/poll", one.proof, null, null), 202).body())
                .path("poll_after_seconds").intValue());
        clock.advance(5);
        assertEquals("11", expect(send("POST", one.path + "/poll", one.proof, null, null), 429)
                .headers().firstValue("Retry-After").orElseThrow());
        clock.advance(10);
        expect(send("POST", one.path + "/poll", one.proof, null, null), 429);
        verify(github, times(2)).poll(DEVICE_CODE);
        start();
        expect(send("POST", SESSIONS, null, null, null), 429);
        clock.advance(580);
        assertEquals("login_expired", code(expect(send("POST", one.path + "/poll", one.proof, null, null), 410)));
        clock.advance(60);
        expect(send("POST", one.path + "/poll", one.proof, null, null), 401);
    }

    @Test
    void cancellationWinsDuringUpstreamIdentityLookupAndBlocksParallelPolling() throws Exception {
        Session session = start();
        clock.advance(5);
        var lookupStarted = new CountDownLatch(1);
        var releaseLookup = new CountDownLatch(1);
        when(github.identify(APPROVED)).thenAnswer(call -> {
            lookupStarted.countDown();
            if (!releaseLookup.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Timed out waiting for cancellation.");
            }
            return new GitHubDeviceClient.Identity(101, "alice");
        });
        var inFlight = HTTP.sendAsync(request("POST", session.path + "/poll", session.proof, null, null),
                HttpResponse.BodyHandlers.ofString());
        try {
            assertTrue(lookupStarted.await(10, TimeUnit.SECONDS));
            clock.advance(5);
            expect(send("POST", session.path + "/poll", session.proof, null, null), 429);
            expect(send("DELETE", session.path, session.proof, null, null), 204);
            expect(send("DELETE", session.path, session.proof, null, null), 204);
        } finally {
            releaseLookup.countDown();
        }
        assertEquals("login_cancelled", code(expect(inFlight.get(10, TimeUnit.SECONDS), 410)));
        verify(github).poll(DEVICE_CODE);
    }

    @Test
    void aVerifiedButUnenrolledIdentityReceivesNoToken() throws Exception {
        when(github.identify(APPROVED)).thenReturn(new GitHubDeviceClient.Identity(303, "unenrolled"));
        Session session = start();
        clock.advance(5);
        var forbidden = expect(send("POST", session.path + "/poll", session.proof, null, null), 403);
        assertEquals("account_not_allowed", code(forbidden));
        assertFalse(forbidden.body().contains("unenrolled"));
        assertEquals("login_denied", code(expect(send("POST", session.path + "/poll", session.proof, null, null), 410)));
    }

    private Login login() throws Exception {
        Session session = start();
        clock.advance(5);
        var response = expect(send("POST", session.path + "/poll", session.proof, null, null), 200);
        assertEquals("no-store", response.headers().firstValue("Cache-Control").orElseThrow());
        JsonNode body = json.readTree(response.body());
        assertEquals("Bearer", body.path("token_type").stringValue());
        assertEquals(900, body.path("expires_in").intValue());
        assertFalse(response.body().contains(APPROVED.accessToken()));
        assertEquals("login_consumed", code(expect(send("POST", session.path + "/poll", session.proof, null, null), 410)));
        expect(send("DELETE", session.path, session.proof, null, null), 410);
        return new Login(body.path("access_token").stringValue(),
                UUID.fromString(body.path("account").path("id").stringValue()),
                body.path("account").path("github_login").stringValue());
    }

    private Session start() throws Exception {
        var response = expect(send("POST", SESSIONS, null, null, null), 201);
        assertEquals("no-store", response.headers().firstValue("Cache-Control").orElseThrow());
        JsonNode body = json.readTree(response.body());
        assertEquals(GitHubDeviceClient.VERIFICATION_URI, body.path("verification_uri").stringValue());
        assertEquals(clock.instant().plusSeconds(600), Instant.parse(body.path("expires_at").stringValue()));
        assertFalse(response.body().contains(DEVICE_CODE));
        return new Session(SESSIONS + "/" + body.path("session_id").stringValue(),
                "DeviceSession " + body.path("session_secret").stringValue());
    }

    private String code(HttpResponse<String> response) {
        return json.readTree(response.body()).path("code").stringValue();
    }

    private HttpResponse<String> api(String method, String path, Login login, UUID operation, String body) throws Exception {
        return send(method, path, "Bearer " + login.token, operation, body);
    }

    private HttpResponse<String> send(String method, String path, String authorization, UUID operation, String body)
            throws Exception {
        return HTTP.send(request(method, path, authorization, operation, body), HttpResponse.BodyHandlers.ofString());
    }

    private HttpRequest request(String method, String path, String authorization, UUID operation, String body) {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(20));
        if (authorization != null) request.header("Authorization", authorization);
        if (operation != null) request.header("Idempotency-Key", operation.toString());
        if (body != null) request.header("Content-Type", "application/json");
        return request.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body))
                .build();
    }

    private static HttpResponse<String> expect(HttpResponse<String> response, int status) {
        assertEquals(status, response.statusCode(), () -> "Unexpected HTTP status for " + response.request().uri().getPath());
        return response;
    }

    record Session(String path, String proof) { }
    record Login(String token, UUID account, String login) { }

    @TestConfiguration(proxyBeanMethods = false)
    static class TestClock {
        @Bean @Primary MutableClock deviceTestClock() { return new MutableClock(); }
    }

    static final class MutableClock extends Clock {
        private final AtomicReference<Instant> instant = new AtomicReference<>(Instant.parse("2026-11-30T15:00:00Z"));
        void advance(long seconds) { instant.updateAndGet(time -> time.plusSeconds(seconds)); }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(instant(), zone); }
        @Override public Instant instant() { return instant.get(); }
    }
}
