package com.daymark.server;

import com.daymark.domain.TaskValidation;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TaskWriteTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final UUID TARGET = UUID.fromString("16e7a8dd-2166-4c2f-b2f4-dcb8060e6908");

    private static JsonNode update(String dueDate) {
        return JSON.readTree("{\"title\":\"t\",\"description\":null,\"due_date\":\"" + dueDate + "\","
                + "\"priority\":\"MEDIUM\",\"recurrence\":\"NONE\",\"done\":false}");
    }

    private static JsonNode create(String dueDate) {
        return JSON.readTree("{\"id\":\"" + TARGET + "\",\"created_at\":\"2026-02-28T09:00:00\","
                + "\"title\":\"t\",\"due_date\":\"" + dueDate + "\"}");
    }

    @Test
    void acceptsTheInclusiveDueDateBoundsOnCreateAndUpdate() {
        for (String bound : List.of("0001-01-01", "9999-12-31")) {
            TaskWrite created = TaskWrite.parse(create(bound), null);
            assertEquals(LocalDate.parse(bound), created.dueDate());
            assertFalse(created.dueDateOutOfRange());

            TaskWrite updated = TaskWrite.parse(update(bound), TARGET);
            assertEquals(LocalDate.parse(bound), updated.dueDate());
            assertFalse(updated.dueDateOutOfRange());
        }
    }

    @Test
    void defersOutOfRangeCheckForRealYearZeroDatesWhilePreservingParsedDate() {
        for (String early : List.of("0000-12-31", "0000-01-01", "0000-02-29")) {
            TaskWrite created = TaskWrite.parse(create(early), null);
            assertEquals(LocalDate.parse(early), created.dueDate());
            assertTrue(created.dueDateOutOfRange());

            TaskWrite updated = TaskWrite.parse(update(early), TARGET);
            assertEquals(LocalDate.parse(early), updated.dueDate());
            assertTrue(updated.dueDateOutOfRange());
        }
    }

    @Test
    void throwsOutOfRangeTogetherWithOtherValidationErrors() {
        JsonNode createWithBlankTitle = JSON.readTree("{\"id\":\"" + TARGET + "\",\"created_at\":\"2026-02-28T09:00:00\","
                + "\"title\":\"   \",\"due_date\":\"0000-02-29\"}");
        ApiException createEx = assertThrows(ApiException.class, () -> TaskWrite.parse(createWithBlankTitle, null));
        assertEquals(HttpStatus.UNPROCESSABLE_CONTENT, createEx.status);
        assertEquals("validation_failed", createEx.error.code());
        assertEquals(List.of("title", "due_date"),
                createEx.error.errors().stream().map(ApiError.FieldError::field).toList());
        assertEquals(List.of("blank", "out_of_range"),
                createEx.error.errors().stream().map(ApiError.FieldError::code).toList());

        JsonNode updateWithUnknownField = JSON.readTree("{\"title\":\"t\",\"description\":null,"
                + "\"due_date\":\"0000-12-31\",\"priority\":\"MEDIUM\",\"recurrence\":\"NONE\",\"done\":false,"
                + "\"extra\":\"nope\"}");
        ApiException updateEx = assertThrows(ApiException.class, () -> TaskWrite.parse(updateWithUnknownField, TARGET));
        assertEquals(HttpStatus.UNPROCESSABLE_CONTENT, updateEx.status);
        assertEquals("validation_failed", updateEx.error.code());
        assertEquals(List.of("extra", "due_date"),
                updateEx.error.errors().stream().map(ApiError.FieldError::field).toList());
        assertEquals(List.of("unknown_field", "out_of_range"),
                updateEx.error.errors().stream().map(ApiError.FieldError::code).toList());
    }

    @Test
    void rejectsDatesBeyondTheMaximumAndImpossibleDatesAsInvalid() {
        for (String invalid : List.of("10000-01-01", "+10000-01-01", "-0001-12-31", "0000-02-30", "9999-12-32")) {
            assertDueDateError(create(invalid), null, "invalid_date");
            assertDueDateError(update(invalid), TARGET, "invalid_date");
        }
    }

    @Test
    void supportedDueDateMatchesTheInclusiveRange() {
        assertTrue(TaskWrite.supportedDueDate(TaskWrite.MIN_DUE_DATE));
        assertTrue(TaskWrite.supportedDueDate(TaskWrite.MAX_DUE_DATE));
        assertFalse(TaskWrite.supportedDueDate(TaskWrite.MIN_DUE_DATE.minusDays(1)));
        assertFalse(TaskWrite.supportedDueDate(TaskWrite.MAX_DUE_DATE.plusDays(1)));
    }

    // The range is defined once in daymark-core so the desktop and the server cannot drift apart.
    @Test
    void supportedDueDateIsTheSharedCoreRangeAndTheErrorTextIsUnchanged() {
        assertEquals(TaskValidation.MIN_DUE_DATE, TaskWrite.MIN_DUE_DATE);
        assertEquals(TaskValidation.MAX_DUE_DATE, TaskWrite.MAX_DUE_DATE);
        for (LocalDate date : List.of(LocalDate.MIN, LocalDate.of(0, 12, 31), LocalDate.of(1, 1, 1),
                LocalDate.of(2000, 2, 29), LocalDate.of(9999, 12, 31), LocalDate.of(10000, 1, 1), LocalDate.MAX)) {
            assertEquals(TaskValidation.isSupportedDueDate(date), TaskWrite.supportedDueDate(date), date.toString());
        }
        assertEquals("due_date", TaskWrite.DUE_DATE_OUT_OF_RANGE.field());
        assertEquals("out_of_range", TaskWrite.DUE_DATE_OUT_OF_RANGE.code());
        assertEquals("Use a date from 0001-01-01 through 9999-12-31.", TaskWrite.DUE_DATE_OUT_OF_RANGE.message());
    }

    private static void assertDueDateError(JsonNode body, UUID target, String code) {
        ApiException ex = assertThrows(ApiException.class, () -> TaskWrite.parse(body, target));
        assertEquals(HttpStatus.UNPROCESSABLE_CONTENT, ex.status);
        assertEquals("validation_failed", ex.error.code());
        assertEquals(List.of(new ApiError.FieldError("due_date", code, ex.error.errors().get(0).message())),
                ex.error.errors());
    }

    @Test
    void acceptsAnOptionalCompletionLocalDateOnlyOnUpdate() {
        String base = "{\"title\":\"t\",\"description\":null,\"due_date\":null,"
                + "\"priority\":\"MEDIUM\",\"recurrence\":\"DAILY\",\"done\":true";
        assertEquals(LocalDate.parse("2026-12-03"), TaskWrite.parse(
                JSON.readTree(base + ",\"completion_local_date\":\"2026-12-03\"}"), TARGET).completionLocalDate());
        assertEquals(null, TaskWrite.parse(
                JSON.readTree(base + ",\"completion_local_date\":null}"), TARGET).completionLocalDate());
        assertEquals(null, TaskWrite.parse(JSON.readTree(base + "}"), TARGET).completionLocalDate());

        var onCreate = assertThrows(ApiException.class, () -> TaskWrite.parse(JSON.readTree(
                "{\"id\":\"" + TARGET + "\",\"created_at\":\"2026-02-28T09:00:00\",\"title\":\"t\","
                        + "\"completion_local_date\":\"2026-12-03\"}"), null));
        assertEquals(List.of(new ApiError.FieldError("completion_local_date", "unknown_field",
                "This field is not writable.")), onCreate.error.errors());
    }

    @Test
    void rejectsAMalformedCompletionLocalDate() {
        String base = "{\"title\":\"t\",\"description\":null,\"due_date\":null,"
                + "\"priority\":\"MEDIUM\",\"recurrence\":\"DAILY\",\"done\":true,\"completion_local_date\":";
        for (String bad : List.of("\"2026-02-30\"", "\"12/03/2026\"", "\"+10000-01-01\"", "20261203")) {
            var error = assertThrows(ApiException.class, () -> TaskWrite.parse(JSON.readTree(base + bad + "}"), TARGET));
            assertEquals("completion_local_date", error.error.errors().get(0).field(), bad);
        }
    }
}
