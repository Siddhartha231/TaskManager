package com.daymark.server;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import javax.sql.DataSource;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.sql.DriverManager;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(DeviceAuthenticationIT.TestClock.class)
class DeviceGrantIT {
    private static final String DEVICE_CODE = "1234567890123456789012345678901234567890";
    private static final GitHubDeviceClient.Approved APPROVED = new GitHubDeviceClient.Approved("synthetic_github_token");
    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static final SecureRandom RANDOM = new SecureRandom();

    @LocalServerPort int port;
    @Autowired DeviceAuthenticationIT.MutableClock clock;
    @Autowired JsonMapper json;
    @Autowired DataSource dataSource;
    @Autowired DeviceGrantRepository grants;
    @MockitoBean GitHubDeviceClient github;

    @DynamicPropertySource
    static void settings(DynamicPropertyRegistry properties) {
        PostgresHttpTestSupport.database(properties);
        DeviceAuthenticationIT.authSettings("101,202").forEach((key, value) -> properties.add(key, () -> value));
    }

    @BeforeEach
    void resetWindowAndGitHubStub() {
        clock.advance(3600);
        when(github.start()).thenReturn(new GitHubDeviceClient.DeviceCode(DEVICE_CODE, "ABCD-1234", 900, 5));
        when(github.poll(DEVICE_CODE)).thenReturn(APPROVED);
        when(github.identify(APPROVED)).thenReturn(new GitHubDeviceClient.Identity(101, "alice"));
    }

    @Test
    void issuesRefreshTokenOnPollAndStoresOnly32ByteSha256Digest() throws Exception {
        SignInResult signedIn = signIn();
        assertTrue(AuthTokens.isValidFormat(signedIn.refreshToken));

        var db = PostgresHttpTestSupport.POSTGRES;
        try (var conn = DriverManager.getConnection(db.getJdbcUrl(), db.getUsername(), db.getPassword());
             var stmt = conn.prepareStatement("""
                     SELECT id, family_id, token_digest, octet_length(token_digest),
                            created_at, last_used_at, replaced_by, replaced_at, revoked_at
                     FROM device_grants
                     WHERE token_digest = ?
                     """)) {
            byte[] expectedDigest = AuthTokens.sha256(signedIn.refreshToken);
            stmt.setBytes(1, expectedDigest);
            try (var rs = stmt.executeQuery()) {
                assertTrue(rs.next());
                assertEquals(32, rs.getInt(4));
                assertArrayEquals(expectedDigest, rs.getBytes(3));
                assertFalse(Arrays.equals(signedIn.refreshToken.getBytes(StandardCharsets.US_ASCII), rs.getBytes(3)));
                assertEquals(clock.instant(), rs.getObject(5, OffsetDateTime.class).toInstant());
                assertEquals(clock.instant(), rs.getObject(6, OffsetDateTime.class).toInstant());
                assertNull(rs.getObject(7));
                assertNull(rs.getObject(8));
                assertNull(rs.getObject(9));
                assertFalse(rs.next());
            }
        }
    }

    @Test
    void rotatesGrantUpdatesLastUsedAtAndIssuesWorkingAccessToken() throws Exception {
        SignInResult initial = signIn();
        UUID familyId = familyIdFor(initial.refreshToken);

        clock.advance(120);
        var response = sendPost(DeviceGrantController.TOKEN, "DeviceGrant " + initial.refreshToken, null, null);
        assertEquals(200, response.statusCode());
        assertEquals("no-store", response.headers().firstValue("Cache-Control").orElseThrow());
        JsonNode body = json.readTree(response.body());
        assertEquals("Bearer", body.path("token_type").stringValue());
        assertEquals(900, body.path("expires_in").intValue());
        assertEquals(initial.accountId.toString(), body.path("account").path("id").stringValue());
        assertEquals("alice", body.path("account").path("github_login").stringValue());
        String rotatedToken = body.path("refresh_token").stringValue();
        assertTrue(AuthTokens.isValidFormat(rotatedToken));
        assertNotEquals(initial.refreshToken, rotatedToken);
        assertNotEquals(initial.accessToken, body.path("access_token").stringValue());

        var tasksResponse = HTTP.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/tasks"))
                .header("Authorization", "Bearer " + body.path("access_token").stringValue())
                .GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, tasksResponse.statusCode());

