package com.daymark.server;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimNames;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.UUID;

@RestController
class TaskController {
    static final String TASKS_PATH = TaskQueryService.TASKS_PATH;
    private final TaskQueryService queryService;

    TaskController(TaskQueryService queryService) {
        this.queryService = queryService;
    }

    @GetMapping(TASKS_PATH)
    ResponseEntity<?> list(@AuthenticationPrincipal Jwt jwt,
                           @RequestParam(name = "limit", required = false) String limit,
                           @RequestParam(name = "page", required = false) String page) {
        UUID account = accountId(jwt);
        if (account == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .header(HttpHeaders.WWW_AUTHENTICATE, "Bearer")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(ApiError.UNAUTHORIZED);
        }
        TaskQueryService.Page result = queryService.list(account, limit, page);
        return ResponseEntity.ok(new TaskPage(result.items().stream().map(TaskView::from).toList(), result.nextPage()));
    }

    private UUID accountId(Jwt jwt) {
        if (jwt == null || !(jwt.getClaims().get(JwtClaimNames.SUB) instanceof String subject)) {
            return null;
        }
        try {
            UUID account = UUID.fromString(subject);
            return account.toString().equals(subject) ? account : null;
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    @ExceptionHandler(TaskQueryService.InvalidLimitException.class)
    ResponseEntity<ApiError> invalidLimit() {
        return ResponseEntity.badRequest().body(new ApiError("invalid_limit", "Limit must be an integer from 1 to 200."));
    }

    @ExceptionHandler(PageTokens.InvalidPageException.class)
    ResponseEntity<ApiError> invalidPage() {
        return ResponseEntity.badRequest().body(new ApiError("invalid_page", "Page token is invalid."));
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    record TaskPage(List<TaskView> items, @JsonProperty("next_page") String nextPage) { }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    record TaskView(String id, String title, String description, @JsonProperty("due_date") String dueDate,
                    String priority, String recurrence, boolean done,
                    @JsonProperty("created_at") String createdAt, @JsonProperty("updated_at") String updatedAt,
                    @JsonProperty("deleted_at") String deletedAt, String version) {
        static TaskView from(TaskEntry task) {
            return new TaskView(task.id().toString(), task.title(), task.description(),
                    task.dueDate() == null ? null : task.dueDate().toString(), task.priority().name(),
                    task.recurrence().name(), task.done(), DateTimeFormatter.ISO_LOCAL_DATE_TIME.format(task.createdAt()),
                    task.updatedAt().toString(),
                    null, Long.toString(task.version()));
        }
    }
}
