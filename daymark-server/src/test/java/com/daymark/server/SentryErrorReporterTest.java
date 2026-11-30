package com.daymark.server;

import io.sentry.Attachment;
import io.sentry.Breadcrumb;
import io.sentry.Hint;
import io.sentry.SentryClient;
import io.sentry.SentryEnvelope;
import io.sentry.SentryEvent;
import io.sentry.SentryOptions;
import io.sentry.SentryItemType;
import io.sentry.hints.SubmissionResult;
import io.sentry.protocol.Message;
import io.sentry.protocol.Request;
import io.sentry.protocol.SentryId;
import io.sentry.protocol.User;
import io.sentry.transport.ITransport;
import io.sentry.transport.RateLimiter;
import io.sentry.util.HintUtils;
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
    private static final SentryMonitoring.Settings LOCAL = new SentryMonitoring.Settings(
            true, "https://synthetic-ingest-key@example.invalid/1", "local", "daymark@abc123");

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
        Hint hint = SentryErrorReporter.captureHint(null);
        hint.addAttachment(attachment);
        hint.setScreenshot(attachment);
        hint.setViewHierarchy(attachment);
        hint.setThreadDump(attachment);
        hint.setTombstone(attachment);
        var options = new SentryOptions();
        SentryMonitoring.configure(options, LOCAL);
        assertThat(options.getBeforeBreadcrumb().execute(new Breadcrumb(sensitive), hint)).isNull();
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
        assertThat(wire).doesNotContain("192.0.2.5", "Authorization", "private.txt", LOCAL.dsn());
        var lines = wire.lines().toList();
        var mapper = JsonMapper.builder().build();
        var header = mapper.readTree(lines.getFirst());
        assertThat(header.has("trace")).isFalse();
        assertThat(header.required("event_id").stringValue()).isEqualTo(input.getEventId().toString());
        var event = mapper.readTree(lines.get(2));
        assertThat(event.required("environment").stringValue()).isEqualTo("local");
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
        var options = new SentryOptions();
        SentryMonitoring.configure(options, LOCAL);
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
                assertThat(client.captureEvent(new SentryEvent(expected), SentryErrorReporter.captureHint(null)))
                        .isEqualTo(SentryId.EMPTY_ID);
            }
            assertThat(client.captureEvent(new SentryEvent())).isEqualTo(SentryId.EMPTY_ID);
            assertThat(client.captureEvent(new SentryEvent(new IllegalStateException("unapproved automatic capture"))))
                    .isEqualTo(SentryId.EMPTY_ID);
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
    void localVerificationRequiresLoopbackAndReportsOneSyntheticException() throws Exception {
        var options = new SentryOptions();
        SentryMonitoring.configure(options, LOCAL);
        var transport = new RecordingTransport(options);
        var reporter = new SentryErrorReporter(new SentryClient(options));
        var auth = mock(AuthSettings.class);
        org.mockito.Mockito.when(auth.environment()).thenReturn(AuthSettings.Environment.LOCAL);
        try {
            assertThatThrownBy(() -> new SentryLocalVerification(LOCAL, auth, reporter, "0.0.0.0"))
                    .isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> SentryLocalVerification.requireLocal(
                    "local", AuthSettings.Environment.DEPLOYED, "127.0.0.1", true))
                    .isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> SentryLocalVerification.requireLocal(
                    "production", AuthSettings.Environment.LOCAL, "127.0.0.1", true))
                    .isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> SentryLocalVerification.requireLocal(
                    "local", AuthSettings.Environment.LOCAL, "127.0.0.1", false))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(transport.envelopes).isEmpty();

            new SentryLocalVerification(LOCAL, auth, reporter, "127.0.0.1").run(null);
            assertThat(transport.envelopes).singleElement().asString()
                    .contains("LOCAL_VERIFICATION", "LocalVerificationException");

            transport.accept = false;
            var secondRun = new SentryLocalVerification(LOCAL, auth, reporter, "127.0.0.1");
            assertThatThrownBy(() -> secondRun.run(null))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("did not accept");
        } finally {
            reporter.close();
        }
    }

    @Test
    void ordinaryTestJvmIgnoresEvenExplicitMonitoringConfiguration() {
        var options = new SentryOptions();
        options.setEnableExternalConfiguration(true);
        new SentryMonitoring().daymarkSentryOptions(LOCAL).configure(options);
        assertThat(options.isEnabled()).isFalse();
        assertThat(options.getDsn()).isEmpty();
        assertThat(options.isEnableExternalConfiguration()).isFalse();
    }

    private static final class RecordingTransport implements ITransport {
        private final SentryOptions options;
        private final List<String> envelopes = new ArrayList<>();
        private final List<SentryItemType> itemTypes = new ArrayList<>();
        private boolean accept = true;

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
            HintUtils.runIfHasType(hint, SubmissionResult.class, submission -> submission.setResult(accept));
        }

        @Override public void flush(long timeoutMillis) { }
        @Override public RateLimiter getRateLimiter() { return null; }
        @Override public void close(boolean isRestarting) { }
        @Override public void close() { }
    }
}
