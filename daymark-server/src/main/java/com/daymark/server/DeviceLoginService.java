package com.daymark.server;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.oauth2.jwt.JwtEncodingException;
import org.springframework.transaction.TransactionException;

import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

final class DeviceLoginService {
    private static final Logger LOG = LoggerFactory.getLogger(DeviceLoginService.class);
    private static final int MIN_POLL_SECONDS = 5;
    private static final Duration MAX_ATTEMPT = Duration.ofMinutes(10);
    private static final Duration TERMINAL_RETENTION = Duration.ofMinutes(1);
    private static final int MAX_PENDING = 100;
    private static final int MAX_TRACKED = 180;
    private static final int MAX_UPSTREAM = 10;
    private static final int MAX_ACCOUNT_RESOLUTIONS = 4;
    private static final byte[] UNKNOWN_PROOF = new byte[32];

    private final GitHubDeviceClient github;
    private final AccountRepository accounts;
    private final DeviceGrantRepository grants;
    private final DaymarkTokens tokens;
    private final AuthSettings settings;
    private final Clock clock;
    private final AuthRateLimiter rateLimiter;
    private final SentryErrorReporter reporter;
    private final SecureRandom random = new SecureRandom();
    private final Map<UUID, Attempt> attempts = new HashMap<>();
    private int startsInFlight;
    private int upstreamInFlight;
    private int accountResolutionsInFlight;

    DeviceLoginService(GitHubDeviceClient github, AccountRepository accounts, DeviceGrantRepository grants,
                       DaymarkTokens tokens, AuthSettings settings, Clock clock,
                       AuthRateLimiter rateLimiter, SentryErrorReporter reporter) {
        this.github = github;
        this.accounts = accounts;
        this.grants = grants;
        this.tokens = tokens;
        this.settings = settings;
        this.clock = clock;
        this.rateLimiter = rateLimiter;
        this.reporter = reporter;
    }

    Started start(String source) {
        Instant requested = clock.instant();
        synchronized (this) {
            cleanup(requested);
            countRequest(source, requested);
            int startThrottle = rateLimiter.checkStartQuota(source, requested);
            if (startThrottle >= 0) {
                throw throttled(startThrottle);
            }
            long pending = attempts.values().stream().filter(attempt -> attempt.end == null).count();
            if (pending + startsInFlight >= MAX_PENDING || attempts.size() + startsInFlight >= MAX_TRACKED
                    || upstreamInFlight >= MAX_UPSTREAM) {
                throw throttled(MIN_POLL_SECONDS);
            }
            rateLimiter.recordStart(source, requested);
            startsInFlight++;
            upstreamInFlight++;
        }
        try {
            var grant = github.start();
            var expires = requested.plusSeconds(Math.min(grant.expiresIn(), MAX_ATTEMPT.toSeconds()));
            int interval = Math.max(MIN_POLL_SECONDS, grant.interval());
            String secret = AuthTokens.mintToken(random);
            synchronized (this) {
                Instant now = clock.instant();
                if (!expires.isAfter(now.plusSeconds(interval))) {
                    throw unavailable(MIN_POLL_SECONDS);
                }
                UUID id;
                do {
                    id = UUID.randomUUID();
                } while (attempts.containsKey(id));
                attempts.put(id, new Attempt(AuthTokens.sha256(secret), grant.deviceCode(), expires, now.plusSeconds(interval), interval));
                return new Started(id, secret, grant.userCode(), GitHubDeviceClient.VERIFICATION_URI, expires, interval);
            }
        } catch (GitHubDeviceClient.TemporaryFailure failure) {
            throw unavailable(Math.max(MIN_POLL_SECONDS, failure.retryAfter));
        } catch (GitHubDeviceClient.Rejected failure) {
            throw restartRequired();
        } finally {
            synchronized (this) {
                startsInFlight--;
                upstreamInFlight--;
            }
        }
    }

