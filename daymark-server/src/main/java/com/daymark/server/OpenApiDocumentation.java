package com.daymark.server;

import io.swagger.v3.oas.models.Operation;
import io.swagger.v3.oas.models.PathItem;
import io.swagger.v3.oas.models.Paths;
import io.swagger.v3.oas.models.headers.Header;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.media.Content;
import io.swagger.v3.oas.models.media.IntegerSchema;
import io.swagger.v3.oas.models.media.MediaType;
import io.swagger.v3.oas.models.media.StringSchema;
import io.swagger.v3.oas.models.parameters.HeaderParameter;
import io.swagger.v3.oas.models.parameters.Parameter;
import io.swagger.v3.oas.models.parameters.PathParameter;
import io.swagger.v3.oas.models.parameters.QueryParameter;
import io.swagger.v3.oas.models.parameters.RequestBody;
import io.swagger.v3.oas.models.responses.ApiResponse;
import io.swagger.v3.oas.models.responses.ApiResponses;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.security.SecurityScheme;
import io.swagger.v3.oas.models.servers.Server;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;

import java.math.BigDecimal;
import java.util.List;

import static com.daymark.server.OpenApiSchemas.ref;
import static com.daymark.server.OpenApiSchemas.uuid;

@Configuration(proxyBeanMethods = false)
class OpenApiDocumentation {
    static final String[] PUBLIC_RESOURCES = {
            "/v3/api-docs", "/v3/api-docs/swagger-config", "/swagger-ui.html", "/swagger-ui/index.html",
            "/swagger-ui/index.css", "/swagger-ui/swagger-ui.css", "/swagger-ui/swagger-ui-bundle.js",
            "/swagger-ui/swagger-ui-standalone-preset.js", "/swagger-ui/swagger-initializer.js",
            "/swagger-ui/favicon-16x16.png", "/swagger-ui/favicon-32x32.png"
    };

    private static final String BEARER = "daymarkBearer";
    private static final String DEVICE = "deviceSession";
    private static final String DEVICE_GRANT = "deviceGrant";
    private static final String CONFLICT_KEY = "idempotency_key_reused: this account used the key for a different method, target or normalized payload.";
    private static final String DEVICE_REQUEST = " Send an empty body. Available when GitHub device sign-in is enabled. "
            + "Requests with an Origin header are rejected. Use the Daymark desktop client for sign-in.";

    @Bean
    OpenApiCustomizer daymarkContract() {
        return api -> {
            api.setInfo(new Info().title("Daymark API").version("v1").description("""
                    Task browsing, synchronization and GitHub device sign-in. All task and change operations
                    are scoped to the authenticated Daymark account. The change feed is the source for initial
                    replication and subsequent pulls.
                    """));
            api.setServers(List.of(new Server().url("/")));
            api.setComponents(OpenApiSchemas.components()
                    .addSecuritySchemes(BEARER, new SecurityScheme().type(SecurityScheme.Type.HTTP)
                            .scheme("bearer").bearerFormat("JWT")
                            .description("Use the Daymark RS256 access token returned by device sign-in."))
                    .addSecuritySchemes(DEVICE, new SecurityScheme().type(SecurityScheme.Type.APIKEY)
                            .in(SecurityScheme.In.HEADER).name(HttpHeaders.AUTHORIZATION)
                            .description("Supply the complete header value: DeviceSession <session_secret>."))
                    .addSecuritySchemes(DEVICE_GRANT, new SecurityScheme().type(SecurityScheme.Type.APIKEY)
                            .in(SecurityScheme.In.HEADER).name(HttpHeaders.AUTHORIZATION)
                            .description("Supply the complete header value: DeviceGrant <refresh_token>.")));
            // Replace inferred byte arrays and generic trees with the approved wire schemas. Describe
            // the device routes even on a development server where sign-in is disabled.
            api.setPaths(new Paths()
                    .addPathItem(TaskController.TASKS_PATH, new PathItem().get(listTasks()).post(createTask()))
                    .addPathItem(TaskController.TASK_PATH, new PathItem().put(updateTask()).delete(deleteTask()))
                    .addPathItem(ChangeController.CHANGES_PATH, new PathItem().get(listChanges()))
                    .addPathItem(DeviceLoginController.SESSIONS, new PathItem().post(startDeviceLogin()))
                    .addPathItem(DeviceLoginController.POLL, new PathItem().post(pollDeviceLogin()))
                    .addPathItem(DeviceLoginController.SESSION, new PathItem().delete(cancelDeviceLogin()))
                    .addPathItem(DeviceGrantController.TOKEN, new PathItem().post(refreshDeviceGrant()))
                    .addPathItem(DeviceGrantController.SIGN_OUT, new PathItem().post(signOutDeviceGrant())));
        };
    }

