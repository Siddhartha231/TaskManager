package com.daymark.server;

import com.daymark.domain.Priority;
import com.daymark.domain.Recurrence;
import com.daymark.domain.TaskValidation;
import tools.jackson.databind.JsonNode;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

record TaskWrite(UUID id, LocalDateTime createdAt, String title, String description, LocalDate dueDate,
                 Priority priority, Recurrence recurrence, boolean done, boolean dueDateOutOfRange,
                 LocalDate completionLocalDate) {
    static final String COMPLETION_LOCAL_DATE = "completion_local_date";

    private static final Set<String> EDITABLE =
            Set.of("title", "description", "due_date", "priority", "recurrence", "done");
    private static final Pattern UUID_TEXT = Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");
    private static final Pattern DATE_TEXT = Pattern.compile("[0-9]{4}-[0-9]{2}-[0-9]{2}");
    // the range is defined once in daymark-core so the desktop and the server cannot drift apart
    static final LocalDate MIN_DUE_DATE = TaskValidation.MIN_DUE_DATE;
    static final LocalDate MAX_DUE_DATE = TaskValidation.MAX_DUE_DATE;
    static final ApiError.FieldError DUE_DATE_OUT_OF_RANGE = new ApiError.FieldError(
            "due_date", "out_of_range", "Use a date from " + TaskValidation.DUE_DATE_RANGE + ".");

    static boolean supportedDueDate(LocalDate date) {
        return TaskValidation.isSupportedDueDate(date);
    }

    static UUID uuid(String value) {
        return value != null && UUID_TEXT.matcher(value).matches() ? UUID.fromString(value) : null;
    }

    static TaskWrite parse(JsonNode body, UUID target) {
        if (!body.isObject()) {
            throw ApiException.validation(List.of(new ApiError.FieldError("body", "invalid_type",
                    "The task body must be a JSON object.")));
        }

        Fields fields = new Fields(body, target == null);
        for (String name : body.propertyNames()) {
            if (!EDITABLE.contains(name) && !(fields.create && (name.equals("id") || name.equals("created_at")))
                    && !(!fields.create && name.equals(COMPLETION_LOCAL_DATE))) {
                fields.error(name, "unknown_field", "This field is not writable.");
            }
        }

        UUID id = fields.create ? uuid(fields.text("id", true, false)) : target;
        if (fields.create && id == null && fields.hasText("id")) {
            fields.error("id", "invalid_uuid", "A UUID is required.");
        }
        LocalDateTime created = fields.create ? fields.createdAt() : null;
        String title = fields.title();
        String description = TaskValidation.cleanDescription(fields.text("description", !fields.create, true));
        LocalDate due = fields.dueDate();
        Priority priority = fields.enumValue("priority", Priority.class, Priority.MEDIUM);
        Recurrence recurrence = fields.enumValue("recurrence", Recurrence.class, Recurrence.NONE);
        boolean done = fields.done();
        LocalDate completionLocalDate = fields.create ? null : fields.completionLocalDate();

        if (fields.errors.size() > (fields.dueDateOutOfRange ? 1 : 0)) {
            throw ApiException.validation(fields.errors);
        }
        return new TaskWrite(id, created, title, description, due, priority, recurrence, done, fields.dueDateOutOfRange,
                completionLocalDate);
    }

    private static final class Fields {
        private final JsonNode body;
        private final boolean create;
        private final List<ApiError.FieldError> errors = new ArrayList<>();
        private boolean dueDateOutOfRange;

        Fields(JsonNode body, boolean create) {
            this.body = body;
            this.create = create;
        }

        void error(String field, String code, String message) {
            errors.add(new ApiError.FieldError(field, code, message));
        }

        boolean hasText(String name) {
            JsonNode value = body.get(name);
            return value != null && value.isString();
        }

        String text(String name, boolean required, boolean nullable) {
            JsonNode value = value(name, required, nullable);
            if (value == null) {
                return null;
            }
            if (!value.isString()) {
                error(name, "invalid_type", "A string is required.");
                return null;
            }
            return value.stringValue();
        }

        private JsonNode value(String name, boolean required, boolean nullable) {
            JsonNode value = body.get(name);
            if (value == null) {
                if (required) {
                    error(name, "required", "This field is required.");
                }
                return null;
            }
            if (value.isNull()) {
                if (!nullable) {
                    error(name, "invalid_type", "This field cannot be null.");
                }
                return null;
            }
            return value;
        }

        String title() {
            String raw = text("title", true, false);
            if (raw == null) {
                return null;
            }
            try {
                return TaskValidation.checkTitle(raw);
            } catch (IllegalArgumentException ex) {
                error("title", raw.trim().isEmpty() ? "blank" : "too_long", ex.getMessage() + ".");
                return null;
            }
        }

        LocalDateTime createdAt() {
            String raw = text("created_at", true, false);
            if (raw == null) {
                return null;
            }
            try {
                return LocalDateTime.parse(raw, DateTimeFormatter.ISO_LOCAL_DATE_TIME);
            } catch (DateTimeParseException ex) {
                error("created_at", "invalid_datetime", "Use an ISO local date-time without an offset.");
                return null;
            }
        }

        LocalDate dueDate() {
            LocalDate date = calendarDate("due_date", !create);
            if (date == null) {
                return null;
            }
            if (!supportedDueDate(date)) {
                dueDateOutOfRange = true;
                errors.add(DUE_DATE_OUT_OF_RANGE);
            }
            return date;
        }

        // The client's local date at completion; only recurrence uses it, and the server clamps it.
        LocalDate completionLocalDate() {
            return calendarDate(COMPLETION_LOCAL_DATE, false);
        }

        private LocalDate calendarDate(String name, boolean required) {
            String raw = text(name, required, true);
            if (raw == null) {
                return null;
            }
            LocalDate date = null;
            try {
                if (DATE_TEXT.matcher(raw).matches()) {
                    date = LocalDate.parse(raw);
                }
            } catch (DateTimeParseException ignored) {
                // The error is the same for invalid syntax and invalid dates.
            }
            if (date == null) {
                error(name, "invalid_date", "Use a real calendar date in YYYY-MM-DD form.");
            }
            return date;
        }

        <E extends Enum<E>> E enumValue(String name, Class<E> type, E defaultValue) {
            String raw = text(name, !create, create);
            if (raw == null) {
                return defaultValue;
            }
            try {
                return Enum.valueOf(type, raw);
            } catch (IllegalArgumentException ex) {
                error(name, "invalid_value", "Use an approved uppercase value.");
                return defaultValue;
            }
        }

        boolean done() {
            JsonNode value = value("done", !create, false);
            if (value == null) {
                return false;
            }
            if (!value.isBoolean()) {
                error("done", "invalid_type", "A boolean is required.");
                return false;
            }
            return value.booleanValue();
        }
    }
}
