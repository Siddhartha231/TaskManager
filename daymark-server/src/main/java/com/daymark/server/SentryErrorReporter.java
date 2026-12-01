package com.daymark.server;

import io.sentry.Hint;
import io.sentry.ISentryClient;
import io.sentry.SentryEvent;
import io.sentry.SentryLevel;
import io.sentry.hints.SubmissionResult;
import io.sentry.protocol.SentryException;
import io.sentry.protocol.SentryId;
import io.sentry.protocol.SentryStackFrame;
import io.sentry.protocol.SentryStackTrace;
import io.sentry.util.HintUtils;
import jakarta.servlet.ServletException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.AuthenticationServiceException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.web.ErrorResponse;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.util.DisconnectedClientHelper;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.CompletionException;

final class SentryErrorReporter {
    private static final Logger LOG = LoggerFactory.getLogger(SentryErrorReporter.class);
    private static final String SOURCE_TAG = "failure_source";
    private static final String CAPTURE_HINT = SentryErrorReporter.class.getName();

    enum Source {
        HTTP, SIGN_IN_STORAGE, SIGN_IN_TOKEN, LOCAL_VERIFICATION
    }

    private final ISentryClient client;

    SentryErrorReporter(ISentryClient client) {
        this.client = client;
    }

    boolean enabled() {
        return client != null && client.isEnabled();
    }

    SentryId report(Throwable failure, Source source) {
        return report(failure, source, null);
    }

    SentryId report(Throwable failure, Source source, SubmissionResult submission) {
        if (!enabled() || expected(failure)) {
            return SentryId.EMPTY_ID;
        }
        var event = new SentryEvent(failure);
        event.setTag(SOURCE_TAG, source.name());
        try {
            // The isolated client has no ambient request scope, trace baggage or attachments.
            return client.captureEvent(event, null, captureHint(submission));
        } catch (RuntimeException captureFailure) {
            LOG.warn("Could not queue a Daymark error for monitoring.");
            return SentryId.EMPTY_ID;
        }
    }

    static Hint captureHint(SubmissionResult submission) {
        Hint hint = submission == null ? new Hint() : HintUtils.createWithTypeCheckHint(submission);
        hint.set(CAPTURE_HINT, Boolean.TRUE);
        return hint;
    }

    static boolean isDaymarkCapture(Hint hint) {
        return Boolean.TRUE.equals(hint.get(CAPTURE_HINT));
    }

    void close() {
        if (client != null) {
            client.close();
        }
    }

    static boolean expected(Throwable failure) {
        for (int depth = 0; depth < 5 && (failure instanceof ServletException || failure instanceof CompletionException);
             depth++) {
            Throwable cause = failure.getCause();
            if (cause == null || cause == failure) {
                break;
            }
            failure = cause;
        }
        if (failure instanceof ApiException api) {
            return api.status.is4xxClientError();
        }
        if (failure instanceof ErrorResponse response) {
            return response.getStatusCode().is4xxClientError();
        }
        if (failure instanceof AuthenticationServiceException) {
            return false;
        }
        ResponseStatus status = AnnotatedElementUtils.findMergedAnnotation(failure.getClass(), ResponseStatus.class);
        return failure instanceof AuthenticationException || failure instanceof AccessDeniedException
                || failure instanceof BadJwtException
                || failure instanceof HttpMessageNotReadableException
                || failure instanceof TaskQueryService.InvalidLimitException
                || failure instanceof PageTokens.InvalidPageException
                || failure instanceof ChangeQueryService.InvalidCursorException
                || failure instanceof DeviceLoginService.Failure
                || (failure instanceof DeviceGrantService.Failure grantFailure && grantFailure.status.is4xxClientError())
                || (status != null && status.code().is4xxClientError())
                || (failure instanceof IOException && DisconnectedClientHelper.isClientDisconnectedException(failure));
    }

    static SentryEvent sanitize(SentryEvent original, Hint hint, SentryMonitoring.Settings settings) {
        Throwable failure = original.getThrowable();
        if (failure == null || expected(failure)) {
            return null;
        }
        hint.clearAttachments();
        hint.setScreenshot(null);
        hint.setViewHierarchy(null);
        hint.setThreadDump(null);
        hint.setTombstone(null);
        // Rebuild the event so request data, exception messages, SDK context, and unknown fields
        // cannot escape through a field we forgot to redact.
        var clean = new SentryEvent(original.getTimestamp());
        clean.setEventId(original.getEventId());
        clean.setLevel(SentryLevel.ERROR);
        clean.setPlatform("java");
        clean.setEnvironment(settings.environment());
        clean.setRelease(settings.release());
        String source = original.getTag(SOURCE_TAG);
        if (Arrays.stream(Source.values()).anyMatch(value -> value.name().equals(source))) {
            clean.setTag(SOURCE_TAG, source);
        }
        var exceptions = new ArrayList<SentryException>();
        for (Throwable current = failure; current != null && exceptions.size() < 5; current = current.getCause()) {
            exceptions.add(exception(current));
        }
        Collections.reverse(exceptions);
        clean.setExceptions(exceptions);
        return clean;
    }

    private static SentryException exception(Throwable failure) {
        var clean = new SentryException();
        clean.setType(failure.getClass().getSimpleName());
        clean.setModule(failure.getClass().getPackageName());
        var frames = new ArrayList<>(Arrays.stream(failure.getStackTrace())
                .filter(frame -> frame.getClassName().startsWith("com.daymark.server."))
                .limit(24).map(SentryErrorReporter::frame).toList());
        Collections.reverse(frames);
        clean.setStacktrace(new SentryStackTrace(frames));
        return clean;
    }

    private static SentryStackFrame frame(StackTraceElement source) {
        var frame = new SentryStackFrame();
        frame.setModule(source.getClassName());
        frame.setFunction(source.getMethodName());
        frame.setLineno(source.getLineNumber());
        frame.setInApp(true);
        return frame;
    }
}