    PollResponse poll(String source, String id, String secret) {
        Attempt attempt;
        String deviceCode;
        synchronized (this) {
            Instant now = clock.instant();
            attempt = requireAttempt(source, id, secret, now);
            if (attempt.end != null) {
                throw attempt.end.asError();
            }
            if (attempt.polling || now.isBefore(attempt.nextPoll) || upstreamInFlight >= MAX_UPSTREAM) {
                throw throttled(Math.max(1, secondsUntil(now, attempt.nextPoll)));
            }
            attempt.polling = true;
            attempt.nextPoll = now.plusSeconds(attempt.interval);
            deviceCode = attempt.deviceCode;
            upstreamInFlight++;
        }
        try {
            return finishPoll(attempt, deviceCode);
        } finally {
            synchronized (this) {
                attempt.polling = false;
            }
        }
    }

    private PollResponse finishPoll(Attempt attempt, String deviceCode) {
        GitHubDeviceClient.Identity identity;
        try {
            var result = pollGitHub(attempt, deviceCode);
            if (result instanceof GitHubDeviceClient.Pending waiting) {
                synchronized (this) {
                    Instant now = requirePending(attempt);
                    // GitHub still reports the grant as pending, so an earlier lost response did not redeem it.
                    attempt.ambiguousRedemption = false;
                    if (waiting.increasedInterval() > 0) {
                        attempt.interval = Math.max(waiting.increasedInterval(), attempt.interval + 5);
                        attempt.nextPoll = now.plusSeconds(attempt.interval);
                        throw throttled(attempt.interval);
                    }
                    return new Pending("pending", Math.max(1, secondsUntil(now, attempt.nextPoll)));
                }
            }
            if (result instanceof GitHubDeviceClient.End upstreamEnd) {
                synchronized (this) {
                    if (upstreamEnd == GitHubDeviceClient.End.EXPIRED && attempt.ambiguousRedemption) {
                        throw failAttempt(attempt, true);
                    }
                    Instant now = requirePending(attempt);
                    End end = upstreamEnd == GitHubDeviceClient.End.DENIED ? End.DENIED : End.EXPIRED;
                    attempt.finish(end, now);
                    throw end.asError();
                }
            }
            synchronized (this) {
                requirePending(attempt);
            }
            try {
                identity = github.identify((GitHubDeviceClient.Approved) result);
            } catch (GitHubDeviceClient.TemporaryFailure | GitHubDeviceClient.Rejected failure) {
                throw failAttempt(attempt);
            }
        } finally {
            synchronized (this) {
                upstreamInFlight--;
            }
        }
        return finishSignIn(attempt, identity);
    }

    private GitHubDeviceClient.Poll pollGitHub(Attempt attempt, String deviceCode) {
        try {
            return github.poll(deviceCode);
        } catch (GitHubDeviceClient.TemporaryFailure failure) {
            synchronized (this) {
                Instant now = requirePending(attempt);
                attempt.ambiguousRedemption |= failure.ambiguousRedemption;
                attempt.nextPoll = now.plusSeconds(Math.max(failure.retryAfter, Math.max(10, attempt.interval)));
                throw unavailable(secondsUntil(now, attempt.nextPoll));
            }
        } catch (GitHubDeviceClient.Rejected failure) {
            throw failAttempt(attempt, failure.unrecognizedOAuthError);
        }
    }

