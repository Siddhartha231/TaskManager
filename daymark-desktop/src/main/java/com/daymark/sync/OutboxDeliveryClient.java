package com.daymark.sync;

import com.daymark.auth.DeviceAuthClient;
import com.daymark.domain.SyncLimits;
import com.daymark.domain.Task;
import com.daymark.http.BoundedBody;
import tools.jackson.databind.JsonNode;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Sends immutable outbox snapshots and interprets server receipts. */
public final class OutboxDeliveryClient implements AutoCloseable {
    static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(20);
    static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
    private final HttpClient http;
    private final Duration timeout;

    public OutboxDeliveryClient() {
        this(DEFAULT_TIMEOUT);
    }

    OutboxDeliveryClient(Duration timeout) {
        this.timeout = timeout;
        this.http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(CONNECT_TIMEOUT).build();
    }

    public record Request(long sequence, long accountId, UUID operationUuid, UUID taskUuid, String method,
                          String requestPath, byte[] body, int formatVersion) {
        public Request {
            Objects.requireNonNull(operationUuid);
            Objects.requireNonNull(taskUuid);
            Objects.requireNonNull(method);
            Objects.requireNonNull(requestPath);
            body = body == null ? null : body.clone();
        }
        @Override public byte[] body() { return body == null ? null : body.clone(); }
        @Override public String toString() { return "Outbox delivery request"; }
    }

    public sealed interface DeliveryResult permits AckLiveTask, AckTombstone, Unauthorized, RetryLater,
            TerminalFailure, TransportFailure { }
    public record AckLiveTask(ServerTaskSnapshot snapshot) implements DeliveryResult {
        public AckLiveTask {
            if (snapshot.isTombstone()) throw new IllegalArgumentException("Expected a live task");
        }
        public Task task() { return snapshot.task(); }
        public long version() { return snapshot.version(); }
        public String updatedAt() { return snapshot.updatedAt(); }
        public String taskJson() { return snapshot.taskJson(); }
    }
    public record AckTombstone(ServerTaskSnapshot snapshot) implements DeliveryResult {
        public AckTombstone {
            if (!snapshot.isTombstone()) throw new IllegalArgumentException("Expected a tombstone");
        }
        public UUID taskUuid() { return snapshot.taskUuid(); }
        public long version() { return snapshot.version(); }
        public String updatedAt() { return snapshot.updatedAt(); }
        public String deletedAt() { return snapshot.deletedAt(); }
        public String taskJson() { return snapshot.taskJson(); }
    }
    public record Unauthorized() implements DeliveryResult { }
    public record RetryLater(Duration delay) implements DeliveryResult { }
    public record TerminalFailure(String errorCode) implements DeliveryResult { }
    public record TransportFailure() implements DeliveryResult { }

    public CompletableFuture<DeliveryResult> send(String origin, String bearer, Request request) {
        String expected = request.method().equals("POST") ? "/api/v1/tasks" : "/api/v1/tasks/" + request.taskUuid();
        boolean delete = request.method().equals("DELETE");
        byte[] body = request.body();
        if (request.formatVersion() != OutboxOperation.CURRENT_FORMAT_VERSION
                || !(request.method().equals("POST") || request.method().equals("PUT") || delete)
                || !expected.equals(request.requestPath()) || delete != (body == null)) {
            return CompletableFuture.completedFuture(new TerminalFailure("invalid_outbox_request"));
        }
        if (bearer == null || bearer.isBlank()) {
            return CompletableFuture.completedFuture(new Unauthorized());
        }
        final HttpRequest wire;
        try {
            URI base = DeviceAuthClient.validateOrigin(origin);
            HttpRequest.Builder builder = HttpRequest.newBuilder(base.resolve(expected)).timeout(timeout)
                    .header("Accept", "application/json").header("Authorization", "Bearer " + bearer)
                    .header("Idempotency-Key", request.operationUuid().toString());
            if (delete) builder.DELETE();
            else builder.header("Content-Type", "application/json")
                    .method(request.method(), HttpRequest.BodyPublishers.ofByteArray(body));
            wire = builder.build();
        } catch (RuntimeException invalid) {
            return CompletableFuture.completedFuture(new TransportFailure());
        }
        int receiptLimit = delete ? SyncLimits.MIN_RECEIPT_BYTES : SyncLimits.maxReceiptBytes(body.length);
        int successStatus = request.method().equals("POST") ? 201 : 200;
        AtomicReference<HttpResponse.ResponseInfo> head = new AtomicReference<>();
        CompletableFuture<HttpResponse<byte[]>> inFlight = http.sendAsync(wire, headers -> {
            head.set(headers);
            return BoundedBody.bytes(headers.statusCode() == successStatus
                    ? receiptLimit
                    : SyncLimits.ERROR_RESPONSE_LIMIT_BYTES).apply(headers);
        });
        CompletableFuture<DeliveryResult> result = new CompletableFuture<>();
        inFlight.whenComplete((response, failure) -> {
            if (failure != null) result.complete(incomplete(head.get()));
            else result.complete(classify(response, request));
        });
        result.whenComplete((ignored, failure) -> { if (!inFlight.isDone()) inFlight.cancel(true); });
        CompletableFuture.delayedExecutor(timeout.toMillis(), TimeUnit.MILLISECONDS)
                .execute(() -> result.complete(incomplete(head.get())));
        return result;
    }

    /** A throttling status and its Retry-After header still apply when the body never completes. */
    private static DeliveryResult incomplete(HttpResponse.ResponseInfo head) {
        if (head != null && (head.statusCode() == 429 || head.statusCode() == 503)) {
            return new RetryLater(RetryAfter.read(head.headers(), Instant.now()));
        }
        return new TransportFailure();
    }

    private DeliveryResult classify(HttpResponse<byte[]> response, Request request) {
        int status = response.statusCode();
        if (status == 401) return new Unauthorized();
        if (status == 429 || status == 503) {
            return new RetryLater(RetryAfter.read(response.headers(), Instant.now()));
        }
        if (status == 400 || status == 403 || status == 404 || status == 409
                || status == 413 || status == 415 || status == 422) {
            String code = "http_" + status;
            try {
                JsonNode error = ServerTaskSnapshot.JSON.readTree(response.body());
                if (!error.isObject()) return new TransportFailure();
                JsonNode value = error.path("code");
                if (value.isString() && value.stringValue().matches("[a-z0-9_]{1,100}")) code = value.stringValue();
            } catch (RuntimeException invalid) { return new TransportFailure(); }
            return new TerminalFailure(code);
        }
        if (status != (request.method().equals("POST") ? 201 : 200)) return new TransportFailure();
        try {
            ServerTaskSnapshot snapshot = ServerTaskSnapshot.decode(response.body(), request.taskUuid());
            return request.method().equals("DELETE") ? new AckTombstone(snapshot) : new AckLiveTask(snapshot);
        } catch (RuntimeException invalid) {
            return new TransportFailure();
        }
    }

    @Override
    public void close() {
        http.shutdownNow();
    }
}
