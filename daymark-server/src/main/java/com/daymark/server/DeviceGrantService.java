package com.daymark.server;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.security.oauth2.jwt.JwtEncodingException;
import org.springframework.transaction.TransactionException;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.Objects;

final class DeviceGrantService {
    private static final Logger LOG = LoggerFactory.getLogger(DeviceGrantService.class);

    private final DeviceGrantRepository grants;
    private final DaymarkTokens tokens;
    private final AuthSettings settings;
    private final Clock clock;
    private final AuthRateLimiter rateLimiter;
    private final SentryErrorReporter reporter;
    private final SecureRandom random = new SecureRandom();

    DeviceGrantService(DeviceGrantRepository grants, DaymarkTokens tokens, AuthSettings settings,
                       Clock clock, AuthRateLimiter rateLimiter, SentryErrorReporter reporter) {
        this.grants = Objects.requireNonNull(grants);
        this.tokens = Objects.requireNonNull(tokens);
        this.settings = Objects.requireNonNull(settings);
        this.clock = Objects.requireNonNull(clock);
        this.rateLimiter = Objects.requireNonNull(rateLimiter);
        this.reporter = Objects.requireNonNull(reporter);
    }

    DeviceLoginService.SignedIn refresh(String source, String rawGrant) {
        Instant now = clock.instant();
        int retryAfter = rateLimiter.tryCountRequest(source, now);
        if (retryAfter >= 0) {
            throw throttled(retryAfter);
        }
        if (!AuthTokens.isValidFormat(rawGrant)) {
            throw invalidGrant();
        }
        byte[] presentedDigest = AuthTokens.sha256(rawGrant);
        String nextRefreshToken = AuthTokens.mintToken(random);
        byte[] successorDigest = AuthTokens.sha256(nextRefreshToken);

        DeviceGrantRepository.RotationOutcome outcome;
        try {
            outcome = grants.rotate(presentedDigest, successorDigest, now, settings::permits, tokens::issue);
        } catch (JwtEncodingException failure) {
            LOG.warn("Daymark could not issue an access token while renewing a device grant.");
            reporter.report(failure, SentryErrorReporter.Source.SIGN_IN_TOKEN);
            throw new Failure(HttpStatus.INTERNAL_SERVER_ERROR, "token_error", "Could not issue an access token.", null);
        } catch (DataAccessException | TransactionException failure) {
            LOG.warn("Daymark could not renew a device grant due to a storage error.");
            reporter.report(failure, SentryErrorReporter.Source.SIGN_IN_STORAGE);
            throw failure;
        }

        return switch (outcome) {
            case DeviceGrantRepository.RotationOutcome.Success success ->
                    new DeviceLoginService.SignedIn(
                            success.accessToken(),
                            "Bearer",
                            DaymarkTokens.LIFETIME.toSeconds(),
                            new DeviceLoginService.Account(success.accountId(), success.githubLogin()),
                            nextRefreshToken);
            case DeviceGrantRepository.RotationOutcome.InvalidGrant ignored -> throw invalidGrant();
            case DeviceGrantRepository.RotationOutcome.AccountNotAllowed ignored ->
                    throw new Failure(HttpStatus.FORBIDDEN, "account_not_allowed", "This account cannot sign in here.", null);
        };
    }

    void signOut(String source, String rawGrant) {
        Instant now = clock.instant();
        int retryAfter = rateLimiter.tryCountRequest(source, now);
        if (retryAfter >= 0) {
            throw throttled(retryAfter);
        }
        if (rawGrant == null || rawGrant.isBlank()) {
            throw invalidGrant();
        }
        if (!AuthTokens.isValidFormat(rawGrant)) {
            return;
        }
        try {
            grants.revokeFamilyByTokenDigest(AuthTokens.sha256(rawGrant), now);
        } catch (DataAccessException | TransactionException failure) {
            LOG.warn("Daymark could not revoke a device grant during sign-out.");
            reporter.report(failure, SentryErrorReporter.Source.SIGN_IN_STORAGE);
            throw failure;
        }
    }

    private static Failure throttled(int seconds) {
        return new Failure(HttpStatus.TOO_MANY_REQUESTS, "rate_limited", "Wait before retrying authentication.", seconds);
    }

    private static Failure invalidGrant() {
        return new Failure(HttpStatus.UNAUTHORIZED, "invalid_grant", "A valid device grant is required.", null);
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
}