    private SignedIn finishSignIn(Attempt attempt, GitHubDeviceClient.Identity identity) {
        UUID account;
        synchronized (this) {
            Instant now = requirePending(attempt);
            if (!settings.permits(identity.id())) {
                attempt.finish(End.DENIED, now);
                throw new Failure(HttpStatus.FORBIDDEN, "account_not_allowed", "This account cannot sign in here.", null);
            }
            if (accountResolutionsInFlight >= MAX_ACCOUNT_RESOLUTIONS) {
                // GitHub has redeemed the device code, so the caller needs to start a fresh sign-in.
                throw failAttempt(attempt);
            }
            accountResolutionsInFlight++;
        }
        try {
            account = accounts.findOrCreate(identity.id(), identity.login());
        } catch (DataAccessException | TransactionException failure) {
            LOG.warn("Daymark could not complete verified sign-in.");
            reporter.report(failure, SentryErrorReporter.Source.SIGN_IN_STORAGE);
            throw failAttempt(attempt);
        } finally {
            synchronized (this) {
                accountResolutionsInFlight--;
            }
        }
        String accessToken;
        try {
            synchronized (this) {
                requirePending(attempt);
                accessToken = tokens.issue(account);
            }
        } catch (JwtEncodingException failure) {
            LOG.warn("Daymark could not complete verified sign-in.");
            reporter.report(failure, SentryErrorReporter.Source.SIGN_IN_TOKEN);
            throw failAttempt(attempt);
        }
        String refreshToken = AuthTokens.mintToken(random);
        Instant issuedAt = clock.instant();
        UUID familyId;
        try {
            familyId = grants.issue(account, AuthTokens.sha256(refreshToken), issuedAt);
        } catch (DataAccessException | TransactionException failure) {
            LOG.warn("Daymark could not complete verified sign-in.");
            reporter.report(failure, SentryErrorReporter.Source.SIGN_IN_STORAGE);
            throw failAttempt(attempt);
        }
        try {
            synchronized (this) {
                attempt.finish(End.CONSUMED, requirePending(attempt));
                return new SignedIn(accessToken, "Bearer", DaymarkTokens.LIFETIME.toSeconds(),
                        new Account(account, identity.login()), refreshToken);
            }
        } catch (Failure ended) {
            try {
                grants.revokeFamily(familyId, clock.instant());
            } catch (DataAccessException | TransactionException ignored) {
                LOG.warn("Daymark could not revoke an abandoned sign-in grant.");
            }
            throw ended;
        }
    }

    synchronized void cancel(String source, String id, String secret) {
        Instant now = clock.instant();
        Attempt attempt = requireAttempt(source, id, secret, now);
        if (attempt.end == End.CANCELLED) {
            return;
        }
        if (attempt.end != null) {
            throw attempt.end.asError();
        }
        attempt.finish(End.CANCELLED, now);
    }

    @Scheduled(fixedDelay = 1000)
    synchronized void pruneExpired() {
        cleanup(clock.instant());
    }

    private void cleanup(Instant now) {
        attempts.values().removeIf(attempt -> {
            if (attempt.end == null && !attempt.expires.isAfter(now)) {
                attempt.finish(End.EXPIRED, attempt.expires);
            }
            return attempt.end != null && !attempt.keepUntil.isAfter(now);
        });
    }

    private Attempt requireAttempt(String source, String id, String secret, Instant now) {
        countRequest(source, now);
        cleanup(now);
        UUID uuid = TaskWrite.uuid(id);
        Attempt attempt = uuid != null && uuid.toString().equals(id) ? attempts.get(uuid) : null;
        if (!AuthTokens.isValidFormat(secret)
                || !MessageDigest.isEqual(attempt == null ? UNKNOWN_PROOF : attempt.proof, AuthTokens.sha256(secret))
                || attempt == null) {
            throw new Failure(HttpStatus.UNAUTHORIZED, "invalid_login_session", "A valid device login session is required.", null);
        }
        return attempt;
    }

    private Instant requirePending(Attempt attempt) {
        Instant now = clock.instant();
        if (attempt.end == null && !attempt.expires.isAfter(now)) {
            attempt.finish(End.EXPIRED, attempt.expires);
        }
        if (attempt.end != null) {
            throw attempt.end.asError();
        }
        return now;
    }

    private Failure failAttempt(Attempt attempt) {
        return failAttempt(attempt, false);
    }

