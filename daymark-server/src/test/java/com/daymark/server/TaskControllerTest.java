package com.daymark.server;

import com.daymark.domain.Priority;
import com.daymark.domain.Recurrence;
import com.daymark.domain.SyncLimits;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

import static com.daymark.server.TaskController.TASKS_PATH;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = TaskController.class, properties = {
        "daymark.cursors.active-key-id=test",
        "daymark.cursors.keys.test=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
})
@Import({TaskQueryService.class, ServerConfiguration.class, TaskControllerTest.Fixtures.class})
class TaskControllerTest {
    @MockitoBean
    private TaskMutationService mutationService;
    private static final UUID FIRST_ACCOUNT = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
    private static final UUID SECOND_ACCOUNT = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb");
    private static final UUID EMPTY_ACCOUNT = UUID.fromString("cccccccc-cccc-cccc-cccc-cccccccccccc");
    private static final UUID FIRST_TASK = new UUID(0, 1);
    private static final UUID COMPLETED_TASK = UUID.fromString("80000000-0000-0000-0000-000000000002");
    private static final LocalDateTime CREATED = LocalDateTime.parse("2026-11-28T09:00:00");
    private static final Instant UPDATED = Instant.parse("2026-11-28T14:00:05Z");
    private static final String AUTH_ERROR = """
            {"code":"unauthorized","message":"Authentication required."}
            """;

    @Autowired
    private MockMvc mvc;

    @Autowired
    private PageTokens tokens;

    @Test
    void rejectsMissingAndInvalidCredentials() throws Exception {
        assertUnauthorized(mvc.perform(get(TASKS_PATH)));
        assertUnauthorized(mvc.perform(get(TASKS_PATH).header(HttpHeaders.AUTHORIZATION, "Bearer invalid")));
    }

    @Test
    void rejectsMissingAndMalformedAccountSubjects() throws Exception {
        assertUnauthorized(mvc.perform(get(TASKS_PATH)
                .with(jwt().jwt(token -> token.claims(claims -> claims.remove("sub"))))));
        for (String subject : List.of("bad", "AAAAAAAA-AAAA-AAAA-AAAA-AAAAAAAAAAAA", "1-1-1-1-1")) {
            assertUnauthorized(mvc.perform(get(TASKS_PATH).with(jwt().jwt(token -> token.subject(subject)))));
        }
    }

    @Test
    void returnsTheExactListShapeInUuidOrderWithCompletedTasksAndWithoutTombstones() throws Exception {
        mvc.perform(get(TASKS_PATH).with(account(FIRST_ACCOUNT)))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(content().json("""
                        {
                          "items": [
                            {
                              "id": "00000000-0000-0000-0000-000000000001",
                              "title": "Draft outline",
                              "description": null,
                              "due_date": null,
                              "priority": "MEDIUM",
                              "recurrence": "NONE",
                              "done": false,
                              "created_at": "2026-11-28T09:00:00",
                              "updated_at": "2026-11-28T14:00:05Z",
                              "deleted_at": null,
                              "version": "9223372036854775807"
                            },
                            {
                              "id": "80000000-0000-0000-0000-000000000002",
                              "title": "Completed task",
                              "description": "Review notes",
                              "due_date": "2026-12-01",
                              "priority": "HIGH",
                              "recurrence": "WEEKLY",
                              "done": true,
                              "created_at": "2026-11-28T09:00:00",
                              "updated_at": "2026-11-28T14:00:05Z",
                              "deleted_at": null,
                              "version": "42"
                            }
                          ],
                          "next_page": null
                        }
                        """, JsonCompareMode.STRICT));
    }

