package com.daymark.server;

import io.sentry.hints.SubmissionResult;
import io.sentry.protocol.SentryId;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

@Component
@ConditionalOnProperty(name = "daymark.monitoring.verify-local", havingValue = "true")
final class SentryLocalVerification implements ApplicationRunner {
    private static final Logger LOG = LoggerFactory.getLogger(SentryLocalVerification.class);
    private static final int TIMEOUT_SECONDS = 8;

    private final SentryMonitoring.Settings settings;
    private final AuthSettings auth;
    private final SentryErrorReporter reporter;
    private final String address;

    SentryLocalVerification(SentryMonitoring.Settings settings, AuthSettings auth, SentryErrorReporter reporter,
                            @Value("${server.address:}") String address) {
        this.settings = settings;
        this.auth = auth;
        this.reporter = reporter;
        this.address = address;
        requireLocal(settings.environment(), auth.environment(), address, reporter.enabled());
    }

    @Override
    public void run(ApplicationArguments arguments) throws InterruptedException {
        requireLocal(settings.environment(), auth.environment(), address, reporter.enabled());
        var submission = new VerificationSubmission();
        SentryId eventId = capture(reporter, submission);
        if (SentryId.EMPTY_ID.equals(eventId)) {
            throw new IllegalStateException("Could not queue the synthetic Sentry event.");
        }
        try {
            if (!submission.result.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Sentry did not accept synthetic event " + eventId + ".");
            }
        } catch (TimeoutException | ExecutionException failure) {
            throw new IllegalStateException("Sentry did not confirm synthetic event " + eventId + ".");
        }
        LOG.info("Sentry ingest accepted synthetic Daymark event {}", eventId);
    }

    static void requireLocal(String environment, AuthSettings.Environment authEnvironment, String address,
                             boolean monitoringEnabled) {
        if (!"local".equals(environment) || authEnvironment != AuthSettings.Environment.LOCAL
                || !AuthSettings.loopback(address) || !monitoringEnabled) {
            throw new IllegalStateException("Sentry verification requires enabled monitoring in a loopback-only local server.");
        }
    }

    private static SentryId capture(SentryErrorReporter reporter, SubmissionResult submission) {
        try {
            throw new LocalVerificationException();
        } catch (LocalVerificationException synthetic) {
            return reporter.report(synthetic, SentryErrorReporter.Source.LOCAL_VERIFICATION, submission);
        }
    }

    private static final class LocalVerificationException extends RuntimeException { }

    private static final class VerificationSubmission implements SubmissionResult {
        private final CompletableFuture<Boolean> result = new CompletableFuture<>();

        @Override
        public void setResult(boolean success) {
            result.complete(success);
        }

        @Override
        public boolean isSuccess() {
            return result.getNow(false);
        }
    }
}
