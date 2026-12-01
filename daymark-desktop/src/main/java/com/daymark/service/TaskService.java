package com.daymark.service;

import com.daymark.domain.Priority;
import com.daymark.domain.Recurrence;
import com.daymark.domain.SuccessorIds;
import com.daymark.domain.Task;
import com.daymark.domain.TaskValidation;
import com.daymark.persistence.TaskRepository;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static com.daymark.domain.TaskValidation.DUE_DATE_RANGE;
import static com.daymark.domain.TaskValidation.checkDueDate;
import static com.daymark.domain.TaskValidation.checkTitle;
import static com.daymark.domain.TaskValidation.cleanDescription;
import static com.daymark.domain.TaskValidation.hasUnsupportedDueDate;

/**
 * Sits between the UI and the repository. The UI should never talk to
 * the repository directly. This service applies the shared validation rules
 * and coordinates storage, recurring occurrences, and Undo.
 *
 * Due dates follow the shared range in TaskValidation (0001-01-01 through 9999-12-31,
 * or no date at all). A row stored by an earlier version can still carry a date outside
 * it; such a row is kept as stored, but nothing new is written for it until the user
 * changes or clears the date.
 */
public class TaskService {

    private final TaskRepository repository;
    private final QuickAddParser quickAddParser = new QuickAddParser();

    // "what day is it" comes from a clock so the tests can pin it to a fixed date
    private final Clock clock;

    // the most recently deleted task, kept around so the delete can be undone
    private Task lastDeleted;

    public boolean isLinkedWorkspace() {
        return repository.isLinkedWorkspace();
    }

    public String uploadBlockReason(int id) {
        return repository.uploadBlockReason(id);
    }

    public boolean isProvisional(int id) {
        return repository.isProvisional(id);
    }

    public Set<Integer> provisionalTaskIds() {
        return repository.provisionalTaskIds();
    }

    public TaskService(TaskRepository repository) {
        this(repository, Clock.systemDefaultZone());
    }

    public TaskService(TaskRepository repository, Clock clock) {
        this.repository = repository;
        this.clock = clock;
    }

    public List<Task> getAllTasks() {
        return repository.findAll();
    }

    public Task createTask(String title, String description, LocalDate dueDate, Priority priority) {
        return createTask(title, description, dueDate, priority, Recurrence.NONE);
    }

    public Task createTask(String title, String description, LocalDate dueDate, Priority priority,
                           Recurrence recurrence) {
        String cleanTitle = checkTitle(title);
        checkDueDate(dueDate);
        if (priority == null) {
            priority = Priority.MEDIUM;
        }
        if (recurrence == null) {
            recurrence = Recurrence.NONE;
        }
        Task task = new Task(cleanTitle, cleanDescription(description), dueDate, priority)
                .withRecurrence(recurrence);
        return repository.insert(task);
    }

    // Creates a task from one line of text like "essay due fri !high".
    // See QuickAddParser for what it understands.
    public Task quickAdd(String text) {
        Task parsed = quickAddParser.parse(text, LocalDate.now(clock));
        return createTask(parsed.title(), parsed.description(), parsed.dueDate(),
                parsed.priority(), parsed.recurrence());
    }

    /**
     * What an import did: how many rows were saved, and which rows were not and why.
     * {@code row} is the row's position among the data rows of the file (the header is not
     * counted and blank lines are skipped), so the user can find it in a spreadsheet.
     */
    public record ImportResult(int imported, List<RejectedRow> rejected) {
        public record RejectedRow(int row, String title, String reason) { }

        public int skipped() {
            return rejected.size();
        }
    }

    /**
     * Saves tasks that came from a file. Each one goes through the same title and due-date
     * checks as everything else, and the ones that fail are skipped instead of stopping the
     * import. Returns how many were saved and why each skipped row was refused, so the UI can
     * report the affected rows instead of failing silently.
     */
    public ImportResult importTasks(List<Task> tasks) {
        List<ImportResult.RejectedRow> rejected = new ArrayList<>();
        int imported = 0;
        int row = 0;
        for (Task task : tasks) {
            row++;
            try {
                Task clean = task.asNewTask()
                        .withTitle(checkTitle(task.title()))
                        .withDescription(cleanDescription(task.description()));
                checkDueDate(clean.dueDate());
                repository.insert(clean);
                imported++;
            } catch (IllegalArgumentException e) {
                // bad title or due date: skip this row, but say which one and why
                rejected.add(new ImportResult.RejectedRow(row,
                        task.title() == null ? "" : task.title().trim(), e.getMessage()));
            } catch (IllegalStateException e) {
                rejected.add(new ImportResult.RejectedRow(row,
                        task.title() == null ? "" : task.title().trim(), e.getMessage()));
                for (int unattempted = row; unattempted < tasks.size(); unattempted++) {
                    rejected.add(new ImportResult.RejectedRow(unattempted + 1,
                            tasks.get(unattempted).title(), "Import stopped after a database error."));
                }
                break;
            }
        }
        return new ImportResult(imported, List.copyOf(rejected));
    }

