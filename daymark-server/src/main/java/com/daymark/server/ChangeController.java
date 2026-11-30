package com.daymark.server;

import com.fasterxml.jackson.annotation.JsonProperty;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.UUID;

@RestController
class ChangeController {
    static final String CHANGES_PATH = "/api/v1/changes";

    private final PostgresTaskRepository repository;
    private final PageTokens tokens;
    private final JsonMapper json;

    ChangeController(PostgresTaskRepository repository, PageTokens tokens, JsonMapper json) {
        this.repository = repository;
        this.tokens = tokens;
        this.json = json;
    }

    @GetMapping(CHANGES_PATH)
    ChangePage list(@AuthenticationPrincipal Jwt jwt, @RequestParam(name = "after", required = false) String after,
                    @RequestParam(name = "limit", required = false) String limit) {
        UUID account = ServerConfiguration.requireAccount(jwt);
        int count = TaskQueryService.pageSize(limit);
        long boundary = decode(after, account);
        List<PostgresTaskRepository.Event> rows = repository.findEventsAfter(account, boundary, count + 1);
        boolean more = rows.size() > count;
        List<PostgresTaskRepository.Event> page = more ? rows.subList(0, count) : rows;
        String cursor = page.isEmpty() && after != null ? after
                : tokens.issueChange(account, page.isEmpty() ? boundary : page.getLast().version());
        return new ChangePage(page.stream()
                .map(row -> new ChangeEvent(Long.toString(row.version()), json.readTree(row.changesJson()))).toList(),
                cursor, more);
    }

    private long decode(String token, UUID account) {
        try {
            return token == null ? 0 : tokens.readChange(token, account);
        } catch (PageTokens.InvalidPageException ex) {
            throw ApiException.badRequest("invalid_cursor", "Change cursor is invalid.");
        }
    }

    record ChangePage(List<ChangeEvent> events, @JsonProperty("next_cursor") String nextCursor,
                      @JsonProperty("has_more") boolean hasMore) { }

    record ChangeEvent(String version, JsonNode changes) { }
}
