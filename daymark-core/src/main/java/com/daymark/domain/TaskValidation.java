package com.daymark.domain;

public final class TaskValidation {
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
}
