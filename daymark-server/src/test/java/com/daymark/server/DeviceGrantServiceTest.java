package com.daymark.server;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.security.oauth2.jwt.JwtEncodingException;

import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class DeviceGrantServiceTest {
    private static final String SOURCE = "127.0.0.1";
    private final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-11-30T15:00:00Z"));
    private final DeviceGrantRepository grants = mock(DeviceGrantRepository.class);
    private final DaymarkTokens tokens = mock(DaymarkTokens.class);
    private final AuthSettings settings = mock(AuthSettings.class);
    private final SentryErrorReporter reporter = mock(SentryErrorReporter.class);
    private DeviceGrantService service;

    @BeforeEach
    void setUp() {
        var clock = mock(Clock.class);
        when(clock.instant()).thenAnswer(call -> now.get());
        service = new DeviceGrantService(grants, tokens, settings, clock, new AuthRateLimiter(), reporter);
    }

    @Test
    void rejectsMalformedGrantWithoutQueryingRepository() {
        for (String bad : new String[] {null, "", "too-short", "invalid!characters!123456789012345678901234"}) {
            var failure = assertThrows(DeviceGrantService.Failure.class, () -> service.refresh(SOURCE, bad));
            assertEquals(HttpStatus.UNAUTHORIZED, failure.status);
            assertEquals("invalid_grant", failure.error.code());
        }
        verifyNoInteractions(grants, tokens, reporter);
    }

    @Test
    void signOutRejectsMissingTokenAndIgnoresMalformedNonBlankToken() {
        var missing = assertThrows(DeviceGrantService.Failure.class, () -> service.signOut(SOURCE, null));
        assertEquals(HttpStatus.UNAUTHORIZED, missing.status);
        assertEquals("invalid_grant", missing.error.code());

        var blank = assertThrows(DeviceGrantService.Failure.class, () -> service.signOut(SOURCE, "   "));
        assertEquals(HttpStatus.UNAUTHORIZED, blank.status);
        assertEquals("invalid_grant", blank.error.code());

        service.signOut(SOURCE, "unknown-non-base64url-token");
        verifyNoInteractions(grants, tokens, reporter);

        String validFormat = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA";
        service.signOut(SOURCE, validFormat);
        verify(grants).revokeFamilyByTokenDigest(eq(AuthTokens.sha256(validFormat)), eq(now.get()));
    }

    @Test
    void mapsRotationOutcomesAndReportsTokenOrStorageFailures() {
        String valid = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA";
        UUID accountId = UUID.randomUUID();
        when(grants.rotate(eq(AuthTokens.sha256(valid)), any(), eq(now.get()), any(), any()))
                .thenReturn(new DeviceGrantRepository.RotationOutcome.Success(accountId, "alice", "jwt-token"))
                .thenReturn(new DeviceGrantRepository.RotationOutcome.InvalidGrant())
                .thenReturn(new DeviceGrantRepository.RotationOutcome.AccountNotAllowed());

        var ok = service.refresh(SOURCE, valid);
        assertEquals("jwt-token", ok.accessToken());
        assertEquals("Bearer", ok.tokenType());
        assertEquals(DaymarkTokens.LIFETIME.toSeconds(), ok.expiresIn());
        assertEquals(accountId, ok.account().id());
        assertEquals("alice", ok.account().githubLogin());
        assertTrue(AuthTokens.isValidFormat(ok.refreshToken()));

        var invalid = assertThrows(DeviceGrantService.Failure.class, () -> service.refresh(SOURCE, valid));
        assertEquals(HttpStatus.UNAUTHORIZED, invalid.status);
        assertEquals("invalid_grant", invalid.error.code());

        var forbidden = assertThrows(DeviceGrantService.Failure.class, () -> service.refresh(SOURCE, valid));
        assertEquals(HttpStatus.FORBIDDEN, forbidden.status);
        assertEquals("account_not_allowed", forbidden.error.code());

        var tokenFailure = new JwtEncodingException("boom");
        var storageFailure = new DataAccessResourceFailureException("db down");
        when(grants.rotate(any(), any(), any(), any(), any())).thenThrow(tokenFailure, storageFailure);
        var serverError = assertThrows(DeviceGrantService.Failure.class, () -> service.refresh(SOURCE, valid));
        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, serverError.status);
        assertEquals("token_error", serverError.error.code());
        verify(reporter).report(tokenFailure, SentryErrorReporter.Source.SIGN_IN_TOKEN);

        assertThrows(DataAccessResourceFailureException.class, () -> service.refresh(SOURCE, valid));
        verify(reporter).report(storageFailure, SentryErrorReporter.Source.SIGN_IN_STORAGE);
    }

    @Test
    void enforces60RequestsPerMinutePerSource() {
        String valid = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA";
        for (int i = 0; i < AuthRateLimiter.REQUESTS_PER_SOURCE; i++) {
            service.signOut(SOURCE, "non-matching");
        }
        var limited = assertThrows(DeviceGrantService.Failure.class, () -> service.refresh(SOURCE, valid));
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, limited.status);
        assertEquals("rate_limited", limited.error.code());
        assertEquals(60, limited.retryAfter);

        now.updateAndGet(t -> t.plusSeconds(60));
        service.signOut(SOURCE, "non-matching");
    }
}
