package com.daymark.server;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;

import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class AccountResolutionTimeoutIT extends PostgresHttpTestSupport {
    private static final String SOURCE = "127.0.0.1";
    private static final long GITHUB_ID = 42_003_101;
    private static final int DEADLINE_SECONDS = 8;

    @Autowired AccountRepository accounts;
    @Autowired DeviceGrantRepository grants;

    @Test
    void lockedAccountTimesOutAndFreshSignInUsesTheCommittedId() throws Exception {
        var now = new AtomicReference<>(Instant.parse("2026-11-30T15:00:00Z"));
        var clock = mock(Clock.class);
        when(clock.instant()).thenAnswer(call -> now.get());
        var github = mock(GitHubDeviceClient.class);
        var approval = new GitHubDeviceClient.Approved("synthetic_github_token");
        when(github.start()).thenReturn(new GitHubDeviceClient.DeviceCode("device", "ABCD-1234", 900, 5));
        when(github.poll("device")).thenReturn(approval);
        when(github.identify(approval)).thenReturn(new GitHubDeviceClient.Identity(GITHUB_ID, "alice"));
        var settings = mock(AuthSettings.class);
        when(settings.permits(GITHUB_ID)).thenReturn(true);
        var tokens = mock(DaymarkTokens.class);
        var reporter = mock(SentryErrorReporter.class);
        var login = new DeviceLoginService(github, accounts, grants, tokens, settings, clock, new AuthRateLimiter(), reporter);
        UUID committedId = UUID.randomUUID();
        var executor = Executors.newSingleThreadExecutor(Thread.ofVirtual().factory());

        try {
            try (var blocker = dataSource.getConnection(); var insert = blocker.prepareStatement(
                    "INSERT INTO accounts (account_id, github_user_id) VALUES (?, ?)")) {
                blocker.setAutoCommit(false);
                try {
                    insert.setObject(1, committedId);
                    insert.setLong(2, GITHUB_ID);
                    assertEquals(1, insert.executeUpdate());

                    var repositoryFailure = executor.submit(() -> assertThrows(DataAccessException.class,
                            () -> accounts.findOrCreate(GITHUB_ID))).get(DEADLINE_SECONDS, TimeUnit.SECONDS);
                    assertEquals("55P03", assertInstanceOf(SQLException.class,
                            repositoryFailure.getMostSpecificCause()).getSQLState());

                    var blockedSession = login.start(SOURCE);
                    now.updateAndGet(time -> time.plusSeconds(5));
                    var signInFailure = executor.submit(() -> assertThrows(DeviceLoginService.Failure.class,
                            () -> poll(login, blockedSession))).get(DEADLINE_SECONDS, TimeUnit.SECONDS);
                    assertEquals(HttpStatus.BAD_GATEWAY, signInFailure.status);
                    assertEquals("restart_required", signInFailure.error.code());
                    assertEquals("login_failed", assertThrows(DeviceLoginService.Failure.class,
                            () -> poll(login, blockedSession)).error.code());
                    assertEquals(0, ReflectionTestUtils.getField(login, "upstreamInFlight"));
                    assertEquals(0, ReflectionTestUtils.getField(login, "accountResolutionsInFlight"));
                    verifyNoInteractions(tokens);
                    verify(reporter).report(org.mockito.ArgumentMatchers.isA(DataAccessException.class),
                            org.mockito.ArgumentMatchers.eq(SentryErrorReporter.Source.SIGN_IN_STORAGE));

                    blocker.commit();
                } finally {
                    blocker.rollback();
                }
            }

            when(tokens.issue(committedId)).thenReturn("synthetic_daymark_token");
            var freshSession = login.start(SOURCE);
            now.updateAndGet(time -> time.plusSeconds(5));
            var signedIn = assertInstanceOf(DeviceLoginService.SignedIn.class,
                    executor.submit(() -> poll(login, freshSession)).get(DEADLINE_SECONDS, TimeUnit.SECONDS));
            assertEquals(committedId, signedIn.account().id());
            assertEquals("synthetic_daymark_token", signedIn.accessToken());
            assertEquals(1, committedCount("SELECT count(*) FROM accounts WHERE github_user_id = ?", GITHUB_ID));
        } finally {
            executor.shutdownNow();
        }
    }

    private static DeviceLoginService.PollResponse poll(DeviceLoginService login, DeviceLoginService.Started session) {
        return login.poll(SOURCE, session.sessionId().toString(), session.sessionSecret());
    }
}