    private synchronized Failure failAttempt(Attempt attempt, boolean codeMayHaveBeenRedeemed) {
        attempt.finish(End.FAILED, requirePending(attempt));
        if (codeMayHaveBeenRedeemed && attempt.ambiguousRedemption) {
            return new Failure(HttpStatus.BAD_GATEWAY, "sign_in_interrupted",
                    "GitHub may have completed sign-in, but the response was lost. Start sign-in again.", null);
        }
        return restartRequired();
    }

    private void countRequest(String source, Instant now) {
        int retryAfter = rateLimiter.tryCountRequest(source, now);
        if (retryAfter >= 0) {
            throw throttled(retryAfter);
        }
    }

    private static int secondsUntil(Instant now, Instant at) {
        return AuthRateLimiter.secondsUntil(now, at);
    }

    private static Failure throttled(int seconds) {
        return new Failure(HttpStatus.TOO_MANY_REQUESTS, "poll_limited", "Wait before retrying device sign-in.", seconds);
    }

    private static Failure unavailable(int seconds) {
        return new Failure(HttpStatus.SERVICE_UNAVAILABLE, "temporarily_unavailable", "GitHub sign-in is temporarily unavailable.", seconds);
    }

    private static Failure restartRequired() {
        return new Failure(HttpStatus.BAD_GATEWAY, "restart_required", "Start a new GitHub sign-in attempt.", null);
    }

    private static final class Attempt {
        private final byte[] proof;
        private final Instant expires;
        private String deviceCode;
        private Instant nextPoll;
        private int interval;
        private boolean polling;
        private boolean ambiguousRedemption;
        private End end;
        private Instant keepUntil;

        private Attempt(byte[] proof, String deviceCode, Instant expires, Instant nextPoll, int interval) {
            this.proof = proof;
            this.deviceCode = deviceCode;
            this.expires = expires;
            this.nextPoll = nextPoll;
            this.interval = interval;
        }

        private void finish(End reason, Instant at) {
            end = reason;
            deviceCode = null;
            keepUntil = at.plus(TERMINAL_RETENTION);
        }
    }

    private enum End {
        EXPIRED("login_expired"), CANCELLED("login_cancelled"), CONSUMED("login_consumed"),
        DENIED("login_denied"), FAILED("login_failed");

        private final String code;

        End(String code) {
            this.code = code;
        }

        private Failure asError() {
            return new Failure(HttpStatus.GONE, code, "This sign-in attempt has ended.", null);
        }
    }

    static final class Failure extends RuntimeException {
        final HttpStatus status;
        final ApiError error;
        final Integer retryAfter;

        private Failure(HttpStatus status, String code, String message, Integer retryAfter) {
            super(message);
            this.status = status;
            this.error = new ApiError(code, message);
            this.retryAfter = retryAfter;
        }
    }

    record Started(@JsonProperty("session_id") UUID sessionId, @JsonProperty("session_secret") String sessionSecret,
                   @JsonProperty("user_code") String userCode, @JsonProperty("verification_uri") String verificationUri,
                   @JsonProperty("expires_at") @JsonFormat(shape = JsonFormat.Shape.STRING) Instant expiresAt,
                   @JsonProperty("poll_after_seconds") int pollAfterSeconds) {
        @Override public String toString() { return "Started device sign-in"; }
    }

    sealed interface PollResponse permits Pending, SignedIn { }
    record Pending(String status, @JsonProperty("poll_after_seconds") int pollAfterSeconds) implements PollResponse { }
    record SignedIn(@JsonProperty("access_token") String accessToken, @JsonProperty("token_type") String tokenType,
                    @JsonProperty("expires_in") long expiresIn, Account account,
                    @JsonProperty("refresh_token") String refreshToken) implements PollResponse {
        @Override public String toString() { return "Completed device sign-in"; }
    }
    record Account(UUID id, @JsonProperty("github_login") String githubLogin) { }
}