    private static Operation listTasks() {
        return taskOperation("listTasks", "Tasks", "List live tasks", """
                Includes completed tasks and omits tombstones. UUIDs are sorted in ascending order.
                Omit page on the first request. Browsing resumes after the last UUID of the previous page
                and concurrent writes can affect later pages.
                """)
                .addParametersItem(limit())
                .addParametersItem(new QueryParameter().name("page").schema(new StringSchema())
                        .description("Opaque next_page from this account's previous task list page. Integrity-protected and bound to this endpoint."))
                .responses(taskResponses("200", "TaskPage", "The account's current page of live tasks.",
                        "invalid_limit or invalid_page, including tampered, cross-account or wrong-endpoint tokens."));
    }

    private static Operation createTask() {
        return mutation("createTask", "Create a task", """
                Use a client-generated task UUID and preserve historical creation time. An already-done
                create does not create a recurring successor. Send a JSON object with unique keys. Server-owned
                fields, including ownership, version and authoritative timestamps, are rejected.
                """)
                .requestBody(jsonBody("CreateTask"))
                .responses(writeBodyErrors(taskResponses("201", "Task", "Full stored task.",
                        "invalid_idempotency_key or malformed_json, including duplicate keys or trailing JSON."))
                        .addApiResponse("409", json("Error", "task_exists or task_deleted if the UUID is already in use. "
                                + CONFLICT_KEY)));
    }

    private static Operation updateTask() {
        return mutation("updateTask", "Replace a task's editable fields", """
                Supply all six editable fields as unique JSON keys. Task identity and creation history
                are immutable. Whole-task updates to a live task follow server commit order. Completing an
                undone recurring task can create one deterministic UUIDv5 successor using today's date in
                UTC. Both tasks appear in one change event. An out-of-range successor rolls back the write
                and returns 422 validation_failed with the due_date field code out_of_range.
                """)
                .addParametersItem(id("UUID of the task to replace."))
                .requestBody(jsonBody("UpdateTask"))
                .responses(writeBodyErrors(taskResponses("200", "Task", "Full stored task.",
                        "invalid_task_id, invalid_idempotency_key or malformed_json, including duplicate keys or trailing JSON."))
                        .addApiResponse("404", missingTask())
                        .addApiResponse("409", json("Error", "task_deleted for an owned tombstone. A successor identity "
                                + "collision returns task_exists or task_deleted. " + CONFLICT_KEY)));
    }

    private static Operation deleteTask() {
        return mutation("deleteTask", "Delete a task", """
                Send an empty body. Successful deletion leaves a tombstone and prevents a stale edit or
                create from resurrecting the task. A fresh operation on an existing tombstone returns it
                without emitting another change.
                """)
                .addParametersItem(id("UUID of the task to delete."))
                .responses(taskResponses("200", "Tombstone", "The stored tombstone.",
                        "invalid_task_id, invalid_idempotency_key or unexpected_body.")
                        .addApiResponse("404", missingTask())
                        .addApiResponse("409", json("Error", CONFLICT_KEY)));
    }

    private static Operation listChanges() {
        return taskOperation("listChanges", "Synchronization", "Pull committed task changes", """
                Omit after to replay from zero. Events are ordered by the account's increasing change number
                and contain historical task snapshots or tombstones. The limit counts events, so a recurring
                parent and successor stay together even at limit 1. An empty poll keeps the input cursor, or
                returns an account-bound zero cursor on the first pull. Persist the new cursor with the applied
                changes. Push acknowledgments, timestamps and version strings never advance the pull cursor.
                """)
                .addParametersItem(limit())
                .addParametersItem(new QueryParameter().name("after").schema(new StringSchema())
                        .description("Opaque next_cursor from this account's previous pull. Integrity-protected and bound to this endpoint."))
                .responses(taskResponses("200", "ChangePage", "Page of committed events.",
                        "invalid_limit or invalid_cursor, including tampered, cross-account or wrong-endpoint tokens."));
    }

