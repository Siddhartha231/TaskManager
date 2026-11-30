package com.daymark.server;

import io.sentry.Attachment;
import io.sentry.Breadcrumb;
import io.sentry.Hint;
import io.sentry.SentryClient;
import io.sentry.SentryEnvelope;
import io.sentry.SentryEvent;
import io.sentry.SentryOptions;
import io.sentry.SentryItemType;
import io.sentry.protocol.Message;
import io.sentry.protocol.Request;
import io.sentry.protocol.SentryId;
import io.sentry.protocol.User;
import io.sentry.transport.ITransport;
import io.sentry.transport.RateLimiter;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.JwtEncodingException;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

class SentryErrorReporterTest {
    private static final SentryMonitoring.Settings STAGING = new SentryMonitoring.Settings(
            true, "https://synthetic-ingest-key@example.invalid/1", "staging", "daymark@abc123");

    @Test
    void sendsOnlyAllowlistedFieldsInTheSerializedEnvelope() throws Exception {
        String sensitive = String.join(" ", "synthetic-bearer", "synthetic-github-token", "synthetic-device-code",
                "synthetic-db-password", "synthetic-cursor-key", "synthetic-task-title", "synthetic-account");
        Throwable cause = new IllegalStateException(sensitive);
        cause.setStackTrace(new StackTraceElement[]{
                new StackTraceElement("com.daymark.server.TaskMutationService", "execute", sensitive, 42)
        });
        var failure = new DataAccessResourceFailureException(sensitive, cause);
        var input = new SentryEvent(failure);
        var request = new Request();
        request.setHeaders(Map.of("Authorization", sensitive, "Cookie", sensitive));
        request.setUrl("https://example.invalid/" + sensitive);
        request.setQueryString("after=" + sensitive);
        request.setData(Map.of("title", sensitive));
        input.setRequest(request);
        var user = new User();
        user.setId(sensitive);
        user.setIpAddress("192.0.2.5");
        input.setUser(user);
        input.setServerName(sensitive);
        input.setTransaction(sensitive);
        input.setExtra("payload", sensitive);
        input.setTag("failure_source", "HTTP");
        input.setTag("arbitrary", sensitive);
        input.setUnknown(Map.of("unknown", sensitive));
        input.getContexts().put("private", Map.of("value", sensitive));
        input.addBreadcrumb(new Breadcrumb(sensitive));
        var message = new Message();
        message.setFormatted(sensitive);
        input.setMessage(message);

        var attachment = new Attachment(sensitive.getBytes(StandardCharsets.UTF_8), "private.txt");
        Hint hint = Hint.withAttachment(attachment);
        hint.setScreenshot(attachment);
        hint.setViewHierarchy(attachment);
        hint.setThreadDump(attachment);
        hint.setTombstone(attachment);
        var options = SentryMonitoring.options(STAGING);
        var transport = new RecordingTransport(options);
        var client = new SentryClient(options);
        try {
            assertThat(client.captureEvent(input, null, hint)).isEqualTo(input.getEventId());
        } finally {
            client.close();
        }

        assertThat(transport.envelopes).hasSize(1);
        assertThat(transport.itemTypes).containsExactly(SentryItemType.Event);
        String wire = transport.envelopes.getFirst();
        for (String secret : sensitive.split(" ")) {
            assertThat(wire).doesNotContain(secret);
        }
        assertThat(wire).doesNotContain("192.0.2.5", "Authorization", "private.txt", STAGING.dsn());
        var lines = wire.lines().toList();
        var mapper = JsonMapper.builder().build();
        var header = mapper.readTree(lines.getFirst());
        assertThat(header.has("trace")).isFalse();
        assertThat(header.required("event_id").stringValue()).isEqualTo(input.getEventId().toString());
        var event = mapper.readTree(lines.get(2));
        assertThat(event.required("environment").stringValue()).isEqualTo("staging");
        assertThat(event.required("release").stringValue()).isEqualTo("daymark@abc123");
        assertThat(event.required("level").stringValue()).isEqualTo("error");
        assertThat(event.required("tags").propertyNames()).containsExactly("failure_source");
        for (String field : List.of("request", "user", "server_name", "message", "extra", "breadcrumbs",
                "transaction", "threads", "modules")) {
            assertThat(event.has(field)).as(field).isFalse();
        }
        assertThat(event.at("/exception/values/0/type").stringValue()).isEqualTo("IllegalStateException");
        assertThat(event.at("/exception/values/0/stacktrace/frames/0/function").stringValue()).isEqualTo("execute");
        assertThat(event.at("/exception/values/0/stacktrace/frames/0/lineno").intValue()).isEqualTo(42);
        assertThat(event.at("/exception/values/1/type").stringValue()).isEqualTo("DataAccessResourceFailureException");
    }

