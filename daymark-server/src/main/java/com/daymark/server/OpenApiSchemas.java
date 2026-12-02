package com.daymark.server;

import com.daymark.domain.Priority;
import com.daymark.domain.Recurrence;
import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.media.ArraySchema;
import io.swagger.v3.oas.models.media.BooleanSchema;
import io.swagger.v3.oas.models.media.IntegerSchema;
import io.swagger.v3.oas.models.media.ObjectSchema;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.media.StringSchema;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

final class OpenApiSchemas {
    private OpenApiSchemas() { }

    static Components components() {
        var schemas = new Components();
        schemas.addSchemas("CreateTask", editableFields(object("id", "created_at", "title"), true)
                .description("Task creation payload. Request bodies are capped at 2 MiB (2,097,152 bytes).")
                .addProperty("id", uuid().description("Client-generated task UUID, separate from the operation UUID."))
                .addProperty("created_at", localDateTime()));
        schemas.addSchemas("UpdateTask", editableFields(
                object("title", "description", "due_date", "priority", "recurrence", "done"), false)
                .description("Task replacement payload. Request bodies are capped at 2 MiB (2,097,152 bytes).")
                .addProperty("completion_local_date", nullable(new StringSchema().format("date")
                        .pattern("^[0-9]{4}-[0-9]{2}-[0-9]{2}$")).description("""
                        Optional. The client's local YYYY-MM-DD date when the user marked the task done. Used only
                        when this update completes a live recurring task: the server clamps it to the dates some
                        time zone (UTC-12:00 to UTC+14:00) shows at the accepted instant and derives the next
                        occurrence from it. Absent or null uses the UTC date. Never stored or returned.
                        """)));
        schemas.addSchemas("Task", object("id", "title", "description", "due_date", "priority", "recurrence", "done",
                        "created_at", "updated_at", "deleted_at", "version")
                .addProperty("id", uuid())
                .addProperty("title", new StringSchema().description("Normalized title."))
                .addProperty("description", nullable(new StringSchema()))
                .addProperty("due_date", nullable(new StringSchema()).description("""
                        Normally a YYYY-MM-DD calendar date. Dates stored before the write range are returned as
                        stored, including year zero. PostgreSQL infinity and -infinity are returned as
                        +999999999-12-31 and -999999999-01-01 respectively. Reads and deletes do not rewrite them.
                        """))
                .addProperty("priority", enumValues(Priority.values()))
                .addProperty("recurrence", enumValues(Recurrence.values()))
                .addProperty("done", new BooleanSchema())
                .addProperty("created_at", localDateTime())
                .addProperty("updated_at", instant())
                .addProperty("deleted_at", nullValue())
                .addProperty("version", version()));
        schemas.addSchemas("Tombstone", object("id", "updated_at", "deleted_at", "version")
                .addProperty("id", uuid()).addProperty("updated_at", instant())
                .addProperty("deleted_at", instant()).addProperty("version", version()));
        schemas.addSchemas("TaskPage", object("items", "next_page")
                .addProperty("items", array(ref("Task")))
                .addProperty("next_page", nullable(new StringSchema()).description("Opaque continuation token or null at the end.")));
        schemas.addSchemas("ChangePage", object("events", "next_cursor", "has_more")
                .addProperty("events", array(ref("ChangeEvent")))
                .addProperty("next_cursor", new StringSchema().description("Opaque cursor to persist with the applied page."))
                .addProperty("has_more", new BooleanSchema().description("More committed events were available at read time.")));
        schemas.addSchemas("ChangeEvent", object("version", "changes")
                .addProperty("version", version())
                .addProperty("changes", array(new Schema<>().oneOf(List.of(ref("UpsertChange"), ref("DeleteChange"))))
                        .minItems(1)));
        schemas.addSchemas("UpsertChange", change("upsert", "Task"));
        schemas.addSchemas("DeleteChange", change("delete", "Tombstone"));
        schemas.addSchemas("Error", error("code", "message"));
        schemas.addSchemas("ValidationError", error("code", "message", "errors")
                .addProperty("errors", array(ref("FieldError")).minItems(1)));
        schemas.addSchemas("FieldError", object("field", "code", "message").addProperty("field", new StringSchema())
                .addProperty("code", new StringSchema().description("""
                        Task validation codes include required, unknown_field, invalid_type, invalid_uuid,
                        invalid_datetime, invalid_date, invalid_value, blank, too_long and out_of_range.
                        """))
                .addProperty("message", new StringSchema()));
        addDeviceSchemas(schemas);
        return schemas;
    }