    private static Operation startDeviceLogin() {
        return deviceOperation("startDeviceLogin", "Start GitHub device sign-in",
                "Show the returned user code and GitHub verification URI to the user." + DEVICE_REQUEST)
                .responses(deviceResponses("browser_origin_denied: use the desktop client.")
                        .addApiResponse("201", noStore(json("DeviceSession", "New device sign-in attempt.")))
                        .addApiResponse("502", noStore(json("Error", "restart_required: start a fresh attempt.")))
                        .addApiResponse("503", deviceRetryable("temporarily_unavailable: wait before retrying.")));
    }

    private static Operation pollDeviceLogin() {
        return deviceProof("pollDeviceLogin", "Poll GitHub device sign-in", """
                Poll after the advertised interval. A 200 response returns a Daymark token once.
                A lost successful response or a server restart requires a new sign-in attempt.
                """ + DEVICE_REQUEST)
                .responses(deviceProofResponses("browser_origin_denied or account_not_allowed.",
                        "login_expired, login_denied, login_cancelled, login_consumed or login_failed")
                        .addApiResponse("200", noStore(json("DeviceSignedIn", "Sign-in complete.")))
                        .addApiResponse("202", noStore(json("DevicePending", "Waiting for GitHub authorization.")))
                        .addApiResponse("502", noStore(json("Error", "restart_required or sign_in_interrupted: start a fresh attempt.")))
                        .addApiResponse("503", deviceRetryable("temporarily_unavailable: wait and retry while the attempt is valid.")));
    }

    private static Operation cancelDeviceLogin() {
        return deviceProof("cancelDeviceLogin", "Cancel GitHub device sign-in",
                "A repeat cancellation of the same recently cancelled attempt also succeeds." + DEVICE_REQUEST)
                .responses(deviceProofResponses("browser_origin_denied: use the desktop client.",
                        "login_expired, login_denied, login_consumed or login_failed")
                        .addApiResponse("204", noStore(new ApiResponse().description("Cancelled. No response body."))));
    }

    private static Operation refreshDeviceGrant() {
        return deviceOperation("refreshDeviceGrant", "Renew access token with a rotating device grant", """
                Rotates the presented device grant and issues a fresh Daymark access token and successor grant.
                A lost-response retry within 60 seconds while the successor is still unused mints a fresh
                successor once and revokes the unused one. Other reuse revokes the grant family.
                """ + DEVICE_REQUEST)
                .addSecurityItem(new SecurityRequirement().addList(DEVICE_GRANT))
                .responses(grantResponses("browser_origin_denied or account_not_allowed.")
                        .addApiResponse("200", noStore(json("DeviceSignedIn", "Access token renewed and grant rotated.")))
                        .addApiResponse("503", noStore(retryable("Grant storage temporarily unavailable (storage_unavailable). Back off and retry.")))
                        .addApiResponse("500", noStore(json("Error", "token_error or storage_error."))));
    }

    private static Operation signOutDeviceGrant() {
        return deviceOperation("signOutDeviceGrant", "Revoke a device grant family", """
                Revokes the grant family associated with the presented device grant. Idempotent for already-revoked
                and unknown grants.
                """ + DEVICE_REQUEST)
                .addSecurityItem(new SecurityRequirement().addList(DEVICE_GRANT))
                .responses(grantResponses("browser_origin_denied: use the desktop client.")
                        .addApiResponse("204", noStore(new ApiResponse().description("Signed out. No response body.")))
                        .addApiResponse("503", noStore(retryable("Grant storage temporarily unavailable (storage_unavailable). Back off and retry.")))
                        .addApiResponse("500", noStore(json("Error", "storage_error."))));
    }

    private static ApiResponses grantResponses(String forbidden) {
        return new ApiResponses()
                .addApiResponse("400", noStore(json("Error", "unexpected_body or invalid_client_address.")))
                .addApiResponse("401", noStore(challenge("DeviceGrant", "invalid_grant: missing, malformed, revoked, reused or unknown device grant.")))
                .addApiResponse("403", noStore(json("Error", forbidden)))
                .addApiResponse("429", deviceRetryable("rate_limited: wait at least the time in Retry-After."));
    }

    private static Operation taskOperation(String operationId, String tag, String summary, String description) {
        return new Operation().operationId(operationId).addTagsItem(tag).summary(summary).description(description)
                .addSecurityItem(new SecurityRequirement().addList(BEARER));
    }