    public Task updateTask(Task task) {
        Task clean = task.withTitle(checkTitle(task.title()))
                .withDescription(cleanDescription(task.description()));
        // also covers a legacy row whose stored date is outside the range: an edit that keeps
        // that date is refused until the user changes or clears it
        checkDueDate(clean.dueDate());
        return repository.inTransaction(transaction -> {
            Task current = transaction.findById(clean.id());
            if (current != null && !current.done() && clean.done()) {
                completeTask(transaction, clean);
            } else {
                transaction.update(clean);
            }
            return clean;
        });
    }

    public void markDone(int id) {
        repository.inTransaction(transaction -> {
            Task task = transaction.findById(id);
            if (task != null && !task.done()) {
                requireSupportedDueDate(task);
                completeTask(transaction, task.withDone(true));
            }
            return null;
        });
    }

    private void completeTask(TaskRepository transaction, Task completed) {
        if (transaction.isLinkedWorkspace()) {
            // Correcting an upload-blocked task creates it on the server. A completed create has no successor.
            boolean createsOnServer = transaction.uploadBlockReason(completed.id()) != null;
            Task next = createsOnServer ? null : nextOccurrence(completed);
            transaction.update(completed);
            if (next != null) {
                transaction.insertProvisionalSuccessor(completed, next);
            }
            return;
        }
        boolean hasLocalSuccessor = transaction.hasLocalSuccessor(completed);
        Task next = hasLocalSuccessor ? null : nextOccurrence(completed);
        transaction.update(completed);
        if (next != null) {
            transaction.insertLocalSuccessor(completed, next);
        }
    }

    public void markUndone(int id) {
        repository.inTransaction(transaction -> {
            Task task = transaction.findById(id);
            if (task != null && task.done()) {
                requireSupportedDueDate(task);
                transaction.update(task.withDone(false));
            }
            return null;
        });
    }

    public void deleteTask(int id) {
        Task deleted = repository.inTransaction(transaction -> {
            Task task = transaction.findById(id);
            if (task == null) {
                return null;
            }
            transaction.delete(id);
            return task;
        });
        if (deleted != null) {
            lastDeleted = deleted;
        }
    }

    public boolean canUndoDelete() {
        return lastDeleted != null;
    }

    // Puts the most recently deleted task back. Returns it, or null if there is nothing to undo.
    // (It gets a new id, everything else is the same as before - including a legacy due date
    // or missing created_at, since this restores the row exactly as it was stored.)
    public Task undoDelete() {
        if (lastDeleted == null) {
            return null;
        }
        Task deleted = lastDeleted;
        Task restored = repository.inTransaction(transaction -> transaction.restoreDeleted(deleted));
        lastDeleted = null;
        return restored;
    }

    // A repeating task comes back as a new task with the next due date. Returns null for a
    // task that doesn't repeat. Throws when the next due date would fall outside the shared
    // range, so the caller must not have written the completion yet.
    private Task nextOccurrence(Task completed) {
        if (completed.recurrence() == Recurrence.NONE) {
            return null;
        }
        Clock recurrenceClock = isLinkedWorkspace() ? clock.withZone(ZoneOffset.UTC) : clock;
        LocalDate next = completed.recurrence().nextDueDate(completed.dueDate(), LocalDate.now(recurrenceClock));
        if (!TaskValidation.isSupportedDueDate(next)) {
            throw new IllegalArgumentException("Completing this task would schedule its next occurrence outside "
                    + DUE_DATE_RANGE + ", so it was not marked done. Change its due date or set Repeats to Never first.");
        }
        UUID syncId = isLinkedWorkspace()
                ? SuccessorIds.forParent(completed.syncId())
                : UUID.randomUUID();
        return new Task(0, completed.title(), completed.description(), next, completed.priority(),
                false, LocalDateTime.now(recurrenceClock), completed.recurrence(), syncId);
    }

    // A row stored by an earlier version can still carry a date outside the shared range. It is
    // kept as stored, but marking it done or undone would write that date again, so the user has
    // to change or clear the date first.
    private static void requireSupportedDueDate(Task task) {
        if (hasUnsupportedDueDate(task)) {
            throw new IllegalArgumentException("This task's due date (" + task.dueDate() + ") is outside "
                    + DUE_DATE_RANGE + ", so it cannot be changed yet. Edit the task and change or clear the due date first.");
        }
    }
}
