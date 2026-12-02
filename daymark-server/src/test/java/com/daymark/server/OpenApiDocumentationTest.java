package com.daymark.server;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration",
        "spring.flyway.enabled=false",
        "daymark.cursors.active-key-id=test",
        "daymark.cursors.keys.test=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
})
@AutoConfigureMockMvc
class OpenApiDocumentationTest {
    @MockitoBean
    private PostgresTaskRepository repository;

    @MockitoBean
    private AccountRepository accounts;

    @MockitoBean
    private DeviceGrantRepository deviceGrants;

    @Autowired
    private MockMvc mvc;

    @Autowired
    private JsonMapper json;

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    private RequestMappingHandlerMapping mappings;

    private JsonNode document;
    private JsonNode paths;
    private JsonNode schemas;

    @BeforeEach
    void readDocument() throws Exception {
        byte[] body = mvc.perform(get("/v3/api-docs"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andReturn().getResponse().getContentAsByteArray();
        document = json.readTree(body);
        paths = document.required("paths");
        schemas = document.at("/components/schemas");
    }

    @Test
    void exposesOnlyTheDocumentedOperationsAndDistinguishesAuthenticationSchemes() {
        assertThat(document.required("openapi").stringValue()).startsWith("3.1.");
        assertThat(document.at("/servers/0/url").stringValue()).isEqualTo("/");
        assertThat(paths.propertyNames()).containsExactlyInAnyOrder(
                "/api/v1/tasks", "/api/v1/tasks/{id}", "/api/v1/changes",
                "/api/v1/auth/github/device/sessions", "/api/v1/auth/github/device/sessions/{id}/poll",
                "/api/v1/auth/github/device/sessions/{id}",
                "/api/v1/auth/token", "/api/v1/auth/sign-out");
        assertThat(taskCollection().propertyNames()).containsExactlyInAnyOrder("get", "post");
        assertThat(taskItem().propertyNames()).containsExactlyInAnyOrder("put", "delete");
        assertThat(paths.required("/api/v1/changes").propertyNames()).containsExactly("get");
        var dataRoutes = mappings.getHandlerMethods().keySet().stream()
                .flatMap(mapping -> mapping.getPatternValues().stream().filter(path -> path.startsWith("/api/v1/"))
                        .flatMap(path -> mapping.getMethodsCondition().getMethods().stream()
                                .map(method -> method.name() + " " + path))).toList();
        assertThat(dataRoutes).containsExactlyInAnyOrder("GET /api/v1/tasks", "POST /api/v1/tasks",
                "PUT /api/v1/tasks/{id}", "DELETE /api/v1/tasks/{id}", "GET /api/v1/changes");

        JsonNode schemes = document.at("/components/securitySchemes");
        assertThat(schemes.at("/daymarkBearer/type").stringValue()).isEqualTo("http");
        assertThat(schemes.at("/daymarkBearer/scheme").stringValue()).isEqualTo("bearer");
        assertThat(schemes.at("/daymarkBearer/bearerFormat").stringValue()).isEqualTo("JWT");
        assertThat(schemes.at("/deviceSession/type").stringValue()).isEqualTo("apiKey");
        assertThat(schemes.at("/deviceSession/in").stringValue()).isEqualTo("header");
        assertThat(schemes.at("/deviceSession/name").stringValue()).isEqualTo(HttpHeaders.AUTHORIZATION);
        assertThat(schemes.at("/deviceSession/description").stringValue()).contains("DeviceSession <session_secret>");
        assertThat(schemes.at("/deviceGrant/type").stringValue()).isEqualTo("apiKey");
        assertThat(schemes.at("/deviceGrant/in").stringValue()).isEqualTo("header");
        assertThat(schemes.at("/deviceGrant/name").stringValue()).isEqualTo(HttpHeaders.AUTHORIZATION);
        assertThat(schemes.at("/deviceGrant/description").stringValue()).contains("DeviceGrant <refresh_token>");
        for (JsonNode operation : List.of(taskCollection().required("get"), taskCollection().required("post"),
                taskItem().required("put"), taskItem().required("delete"), changes())) {
            assertThat(operation.at("/security/0/daymarkBearer").isArray()).isTrue();
            assertResponse(operation, "401", "Error");
            assertThat(operation.at("/responses/401/headers/WWW-Authenticate/schema/const").stringValue()).isEqualTo("Bearer");
        }
    }

    @Test
    void describesStrictCreateAndReplacementBodiesAndRequiredOperationKeys() {
        JsonNode post = taskCollection().required("post");
        JsonNode put = taskItem().required("put");
        JsonNode delete = taskItem().required("delete");
        assertRequest(post, "CreateTask");
        assertRequest(put, "UpdateTask");
        assertThat(delete.has("requestBody")).isFalse();

        JsonNode create = schemas.required("CreateTask");
        JsonNode update = schemas.required("UpdateTask");
        assertThat(create.required("properties").propertyNames()).containsExactlyInAnyOrder(
                "id", "created_at", "title", "description", "due_date", "priority", "recurrence", "done");
        assertThat(strings(create.required("required"))).containsExactlyInAnyOrder("id", "title", "created_at");
        assertThat(update.required("properties").propertyNames()).containsExactlyInAnyOrder(
                "title", "description", "due_date", "priority", "recurrence", "done", "completion_local_date");
        assertThat(update.at("/properties/completion_local_date/description").stringValue())
                .contains("clamps", "UTC-12:00 to UTC+14:00", "Never stored");
        assertThat(strings(update.required("required"))).containsExactlyInAnyOrder(
                "title", "description", "due_date", "priority", "recurrence", "done");
        assertThat(create.required("additionalProperties").booleanValue()).isFalse();
        assertThat(update.required("additionalProperties").booleanValue()).isFalse();
        assertThat(create.at("/properties/created_at/description").stringValue()).contains("without an offset");
        assertThat(create.at("/properties/title/description").stringValue()).contains("100 UTF-16 code units");
        assertThat(create.at("/properties/priority/default").stringValue()).isEqualTo("MEDIUM");
        assertThat(create.at("/properties/recurrence/default").stringValue()).isEqualTo("NONE");
        assertThat(create.at("/properties/done/default").booleanValue()).isFalse();
        assertThat(create.at("/properties/priority/oneOf/1/type").stringValue()).isEqualTo("null");
        assertThat(update.at("/properties/description/oneOf/1/type").stringValue()).isEqualTo("null");
        assertThat(update.at("/properties/due_date/oneOf/1/type").stringValue()).isEqualTo("null");
        assertThat(update.at("/properties/due_date/description").stringValue())
                .contains("0001-01-01", "9999-12-31", "before the range check");
        assertThat(strings(update.at("/properties/priority/enum"))).containsExactlyInAnyOrder("LOW", "MEDIUM", "HIGH");
        assertThat(strings(update.at("/properties/recurrence/enum"))).containsExactlyInAnyOrder(
                "NONE", "DAILY", "WEEKLY", "MONTHLY");
        for (JsonNode operation : List.of(post, put, delete)) {
            JsonNode key = parameter(operation, "Idempotency-Key");
            assertThat(key.required("in").stringValue()).isEqualTo("header");
            assertThat(key.required("required").booleanValue()).isTrue();
            assertThat(key.at("/schema/format").stringValue()).isEqualTo("uuid");
            assertResponse(operation, "409", "Error");
            assertThat(operation.at("/responses/409/description").stringValue()).contains("idempotency_key_reused");
        }
        for (JsonNode operation : List.of(put, delete)) {
            JsonNode id = parameter(operation, "id");
            assertThat(id.required("in").stringValue()).isEqualTo("path");
            assertThat(id.required("required").booleanValue()).isTrue();
            assertThat(id.at("/schema/format").stringValue()).isEqualTo("uuid");
        }
    }

    @Test
    void describesTaskAndFeedResponsesIncludingLegacyDatesAndRetryableErrors() {
        assertResponse(taskCollection().required("get"), "200", "TaskPage");
        assertResponse(taskCollection().required("post"), "201", "Task");
        assertResponse(taskItem().required("put"), "200", "Task");
        assertResponse(taskItem().required("delete"), "200", "Tombstone");
        assertResponse(changes(), "200", "ChangePage");
        for (JsonNode read : List.of(taskCollection().required("get"), changes())) {
            JsonNode limit = parameter(read, "limit").required("schema");
            assertThat(limit.required("default").intValue()).isEqualTo(50);
            assertThat(limit.required("minimum").intValue()).isEqualTo(1);
            assertThat(limit.required("maximum").intValue()).isEqualTo(200);
            assertResponse(read, "400", "Error");
            assertResponse(read, "429", "Error");
            assertResponse(read, "503", "Error");
            assertThat(read.at("/responses/503/headers/Retry-After").isObject()).isTrue();
        }
        assertThat(parameter(taskCollection().required("get"), "page").required("description").stringValue())
                .contains("Opaque", "bound to this endpoint");
        assertThat(parameter(changes(), "after").required("description").stringValue())
                .contains("Opaque", "bound to this endpoint");
        assertThat(schemas.at("/TaskPage/properties/next_page/oneOf/1/type").stringValue()).isEqualTo("null");
        assertThat(strings(schemas.at("/Task/required"))).contains(
                "description", "due_date", "created_at", "updated_at", "deleted_at", "version");
        assertThat(schemas.at("/Task/properties/deleted_at/type").stringValue()).isEqualTo("null");
        assertThat(schemas.at("/Task/properties/version/type").stringValue()).isEqualTo("string");
        assertThat(schemas.at("/Task/properties/due_date/description").stringValue()).contains(
                "year zero", "+999999999-12-31", "-999999999-01-01");
        assertThat(strings(schemas.at("/Tombstone/required"))).containsExactlyInAnyOrder(
                "id", "updated_at", "deleted_at", "version");
        assertThat(strings(schemas.at("/ChangePage/required"))).containsExactlyInAnyOrder("events", "next_cursor", "has_more");
        assertThat(schemas.at("/ChangeEvent/properties/changes/minItems").intValue()).isEqualTo(1);
        assertThat(schemas.at("/ChangeEvent/properties/changes/items/oneOf/0/$ref").stringValue())
                .isEqualTo("#/components/schemas/UpsertChange");
        assertThat(schemas.at("/DeleteChange/properties/task/$ref").stringValue()).isEqualTo("#/components/schemas/Tombstone");
        assertThat(schemas.at("/UpsertChange/properties/kind/const").stringValue()).isEqualTo("upsert");

        assertResponse(taskItem().required("put"), "404", "Error");
        assertResponse(taskItem().required("delete"), "404", "Error");
        for (JsonNode write : List.of(taskCollection().required("post"), taskItem().required("put"))) {
            assertResponse(write, "413", "Error");
            assertResponse(write, "415", "Error");
            assertResponse(write, "422", "ValidationError");
        }
        assertThat(strings(schemas.at("/ValidationError/required"))).containsExactlyInAnyOrder("code", "message", "errors");
        assertThat(strings(schemas.at("/FieldError/required"))).containsExactlyInAnyOrder("field", "code", "message");
    }

    @Test
    void describesTheConditionalDeviceRoutesWithoutCredentialExamples() {
        JsonNode start = paths.required("/api/v1/auth/github/device/sessions").required("post");
        JsonNode poll = paths.required("/api/v1/auth/github/device/sessions/{id}/poll").required("post");
        JsonNode cancel = paths.required("/api/v1/auth/github/device/sessions/{id}").required("delete");
        assertThat(start.has("security")).isFalse();
        assertThat(start.required("description").stringValue()).contains("when GitHub device sign-in is enabled");
        assertResponse(start, "201", "DeviceSession");
        assertResponse(poll, "202", "DevicePending");
        assertResponse(poll, "200", "DeviceSignedIn");
        assertThat(cancel.at("/responses/204").has("content")).isFalse();
        assertThat(strings(schemas.at("/DeviceSession/required"))).containsExactlyInAnyOrder(
                "session_id", "session_secret", "user_code", "verification_uri", "expires_at", "poll_after_seconds");
        assertThat(strings(schemas.at("/DeviceSignedIn/required"))).containsExactlyInAnyOrder(
                "access_token", "token_type", "expires_in", "refresh_token", "account");
        assertThat(schemas.at("/DeviceSession/properties/poll_after_seconds/minimum").intValue()).isEqualTo(5);
        assertThat(schemas.at("/DevicePending/properties/poll_after_seconds/minimum").intValue()).isEqualTo(1);
        assertThat(schemas.at("/DeviceSession/properties/session_secret").has("example")).isFalse();
        assertThat(schemas.at("/DeviceSignedIn/properties/access_token").has("example")).isFalse();
        assertThat(schemas.at("/DeviceSignedIn/properties/refresh_token").has("example")).isFalse();
        for (JsonNode proof : List.of(poll, cancel)) {
            assertThat(proof.at("/security/0/deviceSession").isArray()).isTrue();
            assertResponse(proof, "401", "Error");
            assertResponse(proof, "410", "Error");
            assertThat(proof.at("/responses/401/headers/WWW-Authenticate/schema/const").stringValue())
                    .isEqualTo("DeviceSession");
            assertThat(proof.at("/responses/429/headers/Retry-After/required").booleanValue()).isTrue();
            assertThat(proof.at("/responses/429/headers/Retry-After/schema/type").stringValue()).isEqualTo("integer");
        }
        assertThat(cancel.at("/responses/204/headers/Cache-Control/schema/const").stringValue()).isEqualTo("no-store");

        JsonNode token = paths.required("/api/v1/auth/token").required("post");
        JsonNode signOut = paths.required("/api/v1/auth/sign-out").required("post");
        assertResponse(token, "200", "DeviceSignedIn");
        assertThat(signOut.at("/responses/204").has("content")).isFalse();
        assertThat(signOut.at("/responses/204/headers/Cache-Control/schema/const").stringValue()).isEqualTo("no-store");
        for (JsonNode grantRoute : List.of(token, signOut)) {
            assertThat(grantRoute.at("/security/0/deviceGrant").isArray()).isTrue();
            assertResponse(grantRoute, "401", "Error");
            assertThat(grantRoute.at("/responses/401/headers/WWW-Authenticate/schema/const").stringValue())
                    .isEqualTo("DeviceGrant");
            assertThat(grantRoute.at("/responses/429/headers/Retry-After/required").booleanValue()).isTrue();
        }
    }

    @Test
    void servesSwaggerAssetsAnonymouslyAndKeepsAllDataRoutesProtected() throws Exception {
        mvc.perform(get("/swagger-ui.html")).andExpect(status().isFound())
                .andExpect(redirectedUrl("/swagger-ui/index.html"));
        mvc.perform(get("/swagger-ui/index.html")).andExpect(status().isOk())
                .andExpect(content().string(containsString("Swagger UI")));
        for (String asset : List.of("index.css", "swagger-ui.css", "swagger-initializer.js", "swagger-ui-bundle.js",
                "swagger-ui-standalone-preset.js", "favicon-16x16.png", "favicon-32x32.png")) {
            mvc.perform(get("/swagger-ui/" + asset)).andExpect(status().isOk());
        }
        mvc.perform(get("/v3/api-docs/swagger-config")).andExpect(status().isOk())
                .andExpect(content().string(containsString("\"url\":\"/v3/api-docs\"")));
        for (String path : List.of("/v3/api-docs.yaml", "/swagger-ui/oauth2-redirect.html", "/swagger-ui/swagger-ui.js",
                "/actuator", "/webjars/swagger-ui/index.html")) {
            mvc.perform(get(path)).andExpect(status().isUnauthorized());
        }
        mvc.perform(post("/v3/api-docs").with(csrf())).andExpect(status().isUnauthorized());

        for (var request : List.of(get("/api/v1/tasks"), post("/api/v1/tasks").contentType(MediaType.APPLICATION_JSON),
                put("/api/v1/tasks/00000000-0000-0000-0000-000000000001").contentType(MediaType.APPLICATION_JSON),
                delete("/api/v1/tasks/00000000-0000-0000-0000-000000000001"), get("/api/v1/changes"),
                get("/api/v1/tasks").header(HttpHeaders.AUTHORIZATION, "Bearer invalid"))) {
            mvc.perform(request).andExpect(status().isUnauthorized())
                    .andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE, "Bearer"))
                    .andExpect(content().json("""
                            {"code":"unauthorized","message":"Authentication required."}
                            """));
        }
        verifyNoInteractions(repository, accounts);
    }

    private JsonNode taskCollection() {
        return paths.required("/api/v1/tasks");
    }

    private JsonNode taskItem() {
        return paths.required("/api/v1/tasks/{id}");
    }

    private JsonNode changes() {
        return paths.required("/api/v1/changes").required("get");
    }

    private static List<String> strings(JsonNode array) {
        return array.valueStream().map(JsonNode::stringValue).toList();
    }

    private static JsonNode parameter(JsonNode operation, String name) {
        return operation.required("parameters").valueStream()
                .filter(parameter -> parameter.required("name").stringValue().equals(name)).findFirst().orElseThrow();
    }

    private static void assertRequest(JsonNode operation, String schema) {
        assertThat(operation.at("/requestBody/required").booleanValue()).isTrue();
        assertThat(operation.at("/requestBody/content/application~1json/schema/$ref").stringValue())
                .isEqualTo("#/components/schemas/" + schema);
    }

    private static void assertResponse(JsonNode operation, String status, String schema) {
        assertThat(operation.at("/responses/" + status + "/content/application~1json/schema/$ref").stringValue())
                .isEqualTo("#/components/schemas/" + schema);
    }
}