        assertEquals(1, liveGrantCountForFamily(familyId));
        assertEquals(familyId, familyIdFor(rotatedToken));
        try (var conn = dataSource.getConnection();
             var stmt = conn.prepareStatement("""
                     SELECT g1.replaced_by, g2.id, g1.replaced_at, g1.last_used_at, g2.last_used_at
                     FROM device_grants g1
                     JOIN device_grants g2 ON g2.token_digest = ?
                     WHERE g1.token_digest = ?
                     """)) {
            stmt.setBytes(1, AuthTokens.sha256(rotatedToken));
            stmt.setBytes(2, AuthTokens.sha256(initial.refreshToken));
            try (var rs = stmt.executeQuery()) {
                assertTrue(rs.next());
                assertEquals(rs.getObject(2, UUID.class), rs.getObject(1, UUID.class));
                assertEquals(clock.instant(), rs.getObject(3, OffsetDateTime.class).toInstant());
                assertEquals(clock.instant(), rs.getObject(4, OffsetDateTime.class).toInstant());
                assertEquals(clock.instant(), rs.getObject(5, OffsetDateTime.class).toInstant());
            }
        }
    }

    @Test
    void oldGrantAfter60SecondWindowRevokesWholeFamily() throws Exception {
        SignInResult initial = signIn();
        UUID familyId = familyIdFor(initial.refreshToken);

        String second = refreshSuccess(initial.refreshToken).refreshToken;
        clock.advance(60);

        var reuse = sendPost(DeviceGrantController.TOKEN, "DeviceGrant " + initial.refreshToken, null, null);
        assertInvalidGrant(reuse);
        assertEquals(0, liveGrantCountForFamily(familyId));

        var secondAttempt = sendPost(DeviceGrantController.TOKEN, "DeviceGrant " + second, null, null);
        assertInvalidGrant(secondAttempt);
    }

    @Test
    void retryWithin60SecondsWorksOnceAndRejectsSecondRetryOrUsedSuccessor() throws Exception {
        SignInResult first = signIn();
        UUID family1 = familyIdFor(first.refreshToken);

        String second = refreshSuccess(first.refreshToken).refreshToken;
        clock.advance(30);

        String third = refreshSuccess(first.refreshToken).refreshToken;
        assertNotEquals(second, third);
        assertEquals(1, liveGrantCountForFamily(family1));
        assertTrue(isRevoked(second));

        // The superseded unused token is revoked; presenting it fails without revoking the live retry successor.
        assertInvalidGrant(sendPost(DeviceGrantController.TOKEN, "DeviceGrant " + second, null, null));
        assertEquals(1, liveGrantCountForFamily(family1));

        // A second retry of the original replaced grant within 60s triggers reuse detection and revokes the family.
        clock.advance(5);
        assertInvalidGrant(sendPost(DeviceGrantController.TOKEN, "DeviceGrant " + first.refreshToken, null, null));
        assertEquals(0, liveGrantCountForFamily(family1));
        assertInvalidGrant(sendPost(DeviceGrantController.TOKEN, "DeviceGrant " + third, null, null));

        // If the successor was already used, presenting the old grant within 60s revokes the family too.
        SignInResult another = signIn();
        UUID family2 = familyIdFor(another.refreshToken);
        String next = refreshSuccess(another.refreshToken).refreshToken;
        clock.advance(10);
        String latest = refreshSuccess(next).refreshToken;
        clock.advance(10);
        assertInvalidGrant(sendPost(DeviceGrantController.TOKEN, "DeviceGrant " + another.refreshToken, null, null));
        assertEquals(0, liveGrantCountForFamily(family2));
        assertInvalidGrant(sendPost(DeviceGrantController.TOKEN, "DeviceGrant " + latest, null, null));
    }

    @Test
    void rejectsUnknownRevokedMalformedAndInvalidHttpRequests() throws Exception {
        assertInvalidGrant(sendPost(DeviceGrantController.TOKEN, null, null, null));
        assertInvalidGrant(sendPost(DeviceGrantController.TOKEN, "Bearer some-jwt", null, null));
        assertInvalidGrant(sendPost(DeviceGrantController.TOKEN, "DeviceGrant malformed", null, null));
        assertInvalidGrant(sendPost(DeviceGrantController.TOKEN,
                "DeviceGrant AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA", null, null));

        var withBody = sendPost(DeviceGrantController.TOKEN,
                "DeviceGrant AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA", "{\"x\":1}", null);
        assertEquals(400, withBody.statusCode());
        assertEquals("no-store", withBody.headers().firstValue("Cache-Control").orElseThrow());
        assertEquals("unexpected_body", code(withBody));

        var withOrigin = sendPost(DeviceGrantController.TOKEN,
                "DeviceGrant AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA", null, "https://evil.example");
        assertEquals(403, withOrigin.statusCode());
        assertEquals("no-store", withOrigin.headers().firstValue("Cache-Control").orElseThrow());
        assertEquals("browser_origin_denied", code(withOrigin));

        var signOutBody = sendPost(DeviceGrantController.SIGN_OUT,
                "DeviceGrant AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA", "{}", null);
        assertEquals(400, signOutBody.statusCode());
        assertEquals("unexpected_body", code(signOutBody));

        var signOutOrigin = sendPost(DeviceGrantController.SIGN_OUT,
                "DeviceGrant AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA", null, "https://evil.example");
        assertEquals(403, signOutOrigin.statusCode());
        assertEquals("browser_origin_denied", code(signOutOrigin));
    }

    @Test
    void signOutIsIdempotentAndRevokesEntireFamily() throws Exception {
        SignInResult initial = signIn();
        UUID familyId = familyIdFor(initial.refreshToken);
        String rotated = refreshSuccess(initial.refreshToken).refreshToken;

        var signedOut = sendPost(DeviceGrantController.SIGN_OUT, "DeviceGrant " + rotated, null, null);
        assertEquals(204, signedOut.statusCode());
        assertEquals("no-store", signedOut.headers().firstValue("Cache-Control").orElseThrow());
        assertEquals(0, liveGrantCountForFamily(familyId));

        assertInvalidGrant(sendPost(DeviceGrantController.TOKEN, "DeviceGrant " + rotated, null, null));

        // Repeat sign-out with already-revoked, replaced, or unknown grants returns 204.
        for (String token : List.of(rotated, initial.refreshToken,
                "BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB", "not-a-valid-token-format")) {
            var repeat = sendPost(DeviceGrantController.SIGN_OUT, "DeviceGrant " + token, null, null);
            assertEquals(204, repeat.statusCode());
            assertEquals("no-store", repeat.headers().firstValue("Cache-Control").orElseThrow());
        }

        assertInvalidGrant(sendPost(DeviceGrantController.SIGN_OUT, null, null, null));
        assertInvalidGrant(sendPost(DeviceGrantController.SIGN_OUT, "Bearer abc", null, null));
    }

    @Test
    void disallowedAccountReturns403AndRevokesAllItsFamilies() throws Exception {
        UUID accountId = UUID.randomUUID();
        String tokenOne = "CCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCC";
        String tokenTwo = "DDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDDD";
        UUID familyOne = UUID.randomUUID();
        UUID familyTwo = UUID.randomUUID();
        try (var conn = dataSource.getConnection()) {
            try (var insAcct = conn.prepareStatement(
                    "INSERT INTO accounts (account_id, github_user_id, github_login) VALUES (?, ?, ?)")) {
                insAcct.setObject(1, accountId);
                insAcct.setLong(2, 303L); // Not in allowedGithubIds (101, 202)
                insAcct.setString(3, "unenrolled");
                insAcct.executeUpdate();
            }
            try (var insGrant = conn.prepareStatement("""
                    INSERT INTO device_grants (id, account_id, family_id, token_digest, created_at, last_used_at)
                    VALUES (?, ?, ?, ?, now(), now())
                    """)) {
                insGrant.setObject(1, UUID.randomUUID());
                insGrant.setObject(2, accountId);
                insGrant.setObject(3, familyOne);
                insGrant.setBytes(4, AuthTokens.sha256(tokenOne));
                insGrant.executeUpdate();

                insGrant.setObject(1, UUID.randomUUID());
                insGrant.setObject(2, accountId);
                insGrant.setObject(3, familyTwo);
                insGrant.setBytes(4, AuthTokens.sha256(tokenTwo));
                insGrant.executeUpdate();
            }
        }

        var forbidden = sendPost(DeviceGrantController.TOKEN, "DeviceGrant " + tokenOne, null, null);
        assertEquals(403, forbidden.statusCode());
        assertEquals("no-store", forbidden.headers().firstValue("Cache-Control").orElseThrow());
        assertTrue(forbidden.headers().firstValue("WWW-Authenticate").isEmpty());
        assertEquals("account_not_allowed", code(forbidden));
        assertEquals(0, liveGrantCountForFamily(familyOne));
        assertEquals(0, liveGrantCountForFamily(familyTwo));
    }

    @Test
    void concurrentRefreshOfSameGrantYieldsOneSuccessPathWithoutTwoLiveGrants() throws Exception {
        SignInResult initial = signIn();
        UUID familyId = familyIdFor(initial.refreshToken);

        var startGate = new CountDownLatch(1);
        var executor = Executors.newFixedThreadPool(2);
        try {
            List<Future<HttpResponse<String>>> futures = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                futures.add(executor.submit(() -> {
                    startGate.await(5, TimeUnit.SECONDS);
                    return sendPost(DeviceGrantController.TOKEN, "DeviceGrant " + initial.refreshToken, null, null);
                }));
            }
            startGate.countDown();

            List<String> returnedTokens = new ArrayList<>();
            for (var future : futures) {
                var resp = future.get(10, TimeUnit.SECONDS);
                if (resp.statusCode() == 200) {
                    returnedTokens.add(json.readTree(resp.body()).path("refresh_token").stringValue());
                } else {
                    assertEquals(401, resp.statusCode());
                }
            }
            assertFalse(returnedTokens.isEmpty());
            assertEquals(1, liveGrantCountForFamily(familyId));

            int successfulFollowUps = 0;
            for (String candidate : returnedTokens) {
                var followUp = sendPost(DeviceGrantController.TOKEN, "DeviceGrant " + candidate, null, null);
                if (followUp.statusCode() == 200) {
                    successfulFollowUps++;
                } else {
                    assertInvalidGrant(followUp);
                }
            }
            assertEquals(1, successfulFollowUps);
            assertEquals(1, liveGrantCountForFamily(familyId));
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void signOutRevocationWaitsForConcurrentRotationAndRevokesSuccessor() throws Exception {
        SignInResult initial = signIn();
        UUID familyId = familyIdFor(initial.refreshToken);
        String rotated = AuthTokens.mintToken(RANDOM);

        var rotationInTransaction = new CountDownLatch(1);
        var releaseRotation = new CountDownLatch(1);
        var executor = Executors.newFixedThreadPool(2);
        try {
            var rotationFuture = executor.submit(() -> grants.rotate(
                    AuthTokens.sha256(initial.refreshToken),
                    AuthTokens.sha256(rotated),
                    clock.instant(),
                    id -> true,
                    id -> {
                        rotationInTransaction.countDown();
                        awaitLatch(releaseRotation);
                        return "synthetic-access-token";
                    }));
            assertTrue(rotationInTransaction.await(5, TimeUnit.SECONDS));

            var revocationFuture = executor.submit(() ->
                    grants.revokeFamilyByTokenDigest(AuthTokens.sha256(initial.refreshToken), clock.instant()));
            try {
                awaitBlockedDatabaseSession();
            } finally {
                releaseRotation.countDown();
            }

            assertInstanceOf(DeviceGrantRepository.RotationOutcome.Success.class, rotationFuture.get(10, TimeUnit.SECONDS));
            revocationFuture.get(10, TimeUnit.SECONDS);

            assertEquals(0, liveGrantCountForFamily(familyId));
            assertInvalidGrant(sendPost(DeviceGrantController.TOKEN, "DeviceGrant " + initial.refreshToken, null, null));
            assertInvalidGrant(sendPost(DeviceGrantController.TOKEN, "DeviceGrant " + rotated, null, null));
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void reuseDetectionRevocationWaitsForConcurrentRotationAndRevokesSuccessor() throws Exception {
        SignInResult initial = signIn();
        UUID familyId = familyIdFor(initial.refreshToken);
        String second = refreshSuccess(initial.refreshToken).refreshToken;
        clock.advance(60);
        String third = AuthTokens.mintToken(RANDOM);
        String unused = AuthTokens.mintToken(RANDOM);

        var rotationInTransaction = new CountDownLatch(1);
        var releaseRotation = new CountDownLatch(1);
        var executor = Executors.newFixedThreadPool(2);
        try {
            var rotationFuture = executor.submit(() -> grants.rotate(
                    AuthTokens.sha256(second),
                    AuthTokens.sha256(third),
                    clock.instant(),
                    id -> true,
                    id -> {
                        rotationInTransaction.countDown();
                        awaitLatch(releaseRotation);
                        return "synthetic-access-token";
                    }));
            assertTrue(rotationInTransaction.await(5, TimeUnit.SECONDS));

            var reuseFuture = executor.submit(() -> grants.rotate(
                    AuthTokens.sha256(initial.refreshToken),
                    AuthTokens.sha256(unused),
                    clock.instant(),
                    id -> true,
                    id -> "unused-access-token"));
            try {
                awaitBlockedDatabaseSession();
            } finally {
                releaseRotation.countDown();
            }

            assertInstanceOf(DeviceGrantRepository.RotationOutcome.Success.class, rotationFuture.get(10, TimeUnit.SECONDS));
            assertInstanceOf(DeviceGrantRepository.RotationOutcome.InvalidGrant.class, reuseFuture.get(10, TimeUnit.SECONDS));

            assertEquals(0, liveGrantCountForFamily(familyId));
            assertInvalidGrant(sendPost(DeviceGrantController.TOKEN, "DeviceGrant " + initial.refreshToken, null, null));
            assertInvalidGrant(sendPost(DeviceGrantController.TOKEN, "DeviceGrant " + second, null, null));
            assertInvalidGrant(sendPost(DeviceGrantController.TOKEN, "DeviceGrant " + third, null, null));
            assertInvalidGrant(sendPost(DeviceGrantController.TOKEN, "DeviceGrant " + unused, null, null));
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void allowListRevocationWaitsForConcurrentRotationAndRevokesAllAccountFamilies() throws Exception {
        SignInResult firstSession = signIn();
        SignInResult secondSession = signIn();
        assertEquals(firstSession.accountId, secondSession.accountId);
        UUID familyOne = familyIdFor(firstSession.refreshToken);
        UUID familyTwo = familyIdFor(secondSession.refreshToken);
        String rotatedOne = AuthTokens.mintToken(RANDOM);
        String unusedTwo = AuthTokens.mintToken(RANDOM);

        var rotationInTransaction = new CountDownLatch(1);
        var releaseRotation = new CountDownLatch(1);
        var executor = Executors.newFixedThreadPool(2);
        try {
            var rotationFuture = executor.submit(() -> grants.rotate(
                    AuthTokens.sha256(firstSession.refreshToken),
                    AuthTokens.sha256(rotatedOne),
                    clock.instant(),
                    id -> true,
                    id -> {
                        rotationInTransaction.countDown();
                        awaitLatch(releaseRotation);
                        return "synthetic-access-token";
                    }));
            assertTrue(rotationInTransaction.await(5, TimeUnit.SECONDS));

            var allowListRevocationFuture = executor.submit(() -> grants.rotate(
                    AuthTokens.sha256(secondSession.refreshToken),
                    AuthTokens.sha256(unusedTwo),
                    clock.instant(),
                    id -> false,
                    id -> "unused-access-token"));
            try {
                awaitBlockedDatabaseSession();
            } finally {
                releaseRotation.countDown();
            }

            assertInstanceOf(DeviceGrantRepository.RotationOutcome.Success.class, rotationFuture.get(10, TimeUnit.SECONDS));
            assertInstanceOf(DeviceGrantRepository.RotationOutcome.AccountNotAllowed.class,
                    allowListRevocationFuture.get(10, TimeUnit.SECONDS));

            assertEquals(0, liveGrantCountForFamily(familyOne));
            assertEquals(0, liveGrantCountForFamily(familyTwo));
            assertInvalidGrant(sendPost(DeviceGrantController.TOKEN, "DeviceGrant " + firstSession.refreshToken, null, null));
            assertInvalidGrant(sendPost(DeviceGrantController.TOKEN, "DeviceGrant " + rotatedOne, null, null));
            assertInvalidGrant(sendPost(DeviceGrantController.TOKEN, "DeviceGrant " + secondSession.refreshToken, null, null));
            assertInvalidGrant(sendPost(DeviceGrantController.TOKEN, "DeviceGrant " + unusedTwo, null, null));
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void concurrentRotationReReadsGrantAfterAllowListRevocationCommits() throws Exception {
        SignInResult firstSession = signIn();
        SignInResult secondSession = signIn();
        assertEquals(firstSession.accountId, secondSession.accountId);
        UUID familyOne = familyIdFor(firstSession.refreshToken);
        UUID familyTwo = familyIdFor(secondSession.refreshToken);
        String rotatedOne = AuthTokens.mintToken(RANDOM);
        String unusedTwo = AuthTokens.mintToken(RANDOM);

        var revocationInTransaction = new CountDownLatch(1);
        var releaseRevocation = new CountDownLatch(1);
        var executor = Executors.newFixedThreadPool(2);
        try {
            var allowListRevocationFuture = executor.submit(() -> grants.rotate(
                    AuthTokens.sha256(secondSession.refreshToken),
                    AuthTokens.sha256(unusedTwo),
                    clock.instant(),
                    id -> {
                        revocationInTransaction.countDown();
                        awaitLatch(releaseRevocation);
                        return false;
                    },
                    id -> "unused-access-token"));
            assertTrue(revocationInTransaction.await(5, TimeUnit.SECONDS));

            var rotationFuture = executor.submit(() -> grants.rotate(
                    AuthTokens.sha256(firstSession.refreshToken),
                    AuthTokens.sha256(rotatedOne),
                    clock.instant(),
                    id -> true,
                    id -> "synthetic-access-token"));
            try {
                awaitBlockedDatabaseSession();
            } finally {
                releaseRevocation.countDown();
            }

            assertInstanceOf(DeviceGrantRepository.RotationOutcome.AccountNotAllowed.class,
                    allowListRevocationFuture.get(10, TimeUnit.SECONDS));
            assertInstanceOf(DeviceGrantRepository.RotationOutcome.InvalidGrant.class,
                    rotationFuture.get(10, TimeUnit.SECONDS));

            assertEquals(0, liveGrantCountForFamily(familyOne));
            assertEquals(0, liveGrantCountForFamily(familyTwo));
            assertInvalidGrant(sendPost(DeviceGrantController.TOKEN, "DeviceGrant " + rotatedOne, null, null));
        } finally {
            executor.shutdownNow();
        }
    }

    private void awaitBlockedDatabaseSession() throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
        while (System.nanoTime() < deadline) {
            try (var conn = dataSource.getConnection();
                 var stmt = conn.prepareStatement("""
                         SELECT count(*)
                         FROM pg_stat_activity
                         WHERE datname = current_database()
                           AND pid <> pg_backend_pid()
                           AND state = 'active'
                           AND wait_event_type = 'Lock'
                           AND array_length(pg_blocking_pids(pid), 1) > 0
                         """);
                 var rs = stmt.executeQuery()) {
                rs.next();
                if (rs.getInt(1) > 0) {
                    return;
                }
            }
            Thread.sleep(10);
        }
        throw new AssertionError("Expected a concurrent session to block on a PostgreSQL lock");
    }

    private static void awaitLatch(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Timed out waiting for concurrent test latch");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted waiting for concurrent test latch", interrupted);
        }
    }

    @Test
    void authRoutesSharePerSourceRateLimit() throws Exception {
        for (int i = 0; i < AuthRateLimiter.REQUESTS_PER_SOURCE; i++) {
            var resp = sendPost(DeviceGrantController.SIGN_OUT, "DeviceGrant non-matching", null, null);
            assertEquals(204, resp.statusCode());
        }
        var limited = sendPost(DeviceGrantController.TOKEN,
                "DeviceGrant AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA", null, null);
        assertEquals(429, limited.statusCode());
        assertEquals("no-store", limited.headers().firstValue("Cache-Control").orElseThrow());
        assertNotNull(limited.headers().firstValue("Retry-After").orElse(null));
        assertEquals("rate_limited", code(limited));
    }

    private SignInResult signIn() throws Exception {
        var started = sendPost(DeviceLoginController.SESSIONS, null, null, null);
        assertEquals(201, started.statusCode());
        JsonNode startJson = json.readTree(started.body());
        clock.advance(startJson.path("poll_after_seconds").intValue());
        var polled = sendPost(
                DeviceLoginController.SESSIONS + "/" + startJson.path("session_id").stringValue() + "/poll",
                "DeviceSession " + startJson.path("session_secret").stringValue(), null, null);
        assertEquals(200, polled.statusCode());
        assertEquals("no-store", polled.headers().firstValue("Cache-Control").orElseThrow());
        JsonNode pollJson = json.readTree(polled.body());
        return new SignInResult(
                UUID.fromString(pollJson.path("account").path("id").stringValue()),
                pollJson.path("access_token").stringValue(),
                pollJson.path("refresh_token").stringValue());
    }

    private SignInResult refreshSuccess(String refreshToken) throws Exception {
        var resp = sendPost(DeviceGrantController.TOKEN, "DeviceGrant " + refreshToken, null, null);
        assertEquals(200, resp.statusCode(), resp.body());
        JsonNode body = json.readTree(resp.body());
        return new SignInResult(
                UUID.fromString(body.path("account").path("id").stringValue()),
                body.path("access_token").stringValue(),
                body.path("refresh_token").stringValue());
    }

    private HttpResponse<String> sendPost(String path, String authorization, String body, String origin) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(10));
        if (authorization != null) {
            builder.header("Authorization", authorization);
        }
        if (origin != null) {
            builder.header("Origin", origin);
        }
        if (body != null) {
            builder.header("Content-Type", "application/json");
        }
        builder.POST(body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        return HTTP.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private void assertInvalidGrant(HttpResponse<String> response) {
        assertEquals(401, response.statusCode(), response.body());
        assertEquals("no-store", response.headers().firstValue("Cache-Control").orElseThrow());
        assertEquals("DeviceGrant", response.headers().firstValue("WWW-Authenticate").orElseThrow());
        assertEquals("invalid_grant", code(response));
    }

    private String code(HttpResponse<String> response) {
        return json.readTree(response.body()).path("code").stringValue();
    }

    private UUID familyIdFor(String rawToken) throws Exception {
        try (var conn = dataSource.getConnection();
             var stmt = conn.prepareStatement("SELECT family_id FROM device_grants WHERE token_digest = ?")) {
            stmt.setBytes(1, AuthTokens.sha256(rawToken));
            try (var rs = stmt.executeQuery()) {
                assertTrue(rs.next());
                return rs.getObject(1, UUID.class);
            }
        }
    }

    private long liveGrantCountForFamily(UUID familyId) throws Exception {
        try (var conn = dataSource.getConnection();
             var stmt = conn.prepareStatement("""
                     SELECT count(*) FROM device_grants
                     WHERE family_id = ? AND replaced_at IS NULL AND revoked_at IS NULL
                     """)) {
            stmt.setObject(1, familyId);
            try (var rs = stmt.executeQuery()) {
                assertTrue(rs.next());
                return rs.getLong(1);
            }
        }
    }

    private boolean isRevoked(String rawToken) throws Exception {
        try (var conn = dataSource.getConnection();
             var stmt = conn.prepareStatement("SELECT revoked_at IS NOT NULL FROM device_grants WHERE token_digest = ?")) {
            stmt.setBytes(1, AuthTokens.sha256(rawToken));
            try (var rs = stmt.executeQuery()) {
                assertTrue(rs.next());
                return rs.getBoolean(1);
            }
        }
    }

    private record SignInResult(UUID accountId, String accessToken, String refreshToken) { }
}
