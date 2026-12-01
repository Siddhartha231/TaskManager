package com.daymark.domain;

import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * The validation rules every Daymark client applies before a task is written. They live in
 * daymark-core so the desktop app and the server enforce the same rules from one definition.
 */
public final class TaskValidation {
    /**
     * The approved due-date write range, inclusive. It is the range the API accepts (see
     * docs/API-CONTRACT.md), so a date the desktop stores can always be uploaded later. Only new
     * writes are checked: a date stored before this rule existed is kept exactly as stored.
     */
    public static final LocalDate MIN_DUE_DATE = LocalDate.of(1, 1, 1);
    public static final LocalDate MAX_DUE_DATE = LocalDate.of(9999, 12, 31);

    /** The same range as text, so every message that names it says the same thing. */
    public static final String DUE_DATE_RANGE = "0001-01-01 through 9999-12-31";

    public static final String DUE_DATE_OUT_OF_RANGE_MESSAGE = "Due date must be from " + DUE_DATE_RANGE;
    public static final String CREATED_AT_OUT_OF_RANGE_MESSAGE = "Creation time must be from " + DUE_DATE_RANGE;

    private TaskValidation() { }

    public static String checkTitle(String title) {
        String trimmed = title == null ? "" : title.trim();
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException("Title cannot be empty");
        }
        if (trimmed.length() > 100) {
            throw new IllegalArgumentException("Title is too long (max 100 characters)");
        }
        return trimmed;
    }

    public static String cleanDescription(String description) {
        String trimmed = description == null ? "" : description.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    /**
     * Whether a real calendar date is inside the approved write range. Null is not a date, so it
     * is not "supported" here; a task without a due date is fine, see checkDueDate.
     */
    public static boolean isSupportedDueDate(LocalDate date) {
        return date != null && !date.isBefore(MIN_DUE_DATE) && !date.isAfter(MAX_DUE_DATE);
    }

    /**
     * Returns the date unchanged when it is null (no due date) or inside the approved range, and
     * throws IllegalArgumentException with a clear message otherwise. Everything that writes a task
     * goes through here, so the desktop and the server agree on which dates are allowed.
     */
    public static LocalDate checkDueDate(LocalDate dueDate) {
        if (dueDate != null && !isSupportedDueDate(dueDate)) {
            throw new IllegalArgumentException(DUE_DATE_OUT_OF_RANGE_MESSAGE);
        }
        return dueDate;
    }

    /**
     * Ensures a task creation timestamp is non-null and has a calendar date within the supported
     * 4-digit year range (0001-01-01 through 9999-12-31) before persisting or queuing a POST.
     */
    public static LocalDateTime checkCreatedAt(LocalDateTime createdAt) {
        if (createdAt == null) {
            throw new IllegalArgumentException("Created timestamp cannot be null");
        }
        if (!isSupportedDueDate(createdAt.toLocalDate())) {
            throw new IllegalArgumentException(CREATED_AT_OUT_OF_RANGE_MESSAGE);
        }
        return createdAt;
    }

    /**
     * Whether a task still carries a date outside the approved range. Only a row stored by an
     * earlier version can be like this, because new writes go through checkDueDate. Such a row is
     * kept exactly as stored and flagged for the user instead of being rewritten or uploaded.
     */
    public static boolean hasUnsupportedDueDate(Task task) {
        return task.dueDate() != null && !isSupportedDueDate(task.dueDate());
    }
}
