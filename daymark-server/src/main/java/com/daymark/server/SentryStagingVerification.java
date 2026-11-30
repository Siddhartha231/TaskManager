package com.daymark.server;

import io.sentry.protocol.SentryId;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;

final class SentryStagingVerification {
    static final String COMMAND = "--verify-sentry";

    private SentryStagingVerification() { }

    static void run() {
        try (var context = new SpringApplicationBuilder(SentryMonitoring.class)
                .web(WebApplicationType.NONE).run()) {
            var settings = context.getBean(SentryMonitoring.Settings.class);
            var reporter = context.getBean(SentryErrorReporter.class);
            SentryId eventId = capture(settings, reporter);
            System.out.println("Queued synthetic Sentry event " + eventId + ". Verify arrival in the staging project.");
        }
    }

    static SentryId capture(SentryMonitoring.Settings settings, SentryErrorReporter reporter) {
        if (!"staging".equals(settings.environment()) || !reporter.enabled()) {
            throw new IllegalStateException("The Sentry verification command requires enabled staging monitoring.");
        }
        SentryId eventId = reporter.report(new StagingVerificationError(), SentryErrorReporter.Source.STAGING_VERIFICATION);
        if (SentryId.EMPTY_ID.equals(eventId)) {
            throw new IllegalStateException("Could not queue the synthetic Sentry event.");
        }
        return eventId;
    }

    private static final class StagingVerificationError extends RuntimeException { }
}
