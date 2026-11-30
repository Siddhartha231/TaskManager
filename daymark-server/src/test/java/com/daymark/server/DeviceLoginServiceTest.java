package com.daymark.server;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;

import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class DeviceLoginServiceTest {
    private static final String SOURCE = "127.0.0.1";
    private final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-11-30T15:00:00Z"));
    private final GitHubDeviceClient github = mock(GitHubDeviceClient.class);
    private final AccountRepository accounts = mock(AccountRepository.class);
    private final DaymarkTokens tokens = mock(DaymarkTokens.class);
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
        login = new DeviceLoginService(github, accounts, tokens, settings, clock);
    }

    @Test
    void refusesToSignWhenPersistenceCrossesTheLoginDeadline() {
        when(accounts.findOrCreate(101)).thenAnswer(call -> {
            now.updateAndGet(time -> time.plusSeconds(595));
            return UUID.randomUUID();
        });
        var session = startAndAdvance();
        assertEquals("login_expired", pollFailure(session));
        assertEquals("login_expired", pollFailure(session));
        verifyNoInteractions(tokens);
    }

    @Test
    void databaseFailureEndsAConsumedGitHubGrantWithoutReplayingAToken() {
        when(accounts.findOrCreate(101)).thenThrow(new DataAccessResourceFailureException("synthetic failure"));
        var session = startAndAdvance();
        assertEquals("restart_required", pollFailure(session));
        assertEquals("login_failed", pollFailure(session));
        verifyNoInteractions(tokens);
    }

    private DeviceLoginService.Started startAndAdvance() {
        var session = login.start(SOURCE);
        now.updateAndGet(time -> time.plusSeconds(5));
        return session;
    }

    private String pollFailure(DeviceLoginService.Started session) {
        return assertThrows(DeviceLoginService.Failure.class,
                () -> login.poll(SOURCE, session.sessionId().toString(), session.sessionSecret())).error.code();
    }
}
