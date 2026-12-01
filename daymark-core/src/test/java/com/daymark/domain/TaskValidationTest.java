package com.daymark.domain;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TaskValidationTest {
    @Test
    void trimsTitleUsingJavaTrimRules() {
        assertEquals("Draft outline", TaskValidation.checkTitle(" \tDraft outline\n"));
        assertEquals("\u00a0Draft\u00a0", TaskValidation.checkTitle("\u00a0Draft\u00a0"));
    }

    @Test
    void rejectsNullAndBlankTitlesWithExistingMessage() {
        assertEquals("Title cannot be empty",
                assertThrows(IllegalArgumentException.class, () -> TaskValidation.checkTitle(null)).getMessage());
        assertEquals("Title cannot be empty",
                assertThrows(IllegalArgumentException.class, () -> TaskValidation.checkTitle(" \t\n")).getMessage());
    }

    @Test
    void measuresLengthAfterTrimmingInUtf16CodeUnits() {
        String title = "\ud83d\ude00".repeat(50);
        assertEquals(title, TaskValidation.checkTitle(" " + title + " "));
        assertEquals("Title is too long (max 100 characters)",
                assertThrows(IllegalArgumentException.class, () -> TaskValidation.checkTitle(title + "x")).getMessage());
    }

    @Test
    void trimsNonblankDescriptionsAndNormalizesEmptyDescriptionsToNull() {
        assertEquals("notes", TaskValidation.cleanDescription(" \tnotes\n"));
        assertNull(TaskValidation.cleanDescription(" \t\n"));
        assertNull(TaskValidation.cleanDescription(null));
    }

    // ---- due dates: the one range every client enforces (0001-01-01 through 9999-12-31) ----

    @Test
    void dueDateRangeIsInclusiveAndMatchesTheApiContract() {
        assertEquals(LocalDate.of(1, 1, 1), TaskValidation.MIN_DUE_DATE);
        assertEquals(LocalDate.of(9999, 12, 31), TaskValidation.MAX_DUE_DATE);
        assertEquals("0001-01-01 through 9999-12-31", TaskValidation.DUE_DATE_RANGE);
        assertEquals("Due date must be from 0001-01-01 through 9999-12-31",
                TaskValidation.DUE_DATE_OUT_OF_RANGE_MESSAGE);
    }

    @Test
    void acceptsBothBoundariesAndLeapDaysInsideTheRange() {
        for (LocalDate accepted : List.of(
                TaskValidation.MIN_DUE_DATE, LocalDate.of(1, 1, 2),
                LocalDate.of(4, 2, 29), LocalDate.of(1600, 2, 29), LocalDate.of(1900, 2, 28),
                LocalDate.of(2000, 2, 29), LocalDate.of(2025, 3, 12), LocalDate.of(2024, 2, 29),
                LocalDate.of(9996, 2, 29), LocalDate.of(9999, 12, 30), TaskValidation.MAX_DUE_DATE)) {
            assertEquals(accepted, TaskValidation.checkDueDate(accepted), accepted.toString());
            assertTrue(TaskValidation.isSupportedDueDate(accepted), accepted.toString());
        }
    }

    @Test
    void keepsNullDueDatesNullable() {
        // "no due date" has always been allowed and must stay that way
        assertNull(TaskValidation.checkDueDate(null));
        assertFalse(TaskValidation.isSupportedDueDate(null), "null is not a date");
    }

    @Test
    void rejectsTheDatesJustOutsideBothBoundariesAndAnyOtherRealDateOutside() {
        for (LocalDate rejected : List.of(
                LocalDate.MIN, LocalDate.of(-1, 12, 31), LocalDate.of(0, 1, 1), LocalDate.of(0, 2, 29),
                LocalDate.of(0, 12, 31), TaskValidation.MIN_DUE_DATE.minusDays(1),
                TaskValidation.MAX_DUE_DATE.plusDays(1), LocalDate.of(10000, 1, 1), LocalDate.MAX)) {
            IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                    () -> TaskValidation.checkDueDate(rejected), rejected.toString());
            assertEquals(TaskValidation.DUE_DATE_OUT_OF_RANGE_MESSAGE, ex.getMessage(), rejected.toString());
            assertFalse(TaskValidation.isSupportedDueDate(rejected), rejected.toString());
        }
    }

    @Test
    void flagsOnlyStoredDatesOutsideTheRange() {
        // only a row written by an earlier version can carry one of these
        assertTrue(TaskValidation.hasUnsupportedDueDate(
                new Task("Year zero", null, LocalDate.of(0, 2, 29), Priority.LOW)));
        assertTrue(TaskValidation.hasUnsupportedDueDate(
                new Task("Far future", null, LocalDate.of(10000, 1, 1), Priority.LOW)));
        assertFalse(TaskValidation.hasUnsupportedDueDate(
                new Task("No date", null, null, Priority.LOW)));
        assertFalse(TaskValidation.hasUnsupportedDueDate(
                new Task("First day", null, TaskValidation.MIN_DUE_DATE, Priority.LOW)));
        assertFalse(TaskValidation.hasUnsupportedDueDate(
                new Task("Last day", null, TaskValidation.MAX_DUE_DATE, Priority.LOW)));
    }

    @Test
    void checkCreatedAtAcceptsYears0001Through9999AndRejectsNullOrOutOfRange() {
        LocalDateTime earliest = LocalDateTime.of(1, 1, 1, 0, 0, 0);
        LocalDateTime latest = LocalDateTime.of(9999, 12, 31, 23, 59, 59);
        assertEquals(earliest, TaskValidation.checkCreatedAt(earliest));
        assertEquals(latest, TaskValidation.checkCreatedAt(latest));

        assertEquals("Created timestamp cannot be null",
                assertThrows(IllegalArgumentException.class, () -> TaskValidation.checkCreatedAt(null)).getMessage());
        for (LocalDateTime rejected : List.of(
                LocalDateTime.of(0, 12, 31, 23, 59),
                LocalDateTime.of(-1, 1, 1, 0, 0),
                LocalDateTime.of(10000, 1, 1, 0, 0))) {
            IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                    () -> TaskValidation.checkCreatedAt(rejected));
            assertEquals(TaskValidation.CREATED_AT_OUT_OF_RANGE_MESSAGE, ex.getMessage());
        }
    }
}
