package com.daymark.server;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.security.oauth2.jwt.JwtEncodingException;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class DeviceLoginServiceTest {
    private static final String SOURCE = "127.0.0.1";
    private final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-11-30T15:00:00Z"));
    private final GitHubDeviceClient github = mock(GitHubDeviceClient.class);
    private final AccountRepository accounts = mock(AccountRepository.class);
    private final DeviceGrantRepository grants = mock(DeviceGrantRepository.class);
    private final DaymarkTokens tokens = mock(DaymarkTokens.class);
    private final SentryErrorReporter reporter = mock(SentryErrorReporter.class);
    private DeviceLoginService login;

    @BeforeEach
    void completeUpstreamAuthorization() {
        var clock = mock(Clock.class);
        when(clock.instant()).thenAnswer(call -> now.get());
        var settings = mock(AuthSettings.class);
        when(settings.permits(101)).thenReturn(true);
        var approval = new GitHubDeviceClient.Approved("synthetic_github_token");
        when(github.start()).thenReturn(new GitHubDeviceClient.DeviceCode("device", "ABCD-1234", 900, 5));
        when(github.poll("device")).thenReturn(approval);
        when(github.identify(approval)).thenReturn(new GitHubDeviceClient.Identity(101, "alice"));
        when(grants.issue(any(), any(), any())).thenReturn(UUID.randomUUID());
        login = new DeviceLoginService(github, accounts, grants, tokens, settings, clock, new AuthRateLimiter(), reporter);
    }

    @Test
    void refusesToSignWhenPersistenceCrossesTheLoginDeadline() {
        when(accounts.findOrCreate(101, "alice")).thenAnswer(call -> {
            now.updateAndGet(time -> time.plusSeconds(595));
            return UUID.randomUUID();
        });
        var session = startAndAdvance();
        assertEquals("login_expired", pollFailure(session));
        assertEquals("login_expired", pollFailure(session));
        verifyNoInteractions(tokens, grants);
    }

    @Test
    void databaseFailureEndsAConsumedGitHubGrantWithoutReplayingAToken() {
        var failure = new DataAccessResourceFailureException("synthetic failure");
        when(accounts.findOrCreate(101, "alice")).thenThrow(failure);
        var session = startAndAdvance();
        assertEquals("restart_required", pollFailure(session));
        assertEquals("login_failed", pollFailure(session));
        verify(reporter).report(failure, SentryErrorReporter.Source.SIGN_IN_STORAGE);
        verifyNoInteractions(tokens, grants);
    }

    @Test
    void signingFailureIsReportedOnceAndTheAttemptKeepsItsTerminalResult() {
        UUID account = UUID.randomUUID();
        var failure = new JwtEncodingException("synthetic signing failure");
        when(accounts.findOrCreate(101, "alice")).thenReturn(account);
        when(tokens.issue(account)).thenThrow(failure);
        var session = startAndAdvance();
        assertEquals("restart_required", pollFailure(session));
        assertEquals("login_failed", pollFailure(session));
        verify(reporter).report(failure, SentryErrorReporter.Source.SIGN_IN_TOKEN);
        verifyNoInteractions(grants);
    }

    @Test
    void aFullAccountResolutionLimitRequiresAFreshSignIn() throws Exception {
        UUID account = UUID.randomUUID();
        var resolving = new CountDownLatch(4);
        var release = new CountDownLatch(1);
        when(accounts.findOrCreate(101, "alice")).thenAnswer(call -> {
            resolving.countDown();
            assertTrue(release.await(10, TimeUnit.SECONDS));
            return account;
        });
        var sessions = new ArrayList<DeviceLoginService.Started>();
        for (int i = 1; i <= 5; i++) {
            sessions.add(login.start("127.0.0." + i));
        }
        now.updateAndGet(time -> time.plusSeconds(5));

        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var inFlight = new ArrayList<Future<DeviceLoginService.PollResponse>>();
            try {
                for (var session : sessions.subList(0, 4)) {
                    inFlight.add(executor.submit(() -> poll(session)));
                }
                assertTrue(resolving.await(10, TimeUnit.SECONDS));
                assertEquals(0, ReflectionTestUtils.getField(login, "upstreamInFlight"));
                assertEquals(4, ReflectionTestUtils.getField(login, "accountResolutionsInFlight"));
                var rejected = sessions.get(4);
                var failure = executor.submit(() -> assertThrows(DeviceLoginService.Failure.class,
                        () -> poll(rejected))).get(5, TimeUnit.SECONDS);
                assertEquals(HttpStatus.BAD_GATEWAY, failure.status);
                assertEquals("restart_required", failure.error.code());
                assertEquals("login_failed", pollFailure(rejected));
                verify(accounts, times(4)).findOrCreate(101, "alice");
                verifyNoInteractions(tokens, grants);
            } finally {
                release.countDown();
            }
            for (var future : inFlight) {
                var signedIn = assertInstanceOf(DeviceLoginService.SignedIn.class, future.get(5, TimeUnit.SECONDS));
                assertEquals(account, signedIn.account().id());
                assertNotNull(signedIn.refreshToken());
            }
        }
    }

    @Test
    void expiredGitHubGrantAfterAnAmbiguousTimeoutReportsAnInterruptedSignIn() {
        when(github.poll("device")).thenThrow(new GitHubDeviceClient.TemporaryFailure(0, true))
                .thenReturn(GitHubDeviceClient.End.EXPIRED);
        var session = startAndAdvance();
        assertEquals("temporarily_unavailable", pollFailure(session));
        now.updateAndGet(time -> time.plusSeconds(10));

        var failure = pollError(session);
        assertEquals(HttpStatus.BAD_GATEWAY, failure.status);
        assertEquals("sign_in_interrupted", failure.error.code());
        assertEquals("GitHub may have completed sign-in, but the response was lost. Start sign-in again.",
                failure.error.message());
        assertEquals("login_failed", pollFailure(session));
        verifyNoInteractions(accounts, tokens);
    }

    @Test
    void aPendingResponseAfterAnAmbiguousTimeoutRestoresNormalExpiry() {
        when(github.poll("device")).thenThrow(new GitHubDeviceClient.TemporaryFailure(0, true))
                .thenReturn(new GitHubDeviceClient.Pending(0), GitHubDeviceClient.End.EXPIRED);
        var session = startAndAdvance();
        assertEquals("temporarily_unavailable", pollFailure(session));
        now.updateAndGet(time -> time.plusSeconds(10));
        assertInstanceOf(DeviceLoginService.Pending.class, poll(session));
        now.updateAndGet(time -> time.plusSeconds(10));

        // GitHub still reported the grant as pending, so the lost response cannot have redeemed it.
        assertEquals("login_expired", pollFailure(session));
        verifyNoInteractions(accounts, tokens);
    }

    @Test
    void anUnrecognizedOAuthErrorStillReportsInterruptionAfterADefiniteFailure() {
        when(github.poll("device")).thenThrow(new GitHubDeviceClient.TemporaryFailure(0, true),
                new GitHubDeviceClient.TemporaryFailure(12)).thenThrow(new GitHubDeviceClient.Rejected(true));
        var session = startAndAdvance();
        assertEquals("temporarily_unavailable", pollFailure(session));
        now.updateAndGet(time -> time.plusSeconds(10));
        assertEquals("temporarily_unavailable", pollFailure(session));
        now.updateAndGet(time -> time.plusSeconds(12));

        assertEquals("sign_in_interrupted", pollFailure(session));
        verifyNoInteractions(accounts, tokens);
    }

    @Test
    void expiredGitHubGrantAfterADefiniteFailureStillReportsExpiry() {
        when(github.poll("device")).thenThrow(new GitHubDeviceClient.TemporaryFailure(12))
                .thenReturn(GitHubDeviceClient.End.EXPIRED);
        var session = startAndAdvance();
        assertEquals("temporarily_unavailable", pollFailure(session));
        now.updateAndGet(time -> time.plusSeconds(12));

        var failure = pollError(session);
        assertEquals(HttpStatus.GONE, failure.status);
        assertEquals("login_expired", failure.error.code());
        verifyNoInteractions(accounts, tokens);
    }

    @Test
    void temporaryFailureWithRetryAfterDefersPollingAndRecoversAfterWindow() {
        UUID account = UUID.randomUUID();
        var approval = new GitHubDeviceClient.Approved("synthetic_github_token");
        when(github.poll("device")).thenThrow(new GitHubDeviceClient.TemporaryFailure(12))
                .thenReturn(approval);
        when(accounts.findOrCreate(101, "alice")).thenReturn(account);
        when(tokens.issue(account)).thenReturn("synthetic_daymark_token");

        var session = startAndAdvance();
        var unavailable = pollError(session);
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, unavailable.status);
        assertEquals("temporarily_unavailable", unavailable.error.code());
        assertEquals(12, unavailable.retryAfter);

        now.updateAndGet(time -> time.plusSeconds(11));
        var throttled = pollError(session);
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, throttled.status);
        assertEquals("poll_limited", throttled.error.code());
        assertEquals(1, throttled.retryAfter);
        verify(github, times(1)).poll("device");

        now.updateAndGet(time -> time.plusSeconds(1));
        var signedIn = assertInstanceOf(DeviceLoginService.SignedIn.class, poll(session));
        assertEquals("synthetic_daymark_token", signedIn.accessToken());
        assertEquals("Bearer", signedIn.tokenType());
        assertEquals(account, signedIn.account().id());
        assertEquals("alice", signedIn.account().githubLogin());
        assertTrue(AuthTokens.isValidFormat(signedIn.refreshToken()));
        verify(github, times(2)).poll("device");
        verify(tokens).issue(account);
        verify(grants).issue(eq(account), eq(AuthTokens.sha256(signedIn.refreshToken())), eq(now.get()));
        verifyNoInteractions(reporter);
    }

    @Test
    void revokesIssuedGrantIfAttemptExpiresDuringGrantPersistence() {
        UUID account = UUID.randomUUID();
        UUID familyId = UUID.randomUUID();
        when(accounts.findOrCreate(101, "alice")).thenReturn(account);
        when(tokens.issue(account)).thenReturn("synthetic_daymark_token");
        when(grants.issue(eq(account), any(), any())).thenAnswer(call -> {
            now.updateAndGet(time -> time.plusSeconds(595));
            return familyId;
        });

        var session = startAndAdvance();
        assertEquals("login_expired", pollFailure(session));
        verify(grants).revokeFamily(familyId, now.get());
    }

    private DeviceLoginService.Started startAndAdvance() {
        var session = login.start(SOURCE);
        now.updateAndGet(time -> time.plusSeconds(5));
        return session;
    }

    private String pollFailure(DeviceLoginService.Started session) {
        return pollError(session).error.code();
    }

    private DeviceLoginService.Failure pollError(DeviceLoginService.Started session) {
        return assertThrows(DeviceLoginService.Failure.class, () -> poll(session));
    }

    private DeviceLoginService.PollResponse poll(DeviceLoginService.Started session) {
        return login.poll(SOURCE, session.sessionId().toString(), session.sessionSecret());
    }
}
