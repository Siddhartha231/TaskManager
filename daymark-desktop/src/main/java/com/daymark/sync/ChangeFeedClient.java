package com.daymark.sync;

import com.daymark.auth.DeviceAuthClient;
import com.daymark.domain.SyncLimits;
import com.daymark.http.BoundedBody;
import tools.jackson.databind.JsonNode;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Fetches and validates one page of the authenticated account change feed. */
public final class ChangeFeedClient implements AutoCloseable {
    public static final int DEFAULT_LIMIT = 50;
    // A recurring completion can carry two full snapshots plus the page and cursor.
    static final int MAX_PAGE_BYTES = 2 * SyncLimits.MAX_RECEIPT_BYTES + SyncLimits.MIN_RECEIPT_BYTES;

    private final HttpClient http;
    private final Duration timeout;

    public ChangeFeedClient() {
        this(OutboxDeliveryClient.DEFAULT_TIMEOUT);
    }

    public ChangeFeedClient(Duration timeout) {
        if (timeout.isZero() || timeout.isNegative()) throw new IllegalArgumentException("Positive timeout required");
        this.timeout = timeout;
        this.http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(OutboxDeliveryClient.CONNECT_TIMEOUT).build();
    }

    public sealed interface Result permits Page, Unauthorized, RetryLater, InvalidCursor, Terminal, TransportFailure { }
    public record Page(ChangePage page) implements Result { }
    public record Unauthorized() implements Result { }
    public record RetryLater(Duration delay) implements Result { }
    public record InvalidCursor() implements Result { }
    public record Terminal(String code) implements Result { }
    public record TransportFailure() implements Result { }

    /** A null cursor starts at the beginning. Cancelling the future cancels the active HTTP attempt. */
    public CompletableFuture<Result> fetch(String origin, String bearer, String cursor, int limit) {
        if (limit < 1 || limit > 200) throw new IllegalArgumentException("Change page limit must be from 1 to 200");
        if (bearer == null || bearer.isBlank()) return CompletableFuture.completedFuture(new Unauthorized());

        CompletableFuture<Result> result = new CompletableFuture<>();
        try {
            URI base = DeviceAuthClient.validateOrigin(origin);
            attempt(base, bearer, cursor, limit, result);
        } catch (RuntimeException failure) {
            result.complete(new TransportFailure());
        }
        return result;
    }

    private void attempt(URI base, String bearer, String cursor, int limit, CompletableFuture<Result> result) {
        if (result.isDone()) return;
        String query = "limit=" + limit;
        if (cursor != null) query += "&after=" + URLEncoder.encode(cursor, StandardCharsets.UTF_8);
        HttpRequest wire = HttpRequest.newBuilder(base.resolve("/api/v1/changes?" + query)).timeout(timeout)
                .header("Accept", "application/json").header("Authorization", "Bearer " + bearer).GET().build();
        AtomicReference<HttpResponse.ResponseInfo> oversized = new AtomicReference<>();
        AtomicReference<HttpResponse.ResponseInfo> head = new AtomicReference<>();
        CompletableFuture<HttpResponse<byte[]>> request = http.sendAsync(wire, headers -> {
            head.set(headers);
            int maxBytes = headers.statusCode() == 200 ? MAX_PAGE_BYTES : SyncLimits.ERROR_RESPONSE_LIMIT_BYTES;
            return BoundedBody.bytes(maxBytes, () -> oversized.set(headers)).apply(headers);
        });
        result.whenComplete((ignored, failure) -> {
            if (!request.isDone()) request.cancel(true);
        });
        request.copy().orTimeout(timeout.toNanos(), TimeUnit.NANOSECONDS).whenComplete((response, failure) -> {
            if (!request.isDone()) request.cancel(true);
            if (result.isDone()) return;
            try {
                var oversizedResponse = oversized.get();
                if (failure == null) {
                    result.complete(classify(response.statusCode(), response.headers(), response.body(), cursor, limit));
                } else if (oversizedResponse != null && oversizedResponse.statusCode() != 200) {
                    result.complete(classify(oversizedResponse.statusCode(), oversizedResponse.headers(),
                            new byte[0], cursor, limit));
                } else if (oversizedResponse != null && limit > 1) {
                    attempt(base, bearer, cursor, limit / 2, result);
                } else if (head.get() != null && (head.get().statusCode() == 429 || head.get().statusCode() == 503)) {
                    // The throttling status and Retry-After header arrived even though the body did not.
                    result.complete(new RetryLater(RetryAfter.read(head.get().headers(), Instant.now())));
                } else {
                    result.complete(new TransportFailure());
                }
            } catch (RuntimeException invalid) {
                result.complete(new TransportFailure());
            }
        });
    }

    private static Result classify(int status, HttpHeaders headers, byte[] body, String cursor, int limit) {
        if (status == 200) {
            ChangePage page = ChangePage.decode(body, cursor);
            return page.events().size() <= limit ? new Page(page) : new TransportFailure();
        }
        if (status == 401) return new Unauthorized();
        if (status == 429 || status == 503) return new RetryLater(RetryAfter.read(headers, Instant.now()));
        if (status >= 400 && status < 500) {
            String code = errorCode(body, status);
            return status == 400 && code.equals("invalid_cursor") ? new InvalidCursor() : new Terminal(code);
        }
        return new TransportFailure();
    }

    private static String errorCode(byte[] body, int status) {
        try {
            JsonNode code = ServerTaskSnapshot.JSON.readTree(body).path("code");
            if (code.isString() && code.stringValue().matches("[a-z0-9_]{1,100}")) return code.stringValue();
        } catch (RuntimeException invalid) {
            // The HTTP status is still authoritative for a terminal client error.
        }
        return "http_" + status;
    }

    @Override
    public void close() {
        http.shutdownNow();
    }
}