    @Test
    void scopesOverlappingTaskIdsToTheAuthenticatedAccount() throws Exception {
        mvc.perform(get(TASKS_PATH).with(account(SECOND_ACCOUNT)).param("limit", "1")
                        .param("account_id", FIRST_ACCOUNT.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items", hasSize(1)))
                .andExpect(jsonPath("$.items[0].id").value(FIRST_TASK.toString()))
                .andExpect(jsonPath("$.items[0].title").value("Second account task 1"));
    }

    @Test
    void resumesAfterTheLastUuidWithoutRepeatingIt() throws Exception {
        String firstPage = mvc.perform(get(TASKS_PATH).with(account(FIRST_ACCOUNT)).param("limit", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items", hasSize(1)))
                .andExpect(jsonPath("$.items[0].id").value(FIRST_TASK.toString()))
                .andReturn().getResponse().getContentAsString();
        String token = JsonPath.read(firstPage, "$.next_page");

        mvc.perform(get(TASKS_PATH).with(account(FIRST_ACCOUNT)).param("limit", "1").param("page", token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items", hasSize(1)))
                .andExpect(jsonPath("$.items[0].id").value(COMPLETED_TASK.toString()))
                .andExpect(jsonPath("$.next_page").value(nullValue()));
    }

    @Test
    void rejectsTamperingAndCrossEndpointOrAccountReuse() throws Exception {
        String valid = tokens.issue(FIRST_ACCOUNT, TASKS_PATH, FIRST_TASK);
        String tampered = (valid.charAt(0) == 'A' ? 'B' : 'A') + valid.substring(1);
        String signedForAnotherEndpoint = tokens.issue(FIRST_ACCOUNT, "/api/v1/changes", FIRST_TASK);
        for (String invalid : List.of("", "bad", tampered, valid + "=", signedForAnotherEndpoint)) {
            assertInvalidPage(FIRST_ACCOUNT, invalid);
        }
        assertInvalidPage(SECOND_ACCOUNT, valid);
        assertInvalidPage(FIRST_ACCOUNT, PageTokensTest.otherTokens().issue(FIRST_ACCOUNT, TASKS_PATH, FIRST_TASK));
    }

    @Test
    void appliesDefaultAndMaximumPageSizes() throws Exception {
        mvc.perform(get(TASKS_PATH).with(account(SECOND_ACCOUNT)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items", hasSize(50)))
                .andExpect(jsonPath("$.next_page").isString());
        mvc.perform(get(TASKS_PATH).with(account(SECOND_ACCOUNT)).param("limit", "200"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items", hasSize(200)))
                .andExpect(jsonPath("$.next_page").isString());
    }

    @Test
    void returnsAnExplicitlyEmptyLastPage() throws Exception {
        mvc.perform(get(TASKS_PATH).with(account(EMPTY_ACCOUNT)))
                .andExpect(status().isOk())
                .andExpect(content().json("""
                        {"items":[],"next_page":null}
                        """, JsonCompareMode.STRICT));
    }

    @Test
    void rejectsInvalidLimits() throws Exception {
        for (String invalid : List.of("", "0", "-1", "201", "1.5", "abc", "999999999999999999999")) {
            mvc.perform(get(TASKS_PATH).with(account(FIRST_ACCOUNT)).param("limit", invalid))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("invalid_limit"))
                    .andExpect(jsonPath("$.message").isString());
        }
    }

    @Test
    void rejectsOversizedCreateAndUpdateRequestsBeforeMutationService() throws Exception {
        byte[] oversized = new byte[SyncLimits.MAX_REQUEST_BYTES + 1];
        java.util.Arrays.fill(oversized, (byte) ' ');
        mvc.perform(post(TASKS_PATH).with(account(FIRST_ACCOUNT))
                        .header(TaskController.IDEMPOTENCY_KEY, UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(oversized))
                .andExpect(status().isContentTooLarge())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.code").value("payload_too_large"))
                .andExpect(jsonPath("$.message").isString());
        mvc.perform(put(TASKS_PATH + "/" + FIRST_TASK).with(account(FIRST_ACCOUNT))
                        .header(TaskController.IDEMPOTENCY_KEY, UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(oversized))
                .andExpect(status().isContentTooLarge())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.code").value("payload_too_large"))
                .andExpect(jsonPath("$.message").isString());
        verifyNoInteractions(mutationService);
    }

    private void assertUnauthorized(ResultActions response) throws Exception {
        response.andExpect(status().isUnauthorized())
                .andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE, "Bearer"))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(content().json(AUTH_ERROR, JsonCompareMode.STRICT));
    }

    private void assertInvalidPage(UUID accountId, String token) throws Exception {
        mvc.perform(get(TASKS_PATH).with(account(accountId)).param("page", token))
                .andExpect(status().isBadRequest())
                .andExpect(content().json("""
                        {"code":"invalid_page","message":"Page token is invalid."}
                        """, JsonCompareMode.STRICT));
    }

    private static RequestPostProcessor account(UUID accountId) {
        return jwt().jwt(token -> token.subject(accountId.toString()));
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class Fixtures {
        @Bean
        @Primary
        TaskRepository fixtureRepository() {
            List<TaskEntry> entries = new ArrayList<>();
            entries.add(new TaskEntry(FIRST_ACCOUNT, COMPLETED_TASK, "Completed task", "Review notes",
                    LocalDate.parse("2026-12-01"), Priority.HIGH, Recurrence.WEEKLY, true, CREATED, UPDATED, null, 42));
            entries.add(new TaskEntry(FIRST_ACCOUNT, new UUID(0, 2), "Deleted task", null, null,
                    Priority.MEDIUM, Recurrence.NONE, false, CREATED, UPDATED, UPDATED, 43));
            entries.add(new TaskEntry(FIRST_ACCOUNT, FIRST_TASK, "Draft outline", null, null,
                    Priority.MEDIUM, Recurrence.NONE, false, CREATED, UPDATED, null, Long.MAX_VALUE));
            for (int i = 1; i <= 201; i++) {
                entries.add(new TaskEntry(SECOND_ACCOUNT, new UUID(0, i), "Second account task " + i, null, null,
                        Priority.MEDIUM, Recurrence.NONE, false, CREATED, UPDATED, null, i));
            }
            return (accountId, after, maximum) -> entries.stream()
                    .filter(entry -> entry.accountId().equals(accountId) && entry.deletedAt() == null)
                    .filter(entry -> after == null || entry.id().toString().compareTo(after.toString()) > 0)
                    .sorted(Comparator.comparing(entry -> entry.id().toString()))
                    .limit(maximum)
                    .toList();
        }
    }
}