    @Test
    void suppressesExpectedErrorsAndReportsUnexpectedFailuresOnce() {
        var options = SentryMonitoring.options(STAGING);
        var transport = new RecordingTransport(options);
        var client = new SentryClient(options);
        var reporter = new SentryErrorReporter(client);
        try {
            for (Throwable expected : List.of(ApiException.badRequest("invalid_cursor", "test"),
                    new ApiException(HttpStatus.UNAUTHORIZED, ApiError.UNAUTHORIZED),
                    new BadJwtException("synthetic invalid token"),
                    new ResponseStatusException(HttpStatus.METHOD_NOT_ALLOWED),
                    mock(DeviceLoginService.Failure.class))) {
                assertThat(reporter.report(expected, SentryErrorReporter.Source.HTTP)).isEqualTo(SentryId.EMPTY_ID);
                assertThat(client.captureEvent(new SentryEvent(expected))).isEqualTo(SentryId.EMPTY_ID);
            }
            assertThat(client.captureEvent(new SentryEvent())).isEqualTo(SentryId.EMPTY_ID);
            var unexpected = new JwtEncodingException("synthetic key details");
            assertThat(reporter.report(unexpected, SentryErrorReporter.Source.SIGN_IN_TOKEN))
                    .isNotEqualTo(SentryId.EMPTY_ID);
            assertThat(reporter.report(unexpected, SentryErrorReporter.Source.HTTP)).isEqualTo(SentryId.EMPTY_ID);
            assertThat(transport.envelopes).hasSize(1);
            assertThat(transport.envelopes.getFirst()).contains("SIGN_IN_TOKEN").doesNotContain("synthetic key details");
        } finally {
            reporter.close();
        }
    }

    @Test
    void oneOffCommandQueuesOneEventOnlyWithEnabledStagingMonitoring() {
        var options = SentryMonitoring.options(STAGING);
        var transport = new RecordingTransport(options);
        var reporter = new SentryErrorReporter(new SentryClient(options));
        try {
            var production = new SentryMonitoring.Settings(true, STAGING.dsn(), "production", STAGING.release());
            assertThatThrownBy(() -> SentryStagingVerification.capture(production, reporter))
                    .isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> SentryStagingVerification.capture(STAGING, new SentryErrorReporter(null)))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(transport.envelopes).isEmpty();
            SentryId id = SentryStagingVerification.capture(STAGING, reporter);
            assertThat(transport.envelopes).singleElement().asString()
                    .contains(id.toString(), "STAGING_VERIFICATION", "StagingVerificationError");
        } finally {
            reporter.close();
        }
    }

    @Test
    void verificationFlagWithExtraArgumentsCannotStartTheWebServer() {
        assertThatThrownBy(() -> DaymarkServer.main(new String[]{"--verify-sentry", "--server.port=0"}))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("no additional arguments");
    }

    @Test
    void ordinaryTestJvmIgnoresEvenExplicitStagingConfiguration() {
        var reporter = new SentryMonitoring().sentryErrorReporter(STAGING);
        try {
            assertThat(reporter.enabled()).isFalse();
            assertThat(reporter.report(new IllegalStateException(), SentryErrorReporter.Source.HTTP))
                    .isEqualTo(SentryId.EMPTY_ID);
        } finally {
            reporter.close();
        }
    }

    private static final class RecordingTransport implements ITransport {
        private final SentryOptions options;
        private final List<String> envelopes = new ArrayList<>();
        private final List<SentryItemType> itemTypes = new ArrayList<>();

        RecordingTransport(SentryOptions options) {
            this.options = options;
            options.setTransportFactory((ignored, destination) -> this);
        }

        @Override
        public void send(SentryEnvelope envelope, Hint hint) throws IOException {
            var bytes = new ByteArrayOutputStream();
            try {
                options.getSerializer().serialize(envelope, bytes);
            } catch (Exception failure) {
                throw new IOException("Could not serialize the test envelope", failure);
            }
            envelopes.add(bytes.toString(StandardCharsets.UTF_8));
            envelope.getItems().forEach(item -> itemTypes.add(item.getHeader().getType()));
        }

        @Override public void flush(long timeoutMillis) { }
        @Override public RateLimiter getRateLimiter() { return null; }
        @Override public void close(boolean isRestarting) { }
        @Override public void close() { }
    }
}
