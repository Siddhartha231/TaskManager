package com.daymark.domain;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Objects;
import java.util.UUID;

/**
 * A task is immutable - to change one you make a copy with the with...() methods
 * and save the copy. That way nothing can modify a task behind the service's back.
 */
public record Task(int id, String title, String description, LocalDate dueDate,
                   Priority priority, boolean done, LocalDateTime createdAt, Recurrence recurrence,
                   UUID syncId) {

    public Task {
        Objects.requireNonNull(syncId, "syncId");
    }

    // Retain the previous full constructor for callers that do not provide a sync identity.
    public Task(int id, String title, String description, LocalDate dueDate,
                Priority priority, boolean done, LocalDateTime createdAt, Recurrence recurrence) {
        this(id, title, description, dueDate, priority, done, createdAt, recurrence, UUID.randomUUID());
    }

    // for new tasks, the real id comes back from the repository after insert
    public Task(String title, String description, LocalDate dueDate, Priority priority) {
        this(0, title, description, dueDate, priority, false, LocalDateTime.now(), Recurrence.NONE,
                UUID.randomUUID());
    }

    public boolean isOverdue() {
        return isOverdue(LocalDate.now());
    }

    /** Overdue relative to {@code today}, which callers take from their clock and chosen time zone. */
    public boolean isOverdue(LocalDate today) {
        if (done || dueDate == null) {
            return false;
        }
        return dueDate.isBefore(today);
    }

    public Task withId(int newId) {
        return new Task(newId, title, description, dueDate, priority, done, createdAt, recurrence, syncId);
    }

    /** Copy this task as a new logical task while retaining its task history and fields. */
    public Task asNewTask() {
        return new Task(0, title, description, dueDate, priority, done, createdAt, recurrence,
                UUID.randomUUID());
    }

    public Task withTitle(String newTitle) {
        return new Task(id, newTitle, description, dueDate, priority, done, createdAt, recurrence, syncId);
    }

    public Task withDescription(String newDescription) {
        return new Task(id, title, newDescription, dueDate, priority, done, createdAt, recurrence, syncId);
    }

    public Task withDueDate(LocalDate newDueDate) {
        return new Task(id, title, description, newDueDate, priority, done, createdAt, recurrence, syncId);
    }

    public Task withPriority(Priority newPriority) {
        return new Task(id, title, description, dueDate, newPriority, done, createdAt, recurrence, syncId);
    }

    public Task withDone(boolean newDone) {
        return new Task(id, title, description, dueDate, priority, newDone, createdAt, recurrence, syncId);
    }

    public Task withRecurrence(Recurrence newRecurrence) {
        return new Task(id, title, description, dueDate, priority, done, createdAt, newRecurrence, syncId);
    }

    @Override
    public String toString() {
        return "Task #" + id + " " + title + " (" + priority + ", due " + dueDate + ")";
    }
}
