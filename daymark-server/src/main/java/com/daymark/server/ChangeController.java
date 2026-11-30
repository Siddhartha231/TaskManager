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

@RestController
class ChangeController {
    static final String CHANGES_PATH = ChangeQueryService.CHANGES_PATH;

    private final ChangeQueryService queryService;
    private final JsonMapper json;

    ChangeController(ChangeQueryService queryService, JsonMapper json) {
        this.queryService = queryService;
        this.json = json;
    }

    @GetMapping(CHANGES_PATH)
    ChangePage list(@AuthenticationPrincipal Jwt jwt, @RequestParam(name = "after", required = false) String after,
                    @RequestParam(name = "limit", required = false) String limit) {
        ChangeQueryService.Page page;
        try {
            page = queryService.list(ServerConfiguration.requireAccount(jwt), limit, after);
        } catch (ChangeQueryService.InvalidCursorException ex) {
            throw ApiException.badRequest("invalid_cursor", "Change cursor is invalid.");
        }
        return new ChangePage(page.events().stream()
                .map(row -> new ChangeEvent(Long.toString(row.version()), json.readTree(row.changesJson()))).toList(),
                page.nextCursor(), page.hasMore());
    }

    record ChangePage(List<ChangeEvent> events, @JsonProperty("next_cursor") String nextCursor,
                      @JsonProperty("has_more") boolean hasMore) { }

    record ChangeEvent(String version, JsonNode changes) { }
}
