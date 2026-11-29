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
    static final String TASKS_PATH = "/api/v1/tasks";
    private static final int DEFAULT_LIMIT = 50;
    private static final int MAXIMUM_LIMIT = 200;
    private final TaskRepository repository;
    private final PageTokens tokens;

    TaskController(TaskRepository repository, PageTokens tokens) {
        this.repository = repository;
        this.tokens = tokens;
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
        int count;
        try {
            count = limit == null ? DEFAULT_LIMIT : Integer.parseInt(limit);
        } catch (NumberFormatException ex) {
            return invalidLimit();
        }
        if (count < 1 || count > MAXIMUM_LIMIT) {
            return invalidLimit();
        }
        UUID after = page == null ? null : tokens.read(page, account, TASKS_PATH);
        List<TaskEntry> rows = repository.findLiveAfter(account, after, count + 1);
        boolean more = rows.size() > count;
        List<TaskEntry> visible = more ? rows.subList(0, count) : rows;
        String next = more ? tokens.issue(account, TASKS_PATH, visible.getLast().id()) : null;
        return ResponseEntity.ok(new TaskPage(visible.stream().map(TaskView::from).toList(), next));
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

    private ResponseEntity<ApiError> invalidLimit() {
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
