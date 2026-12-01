package com.daymark.auth;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SignInGrantsTest {
    private static final UUID ACCOUNT_ID = UUID.fromString("123e4567-e89b-12d3-a456-426614174001");

    @Test
    void savesAfterSignInRenewsBeforeReturningAndHandles401And403AndTransportErrors() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger tokenStatus = new AtomicInteger(200);
        AtomicReference<String> tokenRetryAfter = new AtomicReference<>();
        AtomicReference<String> tokenBody = new AtomicReference<>("""
                {"access_token":"access-2","token_type":"Bearer","expires_in":900,
                 "refresh_token":"refresh-2",
                 "account":{"id":"123e4567-e89b-12d3-a456-426614174001","github_login":"alice"}}
                """);
        AtomicInteger signOutStatus = new AtomicInteger(204);

        server.createContext("/api/v1/auth/token", exchange -> {
            try (exchange) {
                String retryAfter = tokenRetryAfter.get();
                if (retryAfter != null) {
                    exchange.getResponseHeaders().set("Retry-After", retryAfter);
                }
                byte[] bytes = tokenBody.get().getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(tokenStatus.get(), bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.createContext("/api/v1/auth/sign-out", exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(signOutStatus.get(), -1);
            }
        });
        server.start();
        String origin = "http://127.0.0.1:" + server.getAddress().getPort();

        try (var client = new DeviceAuthClient()) {
            var recordingStore = new RecordingCredentialStore();
            var grants = new SignInGrants(recordingStore, client);

            // Save after sign-in.
            grants.save(origin, new DeviceAuthClient.Account(
                    "access-1", Instant.now().plusSeconds(900), ACCOUNT_ID, "alice", "refresh-1"));
            assertEquals(Optional.of("refresh-1"), recordingStore.load(origin, ACCOUNT_ID));

            // If saving the rotated grant fails, renew() must throw BEFORE returning the access token.
            recordingStore.failNextSave.set(true);
            assertThrows(CredentialStoreException.class, () -> grants.renew(origin, ACCOUNT_ID));
            assertEquals(Optional.of("refresh-1"), recordingStore.load(origin, ACCOUNT_ID));

            // Normal renewal persists rotated grant before returning fresh access token.
            var renewed = assertInstanceOf(SignInGrants.RenewResult.Renewed.class, grants.renew(origin, ACCOUNT_ID));
            assertEquals("access-2", renewed.account().token());
            assertEquals("refresh-2", renewed.account().refreshToken());
            assertEquals(Optional.of("refresh-2"), recordingStore.load(origin, ACCOUNT_ID));

            // 503 / 429 map to RetryLater with Retry-After seconds and leave the stored grant untouched.
            tokenStatus.set(503);
            tokenRetryAfter.set(null);
            tokenBody.set("{\"code\":\"storage_unavailable\",\"message\":\"down\"}");
            var retryDefault = assertInstanceOf(SignInGrants.RenewResult.RetryLater.class, grants.renew(origin, ACCOUNT_ID));
            assertEquals(DeviceAuthClient.DEFAULT_REFRESH_RETRY_SECONDS, retryDefault.retryAfterSeconds());
            assertEquals(Optional.of("refresh-2"), recordingStore.load(origin, ACCOUNT_ID));

            tokenStatus.set(429);
            tokenRetryAfter.set("45");
            tokenBody.set("{\"code\":\"rate_limited\",\"message\":\"slow down\"}");
            var retryHeader = assertInstanceOf(SignInGrants.RenewResult.RetryLater.class, grants.renew(origin, ACCOUNT_ID));
            assertEquals(45, retryHeader.retryAfterSeconds());
            assertEquals(Optional.of("refresh-2"), recordingStore.load(origin, ACCOUNT_ID));
            tokenRetryAfter.set(null);

            // 401 maps to SignedOut and deletes the stored grant.
            tokenStatus.set(401);
            tokenBody.set("{\"code\":\"invalid_grant\",\"message\":\"revoked\"}");
            assertInstanceOf(SignInGrants.RenewResult.SignedOut.class, grants.renew(origin, ACCOUNT_ID));
            assertEquals(Optional.empty(), recordingStore.load(origin, ACCOUNT_ID));

            // Missing stored grant maps directly to SignedOut.
            assertInstanceOf(SignInGrants.RenewResult.SignedOut.class, grants.renew(origin, ACCOUNT_ID));

            // 403 maps to SignedOut and deletes the stored grant.
            grants.save(origin, ACCOUNT_ID, "refresh-3");
            tokenStatus.set(403);
            tokenBody.set("{\"code\":\"account_not_allowed\",\"message\":\"denied\"}");
            var forbidden = assertInstanceOf(SignInGrants.RenewResult.SignedOut.class, grants.renew(origin, ACCOUNT_ID));
            assertEquals("This GitHub account is not allowed to sign in.", forbidden.reason());
            assertEquals(Optional.empty(), recordingStore.load(origin, ACCOUNT_ID));

            // Online signOut revokes remotely and clears local copy.
            grants.save(origin, ACCOUNT_ID, "refresh-4");
            assertTrue(grants.signOut(origin, ACCOUNT_ID));
            assertEquals(Optional.empty(), recordingStore.load(origin, ACCOUNT_ID));

            // Offline / unreachable signOut still deletes local copy and returns false.
            grants.save(origin, ACCOUNT_ID, "refresh-5");
            signOutStatus.set(503);
            assertFalse(grants.signOut(origin, ACCOUNT_ID));
            assertEquals(Optional.empty(), recordingStore.load(origin, ACCOUNT_ID));
        } finally {
            server.stop(0);
        }
    }

    private static final class RecordingCredentialStore implements CredentialStore {
        private final InMemoryCredentialStore delegate = new InMemoryCredentialStore();
        private final AtomicBoolean failNextSave = new AtomicBoolean();

        @Override
        public Optional<String> load(String origin, UUID accountId) {
            return delegate.load(origin, accountId);
        }

        @Override
        public void save(String origin, UUID accountId, String refreshToken) {
            if (failNextSave.getAndSet(false)) {
                throw new CredentialStoreException("simulated store write failure");
            }
            delegate.save(origin, accountId, refreshToken);
        }

        @Override
        public void delete(String origin, UUID accountId) {
            delegate.delete(origin, accountId);
        }
    }
}
