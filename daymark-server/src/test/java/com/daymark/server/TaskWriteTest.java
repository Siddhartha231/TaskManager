package com.daymark.server;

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
            assertEquals(LocalDate.parse(bound), TaskWrite.parse(create(bound), null).dueDate());
            assertEquals(LocalDate.parse(bound), TaskWrite.parse(update(bound), TARGET).dueDate());
        }
    }

    @Test
    void rejectsRealDatesBeforeTheMinimumAsOutOfRange() {
        for (String early : List.of("0000-12-31", "0000-01-01", "0000-02-29")) {
            assertDueDateError(create(early), null, "out_of_range");
            assertDueDateError(update(early), TARGET, "out_of_range");
        }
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

    private static void assertDueDateError(JsonNode body, UUID target, String code) {
        ApiException ex = assertThrows(ApiException.class, () -> TaskWrite.parse(body, target));
        assertEquals(HttpStatus.UNPROCESSABLE_CONTENT, ex.status);
        assertEquals("validation_failed", ex.error.code());
        assertEquals(List.of(new ApiError.FieldError("due_date", code, ex.error.errors().get(0).message())),
                ex.error.errors());
    }
}
