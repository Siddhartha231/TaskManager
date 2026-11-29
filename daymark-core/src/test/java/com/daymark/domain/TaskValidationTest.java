package com.daymark.domain;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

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
}
