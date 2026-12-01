package com.daymark.server;

import com.daymark.domain.SyncLimits;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.UUID;

@RestController
class TaskController {
    static final String TASKS_PATH = TaskQueryService.TASKS_PATH;
    static final String TASK_PATH = TASKS_PATH + "/{id}";
    static final String IDEMPOTENCY_KEY = "Idempotency-Key";

    private final TaskQueryService queryService;
    private final TaskMutationService mutationService;
    private final ObjectReader reader;

    TaskController(TaskQueryService queryService, TaskMutationService mutationService, JsonMapper json) {
        this.queryService = queryService;
        this.mutationService = mutationService;
        this.reader = json.reader().with(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }

    @GetMapping(TASKS_PATH)
    TaskPage list(@AuthenticationPrincipal Jwt jwt,
                  @RequestParam(name = "limit", required = false) String limit,
                  @RequestParam(name = "page", required = false) String page) {
        TaskQueryService.Page result = queryService.list(ServerConfiguration.requireAccount(jwt), limit, page);
        return new TaskPage(result.items().stream().map(TaskView::from).toList(), result.nextPage());
    }

    @PostMapping(path = TASKS_PATH, consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<byte[]> create(@AuthenticationPrincipal Jwt jwt,
                                  @RequestHeader(name = IDEMPOTENCY_KEY, required = false) String key,
                                  HttpServletRequest httpRequest) throws IOException {
        UUID account = ServerConfiguration.requireAccount(jwt);
        byte[] body = readBody(httpRequest);
        UUID operation = operationId(key);
        TaskWrite request = TaskWrite.parse(parse(body), null);
        return response(mutationService.execute(account, operation, TaskMutationService.Method.POST,
                request.id(), request));
    }

    @PutMapping(path = TASK_PATH, consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<byte[]> update(@AuthenticationPrincipal Jwt jwt, @PathVariable("id") String id,
                                  @RequestHeader(name = IDEMPOTENCY_KEY, required = false) String key,
                                  HttpServletRequest httpRequest) throws IOException {
        UUID account = ServerConfiguration.requireAccount(jwt);
        byte[] body = readBody(httpRequest);
        UUID target = targetId(id);
        UUID operation = operationId(key);
        TaskWrite request = TaskWrite.parse(parse(body), target);
        return response(mutationService.execute(account, operation, TaskMutationService.Method.PUT, target, request));
    }

    @DeleteMapping(TASK_PATH)
    ResponseEntity<byte[]> delete(@AuthenticationPrincipal Jwt jwt, @PathVariable("id") String id,
                                  @RequestHeader(name = IDEMPOTENCY_KEY, required = false) String key,
                                  HttpServletRequest httpRequest) throws IOException {
        UUID account = ServerConfiguration.requireAccount(jwt);
        UUID target = targetId(id);
        UUID operation = operationId(key);
        if (httpRequest.getContentLengthLong() > 0 || httpRequest.getInputStream().read() != -1) {
            throw ApiException.badRequest("unexpected_body", "DELETE requires an empty request body.");
        }
        return response(mutationService.execute(account, operation, TaskMutationService.Method.DELETE, target, null));
    }

    private static byte[] readBody(HttpServletRequest httpRequest) throws IOException {
        long contentLength = httpRequest.getContentLengthLong();
        if (contentLength > SyncLimits.MAX_REQUEST_BYTES) {
            throw ApiException.payloadTooLarge();
        }
        int initialCapacity = contentLength > 0 ? (int) contentLength : 4096;
        var buffer = new ByteArrayOutputStream(Math.min(initialCapacity, SyncLimits.MAX_REQUEST_BYTES));
        byte[] chunk = new byte[8192];
        int total = 0;
        InputStream input = httpRequest.getInputStream();
        int read;
        while ((read = input.read(chunk)) != -1) {
            if (read > SyncLimits.MAX_REQUEST_BYTES - total) {
                throw ApiException.payloadTooLarge();
            }
            buffer.write(chunk, 0, read);
            total += read;
        }
        return buffer.toByteArray();
    }

    private JsonNode parse(byte[] body) {
        try {
            JsonNode value = reader.readTree(body);
            if (!value.isMissingNode()) {
                return value;
            }
        } catch (JacksonException ignored) {
            // A malformed body must not expose parser errors or user-provided data.
        }
        throw ApiException.badRequest("malformed_json", "The request body is not valid JSON.");
    }

    private static UUID operationId(String value) {
        UUID operation = TaskWrite.uuid(value);
        if (operation == null) {
            throw ApiException.badRequest("invalid_idempotency_key", "Idempotency-Key must be a UUID.");
        }
        return operation;
    }

    private static UUID targetId(String value) {
        UUID target = TaskWrite.uuid(value);
        if (target == null) {
            throw ApiException.badRequest("invalid_task_id", "Task ID must be a UUID.");
        }
        return target;
    }

    private static ResponseEntity<byte[]> response(TaskMutationService.Result result) {
        return ResponseEntity.status(result.status()).contentType(MediaType.APPLICATION_JSON).body(result.body());
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    record TaskPage(List<TaskView> items, @JsonProperty("next_page") String nextPage) { }
}
