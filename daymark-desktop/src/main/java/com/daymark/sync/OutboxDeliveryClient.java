package com.daymark.sync;

import com.daymark.auth.DeviceAuthClient;
import com.daymark.domain.Priority;
import com.daymark.domain.Recurrence;
import com.daymark.domain.Task;
import com.daymark.domain.TaskValidation;
import com.daymark.http.BoundedBody;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** Sends immutable outbox snapshots and interprets server receipts. */
public final class OutboxDeliveryClient implements AutoCloseable {
    private static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(20);
    private static final int RESPONSE_LIMIT = 65_536;
    private static final int RECEIPT_METADATA_ALLOWANCE = 4_096;
    private final HttpClient http;
    private final Duration timeout;
    private final ObjectReader json = JsonMapper.builder().build().reader()
            .with(StreamReadFeature.STRICT_DUPLICATE_DETECTION).with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    public OutboxDeliveryClient() {
        this(DEFAULT_TIMEOUT);
    }

    OutboxDeliveryClient(Duration timeout) {
        this.timeout = timeout;
        this.http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofSeconds(10)).build();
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
    public record AckLiveTask(Task task, long version, String updatedAt, String taskJson) implements DeliveryResult { }
    public record AckTombstone(UUID taskUuid, long version, String updatedAt, String deletedAt,
                               String taskJson) implements DeliveryResult { }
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
        // Successful writes echo the submitted description, which has no API length limit.
        int receiptLimit = delete ? RESPONSE_LIMIT : (int) Math.min(Integer.MAX_VALUE,
                Math.max(RESPONSE_LIMIT, (long) body.length + RECEIPT_METADATA_ALLOWANCE));
        int successStatus = request.method().equals("POST") ? 201 : 200;
        CompletableFuture<HttpResponse<byte[]>> inFlight = http.sendAsync(wire, headers ->
                BoundedBody.bytes(headers.statusCode() == successStatus ? receiptLimit : RESPONSE_LIMIT).apply(headers));
        CompletableFuture<DeliveryResult> result = new CompletableFuture<>();
        inFlight.whenComplete((response, failure) -> {
            if (failure != null) result.complete(new TransportFailure());
            else result.complete(classify(response, request));
        });
        result.whenComplete((ignored, failure) -> { if (!inFlight.isDone()) inFlight.cancel(true); });
        return result.completeOnTimeout(new TransportFailure(), timeout.toMillis(), TimeUnit.MILLISECONDS);
    }

    private DeliveryResult classify(HttpResponse<byte[]> response, Request request) {
        int status = response.statusCode();
        if (status == 401) return new Unauthorized();
        if (status == 429 || status == 503) {
            long seconds = response.headers().firstValue("Retry-After").map(value -> {
                try { long n = Long.parseLong(value.trim()); return n >= 0 ? n : 30L; }
                catch (NumberFormatException e) { return 30L; }
            }).orElse(30L);
            return new RetryLater(Duration.ofSeconds(seconds));
        }
        if (status == 400 || status == 403 || status == 404 || status == 409 || status == 415 || status == 422) {
            String code = "http_" + status;
            try {
                JsonNode error = json.readTree(response.body());
                if (!error.isObject()) return new TransportFailure();
                JsonNode value = error.path("code");
                if (value.isString() && value.stringValue().matches("[a-z0-9_]{1,100}")) code = value.stringValue();
            } catch (RuntimeException invalid) { return new TransportFailure(); }
            return new TerminalFailure(code);
        }
        if (status != (request.method().equals("POST") ? 201 : 200)) return new TransportFailure();
        try {
            JsonNode node = json.readTree(response.body());
            String idText = required(node, "id");
            UUID id = UUID.fromString(idText);
            if (!id.toString().equals(idText) || !id.equals(request.taskUuid())) throw new IllegalArgumentException();
            String versionText = required(node, "version");
            if (!versionText.matches("[1-9][0-9]*")) throw new IllegalArgumentException();
            long version = Long.parseLong(versionText);
            if (version < 1) throw new IllegalArgumentException();
            String updated = required(node, "updated_at");
            Instant.parse(updated);
            String raw = new String(response.body(), StandardCharsets.UTF_8);
            if (request.method().equals("DELETE")) {
                String deleted = required(node, "deleted_at");
                Instant.parse(deleted);
                return new AckTombstone(id, version, updated, deleted, raw);
            }
            if (!node.path("done").isBoolean() || !node.has("description") || !node.has("due_date")
                    || !node.has("deleted_at") || !node.path("deleted_at").isNull()) throw new IllegalArgumentException();
            String description = nullable(node, "description");
            String due = nullable(node, "due_date");
            Task task = new Task(0, required(node, "title"), description, due == null ? null : LocalDate.parse(due),
                    Priority.valueOf(required(node, "priority")), node.path("done").booleanValue(),
                    LocalDateTime.parse(required(node, "created_at")), Recurrence.valueOf(required(node, "recurrence")), id);
            TaskValidation.checkTitle(task.title());
            TaskValidation.checkDueDate(task.dueDate());
            TaskValidation.checkCreatedAt(task.createdAt());
            return new AckLiveTask(task, version, updated, raw);
        } catch (RuntimeException invalid) {
            return new TransportFailure();
        }
    }

    private static String required(JsonNode node, String key) {
        JsonNode value = node.path(key);
        if (!value.isString() || value.stringValue().isBlank()) throw new IllegalArgumentException();
        return value.stringValue();
    }
    private static String nullable(JsonNode node, String key) {
        JsonNode value = node.path(key);
        if (value.isNull()) return null;
        if (!value.isString()) throw new IllegalArgumentException();
        return value.stringValue();
    }
    @Override
    public void close() {
        http.shutdownNow();
    }
}