    private static Schema<?> editableFields(Schema<?> schema, boolean create) {
        return schema
                .addProperty("title", new StringSchema().description("Apply Java String.trim(), then require 1–100 UTF-16 code units."))
                .addProperty("description", nullable(new StringSchema()).description(create
                        ? "Trim text. Blank, null or absent text is stored as null."
                        : "Supply this key. Trim text. Blank or null clears the description."))
                .addProperty("due_date", nullable(new StringSchema().format("date").pattern("^[0-9]{4}-[0-9]{2}-[0-9]{2}$"))
                        .description("""
                                Real YYYY-MM-DD calendar date, or null to clear. New writes require
                                0001-01-01 through 9999-12-31 inclusive. A real date outside the range
                                returns the out_of_range field code. An identical retry of a legacy
                                operation replays its stored response before the range check.
                                """))
                .addProperty("priority", create ? nullable(enumValues(Priority.values()))._default("MEDIUM")
                        : enumValues(Priority.values()))
                .addProperty("recurrence", create ? nullable(enumValues(Recurrence.values()))._default("NONE")
                        : enumValues(Recurrence.values()))
                .addProperty("done", create ? new BooleanSchema()._default(false) : new BooleanSchema());
    }

    private static void addDeviceSchemas(Components schemas) {
        schemas.addSchemas("DeviceSession", object("session_id", "session_secret", "user_code", "verification_uri",
                        "expires_at", "poll_after_seconds")
                .addProperty("session_id", uuid())
                .addProperty("session_secret", new StringSchema().pattern("^[A-Za-z0-9_-]{43}$")
                        .description("Base64url session proof. Keep it private and in memory."))
                .addProperty("user_code", new StringSchema().description("Code to enter only on GitHub's verification page."))
                .addProperty("verification_uri", new StringSchema().format("uri")._const("https://github.com/login/device"))
                .addProperty("expires_at", instant())
                .addProperty("poll_after_seconds", pollInterval(5)));
        schemas.addSchemas("DevicePending", object("status", "poll_after_seconds")
                .addProperty("status", new StringSchema()._const("pending"))
                .addProperty("poll_after_seconds", pollInterval(1)));
        schemas.addSchemas("DeviceSignedIn", object("access_token", "token_type", "expires_in", "refresh_token", "account")
                .addProperty("access_token", new StringSchema().description("Daymark RS256 JWT. Keep it private and in memory."))
                .addProperty("token_type", new StringSchema()._const("Bearer"))
                .addProperty("expires_in", new IntegerSchema()._const(900).description("Token lifetime in seconds."))
                .addProperty("refresh_token", new StringSchema().pattern("^[A-Za-z0-9_-]{43}$")
                        .description("Long-lived rotating sign-in grant. Store only in the OS credential store."))
                .addProperty("account", ref("DeviceAccount")));
        schemas.addSchemas("DeviceAccount", object("id", "github_login")
                .addProperty("id", uuid().description("Daymark account UUID."))
                .addProperty("github_login", new StringSchema().description("GitHub display login.")));
    }

    private static Schema<?> object(String... required) {
        return new ObjectSchema().required(List.of(required)).additionalProperties(false);
    }

    private static Schema<?> change(String kind, String task) {
        return object("kind", "task").addProperty("kind", new StringSchema()._const(kind)).addProperty("task", ref(task));
    }

    private static Schema<?> error(String... required) {
        return object(required).addProperty("code", new StringSchema().description("Stable machine-readable error code."))
                .addProperty("message", new StringSchema());
    }

    private static ArraySchema array(Schema<?> items) {
        return new ArraySchema().items(items);
    }

    private static StringSchema enumValues(Enum<?>[] values) {
        return new StringSchema()._enum(Arrays.stream(values).map(Enum::name).toList());
    }

    private static Schema<Object> nullable(Schema<?> value) {
        var schema = new Schema<>();
        schema.setOneOf(List.of(value, nullValue()));
        return schema;
    }

    private static Schema<?> nullValue() {
        return new Schema<>().types(Set.of("null"));
    }

    private static Schema<?> localDateTime() {
        return new StringSchema().description("ISO local date-time without an offset. Historical creation time is immutable.");
    }

    private static Schema<?> instant() {
        return new StringSchema().format("date-time").description("UTC instant.");
    }

    private static Schema<?> version() {
        return new StringSchema().pattern("^[1-9][0-9]*$")
                .description("Account change number encoded as a decimal string. Never derive a cursor from it.");
    }

    private static Schema<?> pollInterval(int minimum) {
        return new IntegerSchema().minimum(BigDecimal.valueOf(minimum)).description("Minimum seconds before polling.");
    }

    static Schema<?> uuid() {
        return new StringSchema().format("uuid");
    }

    static Schema<?> ref(String name) {
        return new Schema<>().$ref("#/components/schemas/" + name);
    }
}