    private static Operation mutation(String operationId, String summary, String description) {
        return taskOperation(operationId, "Tasks", summary, description + """
                An identical normalized retry preserves the original status and response, even after deletion.
                Retry a lost response or transient failure with the same operation UUID and payload.
                """)
                .addParametersItem(new HeaderParameter().name(TaskController.IDEMPOTENCY_KEY).required(true).schema(uuid())
                        .description("Separate account-scoped operation UUID. Formatting and JSON member order have no effect on replay."));
    }

    private static Operation deviceOperation(String operationId, String summary, String description) {
        return new Operation().operationId(operationId).addTagsItem("GitHub device sign-in")
                .summary(summary).description(description);
    }

    private static Operation deviceProof(String operationId, String summary, String description) {
        return deviceOperation(operationId, summary, description)
                .addSecurityItem(new SecurityRequirement().addList(DEVICE))
                .addParametersItem(id("UUID returned when starting the device session."));
    }

    private static ApiResponses taskResponses(String success, String schema, String result, String invalid) {
        return new ApiResponses()
                .addApiResponse(success, json(schema, result))
                .addApiResponse("400", json("Error", invalid))
                .addApiResponse("401", challenge("Bearer", "unauthorized: missing, invalid or expired Daymark token."))
                .addApiResponse("429", retryable("If rate-limited, back off and honor Retry-After when supplied."))
                .addApiResponse("503", retryable("Task storage temporarily unavailable (storage_unavailable). Back off and retry."))
                .addApiResponse("500", json("Error", "storage_error: the storage operation failed."));
    }

    private static ApiResponses writeBodyErrors(ApiResponses responses) {
        return responses.addApiResponse("413", json("Error", "payload_too_large: request body exceeds the 2 MiB limit."))
                .addApiResponse("415", json("Error", "unsupported_media_type: send application/json."))
                .addApiResponse("422", json("ValidationError", "validation_failed: well-formed JSON violates the task write rules."));
    }

    private static ApiResponses deviceResponses(String forbidden) {
        return new ApiResponses()
                .addApiResponse("400", noStore(json("Error", "unexpected_body or invalid_client_address.")))
                .addApiResponse("403", noStore(json("Error", forbidden)))
                .addApiResponse("429", deviceRetryable("poll_limited: wait at least the time in Retry-After."));
    }

    private static ApiResponses deviceProofResponses(String forbidden, String terminalCodes) {
        return deviceResponses(forbidden)
                .addApiResponse("401", noStore(challenge("DeviceSession", "invalid_login_session: unknown ID or missing or incorrect proof.")))
                .addApiResponse("410", noStore(json("Error", "The attempt ended: " + terminalCodes + ". Start a fresh attempt.")));
    }

    private static ApiResponse missingTask() {
        return json("Error", "task_not_found: unknown and foreign tasks are indistinguishable.");
    }

    private static ApiResponse challenge(String scheme, String description) {
        return json("Error", description).addHeaderObject(HttpHeaders.WWW_AUTHENTICATE,
                new Header().required(true).schema(new StringSchema()._const(scheme)));
    }

    private static ApiResponse retryable(String description) {
        return json("Error", description).addHeaderObject(HttpHeaders.RETRY_AFTER,
                new Header().description("Wait before retrying.").schema(new StringSchema()));
    }

    private static ApiResponse deviceRetryable(String description) {
        return noStore(json("Error", description).addHeaderObject(HttpHeaders.RETRY_AFTER, new Header().required(true)
                .description("Minimum seconds before retrying.").schema(new IntegerSchema().minimum(BigDecimal.ONE))));
    }

    private static ApiResponse noStore(ApiResponse response) {
        return response.addHeaderObject(HttpHeaders.CACHE_CONTROL,
                new Header().required(true).schema(new StringSchema()._const("no-store")));
    }

    private static ApiResponse json(String schema, String description) {
        return new ApiResponse().description(description).content(content(schema));
    }

    private static RequestBody jsonBody(String schema) {
        return new RequestBody().required(true).content(content(schema));
    }

    private static Content content(String schema) {
        return new Content().addMediaType("application/json", new MediaType().schema(ref(schema)));
    }

    private static Parameter limit() {
        var limit = new IntegerSchema()._default(50).minimum(BigDecimal.ONE).maximum(BigDecimal.valueOf(200));
        return new QueryParameter().name("limit").schema(limit);
    }

    private static Parameter id(String description) {
        return new PathParameter().name("id").required(true).description(description).schema(uuid());
    }
}
